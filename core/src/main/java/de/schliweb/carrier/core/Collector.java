package de.schliweb.carrier.core;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

/**
 * Keeps the {@link Shelf} of an account the same as the server: fetches everything once, the newest first,
 * afterwards only what has changed, and is told by the server when a letter arrives.
 */
public final class Collector implements Closeable {
    /** What it does at the moment. */
    public enum Doing {
        CONNECTING,
        /** {@link State#done} of {@link State#total} letters. */
        FETCHING,
        /** Everything is here, and the server says when something new comes. */
        WAITING,
        /** No connection; tried again by itself. */
        OFFLINE,
        /** Goes on only when somebody helps, see {@link #tryAgain}. */
        LOGIN_REFUSED,
        NO_PASSWORD,
        UNKNOWN_CERTIFICATE,
        /** This computer has no room, for example. */
        FAILED
    }

    public record State(Doing doing, String folder, int done, int total, Exception reason) {
        static State of(Doing doing, Exception reason) {
            return new State(doing, "", 0, 0, reason);
        }
    }

    /** How the letter list or the state has changed is up to the listener to look at. Called from any thread. */
    public interface Listener {
        void state(State state);

        void changed();

        /** New ones in the inbox, not those that are fetched for the first time. */
        default void arrived(List<Entry> fresh) {}
    }

    /** Larger letters are not fetched whole. */
    public static final int LARGEST = 64 << 20;

    /** The first piece of every letter; what is written stands before what is attached. */
    private static final int PIECE = 256 << 10;

    private static final int BATCH_BYTES = 4 << 20;
    private static final int BATCH_LETTERS = 100;
    private static final long CACHE = 300L << 20;

    /** Servers may hang up after 30 minutes, and routers forget a silent connection much sooner. */
    private static final long IDLE = 9 * 60_000;
    private static final long EVERYTHING = 10 * 60_000;
    private static final long WITHOUT_IDLE = 60_000;
    private static final long NEW = 24 * 3600_000L;

    private volatile Account account;
    private final Digest.Maker maker;
    private final Listener listener;
    private final Shelf shelf;
    private final Cache cache;
    private final ExecutorService storing = Executors.newSingleThreadExecutor(run -> {
        Thread thread = new Thread(run, "store letters");
        thread.setDaemon(true);
        return thread;
    });
    private final Thread thread = new Thread(this::run, "collect letters");

    private volatile char[] password;
    private volatile boolean isClosed;
    private volatile Imap line;
    private volatile State state = State.of(Doing.CONNECTING, null);
    private boolean isWanted;

    /** A line of its own for letters being opened, so that nobody waits for the fetching. */
    private final ReentrantLock readingLock = new ReentrantLock();
    private Imap reading;
    private int readingFolder = -1;
    private long readingUsed;

    /** And one for what is changed there, so that a large letter being fetched does not hold it up. */
    private final ReentrantLock changingLock = new ReentrantLock();
    private Imap changing;
    private long changingUsed;

    /** @param password null if there is none yet */
    public Collector(Account account, String password, Path directory, byte[] key, Digest.Maker maker,
            Listener listener) throws IOException {
        this.account = account;
        this.password = password == null ? null : password.toCharArray();
        this.maker = maker;
        this.listener = listener;
        shelf = Shelf.open(directory, key);
        cache = new Cache(directory.resolve("opened"), key, CACHE);
        thread.setDaemon(true);
    }

    public void start() {
        thread.start();
    }

    public Shelf shelf() {
        return shelf;
    }

    public Account account() {
        return account;
    }

    /** How letters are sent from now on; the fetching goes on as it is. */
    public void setSender(Account.Sender sender) {
        account = account.withSender(sender);
    }

    public State state() {
        return state;
    }

    /** Whether one gets in with this; fails with what is in the way. */
    public static void check(Account account, String password) throws IOException {
        try (Imap imap = new Imap(account.host(), account.port(), account.pin(), account.user(), password)) {
            imap.list();
        }
    }

    public static boolean isLoginRefused(Exception e) {
        return e instanceof Imap.LoginRefused;
    }

    /** Looks for new letters now. */
    public void refresh() {
        synchronized (this) {
            isWanted = true;
            notifyAll();
        }
        Imap now = line;
        if (now != null) {
            now.wake();
        }
    }

