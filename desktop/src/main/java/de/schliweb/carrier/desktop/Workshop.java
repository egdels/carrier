package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Seals;
import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Wire;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * The app's end of a {@link Worker}. Letters come from anybody, so another process reads them and decodes
 * their pictures. On macOS it is shut in: no network, no files but Java's own, no other programs. It is ended
 * when it takes too long and begun again when it is needed. Where it cannot be shut in, letters are shown as
 * plain text, without pictures.
 */
class Workshop implements AutoCloseable, Digest.Maker {
    /** The process cannot be started: nothing is wrong with the letter. */
    static final class NoWorker extends IOException {
        private static final long serialVersionUID = 1L;

        NoWorker(Throwable cause) {
            super("the process that reads letters does not start", cause);
        }
    }

    record Picture(int width, int height, int[] pixels) {}

    private static final String SANDBOX = "/usr/bin/sandbox-exec";
    private static final ScheduledExecutorService GUARDS = Executors.newSingleThreadScheduledExecutor(run -> {
        Thread thread = new Thread(run, "worker guard");
        thread.setDaemon(true);
        return thread;
    });

    /** Not the guards' thread: this one may have to wait for an answer that a guard has to end. */
    private static final ScheduledExecutorService RESTS = Executors.newSingleThreadScheduledExecutor(run -> {
        Thread thread = new Thread(run, "worker rest");
        thread.setDaemon(true);
        return thread;
    });

    /** Whether the system can shut it in; asked once, by starting one so. */
    private static Boolean canShutIn;

    private volatile Process process;
    private DataInputStream in;
    private DataOutputStream out;
    private boolean isShutIn;
    private volatile boolean isClosed;
    /** What is open in the process, so that it can be opened again after it was lost. */
    private byte[] openedRaw;

    private final long restAfter;
    private long lastUsed;
    private boolean isRestPlanned;

    Workshop() {
        this(60_000);
    }

    /**
     * @param restAfter the process is ended when nobody has asked it anything for so many milliseconds. That gives
     *     its memory back, and a letter that has taken it over is gone as well.
     */
    Workshop(long restAfter) {
        this.restAfter = restAfter;
    }

    private void planRest(long wait) {
        isRestPlanned = true;
        RESTS.schedule(this::rest, wait, TimeUnit.MILLISECONDS);
    }

    private synchronized void rest() {
        isRestPlanned = false;
        long left = lastUsed + restAfter - System.nanoTime() / 1_000_000;
        if (process == null) {
            return;
        }
        if (left > 0) {
            planRest(left);
        } else {
            stop();
        }
    }

    private interface Asking<T> {
        T ask() throws IOException;
    }

    private void start() throws NoWorker {
        if (isClosed) {
            throw new NoWorker(null);
        }
        if (process != null && process.isAlive()) {
            return;
        }
        if (canBeShutIn()) {
            start(true);
        } else {
            start(false);
        }
    }

    private void start(boolean shutIn) throws NoWorker {
        stop();
        try {
            ProcessBuilder builder = new ProcessBuilder(command(shutIn));
            builder.directory(new File(System.getProperty("java.home")));
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            environment(builder);
            process = builder.start();
            in = new DataInputStream(new BufferedInputStream(process.getInputStream(), 1 << 16));
            out = new DataOutputStream(new BufferedOutputStream(process.getOutputStream(), 1 << 16));
            isShutIn = shutIn;
            within(30, () -> {
                if (in.read() != Worker.HELLO) {
                    throw new IOException("no greeting");
                }
                return null;
            });
        } catch (IOException e) {
            stop();
            throw new NoWorker(e);
        }
    }

    /** Nothing of the user's. Without a HOME Java asks macOS who the user is, which the sandbox forbids, and crashes. */
    static void environment(ProcessBuilder builder) {
        String root = builder.environment().get("SystemRoot"); // Windows cannot do without
        builder.environment().clear();
        builder.environment().put("HOME", "/");
        if (root != null) {
            builder.environment().put("SystemRoot", root);
        }
    }

    static boolean canBeShutIn() {
        synchronized (Workshop.class) {
            if (canShutIn == null) {
                canShutIn = false;
                if (new File(SANDBOX).canExecute()) {
                    try (Workshop trial = new Workshop()) {
                        trial.start(true);
                        canShutIn = true;
                    } catch (NoWorker e) {
                        System.getLogger("Workshop").log(System.Logger.Level.WARNING, "cannot be shut in", e);
                    }
                }
            }
            return canShutIn;
        }
    }

