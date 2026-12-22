package de.schliweb.carrier.desktop;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.Assume;
import org.junit.Test;

public class WorkshopTest {
    static byte[] picture(int width, int height, String kind) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = image.createGraphics();
        g.setPaint(new java.awt.GradientPaint(0, 0, new java.awt.Color(0x2F6FAB), width, height, new java.awt.Color(0xF2A33A)));
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, kind, out);
        return out.toByteArray();
    }

    static byte[] withPicture(byte[] picture, String type) {
        return ("Subject: Bild\r\nFrom: a@example.org\r\nContent-Type: multipart/related; boundary=b\r\n\r\n--b\r\n"
                + "Content-Type: text/html\r\n\r\n<p>vorher</p><img src='cid:p'><p>nachher</p>\r\n--b\r\nContent-Type: " + type
                + "\r\nContent-ID: <p>\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + Base64.getMimeEncoder().encodeToString(picture) + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static boolean isMac() {
        return System.getProperty("os.name").startsWith("Mac");
    }

    @Test
    public void picturesAreDecodedElsewhere() throws Exception {
        Assume.assumeTrue(isMac());
        try (Workshop workshop = new Workshop()) {
            assertTrue(workshop.isShutIn());
            for (String kind : List.of("png", "jpg", "gif")) {
                Letter letter = workshop.open(withPicture(picture(400, 300, kind), "image/" + kind));
                assertEquals("Bild", letter.subject());
                Block image = letter.blocks().get(1);
                assertEquals(Block.Kind.IMAGE, image.kind());
                Workshop.Picture shown = workshop.picture(image.image());
                assertEquals(400, shown.width());
                assertEquals(300, shown.height());
                assertEquals(0xFF, shown.pixels()[0] >>> 24);
            }
            workshop.open(withPicture(picture(5000, 1000, "jpg"), "image/jpeg"));
            assertEquals("coarser", 1250, workshop.picture(0).width());
            workshop.open(withPicture("kein Bild".getBytes(StandardCharsets.UTF_8), "image/png"));
            assertNull(workshop.picture(0));
            assertNull(workshop.picture(7));
            assertEquals("kein Bild", new String(workshop.content(0), StandardCharsets.UTF_8));
        }
    }

    /** What a letter could do that has taken over the process: this starts something else in the same sandbox. */
    @Test
    public void theProcessIsShutIn() throws Exception {
        Assume.assumeTrue(isMac());
        Path secret = java.nio.file.Files.createTempFile(Path.of(System.getProperty("user.home")), ".carrier-test", "");
        try {
            java.nio.file.Files.writeString(secret, "geheim");
            List<String> command = new ArrayList<>(Workshop.command(true));
            command.set(command.size() - 1, Intruder.class.getName());
            command.add(secret.toString());
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            Workshop.environment(builder);
            builder.directory(new java.io.File(System.getProperty("java.home")));
            Process process = builder.start();
            String said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(said, 0, process.waitFor());
            assertEquals("no, no, no, no, no, no, ", said);
            // and the same outside, so that the test itself is right
            List<String> free = new ArrayList<>(Workshop.command(false));
            free.set(free.size() - 1, Intruder.class.getName());
            free.add(secret.toString());
            process = new ProcessBuilder(free).redirectErrorStream(true).start();
            said = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals("yes, yes, yes, yes, yes, yes, ", said);
        } finally {
            java.nio.file.Files.delete(secret);
        }
    }

    @Test
    public void theProcessRestsAndComesBack() throws Exception {
        try (Workshop workshop = new Workshop(300)) {
            byte[] raw = withPicture(picture(10, 10, "png"), "image/png");
            assertNotNull(workshop.open(raw));
            Process first = workshop.process();
            for (int i = 0; i < 6; i++) { // in use it goes on
                Thread.sleep(100);
                assertNotNull(workshop.content(0));
            }
            assertEquals(first, workshop.process());
            assertTrue(first.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            assertNotNull("the letter is still open", workshop.content(0));
        }
    }

    @Test
    public void aLostProcessIsStartedAgain() throws Exception {
        try (Workshop workshop = new Workshop()) {
            byte[] raw = withPicture(picture(10, 10, "png"), "image/png");
            assertNotNull(workshop.open(raw));
            workshop.process().destroyForcibly().waitFor();
            assertNotNull(workshop.content(0));
            workshop.process().destroyForcibly().waitFor();
            List<Digest> digests = workshop.digest(List.of(raw, raw));
            assertEquals(2, digests.size());
            assertEquals("Bild", digests.get(1).subject());
            assertFalse(digests.get(0).hasAttachments());
        }
    }
}
