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

    record Reply(int code, List<String> lines) {}

    private static final int MOST_LINES = 200;
    private static final int LONGEST_LINE = 4000;
    /** The tests have less patience. */
    static volatile int timeout = 60_000;
    /** After a letter a server may look at it for a while. */
    static volatile int timeoutForLetter = 5 * 60_000;

    private final SSLSocket socket;
    private final InputStream in;
    private final OutputStream out;
    private final Set<String> can = new TreeSet<>();
    private long mostBytes = Long.MAX_VALUE;

    Smtp(Account account, String password) throws IOException {
        Account.Sender sender = account.sender();
        socket = Tls.connect(sender.host(), sender.port(), sender.pin(), 20_000);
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
            logIn(account.user(), password);
        } catch (IOException | RuntimeException e) {
            socket.close();
            throw e;
        }
    }

    /** Whether one gets in with this; fails with what is in the way. Nothing is sent. */
    public static void check(Account account, String password) throws IOException {
        try (Smtp smtp = new Smtp(account, password)) {
            smtp.leave();
        }
    }

    static void send(Account account, String password, List<String> recipients, byte[] message) throws IOException {
        try (Smtp smtp = new Smtp(account, password)) {
            smtp.send(Draft.exact(account.sender().address()), recipients, message);
            smtp.leave();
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
        // A dot alone in a line is the end, so one at a line's beginning is doubled.
        int start = 0;
        for (int i = 0; i < message.length; i++) {
            if (message[i] == '.' && (i == 0 || message[i - 1] == '\n')) {
                out.write(message, start, i - start);
                out.write('.');
                start = i;
            }
        }
        out.write(message, start, message.length - start);
        if (message.length < 2 || message[message.length - 1] != '\n') {
            out.write('\r');
            out.write('\n');
        }
        out.flush(); // if the line breaks until here, the server throws away what it has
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