    static List<String> command(boolean shutIn) {
        String home = System.getProperty("java.home");
        String java = home + File.separator + "bin" + File.separator + (File.separatorChar == '\\' ? "java.exe" : "java");
        List<String> worker = new ArrayList<>(List.of(java, "-Xmx768m", "-Xss2m", "-XX:+UseSerialGC",
                "-XX:-UsePerfData", "-XX:+DisableAttachMechanism", "-XX:-CreateCoredumpOnCrash",
                "-XX:+SuppressFatalErrorMessage", "-Djava.awt.headless=true"));
        List<String> readable = new ArrayList<>(List.of(home));
        String main = Worker.class.getName();
        String modules = System.getProperty("jdk.module.path", "");
        String path = Worker.class.getModule().isNamed() ? modules : System.getProperty("java.class.path");
        List<String> places = Arrays.stream(path.split(File.pathSeparator)).filter(one -> !one.isEmpty())
                .map(one -> new File(one).getAbsolutePath()).toList();
        readable.addAll(places);
        if (Worker.class.getModule().isNamed()) {
            if (!places.isEmpty()) { // from the build; the finished app has everything in its runtime
                worker.addAll(List.of("--module-path", String.join(File.pathSeparator, places)));
            }
            worker.addAll(List.of("--module", Worker.class.getModule().getName() + "/" + main));
        } else {
            worker.addAll(List.of("-cp", String.join(File.pathSeparator, places), main));
        }
        if (!shutIn) {
            return worker;
        }
        List<String> all = new ArrayList<>(List.of(SANDBOX, "-p", profile(java, readable)));
        all.addAll(worker);
        return all;
    }

    /** Everything is forbidden but this. */
    private static String profile(String java, List<String> readable) {
        StringBuilder places = new StringBuilder();
        readable.forEach(place -> places.append(" (subpath ").append(quoted(place)).append(')'));
        return """
                (version 1)
                (deny default)
                (allow process-exec* (literal %s))
                (allow file-read-metadata)
                (allow file-read* (literal "/") (subpath "/usr/lib") (subpath "/usr/share") (subpath "/System")
                    (literal "/dev/null") (literal "/dev/random") (literal "/dev/urandom")
                    (literal "/private/etc/localtime") (subpath "/private/var/db/timezone")
                    (subpath "/private/var/db/dyld")%s)
                (allow file-write-data (literal "/dev/null"))
                (allow sysctl-read)
                """.formatted(quoted(java), places);
    }

    private static String quoted(String path) {
        String real;
        try {
            real = new File(path).getCanonicalPath();
        } catch (IOException e) {
            real = path;
        }
        return '"' + real.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /** Ends the process if it does not answer in time; then reading its answer fails. */
    private <T> T within(int seconds, Asking<T> asking) throws IOException {
        Process mine = process;
        ScheduledFuture<?> guard = GUARDS.schedule(mine::destroyForcibly, seconds, TimeUnit.SECONDS);
        try {
            return asking.ask();
        } catch (IOException | RuntimeException e) {
            stop(); // whatever comes after that cannot be understood any more
            throw e;
        } finally {
            guard.cancel(false);
            lastUsed = System.nanoTime() / 1_000_000;
            if (!isRestPlanned) {
                planRest(restAfter);
            }
        }
    }

    private void stop() {
        if (process != null) {
            process.destroyForcibly();
            process = null;
        }
    }

    /** For the tests. */
    synchronized Process process() {
        return process;
    }

    synchronized boolean isShutIn() throws NoWorker {
        start();
        return isShutIn;
    }

    // ---- What it is asked

    @Override
    public synchronized List<Digest> digest(List<byte[]> letters) throws IOException {
        if (letters.isEmpty()) {
            return List.of();
        }
        start();
        try {
            return digestNow(letters);
        } catch (NoWorker e) {
            throw e;
        } catch (IOException e) {
            if (isClosed) {
                throw e;
            }
            if (letters.size() == 1) {
                return List.of(Digest.NONE); // this one brings it down
            }
            List<Digest> all = new ArrayList<>();
            for (byte[] letter : letters) {
                all.addAll(digest(List.of(letter)));
            }
            return all;
        }
    }

    private List<Digest> digestNow(List<byte[]> letters) throws IOException {
        return within(30, () -> {
            out.writeByte(Worker.DIGEST);
            out.writeInt(letters.size());
            for (byte[] letter : letters) {
                Wire.bytes(out, letter);
            }
            out.flush();
            List<Digest> all = new ArrayList<>();
            for (int i = 0; i < letters.size(); i++) {
                all.add(Wire.digest(in));
            }
            return all;
        });
    }

    /** The OpenPGP keys, each to be overwritten after use; see {@link Seals}. */
    record Keys(List<Seals.Own> own, byte[] others) {
        boolean isEmpty() {
            return own.isEmpty() && others.length == 0;
        }
    }

    /**
     * Asked when a letter turns out to be encrypted (true) or only signed (false); may give null. For a signed
     * one nothing private is to come: the process has read a stranger's letter by then.
     */
    private volatile java.util.function.Function<Boolean, Keys> keys = toOpen -> null;

    void setKeys(java.util.function.Function<Boolean, Keys> keys) {
        this.keys = keys;
    }

    /** Null if nothing can be made of it. */
    synchronized Letter open(byte[] raw) throws NoWorker {
        openedRaw = null;
        Letter letter = openNow(raw);
        // Only a letter that needs them gets the keys into the process that reads it.
        if (letter != null && (letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.NO_KEY
                || letter.seal().proof() == de.schliweb.carrier.core.Envelope.Proof.UNCHECKED)) {
            Keys known = keys.apply(letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.NO_KEY);
            if (known != null && !known.isEmpty()) {
                try {
                    Letter sealed = openSealed(raw, known);
                    letter = sealed == null ? letter : sealed;
                } finally {
                    for (Seals.Own one : known.own()) {
                        java.util.Arrays.fill(one.key(), (byte) 0);
                        java.util.Arrays.fill(one.password(), (char) 0);
                    }
                }
            }
        }
        openedRaw = letter == null ? null : raw;
        return letter == null || isShutIn ? letter : plain(letter);
    }

    private Letter openNow(byte[] raw) throws NoWorker {
        start();
        try {
            return within(30, () -> {
                out.writeByte(Worker.OPEN);
                Wire.bytes(out, raw);
                out.flush();
                return isYes() ? Wire.letter(in) : null;
            });
        } catch (IOException e) {
            return null;
        }
    }

    private Letter openSealed(byte[] raw, Keys known) throws NoWorker {
        start();
        List<byte[]> passwords = new ArrayList<>();
        for (Seals.Own one : known.own()) {
            java.nio.ByteBuffer encoded = java.nio.charset.StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(one.password()));
            passwords.add(java.util.Arrays.copyOf(encoded.array(), encoded.limit())); // the buffer may be longer than what is in it
            java.util.Arrays.fill(encoded.array(), (byte) 0);
        }
        try {
            return within(60, () -> {
                out.writeByte(Worker.OPEN_SEALED);
                Wire.bytes(out, raw);
                out.writeInt(known.own().size());
                for (int i = 0; i < known.own().size(); i++) {
                    Wire.bytes(out, known.own().get(i).key());
                    Wire.bytes(out, passwords.get(i));
                }
                Wire.bytes(out, known.others());
                out.flush();
                return isYes() ? Wire.letter(in) : null;
            });
        } catch (IOException e) {
            return null;
        } finally {
            passwords.forEach(one -> java.util.Arrays.fill(one, (byte) 0));
        }
    }

