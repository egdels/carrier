package de.schliweb.carrier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Post;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The screens with an invented mail server, kept apart from what the user has in the app. */
public class ScreenTest {
    private final Instrumentation by = CoreOnAndroid.instrumentation;
    private final Context app = CoreOnAndroid.app;
    private Post post;
    private Activity screen;

    @Before
    public void begin() throws Exception {
        Carrier.close();
        Carrier.folder = app.getCacheDir().toPath().resolve("screen-test");
        Carrier.alias = "carrier-test";
        Carrier.startAnew(app);
        post = new Post();
        Samples.fill(post);
        MainActivity.readAfter = 600_000; // nothing is marked as read unless a test wants it
    }

    @After
    public void end() throws Exception {
        try {
            if (screen != null) {
                by.runOnMainSync(screen::finish);
            }
            Carrier.startAnew(app);
            post.close();
        } finally {
            Carrier.folder = null; // the user's own again
            MainActivity.readAfter = 2000;
            Carrier.alias = "carrier";
        }
    }

    private <T> T onMain(Callable<T> asked) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            try {
                return asked.call();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
        AtomicReference<T> answer = new AtomicReference<>();
        AtomicReference<Exception> failed = new AtomicReference<>();
        by.runOnMainSync(() -> {
            try {
                answer.set(asked.call());
            } catch (Exception e) {
                failed.set(e);
            }
        });
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
        return answer.get();
    }

    private View view(String tag) {
        return onMain(() -> screen.findViewById(android.R.id.content).findViewWithTag(tag));
    }

    private String text(String tag) {
        return onMain(() -> {
            View found = screen.findViewById(android.R.id.content).findViewWithTag(tag);
            return found == null ? null : ((TextView) found).getText().toString();
        });
    }

