package de.schliweb.carrier.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * A file that only grows, of pieces that are each encrypted with AES-256-GCM. Every file has a key of its
 * own, made of the app's key and a random number in the file's head. A piece is bound to its file and its
 * place in it, so none can be changed, moved or put into another file without being noticed. Pieces taken
 * off the end are not noticed; whoever could do that could delete the file as well.
 *
 * <p>Reading may go on beside adding, by several threads.
 */
final class Sealed implements Closeable {
    static final int KEY = 32;
    /** One that would have to be read into memory at once. */
    static final int LARGEST = 256 << 20;

    private static final byte[] HEAD = {'O', 'A', 'L', 2};
    /** Before 1.4.0 a file was not bound to its name. */
    private static final byte[] OLD = {'O', 'A', 'L', 1};
    private static final int ID = 16;
    private static final int NONCE = 12;
    private static final int TAG = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ThreadLocal<Cipher> CIPHER = ThreadLocal.withInitial(() -> {
        try {
            return Cipher.getInstance("AES/GCM/NoPadding");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    });

    private final FileChannel file;
    private final byte[] id = new byte[ID];
    private final SecretKeySpec key;
    private final List<Long> places = new ArrayList<>();
    private long end;

    /** Named as its file and the folder that is in. */
    Sealed(Path path, byte[] master) throws IOException {
        this(path, master, path.toAbsolutePath().getParent().getFileName() + "/" + path.getFileName(), true);
    }

    /**
     * Opens it or makes it. What a crash left half written at the end is taken off.
     *
     * @param name what it is for: under another one it cannot be read, so that none can be put in the place of another
     * @param takesOld whether one made before there were names is good as well
     */
    Sealed(Path path, byte[] master, String name, boolean takesOld) throws IOException {
        file = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
        try {
            long size = file.size();
            boolean isOld = false;
            if (size < HEAD.length + ID) {
                file.truncate(0);
                RANDOM.nextBytes(id);
                ByteBuffer head = ByteBuffer.allocate(HEAD.length + ID).put(HEAD).put(id);
                head.flip(); // by itself: on Android it gives back a Buffer
                write(head, 0);
                size = HEAD.length + ID;
            } else {
                byte[] head = read(0, HEAD.length + ID);
                isOld = takesOld && java.util.Arrays.equals(head, 0, OLD.length, OLD, 0, OLD.length);
                if (!isOld && !java.util.Arrays.equals(head, 0, HEAD.length, HEAD, 0, HEAD.length)) {
                    throw new IOException("not a file of this version");
                }
                System.arraycopy(head, HEAD.length, id, 0, ID);
            }
            key = keyFor(master, id, isOld ? "" : name);
            end = HEAD.length + ID;
            while (end + 4 <= size) {
                int length = ByteBuffer.wrap(read(end, 4)).getInt();
                if (length < NONCE + TAG || length > LARGEST + NONCE + TAG) {
                    if (places.isEmpty()) {
                        throw new IOException("damaged at " + end);
                    }
                    break; // the rest of a write that failed
                }
                if (end + 4 + length > size) {
                    break;
                }
                places.add(end);
                end += 4 + length;
            }
            if (end < size) {
                file.truncate(end);
            }
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
    }

    private static SecretKeySpec keyFor(byte[] master, byte[] id, String name) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(master, "HmacSHA256"));
            mac.update("Carrier file".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            mac.update(id);
            return new SecretKeySpec(mac.doFinal(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    synchronized int count() {
        return places.size();
    }

    /** Which file it is, however it is named. */
    String id() {
        return java.util.HexFormat.of().formatHex(id);
    }

    synchronized long size() {
        return end;
    }

    /** Returns its number. When it fails, nothing was added. */
    int add(byte[] clear) throws IOException {
        if (clear.length > LARGEST) {
            throw new IOException("too large");
        }
        synchronized (this) {
            byte[] nonce = new byte[NONCE];
            RANDOM.nextBytes(nonce);
            ByteBuffer out = ByteBuffer.allocate(4 + NONCE + clear.length + TAG);
            out.putInt(NONCE + clear.length + TAG).put(nonce);
            try {
                Cipher cipher = CIPHER.get();
                cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(8 * TAG, nonce));
                cipher.updateAAD(place(end));
                cipher.doFinal(clear, 0, clear.length, out.array(), 4 + NONCE);
            } catch (GeneralSecurityException e) {
                throw new IOException(e);
            }
            out.position(0);
            try {
                write(out, end);
            } catch (IOException e) {
                try {
                    file.truncate(end); // the disk is full, for example
                } catch (IOException x) {
                    e.addSuppressed(x);
                }
                throw e;
            }
            places.add(end);
            end += out.capacity();
            return places.size() - 1;
        }
    }

    byte[] get(int number) throws IOException {
        long at;
        synchronized (this) {
            if (number < 0 || number >= places.size()) {
                throw new IOException("no piece " + number);
            }
            at = places.get(number);
        }
        byte[] in = read(at + 4, ByteBuffer.wrap(read(at, 4)).getInt());
        try {
            Cipher cipher = CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(8 * TAG, in, 0, NONCE));
            cipher.updateAAD(place(at));
            return cipher.doFinal(in, NONCE, in.length - NONCE);
        } catch (GeneralSecurityException e) {
            throw new IOException("damaged at " + at, e);
        }
    }

    /** Memory to use again and again when many pieces are read one after the other. */
    static final class Room {
        private byte[] in = {};
        byte[] clear = {};
    }

    /** As {@link #get}, but into {@code room.clear}, and the size comes back. */
    int get(int number, Room room) throws IOException {
        long at;
        long next;
        synchronized (this) {
            if (number < 0 || number >= places.size()) {
                throw new IOException("no piece " + number);
            }
            at = places.get(number);
            next = number + 1 < places.size() ? places.get(number + 1) : end;
        }
        int size = (int) (next - at - 4);
        if (room.in.length < size) {
            room.in = new byte[size + size / 4];
            room.clear = new byte[size + size / 4];
        }
        ByteBuffer buffer = ByteBuffer.wrap(room.in, 0, size);
        while (buffer.hasRemaining()) {
            if (file.read(buffer, at + 4 + buffer.position()) < 0) {
                throw new java.io.EOFException();
            }
        }
        try {
            Cipher cipher = CIPHER.get();
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(8 * TAG, room.in, 0, NONCE));
            cipher.updateAAD(place(at));
            return cipher.doFinal(room.in, NONCE, size - NONCE, room.clear, 0);
        } catch (GeneralSecurityException e) {
            throw new IOException("damaged at " + at, e);
        }
    }

    private byte[] place(long at) {
        return ByteBuffer.allocate(ID + 8).put(id).putLong(at).array();
    }

    private byte[] read(long at, int size) throws IOException {
        if (size < 0 || size > LARGEST + NONCE + TAG) {
            throw new IOException("damaged at " + at);
        }
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) {
            if (file.read(buffer, at + buffer.position()) < 0) {
                throw new java.io.EOFException();
            }
        }
        return buffer.array();
    }

