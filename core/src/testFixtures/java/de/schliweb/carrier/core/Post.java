package de.schliweb.carrier.core;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/**
 * A small IMAP server for the tests, with a certificate nobody vouches for. It knows what the app uses, and
 * writes down everything it is asked: {@link #commands}.
 */
public final class Post implements Closeable {
    public static final String USER = "erika";
    public static final String PASSWORD = "gehe\"im\\ü";

    public static final class Kept {
        final byte[] raw;
        public String flags;
        long modSeq;
        final long arrived;

        Kept(byte[] raw, String flags, long modSeq, long arrived) {
            this.raw = raw;
            this.flags = flags;
            this.modSeq = modSeq;
            this.arrived = arrived;
        }
    }

    public static final class Box {
        public final TreeMap<Long, Kept> letters = new TreeMap<>();
        final TreeMap<Long, Long> gone = new TreeMap<>();
        public long validity = 1000;
        long next = 1;
        String marks = "";
    }

    public final Map<String, Box> boxes = new LinkedHashMap<>();
    public final List<String> commands = new CopyOnWriteArrayList<>();
    /** What it says it can. */
    public volatile String abilities = "IMAP4rev1 AUTH=PLAIN IDLE ENABLE CONDSTORE QRESYNC";
    /** Letters it says NO to. */
    public final TreeSet<Long> broken = new TreeSet<>();
    public volatile int logins;

    private static KeyStore store;
    private final SSLServerSocket server;
    private final List<SSLSocket> lines = new CopyOnWriteArrayList<>();
    private long modSeq = 1;
    private volatile boolean isClosed;

    public Post() throws Exception {
        this(0);
    }

