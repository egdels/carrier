package de.schliweb.carrier;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Wire;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The app's end of a {@link Reader}. Letters come from anybody, so another process reads them and decodes
 * their pictures. What it answers is not trusted either, see {@link Wire}. It is left when it takes too long
 * or has had nothing to do for a while, and another one is begun when it is needed.
 *
 * <p>Never to be asked on the main thread: an answer may take seconds.
 */
final class Workshop implements AutoCloseable, Digest.Maker {
    /** The process cannot be started: nothing is wrong with the letter. */
    static final class NoWorker extends IOException {
        private static final long serialVersionUID = 1L;

        NoWorker(Throwable cause) {
            super("the process that reads letters does not start", cause);
        }
    }

    record Picture(int width, int height, int[] pixels) {}

    private static final ScheduledExecutorService GUARDS = Executors.newSingleThreadScheduledExecutor(run -> {
        Thread thread = new Thread(run, "worker guard");
        thread.setDaemon(true);
        return thread;
    });

    /** Not the guards' thread: this one may have to wait for an answer that a guard has to end. */
    private static final ScheduledExecutorService RESTS = Executors.newSingleThreadScheduledExecutor(run -> {
        Thread thread = new Thread(run, "worker rest");
        thread.setDaemon(true);
        return thread;
    });

    /** Android tells here that a process is there or gone; nothing waits on this thread. */
    private static final ScheduledExecutorService NEWS = Executors.newSingleThreadScheduledExecutor(run -> {
        Thread thread = new Thread(run, "worker news");
        thread.setDaemon(true);
        return thread;
    });

    /** Every process gets a name of its own, so that none is ever used again after it was left. */
    private static final AtomicInteger COUNT = new AtomicInteger();

    /** One process and the two pipes to it. */
    private final class Line implements ServiceConnection, Closeable {
        private final CountDownLatch isThere = new CountDownLatch(1);
        private volatile IBinder binder;
        private volatile boolean isLeft;
        private DataInputStream in;
        private DataOutputStream out;
        /** The pipes themselves. Closing the streams above would first wait for whoever writes into them. */
        private ParcelFileDescriptor asking;
        private ParcelFileDescriptor answering;

        /** False if the line was left meanwhile; then they are closed already. */
        synchronized boolean take(ParcelFileDescriptor ask, ParcelFileDescriptor answer) {
            asking = ask;
            answering = answer;
            if (isLeft) {
                shut();
                return false;
            }
            out = new DataOutputStream(new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(ask), 1 << 16));
            in = new DataInputStream(new BufferedInputStream(new ParcelFileDescriptor.AutoCloseInputStream(answer), 1 << 16));
            return true;
        }