    private void write(ByteBuffer buffer, long at) throws IOException {
        int start = buffer.position();
        while (buffer.hasRemaining()) {
            file.write(buffer, at + buffer.position() - start);
        }
    }

    /** Returns when everything added is on the disk. */
    void sync() throws IOException {
        file.force(false);
    }

    @Override
    public void close() throws IOException {
        file.close();
    }

    /**
     * Java decrypts slowly until it has translated its AES: on an old computer the first search would take
     * seconds. So it gets something to do beforehand, beside everything else.
     */
    static void warmUp() {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            SecretKeySpec some = new SecretKeySpec(new byte[KEY], "AES");
            byte[] clear = new byte[1 << 16];
            byte[] sealed = new byte[clear.length + TAG];
            for (int i = 0; i < 1500 && !Thread.currentThread().isInterrupted(); i++) {
                byte[] nonce = ByteBuffer.allocate(NONCE).putInt(i).array();
                cipher.init(Cipher.ENCRYPT_MODE, some, new GCMParameterSpec(8 * TAG, nonce));
                cipher.doFinal(clear, 0, clear.length, sealed, 0);
                cipher.init(Cipher.DECRYPT_MODE, some, new GCMParameterSpec(8 * TAG, nonce));
                cipher.doFinal(sealed, 0, sealed.length, clear, 0);
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
