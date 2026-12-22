import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.Shape;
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
 * <p>An open envelope with a letter in it, in the tile of SambaLite and KeepAKey: a tenth of the canvas is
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
        Path2D back = new Path2D.Double(); // the flap stands open
        back.moveTo(252, 500);
        back.lineTo(512, 290);
        back.lineTo(772, 500);
        back.lineTo(772, 720);
        back.lineTo(252, 720);
        back.closePath();
        g.setColor(new Color(0xBCD6EE));
        g.setStroke(new BasicStroke(24, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.fill(back);
        g.draw(back);
        g.setColor(Color.WHITE);
        g.fill(new RoundRectangle2D.Double(312, 268, 400, 420, 36, 36));
        g.setColor(new Color(0x8FB6DB));
        g.fill(new RoundRectangle2D.Double(364, 334, 210, 30, 30, 30));
        g.fill(new RoundRectangle2D.Double(364, 402, 296, 30, 30, 30));
        g.fill(new RoundRectangle2D.Double(364, 470, 296, 30, 30, 30));
        Path2D front = new Path2D.Double();
        front.moveTo(252, 512);
        front.lineTo(512, 640);
        front.lineTo(772, 512);
        front.lineTo(772, 742);
        front.lineTo(252, 742);
        front.closePath();
        g.setColor(new Color(0xE4EFF9));
        g.fill(front);
        g.draw(front);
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
