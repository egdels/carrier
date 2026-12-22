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
    /** For searching. Its threads are never interrupted: Java would close the letters' file under all others. */
    static final ExecutorService SEARCH = Executors.newSingleThreadExecutor(run -> new Thread(run, "search"));

    /** The letters being written or sent, by their key: they are not offered as left behind. */
    static final java.util.Set<String> WRITING = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private static Desk desk;
    private static Workshop arriving;
    private static Workshop reading;
    private static boolean isWatching;
    /** The screens there are, shown or not: while there is one, nothing is closed under it. */
    private static int screens;

    private Carrier() {}

    static synchronized void screenCame() {
        screens++;
    }

    static synchronized void screenLeft() {
        screens--;
    }

    static synchronized boolean isOpen() {
        return desk != null;
    }

    /** After a look in the background; see {@link Watch}. */
    static synchronized void closeIfUnseen() {
        if (screens == 0 && WRITING.isEmpty()) {
            try {
                close();
            } catch (IOException e) {
                android.util.Log.w("Carrier", "could not close", e);
            }
        }
    }

    // ---- What the user has set; nothing secret

    private static final String WATCH = "watch";
    private static final String MORE = "notice.more";

    private static String setting(Context context, String name) {
        try {
            return Stored.read(folder(context.getApplicationContext()).resolve("settings.properties")).getProperty(name, "");
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** Looks for new letters in the background and tells of them. */
    static boolean isWatching(Context context) {
        return setting(context, WATCH).equals("true");
    }

    /** Tells who wrote and about what, not only how many. */
    static boolean isTellingMore(Context context) {
        return setting(context, MORE).equals("true");
    }

    static synchronized void set(Context context, boolean watch, boolean more) throws IOException {
        Path all = folder(context.getApplicationContext());
        java.nio.file.Files.createDirectories(all);
        java.util.Properties kept = new java.util.Properties();
        kept.setProperty(WATCH, String.valueOf(watch));
        kept.setProperty(MORE, String.valueOf(more));
        Stored.write(all.resolve("settings.properties"), kept);
    }

    static void add(Listener listener) {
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
            watchTheNetwork(app);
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
        Path all = folder(context.getApplicationContext());
        Secrets.startAnew(secrets(context.getApplicationContext()), alias);
        Stored.deleteAll(all);
    }

    /** For the tests, and before everything is thrown away. */
    static synchronized void close() throws IOException {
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
