package de.schliweb.carrier;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Handler;
import android.os.Looper;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Entry;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * What there is once in the process, whatever screens come and go: the accounts with their letters, and the
 * two processes that read letters. Nothing of it is opened before a screen asks for it: the processes that
 * read letters run this class too and must not get at any file or key.
 */
final class Carrier {
    /** Told on the main thread. */
    interface Listener {
        void changed(String account);

        void state(String account, Collector.State state);
    }

    /** Where everything is kept; the tests put it elsewhere, with another key, to leave the user's alone. */
    static volatile Path folder;
    static volatile String alias = "carrier";

    /** For what the screens ask of the accounts and the server: never on the main thread, and in order. */
    static final ExecutorService WORK = Executors.newSingleThreadExecutor(run -> new Thread(run, "work"));
    /** For the letter being read, so that it does not wait for the rest. */
    static final ExecutorService READING = Executors.newSingleThreadExecutor(run -> new Thread(run, "reading"));
    /** For files of other apps that are attached: such an app may take its time, and nothing else waits for it. */
    static final ExecutorService FILES = Executors.newSingleThreadExecutor(run -> new Thread(run, "files"));
    /** For searching. Its threads are never interrupted: Java would close the letters' file under all others. */
    static final ExecutorService SEARCH = Executors.newSingleThreadExecutor(run -> new Thread(run, "search"));

    /** The letters being written or sent, by their key: they are not offered as left behind. */
    static final java.util.Set<String> WRITING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The letter being written, if there is one: it outlives the screen it was begun on. */
    static volatile Writing written;

    /**
     * What is said above the list for a while, with the way back if something was moved. Here, since a screen
     * may be built anew within that minute.
     *
     * @param account whose letters were moved, or null
     * @param moved what, or null if there is no way back
     * @param until in milliseconds
     */
    record Told(String words, String account, Collector.Moved moved, long until) {}

    static volatile Told told;

    /** What was typed into a form or the search when Android took the screen away to build it anew. */
    record Typed(String screen, String account, java.util.Map<String, String> typed) {}

    static volatile Typed typed;
    static final long TOLD_FOR = 60_000;

    static void tell(String words, String account, Collector.Moved moved) {
        told = new Told(words, account, moved, System.currentTimeMillis() + TOLD_FOR);
    }