    public Post(int port) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store(), "geheim".toCharArray());
        context.init(keys.getKeyManagers(), null, null);
        server = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(port, 50, InetAddress.getLoopbackAddress());
        box("INBOX");
        start("post", this::listen);
    }

    /** Made with Java's own keytool, once for all tests. */
    static synchronized KeyStore store() throws Exception {
        if (store == null) {
            Path folder = Files.createTempDirectory("post");
            Path file = folder.resolve("post.p12");
            String tool = System.getProperty("java.home") + File.separator + "bin" + File.separator + "keytool";
            Process made = new ProcessBuilder(tool, "-genkeypair", "-alias", "post", "-keyalg", "EC", "-groupname",
                    "secp256r1", "-dname", "CN=mail.example.org", "-ext", "san=dns:mail.example.org", "-validity", "30",
                    "-storetype", "PKCS12", "-storepass", "geheim", "-keystore", file.toString())
                    .redirectErrorStream(true).start();
            String said = new String(made.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (made.waitFor() != 0) {
                throw new IOException(said);
            }
            KeyStore loaded = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(file)) {
                loaded.load(in, "geheim".toCharArray());
            }
            Files.delete(file);
            Files.delete(folder);
            store = loaded;
        }
        return store;
    }

    public int port() {
        return server.getLocalPort();
    }

    public String fingerprint() throws Exception {
        return Tls.fingerprint((X509Certificate) store().getCertificate("post"));
    }

    public X509Certificate certificate() throws Exception {
        return (X509Certificate) store().getCertificate("post");
    }

    public Account account() throws Exception {
        return new Account("test", "Erika", "localhost", port(), USER, fingerprint());
    }

    // ---- What happens in the boxes

    public synchronized Box box(String name) {
        return boxes.computeIfAbsent(name, k -> new Box());
    }

    public synchronized Box box(String name, String marks) {
        Box box = box(name);
        box.marks = marks;
        return box;
    }

    public synchronized long put(String box, String raw, String flags, Instant arrived) {
        return put(box, raw.replace("\r\n", "\n").replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8), flags, arrived);
    }

    public synchronized long put(String name, byte[] raw, String flags, Instant arrived) {
        Box box = box(name);
        box.letters.put(box.next, new Kept(raw, flags, ++modSeq, arrived.toEpochMilli()));
        notifyAll();
        return box.next++;
    }

    public synchronized void flag(String box, long uid, String flags) {
        box(box).letters.get(uid).flags = flags;
        box(box).letters.get(uid).modSeq = ++modSeq;
        notifyAll();
    }

    public synchronized void take(String box, long uid) {
        box(box).letters.remove(uid);
        box(box).gone.put(uid, ++modSeq);
        notifyAll();
    }

    /** As after restoring a backup: the numbers mean other letters now. */
    public synchronized void renumber(String name) {
        Box box = box(name);
        List<Kept> all = new ArrayList<>(box.letters.values());
        box.letters.clear();
        box.gone.clear();
        box.validity++;
        box.next = 1;
        for (int i = all.size() - 1; i >= 0; i--) {
            box.letters.put(box.next++, all.get(i));
        }
        notifyAll();
    }

    /** All lines are cut, as when the network goes away. */
    public void cut() throws IOException {
        for (SSLSocket line : lines) {
            line.close();
        }
    }

    // ---- The lines

    private interface Work {
        void run() throws Exception;
    }

    private void start(String name, Work work) {
        Thread thread = new Thread(() -> {
            try {
                work.run();
            } catch (IOException e) {
                // the line is cut
            } catch (Exception e) {
                if (!isClosed) {
                    e.printStackTrace();
                }
            }
        }, name);
        thread.setDaemon(true);
        thread.start();
    }

    private void listen() throws Exception {
        while (!isClosed) {
            SSLSocket line = (SSLSocket) server.accept();
            lines.add(line);
            start("post line", () -> {
                try (line) {
                    talk(line);
                } finally {
                    lines.remove(line);
                }
            });
        }
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder text = new StringBuilder();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) {
                throw new IOException("end");
            }
            if (c != '\r') {
                text.append((char) c);
            }
        }
        return text.toString();
    }

    private static void say(OutputStream out, String text) throws IOException {
        out.write((text + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static List<String> words(String text) {
        List<String> words = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"|\\S+").matcher(text);
        while (m.find()) {
            words.add(m.group(1) == null ? m.group() : m.group(1).replaceAll("\\\\(.)", "$1"));
        }
        return words;
    }

    private void talk(SSLSocket socket) throws Exception {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        say(out, "* OK [CAPABILITY IMAP4rev1] ready");
        boolean isIn = false;
        boolean isQresync = false;
        Box open = null;
        while (true) {
            String line = line(in);
            List<String> words = words(line);
            String tag = words.get(0);
            String what = words.get(1).toUpperCase(Locale.ROOT);
            commands.add(line.substring(tag.length() + 1).replace(PASSWORD, "***"));
            if (!isIn && !List.of("CAPABILITY", "LOGIN", "AUTHENTICATE", "LOGOUT").contains(what)) {
                say(out, tag + " BAD not now");
                continue;
            }
            switch (what) {
                case "CAPABILITY" -> {
                    say(out, "* CAPABILITY " + abilities);
                    say(out, tag + " OK done");
                }
                case "LOGIN", "AUTHENTICATE" -> {
                    String user;
                    String password;
                    if (what.equals("LOGIN")) {
                        user = words.get(2);
                        password = new String(words.get(3).getBytes(StandardCharsets.ISO_8859_1), StandardCharsets.UTF_8);
                    } else {
                        say(out, "+ ");
                        String[] parts = new String(Base64.getDecoder().decode(line(in)), StandardCharsets.UTF_8).split("\0");
                        user = parts[1];
                        password = parts[2];
                    }
                    logins++;
                    isIn = user.equals(USER) && password.equals(PASSWORD);
                    say(out, tag + (isIn ? " OK welcome" : " NO [AUTHENTICATIONFAILED] Authentication failed."));
                }
                case "ENABLE" -> {
                    isQresync = true;
                    say(out, "* ENABLED QRESYNC");
                    say(out, tag + " OK done");
                }
                case "LIST" -> {
                    synchronized (this) {
                        for (Map.Entry<String, Box> box : boxes.entrySet()) {
                            say(out, "* LIST (" + box.getValue().marks + ") \"/\" \"" + box.getKey() + "\"");
                        }
                    }
                    say(out, tag + " OK done");
                }
                case "EXAMINE" -> {
                    synchronized (this) {
                        open = boxes.get(words.get(2));
                        if (open == null) {
                            say(out, tag + " NO [NONEXISTENT] no such box");
                            break;
                        }
                        say(out, "* FLAGS (\\Seen \\Answered \\Flagged \\Deleted \\Draft)");
                        say(out, "* " + open.letters.size() + " EXISTS");
                        say(out, "* 0 RECENT");
                        say(out, "* OK [UIDVALIDITY " + open.validity + "] ok");
                        say(out, "* OK [UIDNEXT " + open.next + "] ok");
                        if (abilities.contains("CONDSTORE")) {
                            say(out, "* OK [HIGHESTMODSEQ " + modSeq + "] ok");
                        }
                        if (isQresync && line.contains("(QRESYNC (")) {
                            String[] since = line.replaceAll(".*QRESYNC \\(|\\)+$", "").split(" ");
                            if (Long.parseLong(since[0]) == open.validity) {
                                long seq = Long.parseLong(since[1]);
                                String gone = String.join(",", open.gone.entrySet().stream()
                                        .filter(e -> e.getValue() > seq).map(e -> e.getKey().toString()).toList());
                                if (!gone.isEmpty()) {
                                    say(out, "* VANISHED (EARLIER) " + gone);
                                }
                                int number = 0;
                                for (Map.Entry<Long, Kept> one : open.letters.entrySet()) {
                                    number++;
                                    if (one.getValue().modSeq > seq) {
                                        say(out, "* " + number + " FETCH (UID " + one.getKey() + " FLAGS ("
                                                + one.getValue().flags + ") MODSEQ (" + one.getValue().modSeq + "))");
                                    }
                                }
                            }
                        }
                    }
                    say(out, tag + " OK [READ-ONLY] done");
                }
                case "UID" -> {
                    byte[] answer;
                    boolean isRefused = false;
                    synchronized (this) {
                        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
                        int number = 0;
                        for (Map.Entry<Long, Kept> one : open.letters.entrySet()) {
                            number++;
                            if (isIn(one.getKey(), words.get(3), open)) {
                                if (line.contains("BODY") && broken.contains(one.getKey())) {
                                    isRefused = true;
                                    break;
                                }
                                fetch(all, number, one.getKey(), one.getValue(), line);
                            }
                        }
                        answer = all.toByteArray();
                    }
                    out.write(answer);
                    say(out, tag + (isRefused ? " NO [SERVERBUG] cannot read it" : " OK done"));
                }
                case "IDLE" -> {
                    say(out, "+ idling");
                    Box watched = open;
                    long before;
                    synchronized (this) {
                        before = modSeq;
                    }
                    boolean[] isOver = {false};
                    start("post idle", () -> {
                        long seen = before;
                        synchronized (this) {
                            while (!isOver[0] && !isClosed) {
                                if (modSeq != seen) {
                                    seen = modSeq;
                                    say(out, "* " + watched.letters.size() + " EXISTS");
                                }
                                wait(1000);
                            }
                        }
                    });
                    line(in); // DONE
                    synchronized (this) {
                        isOver[0] = true;
                        notifyAll();
                    }
                    say(out, tag + " OK done");
                }
                case "APPEND" -> {
                    Box box = boxes.get(words.get(2));
                    if (box == null) {
                        say(out, tag + " NO [TRYCREATE] no such box");
                        break;
                    }
                    int size = Integer.parseInt(line.replaceAll(".*\\{(\\d+)\\}$", "$1"));
                    say(out, "+ go on");
                    byte[] raw = in.readNBytes(size);
                    line(in);
                    put(words.get(2), raw, line.replaceAll(".*\\((.*)\\).*", "$1"), Instant.now());
                    say(out, tag + " OK done");
                }
                case "LOGOUT" -> {
                    say(out, "* BYE");
                    say(out, tag + " OK done");
                    return;
                }
                default -> say(out, tag + " BAD unknown");
            }
        }
    }

    private static boolean isIn(long uid, String set, Box box) {
        for (String one : set.split(",")) {
            String[] ends = one.split(":");
            long last = box.letters.isEmpty() ? 0 : box.letters.lastKey();
            long a = ends[0].equals("*") ? last : Long.parseLong(ends[0]);
            long b = ends.length == 1 ? a : ends[1].equals("*") ? last : Long.parseLong(ends[1]);
            if (uid >= Math.min(a, b) && uid <= Math.max(a, b)) {
                return true;
            }
        }
        return false;
    }

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd-MMM-yyyy HH:mm:ss Z", Locale.US).withZone(ZoneOffset.UTC);

    private static void fetch(OutputStream out, int number, long uid, Kept kept, String what) throws IOException {
        StringBuilder text = new StringBuilder("* " + number + " FETCH (UID " + uid);
        if (what.contains("FLAGS")) {
            text.append(" FLAGS (").append(kept.flags).append(") RFC822.SIZE ").append(kept.raw.length)
                    .append(" INTERNALDATE \"").append(DATE.format(Instant.ofEpochMilli(kept.arrived))).append('"');
        }
        if (what.contains("BODY.PEEK[]")) {
            int most = what.contains("<0.") ? Integer.parseInt(what.replaceAll(".*<0\\.(\\d+)>.*", "$1")) : Integer.MAX_VALUE;
            int size = Math.min(most, kept.raw.length);
            text.append(" BODY[]").append(what.contains("<0.") ? "<0>" : "").append(" {").append(size).append("}\r\n");
            out.write(text.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(kept.raw, 0, size);
            text.setLength(0);
        }
        out.write(text.append(")\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    @Override
    public void close() throws IOException {
        isClosed = true;
        server.close();
        cut();
        synchronized (this) {
            notifyAll();
        }
    }
}