        private synchronized void shut() {
            for (ParcelFileDescriptor one : new ParcelFileDescriptor[] {asking, answering}) {
                try {
                    if (one != null) {
                        one.close();
                    }
                } catch (IOException e) {
                    // gone either way
                }
            }
        }

        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            binder = service;
            isThere.countDown();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            close(); // it is not taken back when Android starts it again: it knows nothing of what was open
        }

        @Override
        public void onBindingDied(ComponentName name) {
            close();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            close();
        }

        /** Leaves the process; it ends itself when its pipe does. Whoever waits for its answer gets none. */
        @Override
        public void close() {
            synchronized (this) {
                if (isLeft) {
                    return;
                }
                isLeft = true;
            }
            isThere.countDown();
            try {
                context.unbindService(this);
            } catch (IllegalArgumentException e) {
                // never bound
            }
            shut();
        }
    }

    private final Context context;
    private final String name;
    private final long restAfter;
    /** How long an answer may take, in milliseconds. */
    volatile long patience = 30_000;

    private volatile Line line;
    private volatile boolean isClosed;
    /** What is open in the process, so that it can be opened again after it was lost. */
    private byte[] openedRaw;
    private long lastUsed;
    private boolean isRestPlanned;

    /**
     * @param name tells the processes of several of these apart; letters, digits, "_" and "."
     */
    Workshop(Context context, String name) {
        this(context, name, 60_000);
    }

    /**
     * @param restAfter the process is left when nobody has asked it anything for so many milliseconds. That gives
     *     its memory back, and a letter that has taken it over is gone as well.
     */
    Workshop(Context context, String name, long restAfter) {
        this.context = context.getApplicationContext();
        this.name = name;
        this.restAfter = restAfter;
    }

    private void planRest(long wait) {
        isRestPlanned = true;
        RESTS.schedule(this::rest, wait, TimeUnit.MILLISECONDS);
    }

    private synchronized void rest() {
        isRestPlanned = false;
        long left = lastUsed + restAfter - System.nanoTime() / 1_000_000;
        if (line == null) {
            return;
        }
        if (left > 0) {
            planRest(left);
        } else {
            stop();
        }
    }

    private interface Asking<T> {
        T ask() throws IOException;
    }

    private void start() throws NoWorker {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("not on the main thread");
        }
        if (isClosed) {
            throw new NoWorker(null);
        }
        Line mine = line;
        if (mine != null && !mine.isLeft) {
            return;
        }
        stop();
        Line fresh = new Line();
        line = fresh;
        try {
            String process = name + "_" + COUNT.incrementAndGet();
            if (!context.bindIsolatedService(new Intent(context, Reader.class), Context.BIND_AUTO_CREATE, process, NEWS, fresh)) {
                throw new IOException("not bound");
            }
            if (!fresh.isThere.await(30, TimeUnit.SECONDS) || fresh.binder == null) {
                throw new IOException("not there");
            }
            ParcelFileDescriptor[] asked = ParcelFileDescriptor.createPipe();
            ParcelFileDescriptor[] answered = ParcelFileDescriptor.createPipe();
            boolean isTaken = fresh.take(asked[1], answered[0]);
            Parcel data = Parcel.obtain();
            try {
                asked[0].writeToParcel(data, 0);
                answered[1].writeToParcel(data, 0);
                if (!isTaken || !fresh.binder.transact(Reader.CONNECT, data, null, 0)) {
                    throw new IOException("not taken");
                }
            } finally {
                data.recycle();
                asked[0].close(); // the process has its own now
                answered[1].close();
            }
            within(30_000, () -> {
                if (fresh.in.read() != Reader.HELLO) {
                    throw new IOException("no greeting");
                }
                return null;
            });
        } catch (IOException | RemoteException | RuntimeException e) {
            stop();
            throw new NoWorker(e);
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
            throw new NoWorker(e);
        }
    }

    /** The letter that was opened is not needed any more; the process keeps it until it rests or opens another. */
    synchronized void forget() {
        openedRaw = null;
    }

    /** Leaves the process if it does not answer in time; then reading its answer fails. */
    private <T> T within(long millis, Asking<T> asking) throws IOException {
        Line mine = line;
        if (mine == null || mine.isLeft) {
            throw new IOException("the process is gone");
        }
        ScheduledFuture<?> guard = GUARDS.schedule(mine::close, millis, TimeUnit.MILLISECONDS);
        try {
            return asking.ask();
        } catch (IOException | RuntimeException e) {
            stop(); // whatever comes after that cannot be understood any more
            throw e;
        } finally {
            guard.cancel(false);
            lastUsed = System.nanoTime() / 1_000_000;
            if (!isRestPlanned) {
                planRest(restAfter);
            }
        }
    }

    private void stop() {
        Line mine = line;
        line = null;
        if (mine != null) {
            mine.close();
        }
    }

    /** For the tests: Android's handle of the process, null if there is none. */
    synchronized IBinder process() {
        Line mine = line;
        return mine == null || mine.isLeft ? null : mine.binder;
    }

    // ---- What it is asked

    @Override
    public synchronized List<Digest> digest(List<byte[]> letters) throws IOException {
        if (letters.isEmpty()) {
            return List.of();
        }
        start();
        try {
            return digestNow(letters);
        } catch (NoWorker e) {
            throw e;
        } catch (IOException e) {
            if (isClosed) {
                throw e;
            }
            if (letters.size() == 1) {
                return List.of(Digest.NONE); // this one brings it down
            }
            List<Digest> all = new ArrayList<>();
            for (byte[] letter : letters) {
                all.addAll(digest(List.of(letter)));
            }
            return all;
        }
    }

    private List<Digest> digestNow(List<byte[]> letters) throws IOException {
        Line mine = line;
        return within(patience, () -> {
            mine.out.writeByte(Reader.DIGEST);
            mine.out.writeInt(letters.size());
            for (byte[] letter : letters) {
                Wire.bytes(mine.out, letter);
            }
            mine.out.flush();
            List<Digest> all = new ArrayList<>();
            for (int i = 0; i < letters.size(); i++) {
                all.add(Wire.digest(mine.in));
            }
            return all;
        });
    }

    /**
     * Asked when a letter turns out to be encrypted (true) or only signed (false); may give null. For a signed
     * one nothing private is to come: the process has read a stranger's letter by then. What it gives is
     * overwritten after use.
     */
    private volatile java.util.function.Function<Boolean, de.schliweb.carrier.pgp.Seals> keys = toOpen -> null;

    void setKeys(java.util.function.Function<Boolean, de.schliweb.carrier.pgp.Seals> keys) {
        this.keys = keys;
    }

    /** Whether the letter that is open was opened with the keys; then it is opened with them again if the process was lost. */
    private boolean isOpenedSealed;
    /** Whether that letter was encrypted: only then the private keys went along. */
    private boolean wasLocked;

    /** Null if nothing can be made of it. */
    synchronized Letter open(byte[] raw) throws NoWorker {
        openedRaw = null;
        isOpenedSealed = false;
        Letter letter = openNow(raw);
        // Only a letter that needs them gets the keys into the process that reads it.
        if (letter != null && (letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.NO_KEY
                || letter.seal().proof() == de.schliweb.carrier.core.Envelope.Proof.UNCHECKED)) {
            boolean isLocked = letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.NO_KEY;
            Letter sealed = openSealed(raw, isLocked);
            if (sealed != null) {
                letter = sealed;
                isOpenedSealed = true;
                wasLocked = isLocked;
            }
        }
        openedRaw = letter == null ? null : raw;
        return letter;
    }

    private Letter openSealed(byte[] raw, boolean toOpen) throws NoWorker {
        de.schliweb.carrier.pgp.Seals known = keys.apply(toOpen);
        if (known == null || known.own().isEmpty() && known.others().length == 0) {
            return null;
        }
        List<byte[]> passwords = new ArrayList<>();
        try {
            for (de.schliweb.carrier.pgp.Seals.Own one : known.own()) {
                java.nio.ByteBuffer encoded = java.nio.charset.StandardCharsets.UTF_8.encode(java.nio.CharBuffer.wrap(one.password()));
                passwords.add(java.util.Arrays.copyOf(encoded.array(), encoded.limit())); // the buffer may be longer than what is in it
                java.util.Arrays.fill(encoded.array(), (byte) 0);
            }
            start();
            Line mine = line;
            return within(patience, () -> {
                mine.out.writeByte(Reader.OPEN_SEALED);
                Wire.bytes(mine.out, raw);
                mine.out.writeInt(known.own().size());
                for (int i = 0; i < known.own().size(); i++) {
                    Wire.bytes(mine.out, known.own().get(i).key());
                    Wire.bytes(mine.out, passwords.get(i));
                }
                Wire.bytes(mine.out, known.others());
                mine.out.flush();
                return isYes(mine) ? Wire.letter(mine.in) : null;
            });
        } catch (IOException e) {
            if (e instanceof NoWorker none) {
                throw none;
            }
            return null;
        } finally {
            passwords.forEach(one -> java.util.Arrays.fill(one, (byte) 0));
            for (de.schliweb.carrier.pgp.Seals.Own one : known.own()) {
                java.util.Arrays.fill(one.key(), (byte) 0);
                java.util.Arrays.fill(one.password(), (char) 0);
            }
        }
    }

    private Letter openNow(byte[] raw) throws NoWorker {
        start();
        Line mine = line;
        try {
            return within(patience, () -> {
                mine.out.writeByte(Reader.OPEN);
                Wire.bytes(mine.out, raw);
                mine.out.flush();
                return isYes(mine) ? Wire.letter(mine.in) : null;
            });
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isYes(Line line) throws IOException {
        int answer = line.in.read();
        if (answer != Reader.YES && answer != Reader.NO) {
            throw new IOException("no answer");
        }
        return answer == Reader.YES;
    }

    private boolean isOpenStill() throws NoWorker {
        if (openedRaw == null) {
            return false;
        }
        Line mine = line;
        return mine != null && !mine.isLeft || (isOpenedSealed ? openSealed(openedRaw, wasLocked) : openNow(openedRaw)) != null;
    }

    /** What is attached to the letter opened last; null if it cannot be had. */
    synchronized byte[] content(int number) throws NoWorker {
        if (!isOpenStill()) {
            return null;
        }
        Line mine = line;
        try {
            return within(patience, () -> {
                mine.out.writeByte(Reader.CONTENT);
                mine.out.writeInt(number);
                mine.out.flush();
                return isYes(mine) ? Wire.bytes(mine.in, Reader.MOST_BYTES) : null;
            });
        } catch (IOException e) {
            return null;
        }
    }

    /** The same as a picture; null if it is none. */
    synchronized Picture picture(int number) throws NoWorker {
        if (!isOpenStill()) {
            return null;
        }
        Line mine = line;
        try {
            return within(Math.min(patience, 20_000), () -> {
                mine.out.writeByte(Reader.PICTURE);
                mine.out.writeInt(number);
                mine.out.flush();
                if (!isYes(mine)) {
                    return null;
                }
                int width = mine.in.readInt();
                int height = mine.in.readInt();
                if (width < 1 || width > Reader.WIDEST || height < 1 || height > Reader.HIGHEST) {
                    throw new IOException("bad size");
                }
                int[] pixels = new int[width * height];
                byte[] row = new byte[4 * width];
                for (int y = 0; y < height; y++) {
                    mine.in.readFully(row);
                    ByteBuffer.wrap(row).asIntBuffer().get(pixels, y * width, width);
                }
                return new Picture(width, height, pixels);
            });
        } catch (IOException e) {
            return null;
        }
    }

    /** The process is left at once, also when somebody is waiting for it. */
    @Override
    public void close() {
        isClosed = true;
        Line mine = line;
        if (mine != null) {
            mine.close();
        }
    }
}