    private void until(String what, Callable<Boolean> reached) throws Exception {
        for (int i = 0; i < 1000; i++) {
            if (onMain(reached)) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("did not happen: " + what + "; state: " + text("state") + ", said: " + text("said"));
    }

    private int rows() {
        View list = screen.findViewById(android.R.id.content).findViewWithTag("list");
        return list == null ? -1 : ((ListView) list).getAdapter().getCount();
    }

    private void start() {
        screen = by.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Test
    public void lettersAreListedFoundAndShown() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        until("up to date", () -> text("state").equals(app.getString(R.string.state_waiting)));
        assertTrue(text("title"), text("title").startsWith(app.getString(R.string.folder_inbox) + " (19)"));

        // Found in another folder, and without the dots of the ö.
        by.runOnMainSync(() -> ((EditText) screen.findViewById(android.R.id.content).findViewWithTag("search")).setText("koln rechnung"));
        until("found", () -> rows() == 1);
        Entry found = onMain(() -> (Entry) ((ListView) screen.findViewById(android.R.id.content).findViewWithTag("list")).getAdapter().getItem(0));
        assertEquals("Alte Rechnung", found.subject());
        by.runOnMainSync(() -> ((EditText) screen.findViewById(android.R.id.content).findViewWithTag("search")).setText(""));
        until("all again", () -> rows() == 53);

        // The newest one has a picture, which another process decodes.
        by.runOnMainSync(() -> {
            ListView list = screen.findViewById(android.R.id.content).findViewWithTag("list");
            list.performItemClick(null, 0, 0);
        });
        until("opened", () -> "Bild vom Ausflug".equals(text("subject")));
        until("picture", () -> screen.findViewById(android.R.id.content).findViewWithTag("picture") != null);
        assertEquals(300, onMain(() -> ((android.widget.ImageView) screen.findViewById(android.R.id.content).findViewWithTag("picture"))
                .getDrawable().getIntrinsicWidth()).intValue());
        by.runOnMainSync(() -> screen.findViewById(android.R.id.content).findViewWithTag("back").performClick());
        until("back", () -> rows() == 53);

        // The one with the lie in it: nothing of it runs, and the sender's real address is shown.
        by.runOnMainSync(() -> {
            ListView list = screen.findViewById(android.R.id.content).findViewWithTag("list");
            list.performItemClick(null, 1, 1);
        });
        until("opened", () -> "Ihr Konto wurde gesperrt".equals(text("subject")));
        String all = onMain(() -> {
            StringBuilder words = new StringBuilder();
            collect(screen.findViewById(android.R.id.content), words);
            return words.toString();
        });
        assertTrue(all, all.contains("<x@evil.example>"));
        assertTrue(all, all.contains("www.bank.example"));
        assertFalse(all, all.contains("alert"));

        // Looking at them for so short a time has changed nothing on the server.
        for (Post.Kept one : post.box("INBOX").letters.values()) {
            assertFalse(one.flags.contains("Deleted"));
        }
        assertEquals(19, post.box("INBOX").letters.values().stream().filter(one -> !one.flags.contains("Seen")).count());
    }

    private void click(String tag) {
        by.runOnMainSync(() -> view0(tag).performClick());
    }

    private Post.Kept newest(String box) {
        java.util.TreeMap<Long, Post.Kept> all = post.box(box).letters;
        synchronized (post) {
            return all.isEmpty() ? null : all.lastEntry().getValue();
        }
    }

    private boolean isNewest(String box, String subject) {
        Post.Kept kept = newest(box);
        return kept != null && new String(kept.raw, java.nio.charset.StandardCharsets.UTF_8).contains("Subject: " + subject);
    }

    /** Read, star, unread, to the trash and back: each is done on the server, once. */
    @Test
    public void whatIsDoneHereIsDoneOnTheServer() throws Exception {
        post.box("Trash", "\\Trash");
        MainActivity.readAfter = 0;
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        until("up to date", () -> text("state").equals(app.getString(R.string.state_waiting)));
        assertFalse(newest("INBOX").flags.contains("Seen"));
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Bild vom Ausflug".equals(text("subject")));
        until("read there", () -> newest("INBOX").flags.contains("Seen"));

        click("star");
        until("star there", () -> newest("INBOX").flags.contains("Flagged"));
        until("star here", () -> "★".equals(text("star")));
        click("star");
        until("no star there", () -> !newest("INBOX").flags.contains("Flagged"));

        click("unread");
        until("unread there", () -> !newest("INBOX").flags.contains("Seen"));
        until("the list again", () -> rows() == 53);
        Thread.sleep(300);
        assertFalse("and it stays unread", newest("INBOX").flags.contains("Seen"));

        MainActivity.readAfter = 600_000;
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Bild vom Ausflug".equals(text("subject")));
        click("delete");
        until("in the trash there", () -> isNewest("Trash", "Bild vom Ausflug") && !isNewest("INBOX", "Bild vom Ausflug"));
        until("said", () -> text("notice") != null && text("notice").contains(app.getString(R.string.folder_trash)));
        until("gone from the list", () -> rows() == 52);
        assertEquals(53, post.box("INBOX").letters.size() + post.box("Trash").letters.size());

        click("undo");
        until("back there", () -> isNewest("INBOX", "Bild vom Ausflug") && post.box("Trash").letters.isEmpty());
        until("back in the list", () -> rows() == 53);
        assertEquals(null, text("notice"));
    }

    private static void collect(View view, StringBuilder words) {
        if (view instanceof TextView text) {
            words.append(text.getText()).append('\n');
        }
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                collect(group.getChildAt(i), words);
            }
        }
    }

    @Test
    public void withoutAnAccountTheFormComes() throws Exception {
        start();
        until("form", () -> screen.findViewById(android.R.id.content).findViewWithTag("connect") != null);
        assertNotNull(view("host"));
        assertEquals("993", text("port"));
        by.runOnMainSync(() -> view0("connect").performClick());
        assertEquals(app.getString(R.string.account_incomplete), text("said"));
        // A password the server refuses: said so, and nothing is kept.
        by.runOnMainSync(() -> {
            ((EditText) view0("host")).setText("localhost");
            ((EditText) view0("port")).setText(String.valueOf(post.port()));
            ((EditText) view0("user")).setText(Post.USER);
            ((EditText) view0("password")).setText("falsch");
            view0("connect").performClick();
        });
        // The certificate is unknown: a question comes, in a window of its own, and no password went out.
        Thread.sleep(1500);
        assertEquals(0, post.logins);
        assertEquals("", text("said"));
        assertTrue(Carrier.desk(app).collectors().isEmpty());
    }

    private View view0(String tag) {
        return screen.findViewById(android.R.id.content).findViewWithTag(tag);
    }
}