    /** After {@link Doing#LOGIN_REFUSED} or {@link Doing#NO_PASSWORD}. */
    public void tryAgain(String other) {
        password = other.toCharArray();
        refresh();
    }

    // ---- The thread

    private void run() {
        long pause = 5_000;
        while (!isClosed) {
            try {
                if (password == null) {
                    tell(State.of(Doing.NO_PASSWORD, null));
                    pause(Long.MAX_VALUE);
                    continue;
                }
                tell(State.of(Doing.CONNECTING, null));
                try (Imap imap = connect()) {
                    line = imap;
                    pause = 5_000;
                    collect(imap);
                } finally {
                    line = null;
                }
            } catch (InterruptedException e) {
                return;
            } catch (Imap.LoginRefused e) {
                // Not again by itself: some servers lock whoever comes with a wrong password too often.
                stop(Doing.LOGIN_REFUSED, e);
            } catch (Tls.Unknown e) {
                stop(Doing.UNKNOWN_CERTIFICATE, e);
            } catch (LocalFailure e) {
                stop(Doing.FAILED, e.reason);
            } catch (IOException | RuntimeException e) {
                if (!isClosed) {
                    tell(State.of(Doing.OFFLINE, e));
                    try {
                        pause(pause);
                    } catch (InterruptedException x) {
                        return;
                    }
                    pause = Math.min(pause * 2, 5 * 60_000);
                }
            }
        }
    }

