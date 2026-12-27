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
        public final byte[] raw;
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

        /** The number of the last change in here. */
        long highest() {
            long most = 1;
            for (Kept one : letters.values()) {
                most = Math.max(most, one.modSeq);
            }
            for (long one : gone.values()) {
                most = Math.max(most, one);
            }
            return most;
        }
    }

    public final Map<String, Box> boxes = new LinkedHashMap<>();
    public final List<String> commands = new CopyOnWriteArrayList<>();
    /** What it says it can. */
    public volatile String abilities = "IMAP4rev1 AUTH=PLAIN IDLE ENABLE CONDSTORE QRESYNC MOVE UIDPLUS COMPRESS=DEFLATE";
    /** Letters it says NO to. */
    public final TreeSet<Long> broken = new TreeSet<>();
    /** Letters at which it hangs up, as Dovecot does. */
    public final TreeSet<Long> deadly = new TreeSet<>();
    /** The line that next ends its waiting gets no answer any more and is not closed either, as behind a router that has forgotten it. */
    public final java.util.concurrent.atomic.AtomicBoolean dead = new java.util.concurrent.atomic.AtomicBoolean();
    /** Letters that are listed, but left out when their text is asked for, without a word. */
    public final java.util.Set<Long> silent = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** It has trouble with every letter for the moment. */
    public volatile boolean isInTrouble;
    /** How many bytes went out to those who asked, on all lines. */
    public final java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong();
    /** Says that a letter may be put in, and then takes none of it. */
    public volatile boolean takesNothing;
    /** A command with {@link #slowAt} in it is answered only when this is at zero. */
    public volatile java.util.concurrent.CountDownLatch slow;
    public volatile String slowAt = "";
    /** A command with this in it gets no answer, once: the line is dead, and nobody says so. */
    public final java.util.concurrent.atomic.AtomicReference<String> deafTo = new java.util.concurrent.atomic.AtomicReference<>();
    public volatile int logins;
    /** It does what begins like this, and is gone before it says so. */
    public volatile String hangsUpAfter;
    public volatile String delimiter = "/";
    /** Folders whose names go out as they are, without quotes. */
    public final java.util.Set<String> bare = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Letters that went with a folder. */
    public volatile int lost;
    /** After every MOVE another letter comes into the box moved from, as often as this says. */
    public volatile int comingIn;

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
                .createServerSocket(port, 50, Post.here());
        box("INBOX");
        start("post", this::listen);
    }

    /**
     * Made with Java's own keytool, once for all tests. Where there is no keytool, on Android, the
     * build has made it the same way and put it next to the tests.
     */
    static synchronized KeyStore store() throws Exception {
        if (store == null) {
            try (InputStream made = Post.class.getResourceAsStream("/post.p12")) {
                if (made != null) {
                    KeyStore loaded = KeyStore.getInstance("PKCS12");
                    loaded.load(made, "geheim".toCharArray());
                    store = loaded;
                    return store;
                }
            }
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

    /**
     * Where "localhost" leads, as the tests ask for it. Not the loopback address Java names: on
     * Android that is ::1, and "localhost" is 127.0.0.1.
     */
    static InetAddress here() throws IOException {
        return InetAddress.getByName("localhost");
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
        OutputStream out = new java.io.FilterOutputStream(socket.getOutputStream()) {
            @Override
            public void write(int b) throws IOException {
                out.write(b);
                sent.incrementAndGet();
            }

            @Override
            public void write(byte[] bytes, int from, int length) throws IOException {
                out.write(bytes, from, length);
                sent.addAndGet(length);
            }
        };
        say(out, "* OK [CAPABILITY IMAP4rev1] ready");
        boolean isIn = false;
        boolean isQresync = false;
        Box open = null;
        boolean isReadOnly = true;
        long visible = 0; // a line knows of letters only from its last command
        long told = 0; // up to which change
        String last = "";
        while (true) {
            if (hangsUpAfter != null && last.startsWith(hangsUpAfter)) {
                return;
            }
            String line = line(in);
            java.util.concurrent.CountDownLatch held = slow;
            if (held != null && !slowAt.isEmpty() && line.contains(slowAt)) {
                held.await(30, java.util.concurrent.TimeUnit.SECONDS);
            }
            String deaf = deafTo.get();
            if (deaf != null && line.contains(deaf) && deafTo.compareAndSet(deaf, null)) {
                while (!isClosed) {
                    Thread.sleep(50);
                }
                return;
            }
            List<String> words = words(line);
            String tag = words.get(0);
            String what = words.get(1).toUpperCase(Locale.ROOT);
            last = line.substring(tag.length() + 1);
            commands.add(last.replace(PASSWORD, "***"));
            if (!isIn && !List.of("CAPABILITY", "LOGIN", "AUTHENTICATE", "LOGOUT").contains(what)) {
                say(out, tag + " BAD not now");
                continue;
            }
            switch (what) {
                case "COMPRESS" -> {
                    say(out, tag + " OK from here on");
                    in = new BufferedInputStream(new java.util.zip.InflaterInputStream(in, new java.util.zip.Inflater(true)));
                    out = new java.util.zip.DeflaterOutputStream(out, new java.util.zip.Deflater(-1, true), 1 << 14, true);
                }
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
                            String name = bare.contains(box.getKey()) ? box.getKey() : '"' + box.getKey() + '"';
                            say(out, "* LIST (" + box.getValue().marks + ") \"" + delimiter + "\" " + name);
                            if (line.contains("RETURN (STATUS (") && !box.getValue().marks.contains("\\Noselect")) {
                                Box its = box.getValue();
                                say(out, "* STATUS " + name + " (MESSAGES " + its.letters.size() + " UIDVALIDITY " + its.validity
                                        + " HIGHESTMODSEQ " + its.highest() + ")");
                            }
                        }
                    }
                    say(out, tag + " OK done");
                }
                case "EXAMINE", "SELECT" -> {
                    isReadOnly = what.equals("EXAMINE");
                    synchronized (this) {
                        open = boxes.get(words.get(2));
                        if (open == null) {
                            say(out, tag + " NO [NONEXISTENT] no such box");
                            break;
                        }
                        visible = open.next;
                        told = modSeq;
                        say(out, "* FLAGS (\\Seen \\Answered \\Flagged \\Deleted \\Draft)");
                        say(out, "* " + open.letters.size() + " EXISTS");
                        say(out, "* 0 RECENT");
                        say(out, "* OK [UIDVALIDITY " + open.validity + "] ok");
                        say(out, "* OK [UIDNEXT " + open.next + "] ok");
                        if (abilities.contains("CONDSTORE")) {
                            say(out, "* OK [HIGHESTMODSEQ " + open.highest() + "] ok");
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
                    say(out, tag + (isReadOnly ? " OK [READ-ONLY] done" : " OK [READ-WRITE] done"));
                }
                case "UID" -> {
                    if (words.get(2).equals("SEARCH")) {
                        StringBuilder all = new StringBuilder("* SEARCH");
                        synchronized (this) {
                            for (long uid : open.letters.keySet()) {
                                if (uid < visible) {
                                    all.append(' ').append(uid);
                                }
                            }
                        }
                        say(out, all.toString());
                        say(out, tag + " OK done");
                        break;
                    }
                    if (!words.get(2).equals("FETCH")) {
                        String answer = isReadOnly ? "NO read-only" : change(open, words, isQresync, out);
                        if (hangsUpAfter == null || !last.startsWith(hangsUpAfter)) {
                            say(out, tag + " " + answer);
                        }
                        break;
                    }
                    byte[] answer;
                    boolean isRefused = false;
                    boolean isOver = false;
                    synchronized (this) {
                        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
                        int number = 0;
                        for (Map.Entry<Long, Kept> one : open.letters.entrySet()) {
                            number++;
                            long since = line.contains("(CHANGEDSINCE ") ? Long.parseLong(line.replaceAll(".*\\(CHANGEDSINCE (\\d+)\\).*", "$1")) : -1;
                            if (one.getKey() < visible && isIn(one.getKey(), words.get(3), open) && one.getValue().modSeq > since) {
                                if (line.contains("BODY") && deadly.contains(one.getKey())) {
                                    isOver = true;
                                    break;
                                }
                                if (line.contains("BODY") && (isInTrouble || broken.contains(one.getKey()))) {
                                    isRefused = true;
                                    break;
                                }
                                if (line.contains("BODY") && silent.contains(one.getKey())) {
                                    continue;
                                }
                                fetch(all, number, one.getKey(), one.getValue(), line);
                            }
                        }
                        answer = all.toByteArray();
                        visible = open.next;
                        if (told != modSeq) { // as Dovecot does, before it says OK
                            told = modSeq;
                            all.writeBytes(("* " + open.letters.size() + " EXISTS\r\n").getBytes(StandardCharsets.US_ASCII));
                            answer = all.toByteArray();
                        }
                    }
                    out.write(answer);
                    if (isOver) {
                        say(out, "* BYE FETCH failed");
                        return;
                    }
                    say(out, tag + (isRefused ? " NO [SERVERBUG] cannot read it" : " OK done"));
                }
                case "IDLE" -> {
                    say(out, "+ idling");
                    Box watched = open;
                    OutputStream wire = out;
                    long before = told;
                    long[] now = {told};
                    boolean[] isOver = {false};
                    start("post idle", () -> {
                        long seen = before;
                        synchronized (this) {
                            while (!isOver[0] && !isClosed) {
                                if (modSeq != seen) {
                                    seen = modSeq;
                                    now[0] = seen;
                                    say(wire, "* " + watched.letters.size() + " EXISTS");
                                }
                                wait(1000);
                            }
                        }
                    });
                    line(in); // DONE
                    synchronized (this) {
                        isOver[0] = true;
                        told = now[0];
                        visible = watched.next;
                        notifyAll();
                    }
                    if (dead.getAndSet(false)) {
                        while (line(in) != null) {
                            // nothing is said to whatever comes
                        }
                        return;
                    }
                    say(out, tag + " OK done");
                }
                case "RENAME" -> {
                    synchronized (this) {
                        String to = words.get(3);
                        if (boxes.containsKey(to) || !boxes.containsKey(words.get(2))) {
                            say(out, tag + " NO cannot");
                            break;
                        }
                        for (String name : List.copyOf(boxes.keySet())) {
                            if (name.equals(words.get(2)) || name.startsWith(words.get(2) + delimiter)) {
                                boxes.put(to + name.substring(words.get(2).length()), boxes.remove(name));
                            }
                        }
                    }
                    say(out, tag + " OK done");
                }
                case "DELETE" -> {
                    Box gone = boxes.remove(words.get(2));
                    lost += gone == null ? 0 : gone.letters.size();
                    say(out, tag + (gone == null ? " NO there is none" : " OK done"));
                }
                case "SUBSCRIBE", "UNSUBSCRIBE" -> say(out, tag + " OK done");
                case "CREATE" -> {
                    if (boxes.containsKey(words.get(2))) {
                        say(out, tag + " NO [ALREADYEXISTS] there is one");
                        break;
                    }
                    box(words.get(2));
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
                    while (takesNothing && !isClosed) {
                        Thread.sleep(20);
                    }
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

    /** MOVE, COPY, STORE and EXPUNGE, on letters by their numbers. */
    private synchronized String change(Box open, List<String> words, boolean isQresync, OutputStream out) throws IOException {
        String what = words.get(2);
        if (what.equals("MOVE") && !abilities.contains("MOVE") || what.equals("EXPUNGE") && !abilities.contains("UIDPLUS")) {
            return "BAD unknown";
        }
        List<Long> uids = open.letters.keySet().stream().filter(uid -> isIn(uid, words.get(3), open)).toList();
        if (what.equals("STORE")) {
            String flag = words.get(5).replaceAll("[()]", "");
            for (long uid : uids) {
                String rest = open.letters.get(uid).flags.replace(flag, "").strip().replace("  ", " ");
                open.letters.get(uid).flags = words.get(4).startsWith("+") ? (rest + " " + flag).strip() : rest;
                open.letters.get(uid).modSeq = ++modSeq;
            }
            notifyAll();
            return "OK done";
        }
        String copied = "";
        if (!what.equals("EXPUNGE")) {
            Box to = boxes.get(words.get(4));
            if (to == null) {
                return "NO [TRYCREATE] no such box";
            }
            List<String> there = new ArrayList<>();
            for (long uid : uids) {
                Kept one = open.letters.get(uid);
                to.letters.put(to.next, new Kept(one.raw, one.flags, ++modSeq, one.arrived));
                there.add(String.valueOf(to.next++));
            }
            if (!uids.isEmpty() && abilities.contains("UIDPLUS")) {
                copied = "OK [COPYUID " + to.validity + " " + String.join(",", uids.stream().map(String::valueOf).toList())
                        + " " + String.join(",", there) + "] ";
            }
        }
        if (what.equals("MOVE") && !copied.isEmpty()) {
            say(out, "* " + copied + "moved");
        }
        if (!what.equals("COPY")) {
            for (long uid : uids) {
                if (what.equals("EXPUNGE") && !open.letters.get(uid).flags.contains("Deleted")) {
                    continue;
                }
                int number = open.letters.headMap(uid, true).size();
                open.letters.remove(uid);
                open.gone.put(uid, ++modSeq);
                say(out, isQresync ? "* VANISHED " + uid : "* " + number + " EXPUNGE");
            }
        }
        if (what.equals("MOVE") && comingIn > 0) {
            comingIn--;
            open.letters.put(open.next++, new Kept("Subject: spaet\r\n\r\nx".getBytes(StandardCharsets.UTF_8), "", ++modSeq, 1));
        }
        notifyAll();
        return what.equals("COPY") && !copied.isEmpty() ? copied + "done" : "OK done";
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

    private static String structure(Part part) {
        String[] type = (part.type + "/x").split("/");
        if (type[0].equals("multipart") && !part.parts.isEmpty()) {
            StringBuilder all = new StringBuilder("(");
            part.parts.forEach(one -> all.append(structure(one)));
            return all.append(" \"").append(type[1]).append("\" NIL NIL NIL)").toString();
        }
        return "(\"" + type[0] + "\" \"" + type[1] + "\" NIL NIL NIL \"7bit\" " + part.length() + (type[0].equals("text") ? " 1" : "")
                + " NIL NIL NIL)";
    }

    private static void fetch(OutputStream out, int number, long uid, Kept kept, String what) throws IOException {
        StringBuilder text = new StringBuilder("* " + number + " FETCH (UID " + uid);
        if (what.contains("FLAGS")) {
            text.append(" FLAGS (").append(kept.flags).append(") RFC822.SIZE ").append(kept.raw.length)
                    .append(" INTERNALDATE \"").append(DATE.format(Instant.ofEpochMilli(kept.arrived))).append('"');
        }
        if (what.contains("BODYSTRUCTURE")) {
            text.append(" BODYSTRUCTURE ").append(structure(Part.of(kept.raw)));
        }
        if (what.contains("BODY.PEEK[HEADER] BODY.PEEK[TEXT]<0.")) {
            int head = new String(kept.raw, StandardCharsets.ISO_8859_1).indexOf("\r\n\r\n");
            head = head < 0 ? kept.raw.length : head + 4;
            int size = Math.min(Integer.parseInt(what.replaceAll(".*<0\\.(\\d+)>.*", "$1")), kept.raw.length - head);
            text.append(" BODY[HEADER] {").append(head).append("}\r\n");
            out.write(text.toString().getBytes(StandardCharsets.ISO_8859_1));
            out.write(kept.raw, 0, head);
            out.write((" BODY[TEXT]<0> {" + size + "}\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(kept.raw, head, size);
            text.setLength(0);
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
