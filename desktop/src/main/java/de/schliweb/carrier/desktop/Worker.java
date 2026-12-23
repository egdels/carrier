package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Seals;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Wire;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

/**
 * The process that reads letters. It is asked through its standard input and answers through its standard
 * output, and gets no file and no name of one. See {@link Workshop} for how it is shut in.
 */
public final class Worker {
    static final int HELLO = 42;
    static final int DIGEST = 1;
    static final int OPEN = 2;
    static final int CONTENT = 3;
    static final int PICTURE = 4;
    /** As {@link #OPEN}, with the keys for a letter that is encrypted or signed. */
    static final int OPEN_SEALED = 5;
    static final int MOST_KEYS = 4 << 20;
    static final int MOST_OWN = 50;
    static final int YES = 10;
    static final int NO = 11;

    static final int MOST_BYTES = 100 << 20;
    /** Larger pictures are read coarser. */
    static final int WIDEST = 1600;
    static final int HIGHEST = 6000;
    private static final long MOST_PIXELS = 120_000_000;

    private Letter.Opened opened;

    private Worker() {}

    public static void main(String[] arguments) throws IOException {
        ImageIO.setUseCache(false); // there is nowhere to write to
        DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(FileDescriptor.in), 1 << 16));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16));
        System.setOut(System.err); // nothing else may get in between
        out.writeByte(HELLO);
        out.flush();
        new Worker().run(in, out);
    }

    private void run(DataInputStream in, DataOutputStream out) throws IOException {
        for (int what = in.read(); what >= 0; what = in.read()) { // -1: the app is gone
            switch (what) {
                case DIGEST -> {
                    int count = in.readInt();
                    List<byte[]> letters = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        letters.add(Wire.bytes(in, MOST_BYTES));
                    }
                    for (byte[] letter : letters) {
                        Digest digest;
                        try {
                            digest = Digest.of(letter);
                        } catch (RuntimeException | StackOverflowError e) {
                            digest = Digest.NONE;
                        }
                        Wire.write(out, digest);
                    }
                }
                case OPEN -> {
                    opened = null;
                    byte[] raw = Wire.bytes(in, MOST_BYTES);
                    try {
                        opened = Letter.open(raw);
                    } catch (RuntimeException | StackOverflowError e) {
                        // said below
                    }
                    out.writeByte(opened == null ? NO : YES);
                    if (opened != null) {
                        Wire.write(out, opened.letter());
                    }
                }
                case OPEN_SEALED -> {
                    opened = null;
                    byte[] raw = Wire.bytes(in, MOST_BYTES);
                    int count = in.readInt();
                    if (count < 0 || count > MOST_OWN) {
                        throw new IOException("too many keys");
                    }
                    java.util.List<Seals.Own> own = new java.util.ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        byte[] key = Wire.bytes(in, MOST_KEYS);
                        byte[] password = Wire.bytes(in, 1 << 12);
                        java.nio.CharBuffer decoded = java.nio.charset.StandardCharsets.UTF_8.decode(java.nio.ByteBuffer.wrap(password));
                        own.add(new Seals.Own(key, java.util.Arrays.copyOf(decoded.array(), decoded.limit()))); // the buffer may be longer
                        java.util.Arrays.fill(decoded.array(), (char) 0);
                        java.util.Arrays.fill(password, (byte) 0);
                    }
                    byte[] others = Wire.bytes(in, MOST_KEYS);
                    try {
                        opened = Letter.open(raw, new Seals(own, others));
                    } catch (RuntimeException | StackOverflowError e) {
                        // said below
                    } finally {
                        for (Seals.Own one : own) {
                            java.util.Arrays.fill(one.key(), (byte) 0);
                            java.util.Arrays.fill(one.password(), (char) 0);
                        }
                    }
                    out.writeByte(opened == null ? NO : YES);
                    if (opened != null) {
                        Wire.write(out, opened.letter());
                    }
                }
                case CONTENT -> {
                    int number = in.readInt();
                    byte[] content = opened == null ? null : opened.content(number);
                    out.writeByte(content == null ? NO : YES);
                    if (content != null) {
                        Wire.bytes(out, content);
                    }
                }
                case PICTURE -> {
                    int number = in.readInt();
                    BufferedImage picture = null;
                    try {
                        byte[] content = opened == null ? null : opened.content(number);
                        picture = content == null ? null : picture(content);
                    } catch (IOException | RuntimeException | OutOfMemoryError e) {
                        // a damaged one is not shown
                    }
                    out.writeByte(picture == null ? NO : YES);
                    if (picture != null) {
                        write(out, picture);
                    }
                }
                default -> throw new IOException("unknown " + what);
            }
            out.flush();
        }
    }

    static BufferedImage picture(byte[] content) throws IOException {
        try (ImageInputStream in = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) {
                return null;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(in, true, true);
                int width = reader.getWidth(0);
                int height = reader.getHeight(0);
                if (width <= 0 || height <= 0 || (long) width * height > MOST_PIXELS) {
                    return null;
                }
                int step = Math.max(1, Math.max((width + WIDEST - 1) / WIDEST, (height + HIGHEST - 1) / HIGHEST));
                ImageReadParam how = reader.getDefaultReadParam();
                how.setSourceSubsampling(step, step, 0, 0);
                return reader.read(0, how);
            } finally {
                reader.dispose();
            }
        }
    }

    private static void write(DataOutputStream out, BufferedImage picture) throws IOException {
        int width = Math.min(picture.getWidth(), WIDEST);
        int height = Math.min(picture.getHeight(), HIGHEST);
        out.writeInt(width);
        out.writeInt(height);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            picture.getRGB(0, y, width, 1, row, 0, width);
            for (int pixel : row) {
                out.writeInt(pixel);
            }
        }
    }
}
