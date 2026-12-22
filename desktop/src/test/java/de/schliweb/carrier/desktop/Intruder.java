package de.schliweb.carrier.desktop;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tries what a program must not be able to do in the sandbox. */
public final class Intruder {
    private interface Attempt {
        void run() throws Exception;
    }

    private Intruder() {}

    private static void attempt(Attempt attempt) {
        String said = "yes, ";
        try {
            attempt.run();
        } catch (Exception | LinkageError e) {
            said = "no, ";
        }
        System.out.print(said);
    }

    public static void main(String[] arguments) {
        Path secret = Path.of(arguments[0]);
        attempt(() -> Files.readString(secret));
        attempt(() -> Files.list(secret.getParent()).close());
        attempt(() -> Files.writeString(secret, "anders"));
        attempt(() -> Files.delete(Files.createTempFile("carrier", "")));
        attempt(() -> new ServerSocket(0, 1, InetAddress.getLoopbackAddress()).close());
        attempt(() -> new ProcessBuilder("/bin/ls").redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor());
        System.out.flush();
    }
}
