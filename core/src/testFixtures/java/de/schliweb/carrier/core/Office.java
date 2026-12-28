package de.schliweb.carrier.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;

/** A small SMTP server for the tests, with the certificate and the user of {@link Post}. */
public final class Office implements Closeable {
    public record Taken(String from, List<String> to, byte[] raw) {}

    public final List<Taken> taken = new CopyOnWriteArrayList<>();
    /** Who is let in. */
    public volatile String letsIn = Post.USER;
    public volatile String withPassword = Post.PASSWORD;
    public final List<String> commands = new CopyOnWriteArrayList<>();
    /** Whom it takes no letters for. */
    public final Set<String> unknown = ConcurrentHashMap.newKeySet();
    public volatile String abilities = "SIZE 1000000|AUTH PLAIN LOGIN|8BITMIME";
    /** Takes the letter, and is gone before it says so. */
    public volatile boolean hangsUpAtTheEnd;
    /** Says "go on" and then takes nothing any more, until this is false again. */
    public volatile boolean takesNothing;
    /** Is gone in the middle of the letter. */
    public volatile boolean hangsUpInBetween;

    private final SSLServerSocket server;

    public Office() throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(Post.store(), "geheim".toCharArray());
        context.init(keys.getKeyManagers(), null, null);
        server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 50, Post.here());
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try (SSLSocket line = (SSLSocket) server.accept()) {
                    talk(line);
                } catch (IOException e) {
                    // the line is cut
                }
            }
        }, "office");
        thread.setDaemon(true);
        thread.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int c = in.read(); c != '\n'; c = in.read()) {
            if (c < 0) {
                throw new IOException("end");
            }
            out.write(c);
        }
        String line = out.toString(StandardCharsets.ISO_8859_1);
        if (!line.endsWith("\r")) {
            throw new IOException("a line without CR");
        }
        return line.substring(0, line.length() - 1);
    }

    private static void say(OutputStream out, String text) throws IOException {
        out.write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static String clear(String text) {
        return new String(Base64.getDecoder().decode(text), StandardCharsets.UTF_8);
    }

    private void talk(SSLSocket socket) throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        say(out, "220 office ESMTP");
        boolean isIn = false;
        String from = null;
        List<String> to = new ArrayList<>();
        while (true) {
            String line = line(in);
            String[] words = line.split(" ");
            commands.add(words[0].equals("AUTH") ? words[0] + " " + words[1] : line);
            switch (words[0]) {
                case "EHLO" -> say(out, "250-office\r\n250-" + abilities.replace("|", "\r\n250-") + "\r\n250 DSN");
                case "AUTH" -> {
                    String user;
                    String password;
                    if (words[1].equals("PLAIN")) {
                        String[] parts = clear(words[2]).split("\0");
                        user = parts[1];
                        password = parts[2];
                    } else {
                        say(out, "334 VXNlcm5hbWU6");
                        user = clear(line(in));
                        say(out, "334 UGFzc3dvcmQ6");
                        password = clear(line(in));
                    }
                    isIn = user.equals(letsIn) && password.equals(withPassword);
                    say(out, isIn ? "235 welcome" : "535 5.7.8 Error: authentication failed");
                }
                case "MAIL" -> {
                    from = line.replaceAll(".*<(.*)>.*", "$1");
                    say(out, isIn ? "250 ok" : "530 login first");
                }
                case "RCPT" -> {
                    String one = line.replaceAll(".*<(.*)>.*", "$1");
                    if (unknown.contains(one)) {
                        say(out, "550 5.1.1 <" + one + ">: Recipient address rejected: unknown");
                    } else {
                        to.add(one);
                        say(out, "250 ok");
                    }
                }
                case "DATA" -> {
                    say(out, "354 go on");
                    while (takesNothing) {
                        try {
                            Thread.sleep(20);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (hangsUpInBetween) {
                        line(in);
                        return;
                    }
                    ByteArrayOutputStream raw = new ByteArrayOutputStream();
                    for (String one = line(in); !one.equals("."); one = line(in)) {
                        raw.writeBytes(((one.startsWith(".") ? one.substring(1) : one) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                    }
                    taken.add(new Taken(from, List.copyOf(to), raw.toByteArray()));
                    if (hangsUpAtTheEnd) {
                        return;
                    }
                    say(out, "250 queued");
                }
                case "QUIT" -> {
                    say(out, "221 bye");
                    return;
                }
                default -> say(out, "502 unknown");
            }
        }
    }

    @Override
    public void close() throws IOException {
        server.close();
    }
}
