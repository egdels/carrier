import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.imageio.ImageIO;

/**
 * Draws the icons: java packaging/Icon.java (in desktop/)
 *
 * <p>A carrier pigeon with a letter in its beak, in the tile of SambaLite and KeepAKey: a tenth of the canvas is
 * free on every side, the corners are 18 % of it, and nothing is drawn outside. macOS 26 takes that for an
 * app's tile and leaves it alone.
 */
public class Icon {
    public static void main(String[] args) throws IOException {
        Files.write(Path.of("packaging/icon.icns"), icns());
        Files.write(Path.of("packaging/icon.png"), png(512));
        Files.write(Path.of("packaging/icon.ico"), ico());
    }

    /** In the grid of 1024, y downwards. */
    static BufferedImage image(int size) {
        BufferedImage image = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.scale(size / 1024.0, size / 1024.0);
        Shape tile = new RoundRectangle2D.Double(102.4, 102.4, 819.2, 819.2, 368.64, 368.64);
        g.setPaint(new GradientPaint(0, 102.4f, new Color(0x4F93D1), 0, 921.6f, new Color(0x235B92)));
        g.fill(tile);
        g.translate(18, 78); // the bird in the middle of the tile
        g.scale(0.93, 0.93);
        Path2D far = new Path2D.Double(); // the wing behind
        far.moveTo(560, 440);
        far.curveTo(560, 330, 610, 240, 700, 190);
        far.curveTo(716, 290, 700, 380, 640, 450);
        far.closePath();
        g.setColor(new Color(0xA9C9E6));
        g.fill(far);
        Path2D body = new Path2D.Double();
        body.moveTo(742, 398); // the forehead, over the beak
        body.curveTo(728, 340, 640, 322, 594, 376);
        body.curveTo(540, 440, 440, 500, 330, 548);
        body.lineTo(196, 566); // the tail
        body.lineTo(236, 612);
        body.lineTo(204, 658);
        body.lineTo(262, 672);
        body.lineTo(268, 722);
        body.lineTo(392, 664);
        body.curveTo(560, 730, 730, 640, 742, 470);
        body.closePath();
        g.setColor(Color.WHITE);
        g.fill(body);
        Path2D wing = new Path2D.Double(); // three feathers at its end
        wing.moveTo(622, 500);
        wing.curveTo(590, 370, 480, 250, 300, 214);
        wing.curveTo(290, 262, 304, 300, 330, 330);
        wing.curveTo(306, 336, 300, 340, 292, 344);
        wing.curveTo(300, 392, 330, 424, 366, 442);
        wing.curveTo(350, 450, 344, 454, 336, 460);
        wing.curveTo(390, 560, 560, 610, 622, 500);
        wing.closePath();
        g.setColor(new Color(0xDCEAF6));
        g.fill(wing);
        g.setColor(new Color(0x3B76AE));
        g.setStroke(new BasicStroke(12, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(wing);
        g.setColor(new Color(0x1F4F80));
        g.fill(new Ellipse2D.Double(664, 378, 32, 32));
        java.awt.geom.AffineTransform straight = g.getTransform(); // the letter hangs from the beak
        g.rotate(Math.toRadians(8), 800, 450);
        Shape letter = new RoundRectangle2D.Double(712, 440, 184, 128, 20, 20);
        g.setColor(new Color(0xFFF3DC));
        g.fill(letter);
        g.setColor(new Color(0xC97F1E));
        g.setStroke(new BasicStroke(14, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.draw(letter);
        Path2D flap = new Path2D.Double();
        flap.moveTo(720, 450);
        flap.lineTo(804, 512);
        flap.lineTo(888, 450);
        g.draw(flap);
        g.setTransform(straight);
        Path2D beak = new Path2D.Double();
        beak.moveTo(730, 384);
        beak.lineTo(828, 440);
        beak.lineTo(738, 458);
        beak.closePath();
        g.setColor(new Color(0xF2A33A));
        g.fill(beak);
        g.dispose();
        return image;
    }

    /** One picture, as a PNG: enough for Windows. */
    private static byte[] ico() throws IOException {
        byte[] png = png(256);
        return ByteBuffer.allocate(22 + png.length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 0).putShort((short) 1).putShort((short) 1)
                .putInt(0).putShort((short) 1).putShort((short) 32).putInt(png.length).putInt(22).put(png).array();
    }

    private static byte[] png(int size) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image(size), "png", out);
        return out.toByteArray();
    }

    /**
     * The sizes as Apple's iconutil writes them. The two smallest are not PNG: the Finder shows a PNG in
     * "icp4" and "icp5" as noise in its lists (as found for KeepAKey).
     */
    private static byte[] icns() throws IOException {
        Map<String, Integer> kinds = new LinkedHashMap<>();
        kinds.put("ic11", 32);
        kinds.put("ic12", 64);
        kinds.put("ic07", 128);
        kinds.put("ic13", 256);
        kinds.put("ic08", 256);
        kinds.put("ic14", 512);
        kinds.put("ic09", 512);
        kinds.put("ic10", 1024);
        ByteArrayOutputStream images = new ByteArrayOutputStream();
        images.writeBytes(block("ic04", argb(16)));
        images.writeBytes(block("ic05", argb(32)));
        for (Map.Entry<String, Integer> kind : kinds.entrySet()) {
            images.writeBytes(block(kind.getKey(), png(kind.getValue())));
        }
        return block("icns", images.toByteArray());
    }

    /** "ARGB", then alpha, red, green and blue of all pixels, each in runs of up to 128 bytes. */
    private static byte[] argb(int size) {
        int[] pixels = image(size).getRGB(0, 0, size, size, null, 0, size);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("ARGB".getBytes(StandardCharsets.US_ASCII));
        for (int shift = 24; shift >= 0; shift -= 8) {
            for (int start = 0; start < pixels.length; start += 128) {
                int count = Math.min(128, pixels.length - start);
                out.write(count - 1); // a run of bytes as they are
                for (int i = start; i < start + count; i++) {
                    out.write(pixels[i] >>> shift & 0xFF);
                }
            }
        }
        return out.toByteArray();
    }

    private static byte[] block(String name, byte[] content) {
        return ByteBuffer.allocate(8 + content.length)
                .put(name.getBytes(StandardCharsets.US_ASCII))
                .putInt(8 + content.length)
                .put(content)
                .array();
    }
}