    /** @param notice what to say above the list, or null */
    static void ended(Writing which, String notice) {
        WRITING.remove(which.key);
        if (written == which) {
            written = null;
        }
        if (notice != null) {
            tell(notice, null, null);
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static volatile Desk desk;
    private static Workshop arriving;
    private static Workshop reading;
    private static boolean isWatching;
    /** The screens there are, shown or not: while there is one, nothing is closed under it. */
    private static final java.util.concurrent.atomic.AtomicInteger SCREENS = new java.util.concurrent.atomic.AtomicInteger();

    private Carrier() {}

    /**
     * Into the system's log, which other tools of the device can read: only what kind of problem it was. What
     * an exception says may hold a server's answer or a path.
     */
    static void complain(String what, Throwable problem) {
        android.util.Log.w("Carrier", what + ": " + problem.getClass().getName());
    }

    static {
        de.schliweb.carrier.core.Drafts.complaints = Carrier::complain;
    }

    /** On the main thread, which waits for nothing: not for whoever opens or closes the accounts either. */
    static void screenCame() {
        SCREENS.incrementAndGet();
    }

    static void screenLeft() {
        SCREENS.decrementAndGet();
    }

    static boolean isOpen() {
        return desk != null;
    }

    /** The accounts if they are open, without waiting for anybody. */
    static Desk opened() {
        return desk;
    }

    /** After a look in the background; see {@link Watch}. */
    static void closeIfUnseen() {
        // After what a screen that has just gone has still asked for: that is done there, and shall be noted here.
        try {
            WORK.submit(Carrier::closeIfUnseenNow).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
            complain("could not close", e);
        }
    }

    // ---- What the user has set; nothing secret

    private static final String WATCH = "watch";
    private static final String MORE = "notice.more";

    /** Read once and kept: asked on the main thread as well. Null while it cannot be read. */
    private static volatile java.util.Properties settings;

    private static String setting(Context context, String name) throws IOException {
        java.util.Properties known = settings;
        if (known == null) {
            synchronized (SETTINGS) {
                known = Stored.read(folder(context.getApplicationContext()).resolve("settings.properties"));
                settings = known;
            }
        }
        return known.getProperty(name, "");
    }

    private static final Object SETTINGS = new Object();

    /** Looks for new letters in the background and tells of them. Fails if nobody can tell right now. */
    static boolean isWatchingForSure(Context context) throws IOException {
        return setting(context, WATCH).equals("true");
    }

    static boolean isWatching(Context context) {
        try {
            return isWatchingForSure(context);
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** Tells who wrote and about what, not only how many. */
    static boolean isTellingMore(Context context) {
        try {
            return setting(context, MORE).equals("true");
        } catch (IOException | RuntimeException e) {
            return false; // the less is told
        }
    }

    /** Which account new letters come from where none is shown; empty if none was chosen. */
    static String usual(Context context) {
        try {
            return setting(context, "usual");
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    static void setUsual(Context context, String id) throws IOException {
        set(context, "usual", id);
    }

    /** In which order the lists are shown. */
    static de.schliweb.carrier.core.Order order(Context context) {
        try {
            return de.schliweb.carrier.core.Order.of(setting(context, "order"));
        } catch (IOException | RuntimeException e) {
            return de.schliweb.carrier.core.Order.NEWEST;
        }
    }

    static void setOrder(Context context, de.schliweb.carrier.core.Order order) throws IOException {
        set(context, "order", order.name().toLowerCase(java.util.Locale.ROOT));
    }

    /** Pictures of the screen may show letters, and so may the overview of the apps. Not unless the user says so. */
    static boolean isShowable(Context context) {
        try {
            return setting(context, "screen.open").equals("true");
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** The app asks for the device's lock again after a while away. */
    static boolean isLocking(Context context) {
        try {
            return setting(context, "lock").equals("true");
        } catch (IOException | RuntimeException e) {
            return true; // if nobody can tell: shut
        }
    }

    static final long LOCK_AFTER = 60_000;
    /** Since the process began; a new one begins shut. */
    static volatile boolean isUnlocked;
    /** When the last screen left the front, by the clock that also runs while the device sleeps. */
    static volatile long leftAt;

    static void set(Context context, boolean watch, boolean more) throws IOException {
        set(context, WATCH, String.valueOf(watch));
        set(context, MORE, String.valueOf(more));
    }

    /** Waits for nobody who opens or closes the accounts: called on the main thread. */
    static void set(Context context, String name, String value) throws IOException {
        Path all = folder(context.getApplicationContext());
        synchronized (SETTINGS) {
            java.nio.file.Files.createDirectories(all);
            java.util.Properties kept = new java.util.Properties();
            try {
                kept.putAll(Stored.read(all.resolve("settings.properties")));
            } catch (IOException e) {
                // then it begins anew
            }
            kept.setProperty(name, value);
            Stored.write(all.resolve("settings.properties"), kept);
            settings = kept;
        }
    }

    // ---- Nothing stays open that nobody looks at

    /** So long after the last screen has left the front the accounts are closed. The tests have less patience. */
    static volatile long restAfter = 60_000;
    private static final Runnable REST = () -> WORK.execute(Carrier::closeIfUnseenNow);

    /**
     * A while after no screen is in front any more, everything is closed: the connections, which Android would
     * let die without a word, and the letters' lists in the memory. A letter being written keeps it open.
     */
    static void restSoon() {
        MAIN.removeCallbacks(REST);
        MAIN.postDelayed(REST, restAfter);
    }

    private static void closeIfUnseenNow() {
        synchronized (Carrier.class) {
            if (LISTENERS.isEmpty() && WRITING.isEmpty()) {
                try {
                    close();
                } catch (IOException e) {
                    complain("could not close", e);
                }
            }
        }
    }

    /** The accounts were opened for a look at the inbox alone: who comes to see them wants all of it. */
    private static volatile boolean isBrief;

    static void lookedBriefly() {
        isBrief = true;
    }

    static void add(Listener listener) {
        if (isBrief) {
            isBrief = false;
            WORK.execute(Carrier::refresh);
        }

        MAIN.removeCallbacks(REST);
        LISTENERS.add(listener);
    }

    static void remove(Listener listener) {
        LISTENERS.remove(listener);
    }

    private static Path folder(Context context) {
        Path own = folder;
        return own != null ? own : context.getFilesDir().toPath().resolve("carrier");
    }

    private static Path secrets(Context context) {
        return folder(context).resolve("secrets.bin");
    }

    /**
     * The accounts, opened with the first call. Not on the main thread. Fails with {@link Secrets.Lost} if the
     * key of what is kept here is gone for good, else with what may pass.
     */
    static synchronized Desk desk(Context context) throws IOException {
        if (desk == null) {
            Context app = context.getApplicationContext();
            java.nio.file.Files.createDirectories(folder(app));
            if (arriving == null) {
                arriving = new Workshop(app, "arriving");
                reading = new Workshop(app, "reading");
            }
            desk = new Desk(folder(app), new Secrets(secrets(app), alias), arriving, new Desk.Listener() {
                @Override
                public void changed(String account) {
                    MAIN.post(() -> LISTENERS.forEach(one -> one.changed(account)));
                }

                @Override
                public void state(String account, Collector.State state) {
                    MAIN.post(() -> LISTENERS.forEach(one -> one.state(account, state)));
                }

                @Override
                public void arrived(String account, List<Entry> fresh) {
                    // Only while nobody looks: who has the list in front sees them come.
                    Collector its;
                    synchronized (Carrier.class) {
                        its = desk == null ? null : desk.collector(account);
                    }
                    if (its != null && LISTENERS.isEmpty() && isWatching(app)) {
                        Notify.arrived(app, account, its.account().name(), fresh, isTellingMore(app));
                    }
                }
            });
            Desk opened = desk;
            reading.setKeys(toOpen -> opened.keys().forReading(toOpen)); // only for a letter that is encrypted or signed
            watchTheNetwork(app);
            // Whoever stops the app by force stops this as well, without a word: asked for again whenever it starts.
            try {
                Watch.plan(app, isWatchingForSure(app));
            } catch (IOException | RuntimeException e) {
                // left as it is
            }
        }
        return desk;
    }

    /** Reads the letter that is shown; see {@link #desk} for when it is there. */
    static synchronized Workshop reading() {
        return reading;
    }

    /** Between Wi-Fi and the mobile network a connection often dies without a word: then it is looked at once. */
    private static void watchTheNetwork(Context app) {
        if (isWatching) {
            return;
        }
        isWatching = true;
        app.getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                WORK.execute(Carrier::refresh);
            }
        });
    }

    static void refresh() {
        Desk now;
        synchronized (Carrier.class) {
            now = desk;
        }
        if (now != null) {
            now.refresh();
        }
    }

    /**
     * Throws away the key and everything kept with it, after {@link Secrets.Lost} and only when the user has
     * said so. The server keeps all letters.
     */
    static synchronized void startAnew(Context context) throws IOException {
        close();
        settings = null;
        Path all = folder(context.getApplicationContext());
        Secrets.startAnew(secrets(context.getApplicationContext()), alias);
        Stored.deleteAll(all);
    }

    /** For the tests, and before everything is thrown away. */
    static synchronized void close() throws IOException {
        isBrief = false;
        typed = null;
        settings = null; // the tests keep theirs elsewhere
        written = null;
        told = null;
        WRITING.clear();
        if (desk != null) {
            desk.close();
            desk = null;
        }
        if (arriving != null) {
            arriving.close();
            reading.close();
            arriving = null;
            reading = null;
        }
    }
}
