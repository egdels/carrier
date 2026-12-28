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
        /** All are here; those of an older version are read once more, {@link State#done} of {@link State#total}. */
        READING_ANEW,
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

    /**
     * Servers may hang up after 30 minutes, and routers forget a silent connection much sooner.
     *
     * <p>How long the server is waited for before it is asked whether it is still there. A line that a router has
     * forgotten says nothing, and no new letter either: it is noticed when the question gets no answer.
     * Shorter for tests.
     */
    static volatile long idle = 2 * 60_000;
    private static final long EVERYTHING = 10 * 60_000;
    private static final long WITHOUT_IDLE = 60_000;
    private static final long NEW = 24 * 3600_000L;
    /** So long until a letter that was not handed out is asked for again. The tests have less patience. */
    static volatile long again = 9 * 60_000;
    /** While another folder is fetched the inbox is looked at this often; shorter for tests. */
    static volatile long inboxEvery = 60_000;
    /**
     * Set while collectors are made for a short look, as the one Android allows now and then while the app is
     * not open: they begin with the inbox alone instead of the list of folders and every one of them.
     */
    public static volatile boolean brief;
    private final boolean isBrief = brief;
    /**
     * How long the line for opening letters is kept after its last use: a new one costs some nine questions and
     * answers before the letter comes.
     */
    private static final long READING_KEPT = 10 * 60_000;
    /** A line that was silent longer than this may have died without a word. */
    static volatile long readingQuiet = 30_000;
    /** How long such a line is waited for, before a new one is taken. */
    static volatile int readingPatience = 8_000;
    /** When the inbox was last looked at; only the collecting thread asks. */
    private long inboxAt;
    /** So many are read once more before it is looked for new ones. */
    private static final int ANEW = 300;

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
    private boolean isGlanced;
    private volatile String mark;
    private int anewDone;

    /** A line of its own for letters being opened, so that nobody waits for the fetching. */
    private final ReentrantLock readingLock = new ReentrantLock();
    private Imap reading;
    private int readingFolder = -1;
    private long readingUsed;

    /** And one for what is changed there, so that a large letter being fetched does not hold it up. */
    private final ReentrantLock changingLock = new ReentrantLock();
    private Imap changing;
    private long changingUsed;

    /** For what the server says about its folders until it is noted here: otherwise an old answer undoes a change. */
    private final ReentrantLock foldersLock = new ReentrantLock();

    // Of the collecting thread only: letters at which the server hangs up.
    private int most = BATCH_LETTERS;
    private String doubtful = "";
    /**
     * Letters at which the line broke twice, and until when they are left alone. Not for good: it may have
     * been the net both times, and then the letter is a healthy one.
     */
    private final Map<String, Long> hopeless = new HashMap<>();
    static volatile long hopelessFor = 60 * 60_000;

    private boolean isHopeless(String name) {
        Long until = hopeless.get(name);
        if (until != null && System.currentTimeMillis() >= until) {
            hopeless.remove(name);
            return false;
        }
        return until != null;
    }
    private boolean isNarrowed;
    private volatile long againAt;

    /** @param password null if there is none yet */
    public Collector(Account account, String password, Path directory, byte[] key, Digest.Maker maker,
            Listener listener) throws IOException {
        this(account, password, directory, key, null, maker, listener);
    }

    /** @param mark see {@link #mark}, from the last time, or null */
    public Collector(Account account, String password, Path directory, byte[] key, String mark, Digest.Maker maker,
            Listener listener) throws IOException {
        this.account = account;
        this.password = password == null ? null : password.toCharArray();
        this.maker = maker;
        this.listener = listener;
        shelf = Shelf.open(directory, key, mark);
        this.mark = shelf.mark();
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

    /** The password for sending where that server has a login of its own, see {@link Account.Sender#user}; null if there is none. */
    public void setSendPassword(String other) {
        sendPassword = other == null ? null : other.toCharArray();
    }

    private volatile char[] sendPassword;

    /**
     * How far the files here have come, when they were opened or closed last. To be kept where nobody can put back an
     * older one: files from before that are not taken for good then.
     */
    public String mark() {
        return mark;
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

    /** Looks at the inbox now, without going through the other folders as {@link #refresh} does. */
    public void glance() {
        synchronized (this) {
            isGlanced = true;
            notifyAll();
        }
        Imap now = line;
        if (now != null) {
            now.wake();
        }
    }

    private synchronized boolean takeGlanced() {
        boolean was = isGlanced;
        isGlanced = false;
        return was;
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
                    long start = System.currentTimeMillis();
                    try {
                        collect(imap);
                    } finally {
                        if (System.currentTimeMillis() - start > 60_000) {
                            pause = 5_000; // it was good for a while
                        }
                    }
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
                        pause(isNarrowed ? 500 : pause);
                    } catch (InterruptedException x) {
                        return;
                    }
                    pause = isNarrowed ? pause : Math.min(pause * 2, 5 * 60_000);
                    isNarrowed = false;
                }
            } catch (Error e) { // out of memory, for example: nobody else would notice that this ends
                stop(Doing.FAILED, new IOException(e));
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
        // A short look goes to the inbox alone, if the folders are known from before: the others wait for a
        // round that somebody asks for, or for the time they are due anyway.
        long lastTime = isBrief && folder("inbox") != null ? System.currentTimeMillis() : 0;
        while (!isClosed) {
            long now = System.currentTimeMillis();
            boolean isEverything = now - lastTime >= EVERYTHING || takeWanted();
            if (isEverything) {
                setFolders(imap);
                lastTime = now;
            }
            Shelf.Folder inbox = null;
            for (Shelf.Folder one : order(shelf.folders())) {
                Shelf.Folder folder = shelf.folder(one.number()); // it may have another name by now, or be gone
                if (folder == null) {
                    continue;
                }
                boolean isInbox = folder.role().equals("inbox");
                inbox = isInbox ? folder : inbox;
                if (isInbox || isEverything && !isUnchanged(folder)) {
                    collect(imap, folder);
                }
            }
            doHere(shelf::sync);
            closeReading(READING_KEPT);
            if (inbox == null) {
                tell(State.of(Doing.WAITING, null));
                pause(EVERYTHING);
                lastTime = 0;
                continue;
            }
            if (isEverything) { // the last one opened is another
                fetchAgain(imap);
                Shelf.Folder current = folder("inbox");
                if (current != null) {
                    collect(imap, current);
                }
            }
            if (readAnew(imap)) {
                continue; // a piece only: new letters are not to wait for it
            }
            tell(State.of(Doing.WAITING, null));
            if (imap.can("IDLE")) {
                boolean isNews = false;
                while (!isNews && !isClosed && !isWanted() && !takeGlanced() && System.currentTimeMillis() - lastTime < EVERYTHING) {
                    isNews = imap.idle(idle);
                    closeReading(READING_KEPT);
                }
            } else {
                pauseShortly();
            }
        }
    }

    /** Sooner if somebody has asked for new letters, but not after every handful. */
    private boolean isTimeForInbox() {
        return System.currentTimeMillis() - inboxAt >= (isWanted() ? Math.min(inboxEvery, 3_000) : inboxEvery);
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
        if (!isWanted && !isGlanced && !isClosed) {
            wait(WITHOUT_IDLE);
        }
        isGlanced = false;
    }

    // ---- Folders

    /** What the server said about the folders with their list; empty if it does not do that. Of the round's thread. */
    private final Map<String, Imap.Status> states = new HashMap<>();

    /** Nothing in it is other than at the last look: it need not be opened. */
    private boolean isUnchanged(Shelf.Folder folder) {
        Imap.Status now = states.remove(folder.name()); // good for one look
        return now != null && folder.modSeq() > 0 && now.modSeq() == folder.modSeq() && now.uidValidity() == folder.uidValidity()
                && now.exists() == shelf.flags(folder.number()).size();
    }

    private void setFolders(Imap imap) throws IOException {
        foldersLock.lock();
        try {
            states.clear();
            setFolders(imap.list(states));
        } finally {
            foldersLock.unlock();
        }
    }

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
        Set<String> names = folders.stream().map(Shelf.Folder::name).collect(Collectors.toSet());
        shelf.folders().stream().filter(one -> !names.contains(one.name())).forEach(one -> forget(one, shelf.flags(one.number()).keySet()));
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
        if (folder.role().equals("inbox")) {
            inboxAt = System.currentTimeMillis();
        }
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
            forget(folder, shelf.flags(folder.number()).keySet());
        }
        int number = isSame ? folder.number() : here(() -> shelf.setState(folder.number(), opened.uidValidity(), 0));
        Shelf.Folder its = shelf.folder(number);
        if (its == null) {
            return; // deleted meanwhile
        }
        Map<Long, Integer> known = shelf.flags(number);
        List<Seen> missing = new ArrayList<>();
        boolean isWhole = false;
        if (isSame && folder.modSeq() > 0 && imap.tellsChanges()) {
            List<Long> taken = known.keySet().stream()
                    .filter(uid -> gone.stream().anyMatch(range -> uid >= range[0] && uid <= range[1])).toList();
            forget(folder, taken);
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
        } else if (isSame && folder.modSeq() > 0 && opened.modSeq() > folder.modSeq() && imap.can("CONDSTORE")) {
            // The server does not tell what changed by itself, but can be asked for it: the marks that are other
            // now and the letters that are new, instead of the marks of every letter there is.
            Map<Long, Integer> other = new HashMap<>();
            for (Seen one : seen(imap, "1:*", folder.modSeq())) {
                if (known.containsKey(one.uid())) {
                    other.put(one.uid(), one.flags());
                } else {
                    missing.add(one);
                }
            }
            doHere(() -> shelf.setFlags(number, other));
            if (known.size() + missing.size() != opened.exists()) {
                // What is gone it does not say: asked for the numbers alone, which is still far less.
                Set<Long> there = imap.uids();
                List<Long> taken = known.keySet().stream().filter(uid -> !there.contains(uid)).toList();
                forget(folder, taken);
                doHere(() -> shelf.remove(number, taken));
                taken.forEach(known::remove);
            }
            isWhole = known.size() + missing.size() == opened.exists();
        }
        if (!isWhole) {
            missing.clear();
            List<Seen> all = opened.exists() == 0 ? List.of() : seen(imap, "1:*");
            Map<Long, Integer> now = all.stream().collect(Collectors.toMap(Seen::uid, Seen::flags, (a, b) -> b));
            List<Long> taken = known.keySet().stream().filter(uid -> !now.containsKey(uid)).toList();
            forget(folder, taken);
            doHere(() -> shelf.remove(number, taken));
            doHere(() -> shelf.setFlags(number, now));
            all.stream().filter(one -> !known.containsKey(one.uid())).forEach(missing::add);
        }
        listener.changed();
        fetch(imap, its, missing, isSame && !known.isEmpty() && folder.role().equals("inbox"), false);
        // Only now, so that a fetching cut short is gone on with next time.
        doHere(() -> shelf.setState(number, opened.uidValidity(), opened.modSeq()));
    }

    /** The copies of letters that were opened go with them. */
    private void forget(Shelf.Folder folder, java.util.Collection<Long> uids) {
        uids.forEach(uid -> cache.remove(cached(folder, uid)));
    }

    /** What the server did not hand out may only have been in its way for a while. */
    private void fetchAgain(Imap imap) throws IOException, InterruptedException {
        if (System.currentTimeMillis() < againAt) {
            return;
        }
        againAt = System.currentTimeMillis() + again;
        for (Shelf.Folder one : shelf.folders()) {
            List<Entry> all = shelf.list(one.number()).stream().filter(e -> e.is(Entry.NOT_FETCHED)
                    && !isHopeless(cached(one, e.uid()))).limit(1000).toList();
            Shelf.Folder folder = shelf.folder(one.number());
            if (all.isEmpty() || folder == null) {
                continue;
            }
            try {
                if (imap.examine(folder.name(), null, new Imap.Heard() {}).uidValidity() != folder.uidValidity()) {
                    continue;
                }
            } catch (Imap.Refused e) {
                continue;
            }
            fetch(imap, folder, new ArrayList<>(all.stream().map(e ->
                    new Seen(e.uid(), e.flags() & Entry.OF_SERVER, e.size(), e.arrived())).toList()), false, true);
        }
    }

    /** Letters that were read by an older version, first those of which it has seen nothing. */
    private boolean readAnew(Imap imap) throws IOException, InterruptedException {
        Shelf.Folder next = null;
        List<Entry> some = List.of();
        int left = 0;
        boolean isEmpty = false;
        for (Shelf.Folder folder : order(shelf.folders())) {
            List<Entry> old = shelf.list(folder.number()).stream().filter(e -> !e.is(Entry.READ_WELL | Entry.NOT_FETCHED)).toList();
            left += old.size();
            List<Entry> empty = old.stream().filter(e -> e.preview().isEmpty()).toList();
            if (!old.isEmpty() && (next == null || !isEmpty && !empty.isEmpty())) {
                next = folder;
                isEmpty = !empty.isEmpty();
                some = isEmpty ? empty : old;
            }
        }
        if (next == null) {
            anewDone = 0;
            return false;
        }
        some = some.stream().limit(ANEW).toList();
        List<Long> uids = some.stream().map(Entry::uid).toList();
        Shelf.Folder folder = shelf.folder(next.number());
        if (folder == null) {
            return true;
        }
        tell(new State(Doing.READING_ANEW, folder.shown(), anewDone, anewDone + left, null));
        try {
            if (imap.examine(folder.name(), null, new Imap.Heard() {}).uidValidity() == folder.uidValidity()) {
                fetch(imap, folder, new ArrayList<>(some.stream().map(e ->
                        new Seen(e.uid(), e.flags() & Entry.OF_SERVER, e.size(), e.arrived())).toList()), false, true);
            }
        } catch (Imap.Refused e) {
            // then it stays as it is
        }
        doHere(() -> shelf.mark(folder.number(), uids, Entry.READ_WELL)); // also those that were not to be had: once is enough
        anewDone += uids.size();
        return true;
    }

    private static List<Seen> seen(Imap imap, String uids) throws IOException {
        return seen(imap, uids, 0);
    }

    /** @param since with a number above 0: only what has changed after that state of the folder */
    private static List<Seen> seen(Imap imap, String uids, long since) throws IOException {
        List<Seen> all = new ArrayList<>();
        imap.fetch(uids, "(UID FLAGS RFC822.SIZE INTERNALDATE)" + (since > 0 ? " (CHANGEDSINCE " + since + ")" : ""), new Imap.Heard() {
            @Override
            public void letter(long uid, int flags, int size, long arrived, byte[] body) {
                if (size >= 0 && flags >= 0) {
                    all.add(new Seen(uid, flags, size, Math.max(0, arrived)));
                }
            }
        });
        return all;
    }

    private void fetch(Imap imap, Shelf.Folder folder, List<Seen> missing, boolean isNews, boolean isAgain)
            throws IOException, InterruptedException {
        missing.sort(Comparator.comparingLong(Seen::arrived).thenComparingLong(Seen::uid).reversed());
        if (!doubtful.isEmpty()) {
            missing.sort(Comparator.comparing(one -> !cached(folder, one.uid()).equals(doubtful))); // it first, by itself
        }
        Future<?> before = null;
        int at = 0;
        try {
            while (at < missing.size()) {
                if (isClosed) {
                    throw new InterruptedException();
                }
                if (at > 0 && !isAgain && !folder.role().equals("inbox") && isTimeForInbox()) {
                    // A large folder takes hours the first time: new letters do not wait for it, nor does
                    // whoever asks for them.
                    finish(before);
                    before = null;
                    Shelf.Folder inbox = folder("inbox");
                    if (inbox != null) {
                        collect(imap, inbox);
                    }
                    inboxAt = System.currentTimeMillis();
                    try {
                        if (imap.examine(folder.name(), null, new Imap.Heard() {}).uidValidity() != folder.uidValidity()) {
                            return; // another folder by now: the next round begins it anew
                        }
                    } catch (Imap.Refused e) {
                        return;
                    }
                }
                if (!isAgain) {
                    tell(new State(Doing.FETCHING, folder.shown(), at, missing.size(), null));
                }
                Map<Long, Seen> batch = new HashMap<>();
                long bytes = 0;
                List<Seen> letters = new ArrayList<>();
                List<byte[]> bodies = new ArrayList<>();
                boolean isDoubtful = false;
                for (; at < missing.size() && !isDoubtful && batch.size() < most && bytes < BATCH_BYTES; at++) {
                    Seen one = missing.get(at);
                    String name = cached(folder, one.uid());
                    if (isHopeless(name)) {
                        letters.add(one);
                        bodies.add(new byte[0]);
                        continue;
                    }
                    isDoubtful = name.equals(doubtful);
                    batch.put(one.uid(), one);
                    bytes += Math.min(one.size(), PIECE);
                }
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
                try {
                    for (Map.Entry<Integer, List<Long>> some : pieces(imap, batch.values()).entrySet()) {
                        String uids = some.getValue().stream().sorted().map(String::valueOf).collect(Collectors.joining(","));
                        if (some.getKey() == 0) {
                            imap.fetchPieces(uids, PIECE, heard);
                        } else {
                            imap.fetchBeginnings(uids, some.getKey(), PIECE, heard);
                        }
                    }
                    most = Math.min(BATCH_LETTERS, most * 2);
                    doubtful = isDoubtful ? "" : doubtful;
                } catch (Imap.Refused e) {
                    // One the server cannot read itself must not keep all others away.
                    for (Seen seen : List.copyOf(batch.values())) {
                        try {
                            imap.fetchPieces(String.valueOf(seen.uid()), PIECE, heard);
                        } catch (Imap.Refused x) {
                            batch.remove(seen.uid());
                            letters.add(seen);
                            bodies.add(new byte[0]);
                        }
                    }
                } catch (IOException e) {
                    broken(folder, batch, isDoubtful, e);
                    finish(before);
                    before = null;
                    store(folder.number(), letters, bodies, isNews, isAgain); // those that came before
                    throw e;
                }
                // Some servers leave a letter out and say that all went well. It was listed, so it is there: it
                // is shown as one that could not be had, and asked for again later, like one that was refused.
                for (Seen seen : batch.values()) {
                    letters.add(seen);
                    bodies.add(new byte[0]);
                }
                finish(before); // one batch is read while the next one comes, not more
                before = storing.submit(() -> {
                    store(folder.number(), letters, bodies, isNews, isAgain);
                    return null;
                });
            }
        } finally {
            finish(before);
        }
    }

    /** Up to this size a letter is fetched without asking how it is built. */
    private static final int SMALL = 64 << 10;
    /** What is allowed for the head of each part of a letter, and the line before it. */
    private static final int PART_HEAD = 2 << 10;

    /**
     * How much of each letter is fetched after its head, and which letters go together; 0 for those of which
     * the first piece is fetched as it is. Of a large one it is the texts it begins with and the head of what
     * follows them, so that it is known to carry a file: the file itself, which the list and the search have no
     * use for, is most of what would come otherwise.
     */
    private static Map<Integer, List<Long>> pieces(Imap imap, java.util.Collection<Seen> letters) throws IOException {
        Map<Integer, List<Long>> all = new java.util.TreeMap<>();
        List<Long> large = letters.stream().filter(one -> one.size() > SMALL).map(Seen::uid).sorted().toList();
        Map<Long, long[]> texts = Map.of();
        if (!large.isEmpty()) {
            try {
                texts = imap.texts(large.stream().map(String::valueOf).collect(Collectors.joining(",")));
            } catch (Imap.Refused e) {
                // a server that cannot say it: then as much as ever
            }
        }
        for (Seen one : letters) {
            long[] its = texts.get(one.uid());
            int size = 0;
            if (its != null) {
                long wanted = its[0] + (its[1] + 1) * PART_HEAD;
                size = 4 << 10; // few sizes, so that few questions do: 4, 6, 8, 12, 16 ... KB
                while (size < wanted && size < PIECE) {
                    size = Integer.bitCount(size) == 1 ? size / 2 * 3 : size / 3 * 4;
                }
                size = Math.min(size, PIECE);
            }
            all.computeIfAbsent(size, any -> new ArrayList<>()).add(one.uid());
        }
        return all;
    }

    /**
     * Some servers hang up instead of saying which letter they cannot read. They answer in the order of the numbers,
     * so it is most likely the first one missing. That is asked for by itself next time; hangs the server up again,
     * it does without.
     */
    private void broken(Shelf.Folder folder, Map<Long, Seen> batch, boolean isDoubtful, IOException why) {
        if (isClosed || batch.isEmpty() || why instanceof java.net.SocketTimeoutException) {
            return; // silence is the net's doing, not the answer of a server to a letter
        }
        String first = cached(folder, batch.keySet().stream().mapToLong(uid -> uid).min().orElseThrow());
        if (isDoubtful) {
            hopeless.put(first, System.currentTimeMillis() + hopelessFor);
            doubtful = "";
        } else {
            doubtful = first;
            most = Math.max(1, most / 2);
        }
        isNarrowed = true;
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

    private void store(int folder, List<Seen> letters, List<byte[]> bodies, boolean isNews, boolean isAgain) throws IOException {
        if (letters.isEmpty()) {
            return;
        }
        List<Digest> digests = maker.digest(bodies);
        List<Shelf.Fresh> fresh = new ArrayList<>();
        for (int i = 0; i < letters.size(); i++) {
            Seen seen = letters.get(i);
            boolean isMissing = bodies.get(i).length == 0 && seen.size() > 0;
            Digest digest = isMissing ? Digest.NONE : digests.get(i);
            if (isAgain && !digest.isReadable()) {
                continue; // what is there is not worse
            }
            int flags = Entry.READ_WELL | seen.flags() | (digest.hasAttachments() ? Entry.HAS_ATTACHMENTS : 0)
                    | (digest.isReadable() ? 0 : Entry.UNREADABLE) | (isMissing ? Entry.NOT_FETCHED : 0);
            fresh.add(new Shelf.Fresh(new Entry(folder, seen.uid(), seen.arrived(), seen.size(), flags, digest.from(),
                    digest.to(), digest.subject(), digest.preview(), null), digest.text()));
        }
        shelf.add(fresh, isAgain);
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
                if (isOld && System.currentTimeMillis() - readingUsed > readingQuiet) {
                    // Nobody is to look at an empty page for a minute because of it.
                    reading.patience(readingPatience);
                }
                byte[] letter = fetchNow(folder, uid);
                reading.patience(Imap.timeout);
                return letter;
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
        try {
            mark = shelf.mark();
        } catch (java.nio.channels.ClosedChannelException e) {
            // closed before: the one from then is right
        } finally {
            shelf.close();
        }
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
        Shelf.Folder source = known(from);
        List<Long> there = new ArrayList<>();
        try {
            change(source, uids, (imap, some) -> {
                if (!imap.canMove()) {
                    throw new CannotDo();
                }
                List<Entry> before = some.stream().map(uid -> shelf.entry(from, uid)).filter(java.util.Objects::nonNull).toList();
                Imap.Moved moved = imap.move(some, target.name());
                there.addAll(moved.uids().values());
                forget(source, some);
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
            forget(trash, some);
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
            case "sent" -> "Sent";
            default -> throw new IllegalArgumentException();
        });
    }

    private static String named(String wanted) throws BadName {
        String plain = wanted.strip();
        if (plain.isEmpty() || plain.length() > 100 || !plain.equals(Clean.line(plain)) || plain.matches(".*[%*\\\\\"].*")) {
            throw new BadName();
        }
        return plain;
    }

    public Shelf.Folder makeFolder(String wanted) throws IOException {
        String plain = named(wanted);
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
            setFolders(imap);
            String its = name;
            Shelf.Folder made = shelf.folders().stream().filter(one -> one.name().equals(its)).findFirst().orElseThrow(CannotDo::new);
            // Its letters can be named only once its uidValidity is known.
            return shelf.folder(shelf.setState(made.number(), imap.examine(name, null, new Imap.Heard() {}).uidValidity(), 0));
        }
    }

    /** It has others in it, which would go with it or stay without a place. */
    public static final class HasFolders extends IOException {
        private static final long serialVersionUID = 1L;

        HasFolders() {
            super("there are folders in it");
        }
    }

    /** There are still letters in it. */
    public static final class NotEmpty extends IOException {
        private static final long serialVersionUID = 1L;

        NotEmpty() {
            super("there are still letters in it");
        }
    }

    /** One in it is there for something, for the trash for example, and would be renamed with it. */
    public static final class HasSpecial extends IOException {
        private static final long serialVersionUID = 1L;

        HasSpecial() {
            super("a folder in it is needed under its name");
        }
    }

    /** Whether one may rename and delete it: not those that are there for something. */
    public static boolean isOwn(Shelf.Folder folder) {
        return folder.role().isEmpty() && !folder.name().equalsIgnoreCase("INBOX");
    }

    private Shelf.Folder own(int number) throws IOException {
        Shelf.Folder folder = known(number);
        if (!isOwn(folder)) {
            throw new IllegalArgumentException("not to be changed");
        }
        if (password == null) {
            throw new IOException("no password");
        }
        return folder;
    }

    private static Imap.Listed listed(List<Imap.Listed> all, Shelf.Folder folder) throws NotToBeHad {
        return all.stream().filter(one -> one.name().equals(folder.name())).findFirst().orElseThrow(() -> new NotToBeHad(false));
    }

    /** It stays where it is among the others, and what is in it stays in it. */
    public void renameFolder(int number, String wanted) throws IOException {
        Shelf.Folder folder = own(number);
        String plain = named(wanted);
        try (Imap imap = connect()) {
            List<Imap.Listed> all = imap.list();
            String delimiter = listed(all, folder).delimiter();
            boolean isDeep = delimiter.length() == 1;
            if (isDeep && plain.contains(delimiter)) {
                throw new BadName();
            }
            String old = folder.name();
            String now = (isDeep ? old.substring(0, old.lastIndexOf(delimiter) + 1) : "") + Imap.coded(plain);
            if (now.equals(old)) {
                return;
            }
            Map<String, String> names = new HashMap<>(Map.of(old, now)); // those in it have other names now as well
            all.stream().map(Imap.Listed::name).filter(one -> isDeep && one.startsWith(old + delimiter))
                    .forEach(one -> names.put(one, now + one.substring(old.length())));
            if (shelf.folders().stream().anyMatch(one -> !one.role().isEmpty() && names.containsKey(one.name()))) {
                throw new HasSpecial();
            }
            foldersLock.lock();
            try {
                imap.rename(old, now);
                shelf.folders().stream().filter(one -> names.containsKey(one.name()))
                        .forEach(one -> forget(one, shelf.flags(one.number()).keySet()));
                note(() -> shelf.rename(names)); // at once: whatever goes wrong now, it is renamed
            } finally {
                foldersLock.unlock();
            }
            for (Map.Entry<String, String> one : names.entrySet()) {
                try {
                    imap.subscribe(one.getValue());
                    imap.unsubscribe(one.getKey());
                } catch (Imap.Refused e) {
                    // it is there all the same
                }
            }
            setFolders(imap);
        } finally {
            refresh();
        }
    }

    /**
     * Its letters go to the trash first. The folder itself only goes when the server says that nothing is in it any
     * more, for it would take all that is with it.
     */
    public void deleteFolder(int number) throws IOException {
        Shelf.Folder folder = own(number);
        Shelf.Folder trash = make("trash");
        try (Imap imap = connect()) {
            List<Imap.Listed> all = imap.list();
            String delimiter = listed(all, folder).delimiter();
            if (delimiter.length() == 1 && all.stream().anyMatch(one -> one.name().startsWith(folder.name() + delimiter))) {
                throw new HasFolders();
            }
            // More than once: some may come in meanwhile. What is there counts, not what is known here.
            for (int i = 0; ; i++) {
                Imap.Opened opened = imap.examine(folder.name(), null, new Imap.Heard() {});
                if (opened.uidValidity() != folder.uidValidity()) {
                    refresh();
                    throw new NotToBeHad(false); // another one by that name
                }
                if (opened.exists() == 0) {
                    break;
                }
                if (i == 3) {
                    throw new NotEmpty();
                }
                Moved moved = move(number, seen(imap, "1:*").stream().map(Seen::uid).toList(), trash.number());
                if (moved.problem() != null) {
                    throw moved.problem();
                }
            }
            // No line may have it open.
            imap.examine("INBOX", null, new Imap.Heard() {});
            closeReading(-1);
            imap.deleteFolder(folder.name());
            try {
                imap.unsubscribe(folder.name());
            } catch (Imap.Refused e) {
                // it is gone all the same
            }
            setFolders(imap);
        } finally {
            refresh();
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

    private void append(String role, byte[] letter) throws IOException {
        append(role, letter, imap -> { });
    }

    /** @param line is told each connection before the letter goes over it */
    private void append(String role, byte[] letter, java.util.function.Consumer<Imap> line) throws IOException {
        Shelf.Folder to = make(role);
        boolean isGone = false;
        try (Imap imap = connect()) {
            line.accept(imap);
            try {
                imap.append(to.name(), letter, role.equals("drafts"));
            } catch (Imap.Refused e) {
                setFolders(imap);
                isGone = folder(role) == null || !folder(role).name().equals(to.name());
                if (!isGone) {
                    throw e;
                }
            }
        }
        if (isGone) { // deleted elsewhere, and not noticed here yet
            Shelf.Folder other = make(role);
            try (Imap imap = connect()) {
                line.accept(imap);
                imap.append(other.name(), letter, role.equals("drafts"));
            }
        }
    }

    /** Puts it into the folder for drafts. The one before goes to the trash, and only once the new one is there. */
    public void saveDraft(Draft draft, String id, Drafts.Spot replaced) throws IOException {
        if (password == null) {
            throw new IOException("no password");
        }
        append("drafts", draft.message(id, java.time.Instant.now(), true, sealer, true));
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

    /** Signs and encrypts what is sent and kept, where a draft asks for it; without one such a draft fails. */
    private volatile Envelope.Sealer sealer;

    public void setSealer(Envelope.Sealer sealer) {
        this.sealer = sealer;
    }

    /** The letter was sent, but there is no copy of it in the folder for sent ones. */
    public static final class NoCopy extends IOException {
        private static final long serialVersionUID = 1L;

        public NoCopy(IOException cause) {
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
        Account.Sender sender = account.sender();
        char[] secret = sender != null && sender.hasOwnLogin() ? sendPassword : password;
        if (secret == null || sender == null) {
            throw new IOException("no password");
        }
        java.time.Instant now = java.time.Instant.now();
        stopped.remove(id);
        byte[] message = draft.message(id, now, false, sealer, false); // fails before any connection if it cannot be protected
        try {
            Smtp.send(account, new String(secret), draft.from().address(), draft.recipients(), message, smtp -> {
                sending.put(id, smtp);
                if (stopped.contains(id)) {
                    smtp.stop(); // said while the connection was being made
                }
            });
        } finally {
            sending.remove(id);
            stopped.remove(id);
        }
        if (folder("sent") == null) {
            throw new NoCopy(null);
        }
        try {
            copy(draft, id);
        } catch (IOException e) {
            throw new NoCopy(e);
        } catch (RuntimeException | OutOfMemoryError e) {
            // It is sent. Said as "not sent", it would be sent again.
            throw new NoCopy(new IOException(e));
        }
    }

    private final java.util.Map<String, Smtp> sending = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> stopped = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Ends the sending of this letter, from another thread; does not wait. {@link #send} then fails with
     * {@link Smtp.Stopped} if the letter was not handed over whole, and with {@link Smtp.Unsure} if it was.
     * Once it is sent, what ends is the keeping of its copy, with {@link NoCopy}.
     */
    public void stopSending(String id) {
        stopped.add(id);
        Smtp smtp = sending.get(id);
        if (smtp != null) {
            smtp.stop();
        }
        Imap copy = copying.get(id);
        if (copy != null) {
            copy.cut(); // the letter is sent by then: what ends is the keeping of its copy, which says so
        }
    }

    private final java.util.Map<String, Imap> copying = new java.util.concurrent.ConcurrentHashMap<>();

    /** Puts the copy of a letter that was sent into the folder for that, and makes one if there is none. */
    public void copy(Draft draft, String id) throws IOException {
        byte[] message = draft.message(id, java.time.Instant.now(), true, sealer, false);
        try {
            append("sent", message, imap -> copying.put(id, imap));
        } finally {
            copying.remove(id);
        }
        refresh();
    }

    /** See {@link Sealed#warmUp}. */
    public static void warmUp() {
        Sealed.warmUp();
    }
}
