package de.schliweb.carrier;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Wire;
import de.schliweb.carrier.pgp.Seals;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The process that reads letters. Letters come from anybody, so this is a process of its own that Android
 * shuts in ({@code isolatedProcess}): no network, no files, no rights of the app, nothing but the two pipes
 * it is handed. It is asked through one and answers through the other, as the desktop's does through its
 * standard input and output. See {@link Workshop} for the app's end.
 *
 * <p>Nothing of the app may be opened in this process: no file, no store. The OpenPGP keys come through the
 * pipe, only with a letter that needs them, and are overwritten after it.
 */
public final class Reader extends Service {
    static final int CONNECT = IBinder.FIRST_CALL_TRANSACTION;

    static final int HELLO = 42;
    static final int DIGEST = 1;
    static final int OPEN = 2;
    static final int CONTENT = 3;
    static final int PICTURE = 4;
    /** A letter that is encrypted or signed, with the keys for it. */
    static final int OPEN_SEALED = 5;
    static final int MOST_KEYS = 4 << 20;
    static final int MOST_OWN = 50;
    static final int YES = 10;
    static final int NO = 11;

    /** A little more than the largest letter that is fetched. */
    static final int MOST_BYTES = 66 << 20;
    /** Larger pictures are read coarser. */
    static final int WIDEST = 1600;
    static final int HIGHEST = 6000;
    private static final long MOST_PIXELS = 120_000_000;
    /** Letters nest; the thread that reads them gets room for that. */
    private static final long STACK = 2 << 20;
    /** Longer than the app waits: this only ends what the app has already given up. */
    private static final long LONGEST_MILLIS = 40_000;

    private final AtomicBoolean isTaken = new AtomicBoolean();
    /** When the question being answered began; 0 while none is. */
    private volatile long busySince;
    private Letter.Opened opened;

    private static final class TooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return new Binder() {
            @Override
            protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code != CONNECT || !isTaken.compareAndSet(false, true)) {
                    return false; // one app's end only, and once
                }
                ParcelFileDescriptor asked = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                ParcelFileDescriptor answered = ParcelFileDescriptor.CREATOR.createFromParcel(data);
                new Thread(null, () -> serve(asked, answered), "reader", STACK).start();
                Thread guard = new Thread(Reader.this::guard, "reader guard");
                guard.setDaemon(true);
                guard.start();
                return true;
            }
        };
    }

    /** Ends the process when an answer takes too long, whatever the letter makes it do. */
    private void guard() {
        while (true) {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                return;
            }
            long since = busySince;
            if (since != 0 && System.nanoTime() / 1_000_000 - since > LONGEST_MILLIS) {
                Process.killProcess(Process.myPid());
            }
        }
    }

    private void serve(ParcelFileDescriptor asked, ParcelFileDescriptor answered) {
        try (DataInputStream in = new DataInputStream(
                        new BufferedInputStream(new ParcelFileDescriptor.AutoCloseInputStream(asked), 1 << 16));
                DataOutputStream out = new DataOutputStream(
                        new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(answered), 1 << 16))) {
            out.writeByte(HELLO);
            out.flush();
            run(in, out);
        } catch (IOException | RuntimeException | Error e) {
            // the app is gone, or nothing can be understood any more
        } finally {
            // The process goes with the app's end of the pipes: that gives its memory back, and a letter
            // that has taken it over is gone as well.
            Process.killProcess(Process.myPid());
        }
    }

    private void run(DataInputStream in, DataOutputStream out) throws IOException {
        for (int what = in.read(); what >= 0; what = in.read()) { // -1: the app is gone
            busySince = Math.max(1, System.nanoTime() / 1_000_000);
            switch (what) {
                case DIGEST -> {
                    int count = in.readInt();
                    if (count < 0 || count > 10_000) {
                        throw new IOException("bad count " + count);
                    }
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
                    List<Seals.Own> own = new ArrayList<>();
                    for (int i = 0; i < count; i++) {
                        byte[] key = Wire.bytes(in, MOST_KEYS);
                        byte[] password = Wire.bytes(in, 1 << 12);
                        java.nio.CharBuffer decoded = java.nio.charset.StandardCharsets.UTF_8.decode(ByteBuffer.wrap(password));
                        own.add(new Seals.Own(key, java.util.Arrays.copyOf(decoded.array(), decoded.limit()))); // the buffer may be longer
                        java.util.Arrays.fill(decoded.array(), (char) 0);
                        java.util.Arrays.fill(password, (byte) 0);
                    }
                    byte[] others = Wire.bytes(in, MOST_KEYS);
                    try {
                        // What is opened is a letter from anybody again, and stays in this process.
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
                    Bitmap picture = null;
                    try {
                        byte[] content = opened == null ? null : opened.content(number);
                        picture = content == null ? null : picture(content);
                    } catch (IOException | RuntimeException | OutOfMemoryError e) {
                        // a damaged one is not shown
                    }
                    out.writeByte(picture == null ? NO : YES);
                    if (picture != null) {
                        write(out, picture);
                        picture.recycle();
                    }
                }
                default -> throw new IOException("unknown " + what);
            }
            out.flush();
            busySince = 0;
        }
    }

    /** Decoded here and nowhere else: what decodes pictures has had holes on every system. */
    static Bitmap picture(byte[] content) throws IOException {
        try {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(content)), (decoder, info, source) -> {
                int width = info.getSize().getWidth();
                int height = info.getSize().getHeight();
                if (width <= 0 || height <= 0 || (long) width * height > MOST_PIXELS) {
                    throw new TooLarge();
                }
                int step = Math.max(1, Math.max((width + WIDEST - 1) / WIDEST, (height + HIGHEST - 1) / HIGHEST));
                decoder.setTargetSampleSize(step);
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE); // its points are read below
            });
        } catch (TooLarge e) {
            return null;
        }
    }

    private static void write(DataOutputStream out, Bitmap picture) throws IOException {
        int width = Math.min(picture.getWidth(), WIDEST);
        int height = Math.min(picture.getHeight(), HIGHEST);
        out.writeInt(width);
        out.writeInt(height);
        int[] row = new int[width];
        for (int y = 0; y < height; y++) {
            picture.getPixels(row, 0, width, 0, y, width, 1);
            for (int pixel : row) {
                out.writeInt(pixel);
            }
        }
    }
}
