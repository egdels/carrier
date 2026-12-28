package de.schliweb.carrier.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import javax.net.ssl.SSLSocket;

/**
 * Hands letters to the server for sending (RFC 5321), encrypted from the first byte on. A letter goes to
 * everybody it is for or to nobody, and it is never tried again by itself: that could make it arrive twice.
 */
public final class Smtp implements Closeable {
    /** The server says no. Nothing was sent. */
    public static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;
        private final String recipient;

        Refused(Reply reply, String recipient) {
            super(Clean.line(reply.code + " " + String.join(" ", reply.lines)));
            this.recipient = recipient;
        }

        /** Whom it does not take letters for, or empty if it is about something else. */
        public String recipient() {
            return recipient;
        }
    }

    /** The server takes no letters of that size. Nothing was sent. */
    public static final class TooLarge extends IOException {
        private static final long serialVersionUID = 1L;
        private final long most;

        TooLarge(long most) {
            super("too large");
            this.most = most;
        }

        /** What all together may have, in bytes; files grow by a third when they are sent. */
        public long most() {
            return most;
        }
    }

    /** The connection broke after everything was handed over, before the server said yes or no. */
    public static final class Unsure extends IOException {
        private static final long serialVersionUID = 1L;

        Unsure(Throwable cause) {
            super("nobody knows whether it was sent", cause);
        }
    }

    /** Somebody said stop before everything was handed over. Nothing was sent. */
    public static final class Stopped extends IOException {
        private static final long serialVersionUID = 1L;

        Stopped(Throwable cause) {
            super("stopped, nothing was sent", cause);
        }
    }

    record Reply(int code, List<String> lines) {}

    private static final int MOST_LINES = 200;
    private static final int LONGEST_LINE = 4000;
    /** The tests have less patience. */
    static volatile int timeout = 60_000;
    /** After a letter a server may look at it for a while. */
    static volatile int timeoutForLetter = 5 * 60_000;

    /** A letter is handed over in pieces of this size, so that it can be seen whether it still moves. */
    private static final int PIECE = 1 << 16;

    private final SSLSocket socket;
    private volatile java.net.Socket below;
    private volatile boolean isStopped;
    private volatile boolean isStuck;
    private volatile long moved;
    private final InputStream in;
    private final OutputStream out;
    private final Set<String> can = new TreeSet<>();
    private long mostBytes = Long.MAX_VALUE;

    Smtp(Account account, String password) throws IOException {
        Account.Sender sender = account.sender();
        socket = Tls.connect(sender.host(), sender.port(), sender.pin(), 20_000, plain -> below = plain);
        try {
            socket.setSoTimeout(timeout);
            in = new BufferedInputStream(socket.getInputStream());
            out = new BufferedOutputStream(socket.getOutputStream(), 1 << 16);
            expect(read(), 220, "");
            // Not the name or address of this computer: every recipient could read it.
            for (String line : expect(ask("EHLO [127.0.0.1]"), 250, "").lines) {
                String ability = line.toUpperCase(Locale.ROOT).strip();
                can.add(ability);
                if (ability.matches("SIZE [1-9]\\d{0,17}")) {
                    mostBytes = Long.parseLong(ability.substring(5));
                }
            }
            logIn(sender.hasOwnLogin() ? sender.user() : account.user(), password);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /**
     * Whether one gets in with this; fails with what is in the way. Nothing is sent.
     *
     * @param password the one for sending if that server has a login of its own, else the one for reading
     */
    public static void check(Account account, String password) throws IOException {
        try (Smtp smtp = new Smtp(account, password)) {
            smtp.leave();
        }
    }

    static void send(Account account, String password, List<String> recipients, byte[] message) throws IOException {
        send(account, password, account.sender().address(), recipients, message, smtp -> { });
    }

    /** @param opened is given the connection once one is in, so that {@link #stop} can be called from elsewhere */
    static void send(Account account, String password, String from, List<String> recipients, byte[] message,
            java.util.function.Consumer<Smtp> opened) throws IOException {
        if (!account.sender().isOwn(from)) {
            throw new IOException("not an address of this account"); // before any connection
        }
        try (Smtp smtp = new Smtp(account, password)) {
            opened.accept(smtp);
            smtp.send(Draft.exact(account.sender().from(from).address()), recipients, message);
            smtp.leave();
        }
    }

    /**
     * Ends it from another thread, at once. Before everything is handed over the server throws away what it
     * has, and sending fails with {@link Stopped}; after that with {@link Unsure}, as nobody can know.
     */
    void stop() {
        isStopped = true;
        cut();
    }

    private void cut() {
        try {
            java.net.Socket plain = below;
            if (plain != null) {
                plain.close(); // the encrypted one would wait for the write that hangs
            }
        } catch (IOException e) {
            // closed is closed
        }
    }

    /** The letter itself. A write does not end by itself when nobody takes it: somebody has to watch. */
    private void hand(byte[] message) throws IOException {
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
        }, "sending guard");
        guard.setDaemon(true);
        guard.start();
        try {
            // A dot alone in a line is the end, so one at a line's beginning is doubled.
            int start = 0;
            for (int i = 0; i < message.length; i++) {
                if (message[i] == '.' && (i == 0 || message[i - 1] == '\n')) {
                    put(message, start, i);
                    out.write('.');
                    start = i;
                }
            }
            put(message, start, message.length);
            if (message.length < 2 || message[message.length - 1] != '\n') {
                out.write('\r');
                out.write('\n');
            }
            out.flush(); // if the line breaks until here, the server throws away what it has
        } catch (IOException e) {
            if (isStuck) {
                throw (IOException) new java.net.SocketTimeoutException("the server does not take the letter").initCause(e);
            }
            throw e;
        } finally {
            guard.interrupt();
        }
    }

    private void put(byte[] message, int from, int to) throws IOException {
        for (int at = from; at < to; at += PIECE) {
            out.write(message, at, Math.min(PIECE, to - at));
            moved = System.nanoTime();
        }
    }

    private void logIn(String user, String password) throws IOException {
        String ways = can.stream().filter(one -> one.startsWith("AUTH ")).findFirst().orElse("") + " ";
        Reply reply;
        if (ways.contains(" PLAIN ")) {
            reply = ask("AUTH PLAIN " + base64("\0" + user + "\0" + password));
        } else if (ways.contains(" LOGIN ")) {
            expect(ask("AUTH LOGIN"), 334, "");
            expect(ask(base64(user)), 334, "");
            reply = ask(base64(password));
        } else {
            throw new Refused(new Reply(0, List.of("AUTH PLAIN, AUTH LOGIN?")), "");
        }
        if (reply.code == 535 || reply.code == 534 || reply.code == 530) {
            throw new Imap.LoginRefused(String.join(" ", reply.lines));
        }
        expect(reply, 235, "");
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void send(String from, List<String> recipients, byte[] message) throws IOException {
        try {
            begin(from, recipients, message);
            hand(message);
        } catch (IOException e) {
            if (isStopped) {
                throw new Stopped(e);
            }
            throw e;
        }
        end();
    }

    private void begin(String from, List<String> recipients, byte[] message) throws IOException {
        if (from.isEmpty() || recipients.isEmpty() || recipients.contains("")) {
            throw new IOException("a wrong address");
        }
        if (message.length > mostBytes) {
            throw new TooLarge(mostBytes);
        }
        boolean isSized = can.stream().anyMatch(one -> one.equals("SIZE") || one.startsWith("SIZE "));
        Reply reply = ask("MAIL FROM:<" + from + ">" + (isSized ? " SIZE=" + message.length : ""));
        if (reply.code == 552) {
            throw new TooLarge(mostBytes);
        }
        expect(reply, 250, "");
        for (String one : recipients) {
            reply = ask("RCPT TO:<" + one + ">");
            if (reply.code != 250 && reply.code != 251) {
                throw new Refused(reply, one); // closing the line takes everything back
            }
        }
        expect(ask("DATA"), 354, "");
    }

    private void end() throws IOException {
        Reply reply;
        try {
            socket.setSoTimeout(timeoutForLetter);
            reply = ask(".");
        } catch (IOException e) {
            throw new Unsure(e);
        }
        if (reply.code == 552) {
            throw new TooLarge(mostBytes);
        }
        expect(reply, 250, "");
    }

    /** What goes wrong now does not matter any more. */
    private void leave() {
        try {
            socket.setSoTimeout(3_000);
            ask("QUIT");
        } catch (IOException e) {
            // so be it
        }
    }

    private Reply ask(String line) throws IOException {
        if (line.chars().anyMatch(c -> c < ' ' || c > '~')) {
            throw new IOException("not to be sent"); // it would be a second command
        }
        out.write((line + "\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return read();
    }

    private static Reply expect(Reply reply, int code, String recipient) throws Refused {
        if (reply.code != code) {
            throw new Refused(reply, recipient);
        }
        return reply;
    }

    private Reply read() throws IOException {
        List<String> lines = new ArrayList<>();
        while (true) {
            StringBuilder line = new StringBuilder();
            for (int c = in.read(); c != '\n'; c = in.read()) {
                if (c < 0) {
                    throw new EOFException();
                }
                if (line.length() > LONGEST_LINE) {
                    throw new IOException("the server's answer is too long");
                }
                if (c != '\r') {
                    line.append((char) c);
                }
            }
            if (!line.toString().matches("[2-5]\\d\\d(?:[ -].*)?") || lines.size() > MOST_LINES) {
                throw new IOException("the server's answer cannot be understood");
            }
            lines.add(line.length() > 4 ? line.substring(4) : "");
            if (line.length() == 3 || line.charAt(3) == ' ') {
                return new Reply(Integer.parseInt(line.substring(0, 3)), lines);
            }
        }
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