    private void stop(Doing why, Exception reason) {
        tell(State.of(why, reason));
        try {
            pause(Long.MAX_VALUE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Until that time is over, or somebody wants something. */
    private synchronized void pause(long time) throws InterruptedException {
        long end = time == Long.MAX_VALUE ? time : System.currentTimeMillis() + time;
        while (!isWanted && !isClosed) {
            long left = end == Long.MAX_VALUE ? 60_000 : end - System.currentTimeMillis();
            if (left <= 0) {
                return;
            }
            wait(left);
        }
        isWanted = false;
        if (isClosed) {
            throw new InterruptedException();
        }
    }

    private void tell(State now) {
        state = now;
        if (!isClosed) {
            listener.state(now);
        }
    }

    private Imap connect() throws IOException {
        return new Imap(account.host(), account.port(), account.pin(), account.user(), new String(password));
    }

    private static final class LocalFailure extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Exception reason;

        LocalFailure(Exception reason) {
            super(reason);
            this.reason = reason;
        }
    }

    /** What goes wrong on this computer is not to be taken for a lost connection. */
    private interface Local<T> {
        T get() throws IOException;
    }

    private static <T> T here(Local<T> what) {
        try {
            return what.get();
        } catch (IOException e) {
            throw new LocalFailure(e);
        }
    }

    private interface LocalStep {
        void run() throws IOException;
    }

    private static void doHere(LocalStep what) {
        here(() -> {
            what.run();
            return null;
        });
    }

    private void collect(Imap imap) throws IOException, InterruptedException {
        long lastTime = 0;
        while (!isClosed) {
            long now = System.currentTimeMillis();
            boolean isEverything = now - lastTime >= EVERYTHING || takeWanted();
            if (isEverything) {
                setFolders(imap.list());
                lastTime = now;
            }
            Shelf.Folder inbox = null;
            for (Shelf.Folder folder : order(shelf.folders())) {
                boolean isInbox = folder.role().equals("inbox");
                inbox = isInbox ? folder : inbox;
                if (isEverything || isInbox) {
                    collect(imap, folder);
                }
            }
            doHere(shelf::sync);
            closeReading(2 * 60_000);
            if (inbox == null) {
                tell(State.of(Doing.WAITING, null));
                pause(EVERYTHING);
                lastTime = 0;
                continue;
            }
            if (isEverything) { // the last one opened is another
                collect(imap, shelf.folder(inbox.number()));
            }
            tell(State.of(Doing.WAITING, null));
            if (imap.can("IDLE")) {
                boolean isNews = false;
                while (!isNews && !isClosed && !isWanted() && System.currentTimeMillis() - lastTime < EVERYTHING) {
                    isNews = imap.idle(IDLE);
                    closeReading(2 * 60_000);
                }
            } else {
                pauseShortly();
            }
        }
    }

    private synchronized boolean isWanted() {
        return isWanted;
    }

    private synchronized boolean takeWanted() {
        boolean was = isWanted;
        isWanted = false;
        return was;
    }

    private synchronized void pauseShortly() throws InterruptedException {
        if (!isWanted && !isClosed) {
            wait(WITHOUT_IDLE);
        }
    }

    // ---- Folders

    private void setFolders(List<Imap.Listed> listed) {
        List<Shelf.Folder> folders = new ArrayList<>();
        for (Imap.Listed one : listed) {
            Set<String> marks = one.marks();
            // \All shows every letter of the other folders once more.
            if (marks.contains("\\noselect") || marks.contains("\\nonexistent") || marks.contains("\\all")) {
                continue;
            }
            String shown = Imap.shown(one.name());
            boolean isInbox = one.name().equalsIgnoreCase("INBOX");
            String role = isInbox ? "inbox" : "";
            for (String kind : List.of("sent", "drafts", "archive", "junk", "trash")) {
                role = marks.contains("\\" + kind) ? kind : role;
            }
            if (!one.delimiter().isEmpty() && !one.delimiter().equals("NIL")) {
                shown = shown.replace(one.delimiter(), " / ");
            }
            folders.add(new Shelf.Folder(0, one.name(), shown, role, 0, 0));
        }
        guessRoles(folders);
        doHere(() -> shelf.setFolders(folders));
        listener.changed();
    }

    private static final Map<String, List<String>> USUAL_NAMES = Map.of(
            "sent", List.of("sent", "sent items", "sent messages", "sent mail", "gesendet", "gesendete objekte", "gesendete elemente"),
            "drafts", List.of("drafts", "entwürfe"),
            "trash", List.of("trash", "deleted items", "deleted messages", "papierkorb", "gelöschte objekte", "gelöschte elemente"),
            "junk", List.of("junk", "spam", "junk-e-mail"),
            "archive", List.of("archive", "archiv"));

    /** Not every server says what a folder is for; then its name does, if it is at the top or in the inbox. */
    private static void guessRoles(List<Shelf.Folder> folders) {
        USUAL_NAMES.forEach((role, names) -> {
            if (folders.stream().anyMatch(folder -> folder.role().equals(role))) {
                return;
            }
            for (String name : names) {
                for (int i = 0; i < folders.size(); i++) {
                    Shelf.Folder one = folders.get(i);
                    if (one.role().isEmpty() && one.shown().toLowerCase(Locale.ROOT).replaceFirst("^inbox / ", "").equals(name)) {
                        folders.set(i, new Shelf.Folder(0, one.name(), one.shown(), role, 0, 0));
                        return;
                    }
                }
            }
        });
    }

    private static final List<String> ORDER = List.of("inbox", "drafts", "sent", "", "archive", "junk", "trash");

    /** As they are shown, and fetched for the first time. */
    public static List<Shelf.Folder> order(List<Shelf.Folder> folders) {
        List<Shelf.Folder> all = new ArrayList<>(folders);
        all.sort(Comparator.comparingInt((Shelf.Folder f) -> ORDER.indexOf(f.role()))
                .thenComparing(f -> f.shown().toLowerCase(Locale.ROOT)));
        return all;
    }

    private record Seen(long uid, int flags, int size, long arrived) {}

    private void collect(Imap imap, Shelf.Folder folder) throws IOException, InterruptedException {
        int number = folder.number();
        Map<Long, Integer> flags = new HashMap<>();
        List<long[]> gone = new ArrayList<>();
        Imap.Opened opened;
        try {
            opened = imap.examine(folder.name(), folder, new Imap.Heard() {
                @Override
                public void letter(long uid, int its, int size, long arrived, byte[] body) {
                    if (its >= 0) {
                        flags.put(uid, its);
                    }
                }

                @Override
                public void gone(List<long[]> uids) {
                    gone.addAll(uids);
                }
            });
        } catch (Imap.Refused e) {
            return; // one that may not be opened; the others may
        }
        boolean isSame = opened.uidValidity() == folder.uidValidity();
        if (!isSame) {
            doHere(() -> shelf.setState(number, opened.uidValidity(), 0));
        }
        Map<Long, Integer> known = shelf.flags(number);
        List<Seen> missing = new ArrayList<>();
        boolean isWhole = false;
        if (isSame && folder.modSeq() > 0 && imap.tellsChanges()) {
            List<Long> taken = known.keySet().stream()
                    .filter(uid -> gone.stream().anyMatch(range -> uid >= range[0] && uid <= range[1])).toList();
            doHere(() -> shelf.remove(number, taken));
            doHere(() -> shelf.setFlags(number, flags));
            taken.forEach(known::remove);
            long last = known.keySet().stream().mapToLong(uid -> uid).max().orElse(0);
            if (opened.exists() > known.size()) {
                missing.addAll(seen(imap, last + 1 + ":*").stream().filter(one -> one.uid() > last).toList());
            }
            // If the count is wrong something was missed: then everything is compared.
            isWhole = known.size() + missing.size() == opened.exists();
        } else if (isSame && folder.modSeq() > 0 && folder.modSeq() == opened.modSeq()) {
            isWhole = known.size() == opened.exists();
        }
        if (!isWhole) {
            missing.clear();
            List<Seen> all = opened.exists() == 0 ? List.of() : seen(imap, "1:*");
            Map<Long, Integer> now = all.stream().collect(Collectors.toMap(Seen::uid, Seen::flags, (a, b) -> b));
            doHere(() -> shelf.remove(number, known.keySet().stream().filter(uid -> !now.containsKey(uid)).toList()));
            doHere(() -> shelf.setFlags(number, now));
            all.stream().filter(one -> !known.containsKey(one.uid())).forEach(missing::add);
        }
        listener.changed();
        fetch(imap, folder, missing, isSame && !known.isEmpty() && folder.role().equals("inbox"));
        // Only now, so that a fetching cut short is gone on with next time.
        doHere(() -> shelf.setState(number, opened.uidValidity(), opened.modSeq()));
    }

    private static List<Seen> seen(Imap imap, String uids) throws IOException {
        List<Seen> all = new ArrayList<>();
        imap.fetch(uids, "(UID FLAGS RFC822.SIZE INTERNALDATE)", new Imap.Heard() {
            @Override
            public void letter(long uid, int flags, int size, long arrived, byte[] body) {
                if (size >= 0 && flags >= 0) {
                    all.add(new Seen(uid, flags, size, Math.max(0, arrived)));
                }
            }
        });
        return all;
    }

    private void fetch(Imap imap, Shelf.Folder folder, List<Seen> missing, boolean isNews)
            throws IOException, InterruptedException {
        missing.sort(Comparator.comparingLong(Seen::arrived).thenComparingLong(Seen::uid).reversed());
        Future<?> before = null;
        int at = 0;
        try {
            while (at < missing.size()) {
                if (isClosed) {
                    throw new InterruptedException();
                }
                tell(new State(Doing.FETCHING, folder.shown(), at, missing.size(), null));
                Map<Long, Seen> batch = new HashMap<>();
                long bytes = 0;
                for (; at < missing.size() && batch.size() < BATCH_LETTERS && bytes < BATCH_BYTES; at++) {
                    batch.put(missing.get(at).uid(), missing.get(at));
                    bytes += Math.min(missing.get(at).size(), PIECE);
                }
                List<Seen> letters = new ArrayList<>();
                List<byte[]> bodies = new ArrayList<>();
                Imap.Heard heard = new Imap.Heard() {
                    @Override
                    public void letter(long uid, int flags, int size, long arrived, byte[] body) {
                        Seen seen = body == null ? null : batch.remove(uid);
                        if (seen != null) {
                            letters.add(seen);
                            bodies.add(body);
                        }
                    }
                };
                String what = "(UID BODY.PEEK[]<0." + PIECE + ">)";
                try {
                    imap.fetch(batch.keySet().stream().sorted().map(String::valueOf).collect(Collectors.joining(",")),
                            what, heard);
                } catch (Imap.Refused e) {
                    // One the server cannot read itself must not keep all others away.
                    for (Seen seen : List.copyOf(batch.values())) {
                        try {
                            imap.fetch(String.valueOf(seen.uid()), what, heard);
                        } catch (Imap.Refused x) {
                            letters.add(seen);
                            bodies.add(new byte[0]);
                        }
                    }
                }
                finish(before); // one batch is read while the next one comes, not more
                before = storing.submit(() -> {
                    store(folder.number(), letters, bodies, isNews);
                    return null;
                });
            }
        } finally {
            finish(before);
        }
    }

    private static void finish(Future<?> storing) throws IOException, InterruptedException {
        if (storing == null) {
            return;
        }
        try {
            storing.get();
        } catch (ExecutionException e) {
            throw new LocalFailure(e.getCause() instanceof Exception cause ? cause : e);
        }
    }

    private void store(int folder, List<Seen> letters, List<byte[]> bodies, boolean isNews) throws IOException {
        List<Digest> digests = maker.digest(bodies);
        List<Shelf.Fresh> fresh = new ArrayList<>();
        for (int i = 0; i < letters.size(); i++) {
            Seen seen = letters.get(i);
            Digest digest = bodies.get(i).length == 0 && seen.size() > 0 ? Digest.NONE : digests.get(i);
            int flags = seen.flags() | (digest.hasAttachments() ? Entry.HAS_ATTACHMENTS : 0)
                    | (digest.isReadable() ? 0 : Entry.UNREADABLE);
            fresh.add(new Shelf.Fresh(new Entry(folder, seen.uid(), seen.arrived(), seen.size(), flags, digest.from(),
                    digest.to(), digest.subject(), digest.preview(), null), digest.text()));
        }
        shelf.add(fresh);
        listener.changed();
        // One moved back into the inbox is not new.
        List<Entry> news = fresh.stream().map(Shelf.Fresh::entry).filter(one -> !one.is(Entry.SEEN)
                && one.arrived() > System.currentTimeMillis() - NEW).toList();
        if (isNews && !news.isEmpty() && !isClosed) {
            listener.arrived(news);
        }
    }

    // ---- Whole letters

    /** The letter is too large, or no longer on the server. */
    public static final class NotToBeHad extends IOException {
        private static final long serialVersionUID = 1L;
        private final boolean isTooLarge;

        NotToBeHad(boolean isTooLarge) {
            super(isTooLarge ? "too large" : "gone");
            this.isTooLarge = isTooLarge;
        }

        public boolean isTooLarge() {
            return isTooLarge;
        }
    }

    private static String cached(Shelf.Folder folder, long uid) {
        return folder.name() + "\0" + folder.uidValidity() + "\0" + uid;
    }

    /** The whole letter: from this computer if it was opened before, else from the server. */
    public byte[] letter(Entry entry) throws IOException {
        Shelf.Folder folder = shelf.folder(entry.folder());
        if (folder == null) {
            throw new NotToBeHad(false);
        }
        String name = cached(folder, entry.uid());
        byte[] kept = cache.get(name);
        if (kept != null) {
            return kept;
        }
        if (entry.size() > LARGEST) {
            throw new NotToBeHad(true);
        }
        byte[] letter = fetch(folder, entry.uid());
        if (letter == null) {
            throw new NotToBeHad(false);
        }
        try {
            cache.put(name, letter);
        } catch (IOException e) {
            // no room: it can be read all the same
        }
        return letter;
    }

    private byte[] fetch(Shelf.Folder folder, long uid) throws IOException {
        if (password == null) {
            throw new IOException("no password");
        }
        readingLock.lock();
        try {
            boolean isOld = reading != null;
            try {
                return fetchNow(folder, uid);
            } catch (NotToBeHad e) {
                throw e;
            } catch (IOException e) {
                if (!isOld) {
                    throw e;
                }
                // The line had been silent for a while and was dead: once more with a new one.
                return fetchNow(folder, uid);
            }
        } finally {
            readingLock.unlock();
        }
    }

    private byte[] fetchNow(Shelf.Folder folder, long uid) throws IOException {
        try {
            if (reading == null) {
                reading = connect();
                readingFolder = -1;
            }
            boolean isFresh = readingFolder != folder.number();
            if (isFresh) {
                openForReading(folder);
            }
            byte[] letter = reading.letter(uid, LARGEST + (1 << 20));
            if (letter == null && !isFresh) {
                // A line sees a folder as it was after its last command: this letter may be newer.
                openForReading(folder);
                letter = reading.letter(uid, LARGEST + (1 << 20));
            }
            readingUsed = System.currentTimeMillis();
            return letter;
        } catch (IOException e) {
            if (reading != null) {
                reading.close();
                reading = null;
            }
            throw e;
        }
    }

    private void openForReading(Shelf.Folder folder) throws IOException {
        readingFolder = -1;
        Imap.Opened opened = reading.examine(folder.name(), null, new Imap.Heard() {});
        if (opened.uidValidity() != folder.uidValidity()) {
            throw new NotToBeHad(false);
        }
        readingFolder = folder.number();
    }

    private void closeReading(long unused) {
        if (changingLock.tryLock()) {
            try {
                if (changing != null && System.currentTimeMillis() - changingUsed > unused) {
                    dropChanging();
                }
            } finally {
                changingLock.unlock();
            }
        }
        if (!readingLock.tryLock()) {
            return; // in use
        }
        try {
            if (reading != null && System.currentTimeMillis() - readingUsed > unused) {
                reading.close();
                reading = null;
            }
        } finally {
            readingLock.unlock();
        }
    }

    /** Does not wait for the server. */
    @Override
    public void close() throws IOException {
        isClosed = true;
        Imap now = line;
        if (now != null) {
            now.close();
        }
        synchronized (this) {
            notifyAll();
        }
        try {
            thread.join(3_000);
            storing.shutdown();
            storing.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        closeReading(-1);
        shelf.close();
    }

    // ---- Changing: only here, and only what somebody has asked for

    /** The server lacks what is needed to do this without harm to other letters. */
    public static final class CannotDo extends IOException {
        private static final long serialVersionUID = 1L;

        CannotDo() {
            super("the server cannot do that");
        }
    }

    /**
     * Letters that are in another folder now.
     *
     * @param uids their numbers there; empty if the server did not tell them
     * @param problem why not all of them are there, or null
     */
    public record Moved(int from, int to, List<Long> uids, IOException problem) {}

    private static final int MOST_AT_ONCE = 500;

    private interface Change {
        void on(Imap imap, List<Long> uids) throws IOException;
    }

    /**
     * In steps, since a line has to end somewhere. Only opening the folder is tried twice, never the change
     * itself: if the line breaks in the middle, fetching everything anew shows what has become of it.
     */
    private void change(Shelf.Folder folder, java.util.Collection<Long> uids, Change what) throws IOException {
        if (password == null) {
            throw new IOException("no password");
        }
        List<Long> all = uids.stream().distinct().sorted().toList();
        changingLock.lock();
        boolean isGood = false;
        try {
            if (changing != null && System.currentTimeMillis() - changingUsed > 60_000) {
                dropChanging(); // it may be dead, and nobody would notice for long
            }
            try {
                openForChanging(folder);
            } catch (Imap.Refused | NotToBeHad e) {
                throw e;
            } catch (IOException e) {
                if (changing == null) {
                    throw e;
                }
                dropChanging();
                openForChanging(folder);
            }
            for (int at = 0; at < all.size(); at += MOST_AT_ONCE) {
                what.on(changing, all.subList(at, Math.min(all.size(), at + MOST_AT_ONCE)));
            }
            changingUsed = System.currentTimeMillis();
            isGood = true;
        } finally {
            if (!isGood) {
                dropChanging();
            }
            changingLock.unlock();
            if (!isGood) {
                refresh();
            }
        }
    }

    private void openForChanging(Shelf.Folder folder) throws IOException {
        if (changing == null) {
            Imap fresh = connect();
            changing = fresh;
        }
        if (changing.select(folder.name()) != folder.uidValidity()) {
            throw new NotToBeHad(false); // the numbers mean other letters now
        }
    }

    private void dropChanging() {
        if (changing != null) {
            changing.close();
            changing = null;
        }
    }

    private Shelf.Folder known(int number) throws NotToBeHad {
        Shelf.Folder folder = shelf.folder(number);
        if (folder == null) {
            throw new NotToBeHad(false);
        }
        return folder;
    }

    /** It is done there; if it cannot be noted here, it will be with the next look at the server. */
    private void note(LocalStep step) {
        try {
            step.run();
            listener.changed();
        } catch (IOException e) {
            refresh();
        }
    }

    /** @param flag {@link Entry#SEEN}, {@link Entry#ANSWERED} or {@link Entry#FLAGGED} */
    public void flag(int folder, java.util.Collection<Long> uids, int flag, boolean isSet) throws IOException {
        String name = switch (flag) {
            case Entry.SEEN -> "\\Seen";
            case Entry.ANSWERED -> "\\Answered";
            case Entry.FLAGGED -> "\\Flagged";
            default -> throw new IllegalArgumentException();
        };
        change(known(folder), uids, (imap, some) -> {
            imap.store(some, name, isSet);
            note(() -> {
                Map<Long, Integer> flags = new HashMap<>();
                for (long uid : some) {
                    Entry entry = shelf.entry(folder, uid);
                    if (entry != null) {
                        int now = entry.flags() & Entry.OF_SERVER;
                        flags.put(uid, isSet ? now | flag : now & ~flag);
                    }
                }
                shelf.setFlags(folder, flags);
            });
        });
    }

    /** Fails if nothing was moved for sure; else see {@link Moved#problem}. */
    public Moved move(int from, java.util.Collection<Long> uids, int to) throws IOException {
        Shelf.Folder target = known(to);
        if (from == to) {
            throw new IllegalArgumentException();
        }
        List<Long> there = new ArrayList<>();
        try {
            change(known(from), uids, (imap, some) -> {
                if (!imap.canMove()) {
                    throw new CannotDo();
                }
                List<Entry> before = some.stream().map(uid -> shelf.entry(from, uid)).filter(java.util.Objects::nonNull).toList();
                Imap.Moved moved = imap.move(some, target.name());
                there.addAll(moved.uids().values());
                if (moved.uidValidity() == target.uidValidity()) {
                    note(() -> shelf.move(before, moved.uids(), to));
                }
                if (moved.uidValidity() != target.uidValidity() || moved.uids().size() < some.size()) {
                    refresh(); // some were gone already, or the server does not say
                }
            });
        } catch (IOException e) {
            if (there.isEmpty()) {
                throw e;
            }
            return new Moved(from, to, there, e);
        }
        return new Moved(from, to, there, null);
    }

    /** For good, and therefore only from the trash. */
    public void delete(int folder, java.util.Collection<Long> uids) throws IOException {
        Shelf.Folder trash = known(folder);
        if (!trash.role().equals("trash")) {
            throw new IllegalArgumentException("not the trash");
        }
        change(trash, uids, (imap, some) -> {
            if (!imap.can("UIDPLUS")) {
                throw new CannotDo();
            }
            imap.delete(some);
            some.forEach(uid -> cache.remove(cached(trash, uid)));
            note(() -> shelf.remove(folder, some));
        });
    }

    /** The folder for that ("trash" or "sent" for example), or null. */
    public Shelf.Folder folder(String role) {
        return shelf.folders().stream().filter(folder -> folder.role().equals(role)).findFirst().orElse(null);
    }

    /** That name cannot be had: it is empty, or has a sign in it that means something to the server. */
    public static final class BadName extends IOException {
        private static final long serialVersionUID = 1L;

        BadName() {
            super("not a name for a folder");
        }
    }

    /** The folder for "trash" or "drafts"; makes one if there is none. */
    public Shelf.Folder make(String role) throws IOException {
        Shelf.Folder there = folder(role);
        return there != null ? there : makeFolder(switch (role) {
            case "trash" -> "Trash";
            case "drafts" -> "Drafts";
            default -> throw new IllegalArgumentException();
        });
    }

    public Shelf.Folder makeFolder(String wanted) throws IOException {
        String plain = wanted.strip();
        if (plain.isEmpty() || plain.length() > 100 || !plain.equals(Clean.line(plain)) || plain.matches(".*[%*\\\\\"].*")) {
            throw new BadName();
        }
        if (password == null) {
            throw new IOException("no password");
        }
        try (Imap imap = connect()) {
            List<Imap.Listed> before = imap.list();
            String delimiter = before.stream().map(Imap.Listed::delimiter).filter(one -> one.length() == 1).findFirst().orElse("");
            if (!delimiter.isEmpty() && plain.contains(delimiter)) {
                throw new BadName();
            }
            // Some servers have all folders within the inbox: "INBOX.Sent".
            String inside = "INBOX" + delimiter;
            boolean isInside = !delimiter.isEmpty() && before.size() > 1 && before.stream()
                    .allMatch(one -> one.name().equalsIgnoreCase("INBOX") || one.name().regionMatches(true, 0, inside, 0, 6));
            String name = (isInside ? inside : "") + Imap.coded(plain);
            try {
                imap.create(name);
            } catch (Imap.Refused e) {
                if (isInside || delimiter.isEmpty() || before.size() > 1) {
                    throw e;
                }
                name = inside + Imap.coded(plain);
                imap.create(name);
            }
            try {
                imap.subscribe(name);
            } catch (Imap.Refused e) {
                // it is there all the same
            }
            setFolders(imap.list());
            String its = name;
            Shelf.Folder made = shelf.folders().stream().filter(one -> one.name().equals(its)).findFirst().orElseThrow(CannotDo::new);
            // Its letters can be named only once its uidValidity is known.
            shelf.setState(made.number(), imap.examine(name, null, new Imap.Heard() {}).uidValidity(), 0);
            return shelf.folder(made.number());
        }
    }

    // ---- Drafts

    public Drafts.Spot spot(Entry entry) {
        Shelf.Folder folder = shelf.folder(entry.folder());
        return folder == null ? Drafts.Spot.NONE : new Drafts.Spot(folder.name(), folder.uidValidity(), entry.uid());
    }

    private Shelf.Folder folder(Drafts.Spot spot) {
        return shelf.folders().stream().filter(one -> one.name().equals(spot.folder()) && one.uidValidity() == spot.uidValidity()
                && spot.uid() > 0).findFirst().orElse(null);
    }

    /** If it is still there. */
    public void markAnswered(Drafts.Spot spot) throws IOException {
        Shelf.Folder folder = folder(spot);
        if (folder != null) {
            flag(folder.number(), List.of(spot.uid()), Entry.ANSWERED, true);
        }
    }

    /** Puts it into the folder for drafts. The one before goes to the trash, and only once the new one is there. */
    public void saveDraft(Draft draft, String id, Drafts.Spot replaced) throws IOException {
        if (password == null) {
            throw new IOException("no password");
        }
        Shelf.Folder drafts = make("drafts");
        try (Imap imap = connect()) {
            imap.append(drafts.name(), draft.message(id, java.time.Instant.now(), true), true);
        }
        dropDraft(replaced);
        refresh();
    }

    /** One that is done with. If that does not work it is still there, which harms nobody. */
    public void dropDraft(Drafts.Spot spot) {
        Shelf.Folder folder = folder(spot);
        if (folder == null || !folder.role().equals("drafts")) {
            return;
        }
        try {
            move(folder.number(), List.of(spot.uid()), make("trash").number());
        } catch (IOException e) {
            refresh();
        }
    }

    // ---- Sending

    /** The letter was sent, but there is no copy of it in the folder for sent ones. */
    public static final class NoCopy extends IOException {
        private static final long serialVersionUID = 1L;

        NoCopy(IOException cause) {
            super("sent, but not kept", cause);
        }

        /** The server has no folder for sent letters, as far as can be seen. */
        public boolean hasNoFolder() {
            return getCause() == null;
        }
    }

    /**
     * Sends a letter and puts a copy into the folder for sent ones. Fails with {@link NoCopy} if only the latter
     * did not work, with {@link Smtp.Unsure} if nobody knows, and with anything else if it was not sent.
     *
     * @param id see {@link Draft#newId}; the same if the same letter is sent again
     */
    public void send(Draft draft, String id) throws IOException {
        char[] secret = password;
        if (secret == null || account.sender() == null) {
            throw new IOException("no password");
        }
        java.time.Instant now = java.time.Instant.now();
        Smtp.send(account, new String(secret), draft.recipients(), draft.message(id, now, false));
        Shelf.Folder sent = folder("sent");
        if (sent == null) {
            throw new NoCopy(null);
        }
        try (Imap imap = connect()) {
            imap.append(sent.name(), draft.message(id, now, true), false);
        } catch (IOException e) {
            throw new NoCopy(e);
        }
        refresh();
    }

    /** See {@link Sealed#warmUp}. */
    public static void warmUp() {
        Sealed.warmUp();
    }
}
