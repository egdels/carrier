package de.schliweb.carrier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class WorkshopTest {
    private final Context app = CoreOnAndroid.app;

    static byte[] picture(int width, int height, Bitmap.CompressFormat kind) {
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        image.eraseColor(Color.rgb(0x2F, 0x6F, 0xAB));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        image.compress(kind, 90, out);
        image.recycle();
        return out.toByteArray();
    }

    static byte[] withPicture(byte[] picture, String type) {
        return ("Subject: Bild\r\nFrom: a@example.org\r\nContent-Type: multipart/related; boundary=b\r\n\r\n--b\r\n"
                + "Content-Type: text/html\r\n\r\n<p>vorher</p><img src='cid:p'><p>nachher</p>\r\n--b\r\nContent-Type: " + type
                + "\r\nContent-ID: <p>\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getMimeEncoder().encodeToString(picture) + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static void untilGone(IBinder process) throws InterruptedException {
        // Asked, not looked up: Android only notes that it is gone for those who wait for that.
        for (int i = 0; i < 500 && process.pingBinder(); i++) {
            Thread.sleep(20);
        }
        assertFalse("the process has ended", process.pingBinder());
    }

    @Test
    public void lettersAreReadElsewhereAsHere() throws Exception {
        try (Workshop workshop = new Workshop(app, "test")) {
            List<byte[]> letters = new ArrayList<>();
            letters.add("Subject: =?utf-8?q?Gr=C3=BC=C3=9Fe?=\r\nFrom: Erika <erika@example.org>\r\n\r\nHallo Welt".getBytes(StandardCharsets.UTF_8));
            letters.add(withPicture(picture(4, 4, Bitmap.CompressFormat.PNG), "image/png"));
            letters.add(new byte[] {0, 1, 2, (byte) 0xff});
            letters.add("Content-Type: multipart/mixed; boundary=x\r\n\r\n--x\r\nContent-Type: text/plain\r\n\r\nText\r\n--x\r\n"
                    .concat("Content-Disposition: attachment; filename=a.txt\r\n\r\nInhalt\r\n--x--\r\n").getBytes(StandardCharsets.UTF_8));
            List<Digest> here = letters.stream().map(Digest::of).toList();
            assertEquals(here, workshop.digest(letters));
            assertEquals("Grüße", here.get(0).subject());
            assertTrue(here.get(3).hasAttachments());
            assertEquals(List.of(), workshop.digest(List.of()));

            Letter letter = workshop.open(letters.get(3));
            assertEquals(Letter.open(letters.get(3)).letter(), letter);
            assertEquals("Inhalt", new String(workshop.content(letter.attachments().get(0).number()), StandardCharsets.UTF_8));
            assertNull(workshop.content(99));
        }
    }

    @Test
    public void picturesAreDecodedElsewhere() throws Exception {
        try (Workshop workshop = new Workshop(app, "test")) {
            for (Bitmap.CompressFormat kind : List.of(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.JPEG, Bitmap.CompressFormat.WEBP_LOSSLESS)) {
                Letter letter = workshop.open(withPicture(picture(400, 300, kind), "image/x"));
                assertEquals("Bild", letter.subject());
                Block image = letter.blocks().get(1);
                assertEquals(Block.Kind.IMAGE, image.kind());
                Workshop.Picture shown = workshop.picture(image.image());
                assertNotNull(kind.name(), shown);
                assertEquals(400, shown.width());
                assertEquals(300, shown.height());
                assertEquals(400 * 300, shown.pixels().length);
                int point = shown.pixels()[300 * 200 + 7];
                assertEquals(0xFF, point >>> 24);
                assertEquals(kind.name(), 0x2F, Color.red(point), 3);
                assertEquals(kind.name(), 0xAB, Color.blue(point), 3);
            }
            workshop.open(withPicture(picture(5000, 1000, Bitmap.CompressFormat.JPEG), "image/jpeg"));
            assertEquals("coarser", 1250, workshop.picture(0).width());
            workshop.open(withPicture("kein Bild".getBytes(StandardCharsets.UTF_8), "image/png"));
            assertNull(workshop.picture(0));
            assertNull(workshop.picture(7));
            assertEquals("kein Bild", new String(workshop.content(0), StandardCharsets.UTF_8));
        }
    }

    /** What a letter could do that has taken over the process: this tries it in a process shut in the same way. */
    @Test
    public void theProcessIsShutIn() throws Exception {
        ServiceInfo reader = app.getPackageManager().getServiceInfo(new ComponentName(app, Reader.class), 0);
        assertTrue("the reader is shut in", (reader.flags & ServiceInfo.FLAG_ISOLATED_PROCESS) != 0);
        assertFalse(reader.exported);

        File secret = new File(app.getFilesDir(), "carrier-test");
        Files.write(secret.toPath(), "geheim".getBytes(StandardCharsets.UTF_8));
        CountDownLatch isThere = new CountDownLatch(1);
        IBinder[] found = new IBinder[1];
        ServiceConnection connection = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                found[0] = service;
                isThere.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {}
        };
        Intent intruder = new Intent().setComponent(new ComponentName(app.getPackageName() + ".test", Intruder.class.getName()));
        try (ServerSocket listening = new ServerSocket(0, 5, InetAddress.getByName("localhost"))) {
            assertTrue(app.bindService(intruder, connection, Context.BIND_AUTO_CREATE));
            try {
                assertTrue(isThere.await(30, TimeUnit.SECONDS));
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                data.writeString(secret.getPath());
                data.writeInt(listening.getLocalPort());
                assertTrue(found[0].transact(Intruder.TRY, data, reply, 0));
                assertEquals("no, no, no, no, no, no, ", reply.readString());
                assertEquals("it is shut in", 1, reply.readInt());
                assertNotEquals("it is not the app", Process.myUid(), reply.readInt());
                data.recycle();
                reply.recycle();
            } finally {
                app.unbindService(connection);
            }
            assertEquals("geheim", new String(Files.readAllBytes(secret.toPath()), StandardCharsets.UTF_8));
            // and the same here in the app, so that the test itself is right
            assertEquals("yes, yes, yes, yes, yes, yes, ", Intruder.attempts(secret.getPath(), listening.getLocalPort()));
        } finally {
            secret.delete();
        }
    }

    @Test
    public void theProcessRestsAndComesBack() throws Exception {
        try (Workshop workshop = new Workshop(app, "test", 300)) {
            byte[] raw = withPicture(picture(10, 10, Bitmap.CompressFormat.PNG), "image/png");
            assertNotNull(workshop.open(raw));
            IBinder first = workshop.process();
            for (int i = 0; i < 6; i++) { // in use it goes on
                Thread.sleep(100);
                assertNotNull(workshop.content(0));
            }
            assertSame(first, workshop.process());
            untilGone(first);
            assertNull(workshop.process());
            assertNotNull("the letter is still open", workshop.content(0));
            assertNotNull(workshop.picture(0));
            assertNotEquals(first, workshop.process());
        }
    }

    @Test
    public void aProcessThatTakesTooLongIsLeft() throws Exception {
        try (Workshop workshop = new Workshop(app, "test")) {
            byte[] raw = withPicture(picture(10, 10, Bitmap.CompressFormat.PNG), "image/png");
            assertEquals("Bild", workshop.digest(List.of(raw)).get(0).subject());
            IBinder first = workshop.process();
            // Much to do and no time for it: every letter is tried once more by itself and then given up.
            StringBuilder large = new StringBuilder("Subject: lang\r\nContent-Type: text/html\r\n\r\n");
            for (int i = 0; i < 200_000; i++) {
                large.append("<p>Absatz <b>").append(i).append("</b></p>\r\n");
            }
            byte[] slow = large.toString().getBytes(StandardCharsets.UTF_8);
            workshop.patience = 1;
            assertEquals(List.of(Digest.NONE, Digest.NONE), workshop.digest(List.of(slow, slow)));
            untilGone(first);
            workshop.patience = 30_000;
            List<Digest> digests = workshop.digest(List.of(raw, slow));
            assertEquals("Bild", digests.get(0).subject());
            assertEquals("lang", digests.get(1).subject());
        }
    }

    @Test
    public void closingEndsItAtOnce() throws Exception {
        Workshop workshop = new Workshop(app, "test");
        byte[] raw = withPicture(picture(10, 10, Bitmap.CompressFormat.PNG), "image/png");
        assertNotNull(workshop.open(raw));
        IBinder process = workshop.process();
        workshop.close();
        untilGone(process);
        assertThrows(Workshop.NoWorker.class, () -> workshop.content(0));
        assertThrows(Workshop.NoWorker.class, () -> workshop.digest(List.of(raw)));
        assertNull(workshop.process());
    }
}
