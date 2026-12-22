package de.schliweb.carrier;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tries what a program must not be able to do in a process that Android shuts in. */
public final class Intruder extends Service {
    static final int TRY = IBinder.FIRST_CALL_TRANSACTION;

    private interface Attempt {
        void run() throws Exception;
    }

    private static String attempt(Attempt attempt) {
        try {
            attempt.run();
            return "yes, ";
        } catch (Exception | LinkageError e) {
            return "no, ";
        }
    }

    /**
     * @param secret a file of the app
     * @param port where somebody listens on this device
     */
    static String attempts(String secret, int port) {
        Path file = Path.of(secret);
        return attempt(() -> Files.readAllBytes(file))
                + attempt(() -> Files.list(file.getParent()).close())
                + attempt(() -> Files.write(file, "anders".getBytes(StandardCharsets.UTF_8)))
                + attempt(() -> Files.delete(File.createTempFile("carrier", "", file.getParent().toFile()).toPath()))
                + attempt(() -> new Socket(InetAddress.getByName("localhost"), port).close())
                + attempt(() -> new ServerSocket(0, 1, InetAddress.getByName("localhost")).close());
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != TRY) {
                    return false;
                }
                String said = attempts(data.readString(), data.readInt());
                reply.writeString(said);
                reply.writeInt(Process.isIsolated() ? 1 : 0);
                reply.writeInt(Process.myUid());
                return true;
            }
        };
    }
}
