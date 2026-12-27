package de.schliweb.carrier.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.SSLSocket;

/**
 * Talks to an IMAP server (RFC 9051 and 3501). For reading, folders are opened with EXAMINE and letters fetched
 * with BODY.PEEK, so that nothing changes by that, not even the mark for "read". What does change something
 * stands together under "What is changed", and works only on letters named by their numbers.
 *
 * <p>For one thread; only {@link #wake} and {@link #close} may come from others.
 */
final class Imap implements Closeable {
    /** The server says no, and why. */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;
        private final String code;

        Refused(String code, String text) {
            super(Clean.line(text));
            this.code = code;
        }

        String code() {
            return code;
        }
    }

    /** User or password are wrong, or this way of logging in is not wanted. */
    static final class LoginRefused extends IOException {
        private static final long serialVersionUID = 1L;

        LoginRefused(String text) {
            super(Clean.line(text));
        }
    }

    record Listed(String name, String delimiter, Set<String> marks) {}

    /** A folder after opening it. {@code modSeq} is 0 if the server does not count changes. */
    record Opened(int exists, long uidValidity, long uidNext, long modSeq) {}

    /** What a folder holds, said without opening it. */
    record Status(long exists, long uidValidity, long modSeq) {}

    /** What a server says about letters, as it says it. */
    interface Heard {
        /** Any of the values may be missing: then it is -1 or null. */
        default void letter(long uid, int flags, int size, long arrived, byte[] body) throws IOException {}

        default void gone(List<long[]> uids) throws IOException {}
    }

    private static final int LONGEST_LINE = 16 << 20;
    private static final int MOST_VALUES = 2_000_000;
    private static final int DEEPEST = 30;
    /** The tests have less patience. */
    static volatile int timeout = 60_000;

    private final SSLSocket socket;
    private InputStream in;
    private OutputStream out;
    private Set<String> can = Set.of();
    private int number;
    private long literalLimit = 64 << 20;
    private volatile boolean isWoken;
    private boolean changesAreNews;
    /** Said beside an answer to something else, so that {@link #idle} would never hear of it. */
    private boolean hasNews;
    private boolean asksFlags;

    Imap(String host, int port, String pin, String user, String password) throws IOException {
        socket = Tls.connect(host, port, pin, 20_000, plain -> below = plain);
        try {
            socket.setSoTimeout(timeout);
            in = new BufferedInputStream(socket.getInputStream(), 1 << 16);
            out = socket.getOutputStream();
            Reply greeting = read();
            if (!greeting.kind.equals("OK")) {
                throw new Refused(greeting.code, greeting.text);
            }
            // The greeting is not asked for abilities: those before the login may be others.
            command("CAPABILITY", null);
            logIn(user, password);
            command("CAPABILITY", null);
            compress();
            if (can.contains("QRESYNC") && can.contains("ENABLE")) {
                command("ENABLE QRESYNC", null);
                changesAreNews = true;
            }
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * From here on both sides press what they say, if the server can do that: heads and texts shrink to a third
     * or less, files in letters by a quarter. Only after the login, so that the password is never pressed
     * together with anything somebody else has written.
     */
    private void compress() throws IOException {
        if (!can.contains("COMPRESS=DEFLATE")) {
            return;
        }
        try {
            command("COMPRESS DEFLATE", null);
        } catch (Refused e) {
            return; // then as it is
        }
        // What the server has sent after its OK is pressed already, and may lie in the buffer: so around that.
        in = new BufferedInputStream(new java.util.zip.InflaterInputStream(in, new java.util.zip.Inflater(true), 1 << 14), 1 << 16);
        out = new java.util.zip.DeflaterOutputStream(out, new java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true),
                1 << 14, true);
    }

    private void logIn(String user, String password) throws IOException {
        try {
            if (can.contains("AUTH=PLAIN")) {
                byte[] secret = ("\0" + user + "\0" + password).getBytes(StandardCharsets.UTF_8);
                String tag = begin("AUTHENTICATE PLAIN");
                try {
                    Reply reply = read();
                    while (!reply.kind.equals("+")) {
                        if (reply.tag.equals(tag)) {
                            finish(reply);
                        }
                        reply = read();
                    }
                    send(Base64.getEncoder().encodeToString(secret));
                    finish(tag, null);
                } finally {
                    java.util.Arrays.fill(secret, (byte) 0);
                }
            } else if (!can.contains("LOGINDISABLED")) {
                command("LOGIN " + quoted(bytes(user)) + " " + quoted(bytes(password)), null);
            } else {
                throw new LoginRefused("LOGINDISABLED");
            }
        } catch (Refused e) {
            // Too many at once, or something the server has trouble with, is no wrong password.
            if (e.code.startsWith("UNAVAILABLE") || e.code.startsWith("INUSE") || e.code.startsWith("LIMIT")
                    || e.code.startsWith("SERVERBUG") || e.code.startsWith("CONTACTADMIN")) {
                throw e;
            }
            throw new LoginRefused(e.getMessage());
        }
    }

    /** How long an answer is waited for from now on. */
    void patience(int millis) throws IOException {
        socket.setSoTimeout(millis);
    }

    boolean can(String what) {
        return can.contains(what);
    }

    /** The server tells changes since the last time by itself when a folder is opened. */
    boolean tellsChanges() {
        return changesAreNews;
    }

    // ---- What is asked

    List<Listed> list() throws IOException {
        return list(null);
    }

    /**
     * @param states null, or where it is put what the folders hold, by their names, if the server can say that
     *         along with the list and keeps count of changes: one question instead of one for every folder
     */
    List<Listed> list(Map<String, Status> states) throws IOException {
        List<Listed> found = new ArrayList<>();
        boolean withStates = states != null && can.contains("LIST-STATUS") && can.contains("CONDSTORE");
        command("LIST \"\" \"*\"" + (withStates ? " RETURN (STATUS (MESSAGES UIDVALIDITY HIGHESTMODSEQ))" : ""), reply -> {
            if (withStates && reply.kind.equals("STATUS") && reply.values.size() >= 2 && reply.values.get(1) instanceof List<?> pairs) {
                long[] its = {-1, -1, -1};
                for (int i = 0; i + 1 < pairs.size(); i += 2) {
                    int at = List.of("MESSAGES", "UIDVALIDITY", "HIGHESTMODSEQ").indexOf(string(pairs.get(i)).toUpperCase(Locale.ROOT));
                    if (at >= 0) {
                        its[at] = number(string(pairs.get(i + 1)));
                    }
                }
                states.put(string(reply.values.get(0)), new Status(its[0], its[1], its[2]));
            }
            if (reply.kind.equals("LIST") && reply.values.size() >= 3 && reply.values.get(0) instanceof List<?> marks) {
                Set<String> all = new HashSet<>();
                marks.forEach(mark -> all.add(string(mark).toLowerCase(Locale.ROOT)));
                found.add(new Listed(string(reply.values.get(2)), string(reply.values.get(1)), all));
            }
        });
        return found;
    }

    /**
     * Opens a folder for reading only.
     *
     * @param since with {@link #tellsChanges}: the state known here, whose changes {@code heard} is told
     */
    Opened examine(String folder, Shelf.Folder since, Heard heard) throws IOException {
        long[] found = {0, 0, 0, 0};
        String command = "EXAMINE " + quoted(folder);
        if (changesAreNews && since != null && since.modSeq() > 0) {
            command += " (QRESYNC (" + since.uidValidity() + " " + since.modSeq() + "))";
        } else if (can.contains("CONDSTORE")) {
            command += " (CONDSTORE)";
        }
        command(command, reply -> {
            if (reply.kind.equals("EXISTS")) {
                found[0] = reply.count;
            } else if (reply.code.startsWith("UIDVALIDITY ")) {
                found[1] = number(reply.code.substring(12));
            } else if (reply.code.startsWith("UIDNEXT ")) {
                found[2] = number(reply.code.substring(8));
            } else if (reply.code.startsWith("HIGHESTMODSEQ ")) {
                found[3] = number(reply.code.substring(14));
            } else {
                tell(reply, heard);
            }
        });
        hasNews = false;
        return new Opened((int) Math.min(found[0], Integer.MAX_VALUE), found[1], found[2], Math.max(0, found[3]));
    }

    /** The numbers of all letters in the open folder: far less to say than their marks. */
    Set<Long> uids() throws IOException {
        Set<Long> all = new HashSet<>();
        command("UID SEARCH ALL", reply -> {
            if (reply.kind.equals("SEARCH")) {
                for (Object one : reply.values) {
                    all.add(number(string(one)));
                }
            }
        });
        return all;
    }

    /**
     * How the letters are built: for each how many bytes the texts it begins with have as they are sent, and how
     * many parts come up to the first one that is no text. A letter the server says nothing about is not in it.
     */
    Map<Long, long[]> texts(String uids) throws IOException {
        Map<Long, long[]> found = new HashMap<>();
        command("UID FETCH " + uids + " (UID BODYSTRUCTURE)", reply -> {
            if (!reply.kind.equals("FETCH") || reply.values.isEmpty() || !(reply.values.get(0) instanceof List<?> pairs)) {
                return;
            }
            long uid = -1;
            long[] its = null;
            for (int i = 0; i + 1 < pairs.size(); i += 2) {
                String name = string(pairs.get(i)).toUpperCase(Locale.ROOT);
                if (name.equals("UID")) {
                    uid = number(string(pairs.get(i + 1)));
                } else if (name.equals("BODYSTRUCTURE") && pairs.get(i + 1) instanceof List<?> built) {
                    its = new long[3];
                    texts(built, its);
                }
            }
            if (uid >= 0 && its != null) {
                found.put(uid, its);
            }
        });
        return found;
    }

    /** @param its the bytes of the texts so far, the parts so far, and 1 once something else than a text was met */
    private static void texts(List<?> built, long[] its) {
        if (built.isEmpty() || its[2] != 0) {
            return;
        }
        its[1]++;
        if (built.get(0) instanceof List<?>) { // several parts, and after them what they are together
            for (Object one : built) {
                if (one instanceof List<?> part) {
                    texts(part, its);
                }
            }
        } else if (string(built.get(0)).equalsIgnoreCase("text") && built.size() > 6 && number(string(built.get(6))) >= 0) {
            its[0] += number(string(built.get(6)));
        } else {
            its[2] = 1;
        }
    }

    /**
     * How letters begin: the head, whatever its size, and the first bytes of what follows it.
     *
     * @param size of what follows the head
     * @param most what a head may have
     */
    void fetchBeginnings(String uids, int size, int most, Heard heard) throws IOException {
        long before = literalLimit;
        literalLimit = (long) size + most + 1024; // both come in one answer, and the limit is for all of it
        try {
            fetch(uids, "(UID BODY.PEEK[HEADER] BODY.PEEK[TEXT]<0." + size + ">)", heard);
        } finally {
            literalLimit = before;
        }
    }

    /** The first bytes of letters; more than that is not taken. */
    void fetchPieces(String uids, int size, Heard heard) throws IOException {
        long before = literalLimit;
        literalLimit = size + 1024;
        try {
            fetch(uids, "(UID BODY.PEEK[]<0." + size + ">)", heard);
        } finally {
            literalLimit = before;
        }
    }

    /** @param uids as "1:*" or "4,7:9" */
    void fetch(String uids, String what, Heard heard) throws IOException {
        command("UID FETCH " + uids + " " + what, reply -> tell(reply, heard));
    }

    /** The whole letter, or null if it is gone. */
    byte[] letter(long uid, int limit) throws IOException {
        byte[][] found = {null};
        long before = literalLimit;
        literalLimit = limit;
        try {
            fetch(String.valueOf(uid), "(UID BODY.PEEK[])", new Heard() {
                @Override
                public void letter(long one, int flags, int size, long arrived, byte[] body) {
                    if (one == uid && body != null) {
                        found[0] = body;
                    }
                }
            });
        } finally {
            literalLimit = before;
        }
        return found[0];
    }

    /**
     * Waits until something changes in the open folder, {@link #wake} is called, or some minutes are over.
     *
     * @return whether the server said something
     */
    boolean idle(long longest) throws IOException {
        if (hasNews) {
            hasNews = false;
            return true;
        }
        String tag = begin("IDLE");
        boolean[] isNews = {false};
        try {
            Reply reply = read();
            while (!reply.kind.equals("+")) {
                if (reply.tag.equals(tag)) {
                    finish(reply);
                    return false;
                }
                isNews[0] |= isNews(reply);
                reply = read();
            }
            long start = System.nanoTime();
            socket.setSoTimeout(1_000);
            while (!isWoken && !isNews[0] && System.nanoTime() - start < longest * 1_000_000) {
                long before = System.currentTimeMillis();
                // Waits for the first byte only: a timeout in the middle of an answer would lose the rest.
                in.mark(1);
                int first;
                try {
                    first = in.read();
                } catch (SocketTimeoutException e) {
                    if (System.currentTimeMillis() - before > 60_000) {
                        throw new IOException("the computer was asleep"); // and the connection is dead
                    }
                    continue;
                }
                if (first < 0) {
                    throw new EOFException();
                }
                in.reset();
                socket.setSoTimeout(timeout);
                reply = read();
                if (reply.kind.equals("BYE")) {
                    throw new EOFException(reply.text);
                }
                isNews[0] |= isNews(reply);
                socket.setSoTimeout(1_000);
            }
        } finally {
            isWoken = false; // not at the beginning: it may have been called just before
            socket.setSoTimeout(Math.min(timeout / 2, 15_000)); // a server that is there answers this at once
        }
        send("DONE");
        finish(tag, more -> isNews[0] |= isNews(more));
        socket.setSoTimeout(timeout);
        hasNews = false;
        return isNews[0];
    }

    private static boolean isNews(Reply reply) {
        return Set.of("EXISTS", "EXPUNGE", "FETCH", "VANISHED").contains(reply.kind);
    }

    /** Ends {@link #idle} within about a second. */
    void wake() {
        isWoken = true;
    }

    // ---- What is changed

    /** Opens a folder so that its letters can be changed; gives its uidValidity. */
    long select(String folder) throws IOException {
        long[] validity = {0};
        boolean[] isReadOnly = {false};
        command("SELECT " + quoted(folder), reply -> {
            if (reply.code.startsWith("UIDVALIDITY ")) {
                validity[0] = number(reply.code.substring(12));
            }
            isReadOnly[0] |= reply.code.equals("READ-ONLY");
        });
        if (isReadOnly[0]) {
            throw new Refused("READ-ONLY", "read-only");
        }
        return validity[0];
    }

    /** @param flag like "\\Seen" */
    void store(List<Long> uids, String flag, boolean isSet) throws IOException {
        command("UID STORE " + set(uids) + (isSet ? " +" : " -") + "FLAGS.SILENT (" + flag + ")", null);
    }

    /** Whether letters can be moved, and be deleted without deleting others with them. */
    boolean canMove() {
        return can.contains("MOVE") || can.contains("UIDPLUS");
    }

    /**
     * Moves letters of the open folder.
     *
     * @return their numbers there by those they had, as far as the server says so
     */
    Moved move(List<Long> uids, String to) throws IOException {
        Moved[] moved = {new Moved(0, Map.of())};
        Each each = reply -> {
            if (reply.code.startsWith("COPYUID ")) {
                moved[0] = moved(reply.code.substring(8), uids);
            }
        };
        if (can.contains("MOVE")) {
            command("UID MOVE " + set(uids) + " " + quoted(to), each);
        } else if (can.contains("UIDPLUS")) {
            command("UID COPY " + set(uids) + " " + quoted(to), each);
            delete(uids); // only once they are there
        } else {
            throw new Refused("CANNOT", "no MOVE, no UIDPLUS");
        }
        return moved[0];
    }

    /** For good. Never a plain EXPUNGE: that would take all others with it that some program has marked. */
    void delete(List<Long> uids) throws IOException {
        if (!can.contains("UIDPLUS")) {
            throw new Refused("CANNOT", "no UIDPLUS");
        }
        store(uids, "\\Deleted", true);
        command("UID EXPUNGE " + set(uids), null);
    }

    void create(String folder) throws IOException {
        command("CREATE " + quoted(folder), null);
    }

    record Moved(long uidValidity, Map<Long, Long> uids) {}

    /** "38505 304,319:320 3956:3958"; whatever does not fit to what was asked counts as not said. */
    private static Moved moved(String text, List<Long> asked) {
        String[] parts = text.strip().split(" ");
        if (parts.length == 3) {
            List<Long> from = numbers(parts[1], asked.size());
            List<Long> to = numbers(parts[2], asked.size());
            if (from.size() == to.size() && new HashSet<>(asked).containsAll(from)) {
                Map<Long, Long> all = new HashMap<>();
                for (int i = 0; i < from.size(); i++) {
                    all.put(from.get(i), to.get(i));
                }
                return new Moved(number(parts[0]), all);
            }
        }
        return new Moved(0, Map.of());
    }

    /** Each one of "4,7:9", or nothing if there are more than that. */
    private static List<Long> numbers(String text, int most) {
        List<Long> all = new ArrayList<>();
        for (long[] range : ranges(text)) {
            if (range[1] - range[0] >= most - all.size()) {
                return List.of();
            }
            for (long uid = range[0]; uid <= range[1]; uid++) {
                all.add(uid);
            }
        }
        return all;
    }

    /** As short as it goes, but never with a number that is not in there: that may be a letter nobody has seen. */
    static String set(List<Long> uids) throws IOException {
        List<Long> sorted = uids.stream().distinct().sorted().toList();
        if (sorted.isEmpty() || sorted.get(0) < 1) {
            throw new IOException("no letters");
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            int end = i;
            while (end + 1 < sorted.size() && sorted.get(end + 1) == sorted.get(end) + 1) {
                end++;
            }
            out.append(out.length() == 0 ? "" : ",").append(sorted.get(i));
            if (end > i) {
                out.append(':').append(sorted.get(end));
            }
            i = end;
        }
        return out.toString();
    }

    void rename(String folder, String to) throws IOException {
        command("RENAME " + quoted(folder) + " " + quoted(to), null);
    }

    /** With everything in it: see {@link Collector#deleteFolder} for what has to come before. */
    void deleteFolder(String folder) throws IOException {
        command("DELETE " + quoted(folder), null);
    }

    void unsubscribe(String folder) throws IOException {
        command("UNSUBSCRIBE " + quoted(folder), null);
    }

    /** So that other programs show it as well; some look only at folders one has subscribed to. */
    void subscribe(String folder) throws IOException {
        command("SUBSCRIBE " + quoted(folder), null);
    }

    /** The other way round than {@link #shown}. */
    static String coded(String name) {
        StringBuilder out = new StringBuilder();
        StringBuilder other = new StringBuilder();
        for (int i = 0; i <= name.length(); i++) {
            char c = i < name.length() ? name.charAt(i) : ' ';
            if (c < ' ' || c > '~') {
                other.append(c);
                continue;
            }
            if (other.length() > 0) {
                out.append('&').append(Base64.getEncoder().withoutPadding()
                        .encodeToString(other.toString().getBytes(StandardCharsets.UTF_16BE)).replace('/', ',')).append('-');
                other.setLength(0);
            }
            if (i < name.length()) {
                out.append(c == '&' ? "&-" : String.valueOf(c));
            }
        }
        return out.toString();
    }

    /** Puts a letter into a folder, as read. */
    void append(String folder, byte[] letter, boolean isDraft) throws IOException {
        String tag = begin("APPEND " + quoted(folder) + (isDraft ? " (\\Draft \\Seen) {" : " (\\Seen) {") + letter.length + "}");
        for (Reply reply = read(); !reply.kind.equals("+"); reply = read()) {
            if (reply.tag.equals(tag)) {
                finish(reply); // it does not want it
                throw new IOException("the server's answer cannot be understood");
            }
        }
        hand(letter);
        send("");
        finish(tag, null);
    }

    private static final int PIECE = 1 << 16;
    private volatile java.net.Socket below;
    private volatile long moved;
    private volatile boolean isStuck;

    /** A write does not end by itself when nobody takes it: somebody has to watch, as in {@link Smtp}. */
    private void hand(byte[] letter) throws IOException {
        moved = System.nanoTime();
        Thread guard = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(Math.max(10, Math.min(1000, timeout / 4)));
                    if (System.nanoTime() - moved > timeout * 1_000_000L) {
                        isStuck = true;
                        cut();
                        return;
                    }
                }
            } catch (InterruptedException e) {
                // done
            }
        }, "appending guard");
        guard.setDaemon(true);
        guard.start();
        try {
            for (int at = 0; at < letter.length; at += PIECE) {
                out.write(letter, at, Math.min(PIECE, letter.length - at));
                moved = System.nanoTime();
            }
            out.flush();
        } catch (IOException e) {
            if (isStuck) {
                throw (IOException) new SocketTimeoutException("the server does not take the letter").initCause(e);
            }
            throw e;
        } finally {
            guard.interrupt();
        }
    }

    /** Ends at once whatever this line waits for, from another thread: also a write, which closing would wait for. */
    void cut() {
        try {
            java.net.Socket plain = below;
            if (plain != null) {
                plain.close();
            }
        } catch (IOException e) {
            // closed is closed
        }
    }

    // ---- Sending

    private interface Each {
        void take(Reply reply) throws IOException;
    }

    private void command(String text, Each each) throws IOException {
        finish(begin(text), each);
    }

    private String begin(String text) throws IOException {
        String tag = "a" + ++number;
        asksFlags = text.contains("FLAGS") || text.startsWith("EXAMINE") || text.startsWith("SELECT");
        send(tag + " " + text);
        return tag;
    }

    private void send(String line) throws IOException {
        if (line.indexOf('\r') >= 0 || line.indexOf('\n') >= 0 || line.indexOf('\0') >= 0) {
            throw new IOException("not to be sent"); // it would be a second command
        }
        out.write((line + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private void finish(String tag, Each each) throws IOException {
        while (true) {
            Reply reply = read();
            if (reply.tag.equals(tag)) {
                if (each != null && !reply.code.isEmpty()) {
                    each.take(reply);
                }
                finish(reply);
                return;
            }
            if (reply.kind.equals("BYE")) {
                throw new EOFException(Clean.line(reply.text));
            }
            if (each != null) {
                each.take(reply);
            }
        }
    }

    private static void finish(Reply reply) throws Refused {
        if (!reply.kind.equals("OK")) {
            throw new Refused(reply.code, reply.text);
        }
    }

    /** UTF-8, one sign for each byte. */
    private static String bytes(String text) {
        return new String(text.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1);
    }

    /** Folder names go back to the server byte for byte as it sent them. */
    private static String quoted(String text) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 0 || c == '\r' || c == '\n' || c > 0xFF) { // all else may stand between quotes
                // Not a broken line: asking again would end the same way, and the other folders are fine.
                throw new Refused("CANNOT", "a name that cannot be sent");
            }
        }
        return '"' + text.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    // ---- Reading

    private static final class Reply {
        String tag = "*";
        String kind = "";
        /** The number in front, as in "* 23 EXISTS". */
        long count = -1;
        /** What stands in brackets behind OK, NO and BAD, in capitals. */
        String code = "";
        String text = "";
        List<Object> values = List.of();
    }

    private int room;
    private int values;
    /** For all literals of one answer. */
    private long literalRoom;

    private int next() throws IOException {
        int c = in.read();
        if (c < 0) {
            throw new EOFException();
        }
        if (--room < 0) {
            throw new IOException("the server's answer is too long");
        }
        return c;
    }

    private Reply read() throws IOException {
        room = LONGEST_LINE;
        values = MOST_VALUES;
        literalRoom = literalLimit;
        Reply reply = new Reply();
        reply.tag = word();
        if (reply.tag.equals("+")) {
            reply.kind = "+";
            reply.text = rest();
            return reply;
        }
        String kind = word().toUpperCase(Locale.ROOT);
        if (!kind.isEmpty() && kind.chars().allMatch(c -> c >= '0' && c <= '9')) {
            reply.count = number(kind);
            kind = word().toUpperCase(Locale.ROOT);
        }
        reply.kind = kind;
        if (Set.of("OK", "NO", "BAD", "BYE", "PREAUTH").contains(kind)) {
            String text = rest();
            int end = text.indexOf(']');
            if (text.startsWith("[") && end > 0) {
                reply.code = text.substring(1, end).toUpperCase(Locale.ROOT);
                text = text.substring(end + 1);
            }
            reply.text = text.strip();
            return reply;
        }
        reply.values = list(-1, 0);
        hasNews |= kind.equals("EXISTS") || kind.equals("EXPUNGE") || kind.equals("VANISHED")
                || kind.equals("FETCH") && !asksFlags && !reply.values.isEmpty() && reply.values.get(0) instanceof List<?> all
                        && all.stream().anyMatch(one -> string(one).equalsIgnoreCase("FLAGS"));
        if (kind.equals("CAPABILITY")) {
            Set<String> all = new HashSet<>();
            reply.values.forEach(value -> all.add(string(value).toUpperCase(Locale.ROOT)));
            can = all;
        }
        return reply;
    }

    /** Until a space, or before the line's end. */
    private String word() throws IOException {
        StringBuilder word = new StringBuilder();
        while (true) {
            in.mark(1);
            int c = next();
            if (c == ' ') {
                return word.toString();
            }
            if (c == '\n') {
                in.reset(); // rest() and list() want to see it
                return word.toString();
            }
            if (c != '\r') {
                word.append((char) c);
            }
        }
    }

    private String rest() throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int c = next(); c != '\n'; c = next()) {
            if (c != '\r') {
                line.write(c);
            }
        }
        return Codes.guess(line.toByteArray());
    }

    /** Values until {@code close}, or until the line's end if that is -1. Strings, byte arrays and lists. */
    private List<Object> list(int close, int depth) throws IOException {
        if (depth > DEEPEST) {
            throw new IOException("the server's answer is nested too deeply");
        }
        List<Object> all = new ArrayList<>();
        StringBuilder atom = new StringBuilder();
        int brackets = 0;
        while (true) {
            int c = next();
            // BODY[HEADER.FIELDS (DATE)] is one word; a bracket that is never closed, as in a folder's name, ends with the line.
            if (brackets > 0 && c != '\n' && c != '\r') {
                brackets += c == '[' ? 1 : c == ']' ? -1 : 0;
                atom.append((char) c);
                continue;
            }
            if (c == '\r') {
                continue;
            }
            if (atom.length() > 0 && (c == ' ' || c == '\n' || c == '(' || c == ')')) {
                add(all, atom.toString());
                atom.setLength(0);
            }
            if (c == '\n') {
                if (close != -1) {
                    throw new IOException("the server's answer ends too early");
                }
                return all;
            }
            if (c == ')') {
                if (close != ')') {
                    throw new IOException("the server's answer cannot be read");
                }
                return all;
            }
            if (c == '(') {
                add(all, list(')', depth + 1));
            } else if (c == '"' && atom.length() == 0) {
                StringBuilder text = new StringBuilder();
                for (c = next(); c != '"'; c = next()) {
                    text.append((char) (c == '\\' ? next() : c));
                }
                add(all, text.toString());
            } else if (c == '{' && atom.length() == 0) {
                add(all, literal());
            } else if (c != ' ') {
                brackets += c == '[' ? 1 : 0;
                atom.append((char) c);
            }
        }
    }

    private void add(List<Object> all, Object value) throws IOException {
        if (--values < 0) {
            throw new IOException("the server's answer is too long");
        }
        all.add(value);
    }

    private byte[] literal() throws IOException {
        StringBuilder digits = new StringBuilder();
        int c = next();
        for (; c != '}'; c = next()) {
            if (c != '+') {
                digits.append((char) c);
            }
        }
        c = next();
        if (c == '\r') {
            c = next();
        }
        long size = number(digits.toString());
        if (c != '\n' || size < 0 || size > literalRoom) {
            throw new IOException("the server's answer is too large: " + size);
        }
        literalRoom -= size;
        // Not all at once: the server may only claim to have that much.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) Math.min(size, 1 << 20));
        byte[] buffer = new byte[1 << 16];
        while (size > 0) {
            int read = in.read(buffer, 0, (int) Math.min(size, buffer.length));
            if (read < 0) {
                throw new EOFException();
            }
            bytes.write(buffer, 0, read);
            size -= read;
        }
        return bytes.toByteArray();
    }

    private static void tell(Reply reply, Heard heard) throws IOException {
        if (reply.kind.equals("VANISHED") && !reply.values.isEmpty()) {
            heard.gone(ranges(string(reply.values.get(reply.values.size() - 1))));
        }
        if (!reply.kind.equals("FETCH") || reply.values.isEmpty() || !(reply.values.get(0) instanceof List<?> pairs)) {
            return;
        }
        long uid = -1;
        int flags = -1;
        int size = -1;
        long arrived = -1;
        byte[] body = null;
        byte[] head = null;
        byte[] rest = null;
        for (int i = 0; i + 1 < pairs.size(); i += 2) {
            String name = string(pairs.get(i)).toUpperCase(Locale.ROOT);
            Object value = pairs.get(i + 1);
            switch (name) {
                case "UID" -> uid = number(string(value));
                case "RFC822.SIZE" -> size = (int) Math.max(0, Math.min(number(string(value)), Integer.MAX_VALUE));
                case "INTERNALDATE" -> arrived = date(string(value));
                case "FLAGS" -> {
                    flags = 0;
                    if (value instanceof List<?> all) {
                        for (Object one : all) {
                            flags |= switch (string(one).toLowerCase(Locale.ROOT)) {
                                case "\\seen" -> Entry.SEEN;
                                case "\\answered" -> Entry.ANSWERED;
                                case "\\flagged" -> Entry.FLAGGED;
                                case "\\deleted" -> Entry.DELETED;
                                case "\\draft" -> Entry.DRAFT;
                                default -> 0;
                            };
                        }
                    }
                }
                default -> {
                    if (name.startsWith("BODY[")) {
                        byte[] its = value instanceof byte[] bytes ? bytes
                                : string(value).equals("NIL") ? new byte[0] : string(value).getBytes(StandardCharsets.ISO_8859_1);
                        if (name.startsWith("BODY[HEADER]")) {
                            head = its;
                        } else if (name.startsWith("BODY[TEXT]")) {
                            rest = its;
                        } else {
                            body = its;
                        }
                    }
                }
            }
        }
        if (head != null) { // asked for in two pieces, see fetchBeginnings: together they are how the letter begins
            body = java.util.Arrays.copyOf(head, head.length + (rest == null ? 0 : rest.length));
            if (rest != null) {
                System.arraycopy(rest, 0, body, head.length, rest.length);
            }
        }
        if (uid > 0) {
            heard.letter(uid, flags, size, arrived, body);
        }
    }

    static String string(Object value) {
        return value instanceof byte[] bytes ? new String(bytes, StandardCharsets.ISO_8859_1)
                : value instanceof String text ? text : "";
    }

    static long number(String text) {
        try {
            return Long.parseLong(text.strip());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** "4,7:9" as pairs of first and last. */
    static List<long[]> ranges(String text) {
        List<long[]> all = new ArrayList<>();
        for (String one : text.split(",")) {
            int colon = one.indexOf(':');
            long first = number(colon < 0 ? one : one.substring(0, colon));
            long last = colon < 0 ? first : number(one.substring(colon + 1));
            if (first > 0 && last > 0) {
                all.add(new long[] {Math.min(first, last), Math.max(first, last)});
            }
        }
        return all;
    }

    private static final java.time.format.DateTimeFormatter DATE =
            java.time.format.DateTimeFormatter.ofPattern("d-MMM-yyyy HH:mm:ss Z", Locale.US);

    static long date(String text) {
        try {
            return java.time.OffsetDateTime.parse(text.strip(), DATE).toInstant().toEpochMilli();
        } catch (java.time.DateTimeException e) {
            return -1;
        }
    }

    /** A folder's name as people write it: IMAP has an encoding of its own for it. */
    static String shown(String name) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            int end = name.charAt(i) == '&' ? name.indexOf('-', i) : -1;
            if (end < 0) {
                out.append(name.charAt(i));
            } else if (end == i + 1) {
                out.append('&');
                i = end;
            } else {
                byte[] coded = name.substring(i + 1, end).replace(',', '/').getBytes(StandardCharsets.ISO_8859_1);
                out.append(new String(Codes.base64(coded, 0, coded.length), StandardCharsets.UTF_16BE));
                i = end;
            }
        }
        // Newer servers send UTF-8 instead.
        String text = out.toString();
        boolean isBytes = text.chars().allMatch(c -> c < 256) && text.chars().anyMatch(c -> c > 127) && text.equals(name);
        return Clean.line(isBytes ? Codes.guess(text.getBytes(StandardCharsets.ISO_8859_1)) : text);
    }

    /** At once, also in the middle of an answer. */
    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException e) {
            // it is of no use any more anyway
        }
    }
}
