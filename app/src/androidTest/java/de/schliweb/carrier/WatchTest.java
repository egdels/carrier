package de.schliweb.carrier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.StatusBarNotification;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Post;
import java.time.Instant;
import java.util.concurrent.Callable;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** New letters while nobody looks, with an invented mail server and kept apart from what the user has in the app. */
public class WatchTest {
    private final Context app = CoreOnAndroid.app;
    private final NotificationManager notices = app.getSystemService(NotificationManager.class);
    private Post post;

    @Before
    public void begin() throws Exception {
        CoreOnAndroid.instrumentation.getUiAutomation().grantRuntimePermission(app.getPackageName(),
                android.Manifest.permission.POST_NOTIFICATIONS);
        Carrier.close();
        Carrier.folder = app.getCacheDir().toPath().resolve("watch-test");
        Carrier.alias = "carrier-test";
        Carrier.startAnew(app);
        Notify.clear(app);
        post = new Post();
        Samples.fill(post);
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        until("fetched", () -> Carrier.desk(app).collectors().get(0).state().doing() == Collector.Doing.WAITING);
    }

    @After
    public void end() throws Exception {
        try {
            Watch.plan(app, false);
            Notify.clear(app);
            Carrier.startAnew(app);
            post.close();
        } finally {
            Carrier.folder = null; // the user's own again
            Carrier.alias = "carrier";
            Watch.longest = 120_000;
        }
    }

    private static void until(String what, Callable<Boolean> reached) throws Exception {
        for (int i = 0; i < 1000; i++) {
            if (reached.call()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("did not happen: " + what);
    }

    private Notification told() {
        StatusBarNotification[] all = notices.getActiveNotifications();
        assertTrue(all.length <= 1);
        return all.length == 0 ? null : all[0].getNotification();
    }

    private void comes(String subject) {
        post.put("INBOX", "Subject: " + subject + "\nFrom: Anna <anna@example.org>\nTo: erika@example.org\n\nHallo Erika.\n", "", Instant.now());
    }

    private static String all(Notification one) {
        StringBuilder words = new StringBuilder();
        for (String key : new String[] {Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_SUMMARY_TEXT,
                Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT}) {
            words.append(one.extras.getCharSequence(key)).append('\n');
        }
        CharSequence[] lines = one.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        words.append(lines == null ? "" : String.join("\n", lines));
        return words.toString();
    }

    /** Nothing unless it is wanted; then how many, and who wrote about what only if that is wanted too. */
    @Test
    public void newLettersAreToldAsMuchAsIsWanted() throws Exception {
        assertFalse(Carrier.isWatching(app));
        comes("Erstes Thema");
        Collector collector = Carrier.desk(app).collectors().get(0);
        until("here", () -> collector.shelf().list(collector.folder("inbox").number()).stream()
                .anyMatch(one -> one.subject().equals("Erstes Thema")));
        Thread.sleep(300);
        assertEquals(null, told());

        Carrier.set(app, true, false);
        comes("Geheimes Thema");
        until("told", () -> told() != null);
        assertEquals(1, told().number);
        assertFalse(all(told()), all(told()).contains("Geheim") || all(told()).contains("Anna"));
        assertTrue(all(told()), all(told()).contains("Erika"));
        assertEquals(Notification.VISIBILITY_PRIVATE, told().visibility);

        Carrier.set(app, true, true);
        comes("Zweites Thema");
        until("told again", () -> told() != null && told().number == 2);
        assertTrue(all(told()), all(told()).contains("Anna <anna@example.org>: Zweites Thema"));
        assertFalse("not on a locked screen", all(told().publicVersion).contains("Zweites"));

        Notify.clear(app);
        until("looked at", () -> told() == null);
    }

    /** What the system starts now and then: fetches what has come since, tells of it and leaves nothing open. */
    @Test
    public void aLookFetchesTellsAndLeavesNothingOpen() throws Exception {
        Carrier.set(app, true, false);
        Carrier.close();
        comes("Über Nacht");
        comes("Noch eins");
        post.commands.clear();
        Watch.look(app, () -> false);
        until("told", () -> told() != null && told().number == 2);
        assertFalse(Carrier.isOpen());
        // the inbox alone, not the list of folders and every one of them
        assertFalse(post.commands.toString(), post.commands.stream().anyMatch(one -> one.startsWith("LIST")));
        assertTrue(post.box("INBOX").letters.lastEntry().getValue().flags.isEmpty()); // looking has changed nothing there

        // Not wanted any more: the next turn only tells the system to leave it.
        Watch.plan(app, true);
        assertTrue(Watch.isPlanned(app));
        Carrier.set(app, false, false);
        Notify.clear(app);
        comes("Ungefragt");
        Watch.look(app, () -> false);
        assertFalse(Watch.isPlanned(app));
        assertFalse(Carrier.isOpen());
        Thread.sleep(300);
        assertEquals(null, told());
    }

    /** The system itself starts it, as it will now and then. */
    @Test
    public void theSystemStartsTheLook() throws Exception {
        Carrier.set(app, true, false);
        Carrier.close();
        comes("Vom System geholt");
        Watch.plan(app, true);
        CoreOnAndroid.instrumentation.getUiAutomation().executeShellCommand("cmd jobscheduler run -f " + app.getPackageName() + " 1").close();
        until("told", () -> told() != null && told().number == 1);
        until("closed again", () -> !Carrier.isOpen());
    }
}