    private static final int MOST_LINKS = 1000;

    /** Only its text, for where the process cannot be shut in. Links stay: where one leads is said, and asked, before it opens. */
    static Letter plain(Letter all) {
        List<Block.Run> runs = Block.onlyLinks(all.blocks().stream().filter(b -> b.kind() != Block.Kind.IMAGE).toList(), MOST_LINKS);
        Block one = new Block(Block.Kind.TEXT, 0, 0, "", runs, -1, List.of());
        List<Letter.Attachment> attachments = all.attachments().stream()
                .map(a -> new Letter.Attachment(a.number(), a.name(), a.type(), a.size(), false)).toList();
        return new Letter(all.subject(), all.from(), all.to(), all.cc(), all.bcc(), all.replyTo(), all.messageId(),
                all.references(), all.date(), List.of(one),
                attachments, all.remoteImages(), all.isCut(), "", all.seal());
    }

    private boolean isYes() throws IOException {
        int answer = in.read();
        if (answer != Worker.YES && answer != Worker.NO) {
            throw new IOException("no answer");
        }
        return answer == Worker.YES;
    }

    private boolean isOpenStill() throws NoWorker {
        if (openedRaw == null) {
            return false;
        }
        return process != null && process.isAlive() || openNow(openedRaw) != null;
    }

    /** What is attached to the letter opened last; null if it cannot be had. */
    synchronized byte[] content(int number) throws NoWorker {
        if (!isOpenStill()) {
            return null;
        }
        try {
            return within(30, () -> {
                out.writeByte(Worker.CONTENT);
                out.writeInt(number);
                out.flush();
                return isYes() ? Wire.bytes(in, Worker.MOST_BYTES) : null;
            });
        } catch (IOException e) {
            return null;
        }
    }

    /** The same as a picture; null if it is none, or the process is not shut in. */
    synchronized Picture picture(int number) throws NoWorker {
        if (!isOpenStill() || !isShutIn) {
            return null;
        }
        try {
            return within(20, () -> {
                out.writeByte(Worker.PICTURE);
                out.writeInt(number);
                out.flush();
                if (!isYes()) {
                    return null;
                }
                int width = in.readInt();
                int height = in.readInt();
                if (width < 1 || width > Worker.WIDEST || height < 1 || height > Worker.HIGHEST) {
                    throw new IOException("bad size");
                }
                int[] pixels = new int[width * height];
                byte[] row = new byte[4 * width];
                for (int y = 0; y < height; y++) {
                    in.readFully(row);
                    java.nio.ByteBuffer.wrap(row).asIntBuffer().get(pixels, y * width, width);
                }
                return new Picture(width, height, pixels);
            });
        } catch (IOException e) {
            return null;
        }
    }

    /** The process goes at once, also when somebody is waiting for it. */
    @Override
    public void close() {
        isClosed = true;
        Process mine = process;
        if (mine != null) {
            mine.destroyForcibly();
        }
    }
}
