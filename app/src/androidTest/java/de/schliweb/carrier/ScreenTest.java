package de.schliweb.carrier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Office;
import java.util.List;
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
    private Office office;
    private Activity screen;

    @Before
    public void begin() throws Exception {
        Carrier.close();
        Carrier.folder = app.getCacheDir().toPath().resolve("screen-test");
        Carrier.alias = "carrier-test";
        Carrier.startAnew(app);
        post = new Post();
        office = new Office();
        Samples.fill(post);
        MainActivity.readAfter = 600_000; // nothing is marked as read unless a test wants it
        MainActivity.finder = address -> null; // a test asks nobody on the net
    }

    @After
    public void end() throws Exception {
        try {
            if (screen != null) {
                by.runOnMainSync(() -> {
                    if (Asking.last() != null) {
                        Asking.last().dismiss(); // a question left open would be taken for the next test's
                    }
                });
                by.runOnMainSync(screen::finish);
            }
            Carrier.startAnew(app);
            post.close();
            office.close();
        } finally {
            Writing.keepAfter = 3000;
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

    /** As Android does when the device goes dark or the type gets larger: the screen is thrown away and made anew. */
    private void buildAnew() throws Exception {
        Activity before = screen;
        Instrumentation.ActivityMonitor coming = by.addMonitor(MainActivity.class.getName(), null, false);
        by.runOnMainSync(before::recreate);
        Activity fresh = coming.waitForActivityWithTimeout(10_000);
        by.removeMonitor(coming);
        assertTrue("built anew", fresh != null && fresh != before);
        screen = fresh;
        by.waitForIdleSync();
    }

    /** A letter being written, the letter being read and the way back all outlive a screen that is built anew. */
    @Test
    public void nothingIsLostWhenTheScreenIsBuiltAnew() throws Exception {
        post.box("Sent", "\\Sent");
        post.box("Trash", "\\Trash");
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);

        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Bild vom Ausflug".equals(text("subject")));
        assertEquals("nothing was searched for", List.of(), marked());
        buildAnew();
        until("open again", () -> "Bild vom Ausflug".equals(text("subject")));

        click("delete");
        until("said", () -> text("notice") != null);
        buildAnew();
        until("still said, with the way back", () -> text("notice") != null && view0("undo") != null);
        click("undo");
        until("back there", () -> isNewest("INBOX", "Bild vom Ausflug") && post.box("Trash").letters.isEmpty());

        until("the list", () -> rows() == 53);
        click("write");
        until("writing", () -> view0("send") != null);
        type("to", "karl@example.org");
        type("subject", "Bleibt");
        type("text", "Das steht noch da.");
        buildAnew();
        until("there as it stood", () -> "Das steht noch da.".equals(text("text")) && "karl@example.org".equals(text("to")));
        assertEquals("Bleibt", text("subject"));
        click("send");
        until("taken", () -> office.taken.size() == 1);
        until("said", () -> app.getString(R.string.write_sent).equals(text("notice")));
        until("nothing left here", () -> kept() == 0);
        assertEquals("once", 1, office.taken.size());
        assertEquals(null, text("unsent"));
    }

    /**
     * An authority vouched for the server, and now it shows a certificate nobody vouches for: that is what
     * somebody in between looks like, and it is said as a warning, not as on the first day.
     */
    @Test
    public void aCertificateNobodyVouchesForAnyMoreIsAWarning() throws Exception {
        Account account = new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint());
        Carrier.desk(app).put(account, Post.PASSWORD);
        until("fetched", () -> !Carrier.desk(app).collector(account.id()).shelf().folders().isEmpty()
                && Carrier.desk(app).collector(account.id()).state().doing() == Collector.Doing.WAITING);
        Carrier.desk(app).put(account.withPin(""), null); // as if no certificate had ever been accepted by hand
        until("refused", () -> Carrier.desk(app).collector(account.id()).state().doing() == Collector.Doing.UNKNOWN_CERTIFICATE);
        int logins = post.logins;
        start();
        until("listed", () -> rows() == 53);
        click("state");
        until("asked", () -> Asking.last() != null);
        StringBuilder words = new StringBuilder();
        by.runOnMainSync(() -> collect(Asking.last().getWindow().getDecorView(), words));
        assertTrue(words.toString(), words.toString().contains(app.getString(R.string.cert_lost_words)));
        assertTrue(words.toString().contains(app.getString(R.string.cert_changed_title)));
        assertFalse(words.toString().contains(app.getString(R.string.cert_words)));
        answer(android.content.DialogInterface.BUTTON_NEGATIVE);
        assertEquals("", Carrier.desk(app).collector(account.id()).account().pin());
        assertEquals(logins, post.logins);
    }

    /** Letters are in no picture of the screen unless the user allows it; the questions asked over them neither. */
    @Test
    public void lettersAreInNoPictureUnlessAllowed() throws Exception {
        int secure = android.view.WindowManager.LayoutParams.FLAG_SECURE;
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        assertTrue((onMain(() -> screen.getWindow().getAttributes().flags) & secure) != 0);
        click("title");
        until("asked", () -> Asking.last() != null);
        assertTrue((onMain(() -> Asking.last().getWindow().getAttributes().flags) & secure) != 0);
        by.runOnMainSync(() -> Asking.last().dismiss());
        Carrier.set(app, "screen.open", "true");
        buildAnew();
        until("listed", () -> rows() == 53);
        assertEquals(0, onMain(() -> screen.getWindow().getAttributes().flags) & secure);
    }

    /**
     * A while after the app has left the front everything is closed, and the server sees the connections go.
     * When it comes back it is as it was.
     */
    @Test
    public void nothingStaysOpenThatNobodyLooksAt() throws Exception {
        Carrier.restAfter = 300;
        try {
            Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
            start();
            until("listed", () -> rows() == 53);
            by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 1, 1));
            until("opened", () -> text("subject") != null);
            String subject = text("subject");
            by.runOnMainSync(() -> {
                by.callActivityOnPause(screen);
                by.callActivityOnStop(screen);
            });
            until("closed", () -> Carrier.opened() == null);
            by.runOnMainSync(() -> {
                by.callActivityOnStart(screen);
                by.callActivityOnResume(screen);
            });
            until("the letter again", () -> subject.equals(text("subject")) && Carrier.opened() != null);
        } finally {
            Carrier.restAfter = 60_000;
        }
    }

    /** The menu is in sight, says what the app is, and the list tells a listener what a reader sees. */
    @Test
    public void theMenuSaysWhatThisIsAndTheListSaysItInWords() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        assertNotNull(onMain(() -> view0("menu").getContentDescription()));
        assertTrue(onMain(() -> view0("title").getContentDescription().toString()).contains("19"));
        // The first letters are unread, and one has an attachment: in words, not only in bold type and a sign.
        String marks = onMain(() -> {
            ListView list = (ListView) view0("list");
            StringBuilder all = new StringBuilder();
            for (int i = 0; i < 3; i++) {
                all.append(list.getAdapter().getView(i, null, list).getStateDescription()).append(';');
            }
            return all.toString();
        });
        assertTrue(marks, marks.contains(app.getString(R.string.row_unread)) && marks.contains(app.getString(R.string.row_attachment)));
        click("menu");
        until("asked", () -> Asking.last() != null);
        by.runOnMainSync(() -> {
            ListView items = Asking.last().getListView();
            items.performItemClick(null, items.getCount() - 1, 0);
        });
        until("about", () -> Asking.last() != null && Asking.last().findViewById(android.R.id.content).findViewWithTag("version") != null);
        StringBuilder words = new StringBuilder();
        by.runOnMainSync(() -> collect(Asking.last().getWindow().getDecorView(), words));
        assertTrue(words.toString().contains(app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName));
        assertTrue("the licence", words.toString().contains("Apache") || words.toString().contains("MIT") || words.toString().contains("GNU"));
        by.runOnMainSync(() -> Asking.last().getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick());
        until("privacy", () -> Asking.last() != null && Asking.last().getWindow().getDecorView().findViewWithTag("privacy") != null);
        StringBuilder privacy = new StringBuilder();
        by.runOnMainSync(() -> collect(Asking.last().getWindow().getDecorView(), privacy));
        assertTrue(privacy.toString(), privacy.toString().contains("christian.kierdorf@schliweb.de") && privacy.toString().contains("Web Key Directory"));
        assertFalse("no signs of how it is written", privacy.toString().contains("**") || privacy.toString().contains("##"));
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        assertEquals(app.getString(R.string.why_nohost), Ui.why(new java.net.UnknownHostException("imap.example.org")));
    }

    /** A form half filled in and a search are still there when the screen goes dark or the type gets larger. */
    @Test
    public void whatWasTypedIsThereAfterTheScreenIsBuiltAnew() throws Exception {
        start();
        until("form", () -> view0("connect") != null);
        type("host", "mail.example.org");
        type("password", "geheim");
        buildAnew();
        until("form again", () -> view0("connect") != null && "mail.example.org".equals(text("host")));
        assertEquals("geheim", text("password"));
        assertEquals(null, Carrier.typed);
        by.runOnMainSync(screen::finish);
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        type("search", "Rundbrief Nummer 47");
        until("found", () -> rows() == 1);
        buildAnew();
        until("found again", () -> "Rundbrief Nummer 47".equals(text("search")) && rows() == 1);
        click("menu");
        until("asked", () -> Asking.last() != null);
        by.runOnMainSync(() -> Asking.last().getListView().performItemClick(null, 1, 1)); // after "look for new letters"
        until("the account", () -> Asking.last() != null && Asking.last().getListView().getCount() == 4);
        by.runOnMainSync(() -> Asking.last().getListView().performItemClick(null, 1, 1));
        until("sender", () -> view0("address") != null);
        type("signature", "Viele Grüße\nErika");
        buildAnew();
        until("sender again", () -> view0("address") != null && "Viele Grüße\nErika".equals(text("signature")));
    }

    /** A letter of ten thousand paragraphs is shown as one text, not as ten thousand pieces the screen would choke on. */
    @Test
    public void aLetterOfVeryManyPiecesIsShownAsText() throws Exception {
        StringBuilder many = new StringBuilder("Subject: Sehr viel\nFrom: x@example.org\nContent-Type: text/html; charset=utf-8\n\n<html><body>");
        for (int i = 0; i < 10_000; i++) {
            many.append("<p>Absatz ").append(i).append("</p>\n");
        }
        post.put("INBOX", many.append("</body></html>\n").toString(), "", java.time.Instant.now());
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Sehr viel".equals(text("subject")));
        until("said why", () -> app.getString(R.string.letter_long).equals(text("long")));
        assertTrue(onMain(() -> ((android.view.ViewGroup) view0("body")).getChildCount()) <= 3);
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
        // Opened from there, it shows where what was searched for stands, as it is written in the letter.
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Alte Rechnung".equals(text("subject")));
        until("marked", () -> marked().contains("Köln"));
        assertEquals(List.of("Rechnung", "Köln"), marked());
        // Built anew, for a dark screen: marked as before, and behind it what was found.
        buildAnew();
        until("opened again", () -> "Alte Rechnung".equals(text("subject")));
        until("marked again", () -> marked().equals(List.of("Rechnung", "Köln")));
        by.runOnMainSync(() -> view0("back").performClick());
        until("back", () -> rows() == 1);
        assertEquals("koln rechnung", onMain(() -> ((EditText) view0("search")).getText().toString()));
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
        assertTrue(all, all.contains("Von: x@evil.example\n"));
        assertFalse("a name with an address in it is not shown", all.contains("service@bank.example"));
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

    /** A letter that is long in coming shows what is kept of it here meanwhile, and then itself. */
    @Test
    public void whatIsKeptIsShownWhileTheLetterComes() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        until("up to date", () -> text("state").equals(app.getString(R.string.state_waiting)));
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        post.slowAt = "(UID BODY.PEEK[])";
        post.slow = slow;
        MainActivity.earlyAfter = 0;
        try {
            by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
            until("what is kept", () -> {
                View kept = screen.findViewById(android.R.id.content).findViewWithTag("kept");
                return kept != null && kept.getVisibility() == View.VISIBLE && !((TextView) kept).getText().toString().isBlank();
            });
            assertEquals(app.getString(R.string.letter_loading), text("said"));
            slow.countDown();
            until("the letter itself", () -> screen.findViewById(android.R.id.content).findViewWithTag("kept") == null);
        } finally {
            slow.countDown();
            post.slow = null;
            MainActivity.earlyAfter = 400;
        }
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
        until("star here", () -> app.getString(R.string.mark_nostar).contentEquals(onMain(() -> view0("star").getContentDescription())));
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

    // ---- Writing

    private Account withSender() throws Exception {
        return new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint())
                .withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(), post.fingerprint(), "Erika"));
    }

    private void type(String tag, String words) {
        by.runOnMainSync(() -> ((EditText) view0(tag)).setText(words));
    }

    /** Answers the question that is asked, once it is. */
    private void answer(int button) throws Exception {
        until("asked", () -> Asking.last() != null);
        by.runOnMainSync(() -> Asking.last().getButton(button).performClick());
        until("answered", () -> Asking.last() == null);
    }

    private static String raw(byte[] letter) {
        return new String(letter, java.nio.charset.StandardCharsets.UTF_8);
    }

    private int kept() throws Exception {
        return Carrier.desk(app).drafts().all().size();
    }

    /** Sending is set up when it is first needed, with the certificate asked about; then the letter goes, once. */
    @Test
    public void sendingIsSetUpAndALetterIsSent() throws Exception {
        post.box("Sent", "\\Sent");
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("asked how to send", () -> view0("check") != null);
        type("sendername", "Erika Muster");
        type("address", "erika@example.org");
        type("senderhost", "localhost");
        type("senderport", String.valueOf(office.port()));
        type("signature", "Erika");
        click("check");
        answer(android.content.DialogInterface.BUTTON_POSITIVE); // the certificate
        until("writing", () -> view0("send") != null);
        assertTrue(office.taken.isEmpty());
        assertTrue(text("text"), text("text").endsWith("-- \nErika\n"));

        click("send");
        until("nobody", () -> app.getString(R.string.write_nobody).equals(text("status")));
        type("to", "Karl <karl@example.org>, anna@example.org");
        type("subject", "Grüße aus Köln");
        type("text", "Hallo Karl,\n\nbis bald!");
        click("send");
        until("taken", () -> office.taken.size() == 1);
        until("said", () -> app.getString(R.string.write_sent).equals(text("notice")));
        assertEquals(List.of("karl@example.org", "anna@example.org"), office.taken.get(0).to());
        assertEquals("erika@example.org", office.taken.get(0).from());
        assertTrue(raw(office.taken.get(0).raw()).contains("bis bald!"));
        until("a copy", () -> post.box("Sent").letters.size() == 1);
        until("nothing left here", () -> kept() == 0);
        Thread.sleep(300);
        assertEquals("once", 1, office.taken.size());
        assertEquals(null, text("unsent"));
    }

    /** A server for sending may know its users by another name and password. */
    @Test
    public void sendingMayHaveALoginOfItsOwn() throws Exception {
        office.letsIn = "versand";
        office.withPassword = "geheim für den Versand";
        post.box("Sent", "\\Sent");
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("asked how to send", () -> view0("check") != null);
        assertFalse("as long as there is no name, there is no password to give", onMain(() -> view0("senderpassword").isEnabled()));
        type("sendername", "Erika Muster");
        type("address", "erika@example.org");
        type("senderhost", "localhost");
        type("senderport", String.valueOf(office.port()));
        type("senderuser", "versand");
        click("check");
        assertEquals(app.getString(R.string.sender_password_missing), text("said"));
        type("senderpassword", office.withPassword);
        click("check");
        answer(android.content.DialogInterface.BUTTON_POSITIVE); // the certificate
        until("writing", () -> view0("send") != null);
        Account known = Carrier.desk(app).collectors().get(0).account();
        assertEquals("versand", known.sender().user());
        type("to", "karl@example.org");
        type("subject", "Mit eigenem Zugang");
        click("send");
        until("taken", () -> office.taken.size() == 1);
        // without the name it is the login for reading again, which this server does not know
        Account plain = known.withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(), known.sender().pin()));
        Carrier.desk(app).put(plain, null);
        org.junit.Assert.assertThrows(java.io.IOException.class, () -> Carrier.desk(app).checkSender(plain));
        // and the name alone does not bring the password back
        org.junit.Assert.assertThrows(java.io.IOException.class, () -> Carrier.desk(app).checkSender(known));
    }

    /** Who has several addresses chooses the one to write from. */
    @Test
    public void aLetterIsWrittenFromOneOfSeveralAddresses() throws Exception {
        post.box("Sent", "\\Sent");
        Account account = new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint());
        Carrier.desk(app).put(account.withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(), post.fingerprint(),
                "", "", List.of("verein@example.org", "e.muster@example.net"))), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("writing", () -> view0("send") != null);
        assertTrue(text("from"), text("from").contains("<erika@example.org>"));
        click("from");
        until("asked", () -> asked("from-2") != null);
        press("from-2");
        until("chosen", () -> text("from").contains("<e.muster@example.net>"));
        type("to", "karl@example.org");
        type("subject", "Von der anderen Adresse");
        click("send");
        until("taken", () -> office.taken.size() == 1);
        assertEquals("e.muster@example.net", office.taken.get(0).from());
        assertTrue(raw(office.taken.get(0).raw()).contains("<e.muster@example.net>"));
        // and it is kept
        assertEquals(List.of("verein@example.org", "e.muster@example.net"), Carrier.desk(app).collectors().get(0).account().sender().others());
    }

    /** Sent with the cursor still where the address stands, as a tap on the button leaves it: the key is fetched all the same. */
    @Test
    public void theKeyIsLookedForWhenSending() throws Exception {
        Writing.keepAfter = 0;
        post.box("Sent", "\\Sent");
        Desk desk = Carrier.desk(app);
        desk.put(withSender(), Post.PASSWORD);
        desk.keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
        byte[] theirs = file("fremd-public.asc");
        List<String> askedOf = new java.util.concurrent.CopyOnWriteArrayList<>();
        desk.keys().setWeb(where -> {
            askedOf.add(where.getHost());
            if (where.getHost().endsWith("weg.example")) {
                throw new java.net.ConnectException("away");
            }
            return theirs;
        });
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("can be encrypted", () -> view0("encrypt") != null && view0("encrypt").isShown());
        type("subject", "Geheim");
        by.runOnMainSync(() -> view0("to").requestFocus());
        type("to", "fre");
        click("encrypt");
        type("cc", "hal");
        Thread.sleep(1000);
        assertEquals("nothing is missed before it is written", "", text("sealed"));
        type("cc", "");
        type("to", "fremd@weg.example");
        Thread.sleep(1000);
        assertEquals("", text("sealed"));
        assertEquals("not for every letter of it", List.of(), askedOf);
        assertTrue(onMain(() -> view0("to").isFocused()));
        click("send");
        until("not sent", () -> text("status").contains(app.getString(R.string.write_nokey_unreached, "fremd@weg.example")));
        by.runOnMainSync(() -> view0("to").requestFocus());
        type("to", "fremd@example.org");
        click("send");
        until("sent", () -> office.taken.size() == 1);
        assertTrue(raw(office.taken.get(0).raw()).contains("Content-Type: multipart/encrypted"));
        until("kept", () -> post.box("Sent").letters.size() == 1);
    }

    /** Where an answer goes stands there from the start: the key is fetched at once, with nothing typed. */
    @Test
    public void theKeyIsLookedForWhenAnswering() throws Exception {
        post.put("INBOX", fromKarl(), "", java.time.Instant.now().plusSeconds(60));
        Desk desk = Carrier.desk(app);
        desk.put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint())
                .withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(), post.fingerprint(), "Erika")), Post.PASSWORD);
        desk.keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
        byte[] karl = file("karl-public.asc");
        desk.keys().setWeb(where -> where.toString().contains("?l=karl") ? karl : null);
        start();
        until("listed", () -> rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> app.getString(R.string.seal_opened).equals(text("seal-lock")));
        assertEquals("reading asks nobody", 0, desk.keys().otherKeys().size());
        click("answer");
        until("writing", () -> view0("send") != null && isChecked("encrypt"));
        until("fetched", () -> !desk.keys().otherKeys().isEmpty()
                && text("sealed").equals(app.getString(R.string.write_key_found, "karl@example.org", "example.org",
                Ui.fingerprint(desk.keys().otherKeys().get(0).fingerprint()))));
        assertEquals(1, desk.keys().otherKeys().size());
    }

    /** A new letter may come from any account; the address chosen decides whose server, copy, draft and signature it is. */
    @Test
    public void aLetterIsWrittenFromTheAccountChosen() throws Exception {
        try (Post other = new Post()) {
            post.box("Sent", "\\Sent");
            other.box("Sent", "\\Sent");
            other.put("INBOX", "From: b@example.org\nTo: verein@example.net\nSubject: Neu im Verein\n\nx", "\\Seen", java.time.Instant.now().plusSeconds(60));
            Carrier.desk(app).put(withSender(), Post.PASSWORD);
            String club = Desk.newId();
            Carrier.desk(app).put(new Account(club, "Verein", "localhost", other.port(), Post.USER, other.fingerprint()).withSender(
                    new Account.Sender("Der Verein", "verein@example.net", "localhost", office.port(), post.fingerprint(), "Der Vorstand")), Post.PASSWORD);
            start();
            until("listed", () -> rows() == 54);
            click("write");
            until("writing", () -> view0("send") != null);
            assertTrue("the first is the usual one", text("from").contains("<erika@example.org>"));
            type("text", "Hallo" + text("text"));
            click("from");
            press("from-1");
            until("chosen", () -> text("from").contains("<verein@example.net>"));
            assertEquals("Hallo\n\n-- \nDer Vorstand\n", text("text"));
            type("to", "karl@example.org");
            type("subject", "Vom Verein");
            until("kept as the other account's", () -> {
                try {
                    List<de.schliweb.carrier.core.Drafts.Kept> all = Carrier.desk(app).drafts().all();
                    return all.size() == 1 && all.get(0).account().equals(club) && all.get(0).id().endsWith("@example.net>");
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
            });
            click("send");
            until("taken", () -> office.taken.size() == 1);
            until("kept there", () -> other.box("Sent").letters.size() == 1);
            assertEquals(0, post.box("Sent").letters.size());
            assertEquals("verein@example.net", office.taken.get(0).from());
            String raw = raw(office.taken.get(0).raw());
            assertFalse("nothing of the other account", raw.toLowerCase(java.util.Locale.ROOT).contains("erika"));
            assertTrue(raw, java.util.regex.Pattern.compile("(?i)message-id: <[^>]*@example\\.net>").matcher(raw).find());

            // the usual account is another one, whichever letter was read last
            until("the list", () -> view0("write") != null && view0("write").isShown());
            click("title");
            press("folder-Verein/INBOX");
            until("one mailbox", () -> rows() == 1);
            click("menu");
            until("the menu", () -> Asking.last() != null && Asking.last().getListView() != null);
            by.runOnMainSync(() -> Asking.last().getListView().performItemClick(null, 1, 1));
            until("the account", () -> Asking.last() != null && Asking.last().getListView() != null && Asking.last().getListView().getCount() == 5);
            assertEquals(app.getString(R.string.account_usual), onMain(() -> Asking.last().getListView().getItemAtPosition(4).toString()));
            by.runOnMainSync(() -> Asking.last().getListView().performItemClick(null, 4, 4));
            until("chosen", () -> Carrier.usual(app).equals(club));
            click("title");
            press("folder-Erika/INBOX");
            until("the other mailbox", () -> rows() == 53);
            click("write");
            until("writing", () -> view0("send") != null && view0("send").isShown());
            assertTrue("in the folder of an account it is that one", text("from").contains("<erika@example.org>"));
            click("back");
            until("the list", () -> view0("write") != null && view0("write").isShown());
            click("title");
            press("folder-all");
            until("both", () -> rows() == 54);
            click("write");
            until("writing", () -> view0("send") != null && view0("send").isShown());
            assertTrue(text("from"), text("from").contains("<verein@example.net>"));
        }
    }

    /** An answer goes to who wrote, quotes the letter and marks it; without a folder for sent ones that is asked about. */
    @Test
    public void anAnswerMarksTheLetterAndTheCopyIsAskedAbout() throws Exception {
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> view0("answer") != null && view0("answer").isShown());
        click("answer");
        until("writing", () -> view0("send") != null);
        assertEquals("Anna <anna@example.org>", text("to"));
        assertEquals("Re: Bild vom Ausflug", text("subject"));
        assertTrue(text("text"), text("text").contains("\n> "));
        click("send");
        // No folder for sent letters: the letter is gone, the copy is offered once more.
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        until("a copy after all", () -> post.boxes.containsKey("Sent") && post.box("Sent").letters.size() == 1);
        until("said", () -> app.getString(R.string.write_sent).equals(text("notice")));
        assertEquals("once", 1, office.taken.size());
        assertEquals(List.of("anna@example.org"), office.taken.get(0).to());
        assertTrue(raw(office.taken.get(0).raw()).contains("Subject: Re: Bild vom Ausflug"));
        until("marked as answered", () -> newest("INBOX").flags.contains("Answered"));
        until("nothing left here", () -> kept() == 0);
    }

    /** Back from a letter the list stands where it stood, in a folder and in what was found. */
    @Test
    public void theListStaysWhereItWasWhenALetterIsLeft() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        by.runOnMainSync(() -> ((ListView) view0("list")).setSelectionFromTop(30, -17));
        until("there", () -> ((ListView) view0("list")).getFirstVisiblePosition() == 30);
        int top = onMain(() -> ((ListView) view0("list")).getChildAt(0).getTop());
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 31, 31));
        until("opened", () -> text("subject") != null);
        by.runOnMainSync(() -> view0("back").performClick());
        until("back", () -> rows() == 53 && ((ListView) view0("list")).getChildAt(0) != null);
        by.waitForIdleSync();
        assertEquals("back where it was", "30/" + top, onMain(() -> ((ListView) view0("list")).getFirstVisiblePosition() + "/"
                + ((ListView) view0("list")).getChildAt(0).getTop()));

        // what was found
        by.runOnMainSync(() -> ((EditText) view0("search")).setText("rundbrief"));
        until("found", () -> rows() > 20 && rows() < 53);
        int found = rows();
        by.runOnMainSync(() -> ((ListView) view0("list")).setSelectionFromTop(10, -40));
        until("there", () -> ((ListView) view0("list")).getFirstVisiblePosition() == 10);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 11, 11));
        until("opened", () -> text("subject") != null);
        by.runOnMainSync(() -> view0("back").performClick());
        until("back where it was", () -> rows() == found && ((ListView) view0("list")).getFirstVisiblePosition() == 10);
        // another search begins at its top
        by.runOnMainSync(() -> ((EditText) view0("search")).setText(""));
        until("all", () -> rows() == 53);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> text("subject") != null);
        by.runOnMainSync(() -> view0("back").performClick());
        until("at the top", () -> rows() == 53 && ((ListView) view0("list")).getFirstVisiblePosition() == 0);
    }

    private TextView linked(View view) {
        if (view instanceof TextView text && text.getText() instanceof android.text.Spanned words
                && words.getSpans(0, words.length(), android.text.style.ClickableSpan.class).length > 0) {
            return text;
        }
        if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = linked(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** The words of a letter can be marked, and a finger on a link still only asks. */
    @Test
    public void wordsCanBeMarkedAndLinksStillAsk() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 1, 1));
        until("opened", () -> view0("body") != null && linked(view0("body")) != null && linked(view0("body")).getLayout() != null);
        by.waitForIdleSync();
        assertTrue(onMain(() -> linked(view0("body")).isTextSelectable()));
        AlertDialog before = onMain(Asking::last);
        by.runOnMainSync(() -> {
            TextView text = linked(view0("body"));
            android.text.Spanned words = (android.text.Spanned) text.getText();
            int at = words.getSpanStart(words.getSpans(0, words.length(), android.text.style.ClickableSpan.class)[0]) + 2;
            int line = text.getLayout().getLineForOffset(at);
            float x = text.getTotalPaddingLeft() + text.getLayout().getPrimaryHorizontal(at);
            float y = text.getTotalPaddingTop() + (text.getLayout().getLineTop(line) + text.getLayout().getLineBottom(line)) / 2f;
            long now = android.os.SystemClock.uptimeMillis();
            for (int action : new int[] {android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP}) {
                android.view.MotionEvent touch = android.view.MotionEvent.obtain(now, now + 30 * action, action, x, y, 0);
                touch.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
                text.dispatchTouchEvent(touch);
                touch.recycle();
            }
        });
        until("asked", () -> Asking.last() != null && Asking.last() != before && Asking.last().isShowing());
        by.runOnMainSync(() -> Asking.last().dismiss());
    }

    @Test
    public void fromFarBelowOneTapLeadsToTheFirstLetter() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        by.waitForIdleSync();
        assertEquals("not at the top", View.INVISIBLE, (int) onMain(() -> view0("totop").getVisibility()));
        by.runOnMainSync(() -> ((ListView) view0("list")).setSelection(30));
        until("offered", () -> view0("totop").getVisibility() == View.VISIBLE);
        by.runOnMainSync(() -> view0("totop").performClick());
        until("at the top", () -> ((ListView) view0("list")).getFirstVisiblePosition() == 0
                && ((ListView) view0("list")).getChildAt(0).getTop() >= 0 && view0("totop").getVisibility() == View.INVISIBLE);
    }

    private View asked(String tag) {
        return onMain(() -> Asking.last() == null ? null : Asking.last().getWindow().getDecorView().findViewWithTag(tag));
    }

    private void press(String tag) throws Exception {
        until("to press: " + tag, () -> Asking.last() != null && Asking.last().getWindow().getDecorView().findViewWithTag(tag) != null);
        by.runOnMainSync(() -> Asking.last().getWindow().getDecorView().findViewWithTag(tag).performClick());
    }

    /** The list is shown in the order chosen in the menu, and that is kept. */
    @Test
    public void theListIsShownInTheOrderChosen() throws Exception {
        try (Post other = new Post()) {
            java.time.Instant now = java.time.Instant.now();
            other.put("INBOX", "From: Zoe <zoe@example.org>\nSubject: Re: Angebot\n\nx", "", now.minusSeconds(300));
            other.put("INBOX", "From: anna <anna@example.org>\nSubject: zebra\n\nx", "", now.minusSeconds(200));
            other.put("INBOX", "From: bernd@example.org\nSubject: Angebot\n\nx", "", now.minusSeconds(100));
            Carrier.desk(app).put(new Account(Desk.newId(), "Verein", "localhost", other.port(), Post.USER, other.fingerprint()), Post.PASSWORD);
            start();
            until("listed", () -> rows() == 3);
            ListView list = (ListView) view0("list");
            java.util.function.Supplier<List<String>> subjects = () -> onMain(() -> {
                List<String> all = new java.util.ArrayList<>();
                for (int i = 0; i < list.getAdapter().getCount(); i++) {
                    all.add(((Entry) list.getAdapter().getItem(i)).subject());
                }
                return all;
            });
            assertEquals(List.of("Angebot", "zebra", "Re: Angebot"), subjects.get());
            int[] names = {R.string.order_oldest, R.string.order_sender, R.string.order_subject};
            List<List<String>> expected = List.of(List.of("Re: Angebot", "zebra", "Angebot"), List.of("zebra", "Angebot", "Re: Angebot"),
                    List.of("Angebot", "Re: Angebot", "zebra"));
            for (int n = 0; n < names.length; n++) {
                for (int name : new int[] {R.string.order_menu, names[n]}) {
                    if (name == R.string.order_menu) {
                        click("menu");
                    }
                    until("asked", () -> Asking.last() != null && Asking.last().isShowing() && Asking.last().getListView() != null
                            && has(Asking.last().getListView(), app.getString(name)));
                    by.runOnMainSync(() -> {
                        ListView items = Asking.last().getListView();
                        for (int i = 0; i < items.getCount(); i++) {
                            if (app.getString(name).equals(items.getItemAtPosition(i).toString())) {
                                items.performItemClick(null, i, i);
                            }
                        }
                    });
                }
                List<String> wanted = expected.get(n);
                until("in order " + n + ": " + subjects.get(), () -> subjects.get().equals(wanted));
            }
            assertEquals("kept", de.schliweb.carrier.core.Order.SUBJECT, Carrier.order(app));
            Carrier.setOrder(app, de.schliweb.carrier.core.Order.NEWEST);
        }
    }

    private boolean has(ListView items, String name) {
        return onMain(() -> {
            for (int i = 0; i < items.getCount(); i++) {
                if (name.equals(items.getItemAtPosition(i).toString())) {
                    return true;
                }
            }
            return false;
        });
    }

    /** Who has several mailboxes sees what has come in one list, and each letter stays what it is in its own. */
    @Test
    public void theInboxesOfAllAccountsAreOneList() throws Exception {
        try (Post other = new Post()) {
            java.time.Instant now = java.time.Instant.now();
            other.put("INBOX", "From: b@example.org\nSubject: Neu im Verein\n\nx", "", now.plusSeconds(60));
            other.put("INBOX", "From: b@example.org\nSubject: Alt im Verein\n\nx", "\\Seen", java.time.Instant.parse("2001-01-01T00:00:00Z"));
            Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
            String club = Desk.newId();
            Carrier.desk(app).put(new Account(club, "Verein", "localhost", other.port(), Post.USER, other.fingerprint()), Post.PASSWORD);
            start();
            until("both listed", () -> rows() == 55);
            assertTrue(text("title"), text("title").startsWith(app.getString(R.string.places_all)));
            ListView list = (ListView) view0("list");
            assertEquals("the newest of both comes first", "Neu im Verein", onMain(() -> ((Entry) list.getAdapter().getItem(0)).subject()));
            assertEquals("and the oldest last", "Alt im Verein", onMain(() -> ((Entry) list.getAdapter().getItem(54)).subject()));
            click("title");
            until("asked", () -> asked("folder-all") != null);
            assertTrue("the one shown is marked", onMain(() -> asked("folder-all").isSelected()));
            assertFalse(onMain(() -> asked("folder-Erika/INBOX").isSelected()));
            press("folder-Verein/INBOX");
            until("one mailbox", () -> rows() == 2);
            click("title");
            press("folder-all");
            until("both again", () -> rows() == 55);
            // a letter is opened, and marked as read, in its own mailbox
            MainActivity.readAfter = 0;
            List<String> before = post.commands.stream().filter(one -> one.contains("STORE")).toList();
            by.runOnMainSync(() -> list.performItemClick(list.getAdapter().getView(0, null, list), 0, 0));
            until("read there", () -> other.box("INBOX").letters.values().stream().allMatch(one -> one.flags.contains("\\Seen")));
            Thread.sleep(500);
            assertEquals("nothing happened in the other one", before, post.commands.stream().filter(one -> one.contains("STORE")).toList());
        }
    }

    /**
     * The folders come up from the lower edge: each with what it is called here and how much is unread in it, the
     * one that is shown marked; a letter is moved by choosing from the same.
     */
    @Test
    public void foldersAreChosenFromASheet() throws Exception {
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("title");
        until("asked", () -> asked("folder-INBOX") != null);
        assertTrue("the one shown is marked", onMain(() -> asked("folder-INBOX").isSelected()));
        assertFalse(onMain(() -> asked("folder-Archiv").isSelected()));
        assertEquals("19", onMain(() -> ((TextView) asked("count-folder-INBOX")).getText().toString()));
        assertNull("nothing unread, no number", asked("count-folder-Archiv"));
        assertTrue(onMain(() -> asked("folder-INBOX").getContentDescription().toString())
                .startsWith(app.getString(R.string.folder_inbox) + ", 19 "));
        assertEquals(android.view.Gravity.BOTTOM, onMain(() -> Asking.last().getWindow().getAttributes().gravity) & android.view.Gravity.BOTTOM);
        press("folder-Archiv");
        until("the other folder", () -> rows() == 1 && Asking.last() == null);
        assertTrue(text("title"), text("title").startsWith(app.getString(R.string.folder_archive)));
        click("title");
        until("asked", () -> asked("folder-Archiv") != null);
        assertTrue(onMain(() -> asked("folder-Archiv").isSelected()));
        assertFalse(onMain(() -> asked("folder-INBOX").isSelected()));
        // what belongs to the account is behind its name
        press("more-Erika");
        until("the account's menu", () -> Asking.last() != null && Asking.last().getListView() != null && Asking.last().getListView().getCount() > 0);
        by.runOnMainSync(() -> Asking.last().dismiss());

        // moving: the folder the letter is in is not offered
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Alte Rechnung".equals(text("subject")));
        click("move");
        until("asked", () -> asked("target-INBOX") != null);
        assertNull(asked("target-Archiv"));
        press("target-INBOX");
        until("moved", () -> post.box("Archiv").letters.isEmpty());
        until("the list again", () -> view0("list") != null);
    }

    // ---- OpenPGP

    private static byte[] file(String name) throws java.io.IOException {
        try (var in = ScreenTest.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    private static byte[] fromKarl() throws java.io.IOException {
        return ("From: Karl Beispiel <karl@example.org>\r\nTo: erika@example.org\r\nSubject: Vertraulich\r\n"
                + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n"
                + new String(file("to-erika-signed.asc"), java.nio.charset.StandardCharsets.UTF_8) + "\r\n--b--\r\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private String all() {
        return onMain(() -> {
            StringBuilder words = new StringBuilder();
            collect(screen.findViewById(android.R.id.content), words);
            return words.toString();
        });
    }

    private boolean isChecked(String tag) {
        return onMain(() -> view0(tag) instanceof android.widget.CheckBox box && box.isChecked() && box.isShown());
    }

    /**
     * A letter that came encrypted and signed is opened with one's own key and says who signed it; the answer
     * is encrypted and signed from the start, to keys that are kept or that the domain offers, and nothing of
     * it goes out readable.
     */
    @Test
    public void lettersAreOpenedAndSentWithOpenPgp() throws Exception {
        post.box("Sent", "\\Sent");
        post.put("INBOX", fromKarl(), "", java.time.Instant.now().plusSeconds(60));
        Desk desk = Carrier.desk(app);
        desk.put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> "Vertraulich".equals(text("subject")));
        // without a key it says so, and shows nothing of it
        until("said", () -> app.getString(R.string.seal_nokey).equals(text("seal-lock")));
        assertFalse(all(), all().contains("Geheim"));
        by.runOnMainSync(() -> view0("back").performClick());
        until("back", () -> rows() == 54);

        // The keys are read in where the menu has them; the file is chosen in the system's own chooser, which no test can press.
        click("menu");
        until("asked", () -> Asking.last() != null);
        by.runOnMainSync(() -> {
            ListView items = Asking.last().getListView();
            for (int i = 0; i < items.getCount(); i++) {
                if (app.getString(R.string.keys_menu).equals(items.getItemAtPosition(i).toString())) {
                    items.performItemClick(null, i, i);
                }
            }
        });
        until("keys", () -> view0("keys-own-take") != null && all().contains(app.getString(R.string.keys_own_none)));
        MainActivity main = (MainActivity) screen;
        byte[] mine = file("erika-secret.asc");
        new Thread(() -> main.keepKey(mine, true, "")).start();
        until("asked for its password", () -> Asking.last() != null && Asking.last().findViewById(android.R.id.content) != null
                && Asking.last().getWindow().getDecorView().findViewWithTag("key-password") != null);
        by.runOnMainSync(() -> ((EditText) Asking.last().getWindow().getDecorView().findViewWithTag("key-password")).setText("falsch"));
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        until("refused", () -> app.getString(R.string.keys_refused_wrong_password).equals(text("keys-said")));
        new Thread(() -> main.keepKey(mine, true, "")).start();
        until("asked again", () -> Asking.last() != null);
        by.runOnMainSync(() -> ((EditText) Asking.last().getWindow().getDecorView().findViewWithTag("key-password")).setText("geheim-12345"));
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        until("taken", () -> app.getString(R.string.keys_own_taken).equals(text("keys-said")));
        until("listed with its fingerprint", () -> all().contains("Erika Musterfrau <erika@example.org>")
                && all().contains(Ui.fingerprint(desk.keys().ownKeys().get(0).fingerprint())));
        byte[] karls = file("karl-public.asc");
        byte[] notTheirs = file("karl-secret.asc");
        new Thread(() -> main.offerKey(notTheirs)).start();
        until("nobody's private key", () -> app.getString(R.string.keys_refused_private).equals(text("keys-said")));
        // whom the key names is asked about first: from then on it is their key
        new Thread(() -> main.offerKey(karls)).start();
        answer(android.content.DialogInterface.BUTTON_NEGATIVE);
        assertEquals("not taken without a yes", 0, desk.keys().otherKeys().size());
        new Thread(() -> main.offerKey(karls)).start();
        until("asked whose it is", () -> Asking.last() != null && Asking.last().getWindow().getDecorView().findViewWithTag("keys-take-for") != null);
        assertEquals(app.getString(R.string.keys_take_for, "karl@example.org"),
                onMain(() -> ((TextView) Asking.last().getWindow().getDecorView().findViewWithTag("keys-take-for")).getText().toString()));
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        until("taken as well", () -> app.getString(R.string.keys_taken).equals(text("keys-said")) && all().contains("karl@example.org"));
        buildAnew(); // nothing of that is lost with the screen
        assertEquals(1, desk.keys().otherKeys().size());

        // Now it opens, and says who signed.
        until("listed", () -> rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> app.getString(R.string.seal_opened).equals(text("seal-lock")));
        assertTrue(all(), all().contains("Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        assertTrue(text("seal-proof"), text("seal-proof").contains("karl@example.org")
                && text("seal-proof").contains(Ui.fingerprint(desk.keys().otherKeys().get(0).fingerprint())));

        // The answer is protected from the start, and quotes.
        click("answer");
        until("writing", () -> view0("send") != null);
        until("keys looked for", () -> isChecked("encrypt") && isChecked("sign"));
        assertTrue(text("text"), text("text").contains("> Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        // somebody there is no key for: said while writing, and nothing is sent
        type("cc", "Fremd@example.org");
        until("said", () -> text("sealed").startsWith(app.getString(R.string.write_nokey, "Fremd@example.org")));
        click("send");
        until("not sent", () -> text("status").contains(app.getString(R.string.write_nokey, "Fremd@example.org")));
        assertEquals("nothing went out", 0, office.taken.size());
        // their domain offers the key: it is fetched, kept, and said with its fingerprint
        byte[] theirs = file("fremd-public.asc");
        List<String> askedOf = new java.util.concurrent.CopyOnWriteArrayList<>();
        desk.keys().setWeb(where -> {
            askedOf.add(where.getHost());
            return where.toString().contains("?l=Fremd") ? theirs : null;
        });
        type("cc", "Fremd@example.org ");
        until("fetched", () -> text("sealed").equals(app.getString(R.string.write_key_found, "fremd@example.org", "example.org",
                "3E7C A062 4737 A7D8 EAF1 14B0 04D7 E482 1A67 9D88")));
        assertEquals(List.of("openpgpkey.example.org"), askedOf);
        assertEquals("what is no longer true is not said any more", "", text("status"));
        desk.keys().setWeb(where -> null);
        buildAnew(); // the letter being written and what it is to be goes on
        until("writing again", () -> view0("send") != null && isChecked("encrypt") && isChecked("sign"));
        by.runOnMainSync(() -> ((EditText) view0("text")).getText().insert(0, "Danke, Karl!"));
        click("send");
        until("sent or said why not", () -> office.taken.size() == 1 || Asking.last() != null
                || text("status") != null && text("status").startsWith(app.getString(R.string.write_failed, "").strip()));
        assertEquals(text("status") + " / " + text("sealed") + " / asked: " + (Asking.last() != null), 1, office.taken.size());
        byte[] raw = office.taken.get(0).raw();
        String outer = raw(raw);
        assertEquals(List.of("karl@example.org", "Fremd@example.org"), office.taken.get(0).to());
        assertTrue(outer, outer.contains("Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\""));
        assertFalse("nothing of it outside", outer.contains("Geheim") || outer.contains("Danke") || outer.contains("=C3"));
        // Karl reads it with his key, and sees that it is Erika's
        de.schliweb.carrier.core.Letter atKarl = de.schliweb.carrier.core.Letter.open(raw, new de.schliweb.carrier.pgp.Seals(
                List.of(new de.schliweb.carrier.pgp.Seals.Own(file("karl-secret.asc"), new char[0])), file("erika-public.asc"))).letter();
        assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, atKarl.seal().lock());
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, atKarl.seal().proof());
        String read = de.schliweb.carrier.core.Block.text(atKarl.blocks());
        assertTrue(read, read.startsWith("Danke, Karl!") && read.contains("> Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        // the copy one keeps is encrypted too
        until("kept", () -> post.box("Sent").letters.size() == 1);
        assertFalse(raw(post.box("Sent").letters.values().iterator().next().raw).contains("Danke"));
    }

    /** Without a key of one's own for the address that answers, nothing of a letter that came encrypted goes out with the answer. */
    @Test
    public void anAnswerThatCannotBeEncryptedQuotesNothing() throws Exception {
        post.put("INBOX", fromKarl(), "", java.time.Instant.now().plusSeconds(60));
        Desk desk = Carrier.desk(app);
        // the letter opens with Erika's key, but this account writes as somebody else
        desk.put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint())
                .withSender(new Account.Sender("Erika Muster", "anders@example.org", "localhost", office.port(), post.fingerprint(), "Erika")), Post.PASSWORD);
        desk.keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
        start();
        until("listed", () -> rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> app.getString(R.string.seal_opened).equals(text("seal-lock")));
        assertTrue("who signed is not known here", text("seal-proof").startsWith(app.getString(R.string.seal_unknown_key, "").substring(0, 20)));
        click("answer");
        until("asked", () -> Asking.last() != null);
        answer(android.content.DialogInterface.BUTTON_NEGATIVE);
        assertTrue("not written then", view0("send") == null);
        // which address it is about is said, and from there it is one step to the keys
        click("answer");
        until("asked again", () -> Asking.last() != null);
        String said = onMain(() -> ((android.widget.TextView) Asking.last().findViewById(android.R.id.message)).getText().toString());
        assertTrue(said, said.contains("anders@example.org"));
        answer(android.content.DialogInterface.BUTTON_NEUTRAL);
        until("the keys", () -> view0("keys-own-take") != null);
        click("keys-back");
        until("listed again", () -> view0("list") != null && rows() == 54);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened again", () -> app.getString(R.string.seal_opened).equals(text("seal-lock")));
        click("answer");
        until("asked once more", () -> Asking.last() != null);
        answer(android.content.DialogInterface.BUTTON_POSITIVE);
        until("writing", () -> view0("send") != null);
        assertEquals("Karl Beispiel <karl@example.org>", text("to"));
        assertFalse(text("text"), text("text").contains("Geheim"));
        until("nothing to protect it with", () -> view0("seals") != null && !view0("seals").isShown());
    }

    /** What is marked on the screen, in the order it stands there. */
    private List<String> marked() {
        return onMain(() -> {
            List<String> all = new java.util.ArrayList<>();
            marked(screen.findViewById(android.R.id.content), all);
            return all;
        });
    }

    private static void marked(View view, List<String> all) {
        if (view instanceof TextView words && words.getText() instanceof android.text.Spanned text) {
            android.text.style.BackgroundColorSpan[] hits = text.getSpans(0, text.length(), android.text.style.BackgroundColorSpan.class);
            java.util.Arrays.sort(hits, java.util.Comparator.comparingInt(text::getSpanStart));
            for (android.text.style.BackgroundColorSpan hit : hits) {
                all.add(text.subSequence(text.getSpanStart(hit), text.getSpanEnd(hit)).toString());
            }
        } else if (view instanceof android.view.ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                marked(group.getChildAt(i), all);
            }
        }
    }

    private int offered(String tag) {
        View all = view0(tag);
        return all == null ? -1 : ((android.view.ViewGroup) all).getChildCount();
    }

    /**
     * The system's own list for addresses filled every field that looked like one, and knew little. The fields
     * are of no kind for it now, and the app offers those one has written with, for the field one types in.
     */
    @Test
    public void addressesOneHasWrittenWithAreOfferedForTheFieldOneTypesIn() throws Exception {
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("writing", () -> view0("send") != null);
        for (String tag : List.of("to", "cc", "bcc", "subject", "text")) {
            assertEquals(tag, View.AUTOFILL_TYPE_NONE, view0(tag).getAutofillType());
        }
        EditText to = (EditText) view0("to");
        // those one has written with are gathered beside the screen: typed again until they are there
        until("offered", () -> { // asked on the screen's thread
            if (offered("offers-to") >= 1) {
                return true;
            }
            to.requestFocus();
            to.setText("ann");
            to.setSelection(3);
            return false;
        });
        StringBuilder words = new StringBuilder();
        collect(((android.view.ViewGroup) view0("offers-to")).getChildAt(0), words);
        assertTrue("the name and the whole address: " + words, words.toString().contains("Anna") && words.toString().contains("anna@example.org"));
        assertTrue(offered("offers-to") <= 4);
        by.runOnMainSync(() -> ((android.view.ViewGroup) view0("offers-to")).getChildAt(0).performClick());
        assertEquals("Anna <anna@example.org>, ", text("to"));
        assertEquals("only the field one typed in", "", text("cc"));
        assertEquals("", text("bcc"));
        assertEquals(0, offered("offers-to"));
        // a second one behind it; one's own address and a whole address are not offered
        by.runOnMainSync(() -> {
            to.append("an");
            to.setSelection(to.length());
        });
        until("offered again", () -> offered("offers-to") >= 1);
        by.runOnMainSync(() -> ((android.view.ViewGroup) view0("offers-to")).getChildAt(0).performClick());
        assertEquals("Anna <anna@example.org>, Anna <anna@example.org>, ", text("to"));
        by.runOnMainSync(() -> {
            to.setText("erika");
            to.setSelection(5);
        });
        by.waitForIdleSync();
        assertEquals("not oneself", 0, offered("offers-to"));
        // in another field, for that one
        EditText cc = (EditText) view0("cc");
        by.runOnMainSync(() -> {
            cc.requestFocus();
            cc.setText("ann");
            cc.setSelection(3);
        });
        until("offered there", () -> offered("offers-cc") >= 1);
        assertEquals("what is left behind offers nothing", 0, offered("offers-to"));
        by.runOnMainSync(() -> ((android.view.ViewGroup) view0("offers-cc")).getChildAt(0).performClick());
        assertEquals("Anna <anna@example.org>, ", text("cc"));
        assertEquals("erika", text("to"));
    }

    /** Nobody knows whether it went: it is said, kept as such, and not sent again without a question. */
    @Test
    public void whatMayHaveBeenSentIsNotSentAgainByItself() throws Exception {
        post.box("Sent", "\\Sent");
        office.hangsUpAtTheEnd = true;
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("writing", () -> view0("send") != null);
        type("to", "karl@example.org");
        type("subject", "Einmal");
        click("send");
        until("unsure", () -> app.getString(R.string.write_unsure_short).equals(text("status")));
        answer(android.content.DialogInterface.BUTTON_POSITIVE); // it was told
        int tried = (int) office.commands.stream().filter(one -> one.startsWith("MAIL FROM")).count();
        assertEquals(1, tried);
        until("kept as maybe sent", () -> kept() == 1 && Carrier.desk(app).drafts().all().get(0).wasSending());
        assertTrue(post.box("Sent").letters.isEmpty());

        click("send");
        answer(android.content.DialogInterface.BUTTON_NEGATIVE); // not again
        Thread.sleep(300);
        assertEquals(tried, office.commands.stream().filter(one -> one.startsWith("MAIL FROM")).count());
    }

    /** A server that takes nothing any more: the button to send is the one to stop, and it is said honestly what became of the letter. */
    @Test
    public void sendingCanBeStopped() throws Exception {
        post.box("Sent", "\\Sent");
        office.takesNothing = true;
        try {
            Carrier.desk(app).put(withSender(), Post.PASSWORD);
            start();
            until("listed", () -> rows() == 53);
            click("write");
            until("writing", () -> view0("send") != null);
            assertEquals(app.getString(R.string.write_send), text("send"));
            type("to", "karl@example.org");
            type("subject", "Halt");
            click("send");
            until("on its way", () -> office.commands.contains("DATA") && app.getString(R.string.write_stop).equals(text("send")));
            Thread.sleep(300);
            assertEquals(app.getString(R.string.write_sending), text("status"));
            click("send");
            // So small a letter was handed over whole before the server fell silent: nobody knows then, and that is said.
            until("said", () -> app.getString(R.string.write_unsure_short).equals(text("status")));
            answer(android.content.DialogInterface.BUTTON_POSITIVE);
            assertEquals("the button sends again", app.getString(R.string.write_send), text("send"));
            assertEquals(0, office.taken.size());
            assertTrue(post.box("Sent").letters.isEmpty());
        } finally {
            office.takesNothing = false;
        }
    }

    /** What is written is kept while it is written, offered after the app was ended, and can go to the server's drafts. */
    @Test
    public void whatIsWrittenSurvivesAndGoesToTheDrafts() throws Exception {
        Writing.keepAfter = 0;
        Carrier.desk(app).put(withSender(), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        by.runOnMainSync(() -> ((EditText) view0("search")).setText("Unterlagen"));
        until("found", () -> rows() == 1);
        by.runOnMainSync(() -> ((ListView) view0("list")).performItemClick(null, 0, 0));
        until("opened", () -> view0("forward") != null && view0("forward").isShown());
        click("forward");
        until("with what was attached", () -> view0("file") != null);
        assertEquals("Fwd: Unterlagen", text("subject"));
        type("to", "karl@example.org");
        type("text", "Zur Kenntnis.");
        until("kept", () -> kept() == 1 && Carrier.desk(app).drafts().all().get(0).draft().text().equals("Zur Kenntnis.")
                && Carrier.desk(app).drafts().all().get(0).draft().files().size() == 1);

        // The app is ended without a word.
        Activity before = screen;
        by.runOnMainSync(before::finish);
        until("ended", before::isDestroyed);
        Carrier.written = null; // with the process, what it remembered is gone; only what was kept is left
        Carrier.WRITING.clear();
        start();
        until("offered", () -> view0("unsent") != null);
        click("unsent");
        answer(android.content.DialogInterface.BUTTON_POSITIVE); // go on with it
        until("there again", () -> "Zur Kenntnis.".equals(text("text")) && view0("file") != null);
        assertEquals("karl@example.org", text("to"));

        click("back");
        answer(android.content.DialogInterface.BUTTON_POSITIVE); // save
        until("on the server", () -> post.boxes.containsKey("Drafts") && post.box("Drafts").letters.size() == 1);
        assertTrue(raw(newest("Drafts").raw).contains("Zur Kenntnis."));
        until("not here any more", () -> kept() == 0);
        until("the list again", () -> rows() >= 0);
        assertEquals(null, text("unsent"));
        assertTrue(office.taken.isEmpty());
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

    /** Whoever gives the address need not know the names of the servers. */
    @Test
    public void theServersOfAnAddressAreFound() throws Exception {
        java.util.List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        MainActivity.finder = address -> {
            asked.add(address);
            return address.endsWith("@example.org") ? new de.schliweb.carrier.core.Setup.Found("localhost", post.port(), Post.USER, "localhost", 465, true) : null;
        };
        start();
        until("form", () -> view0("connect") != null);
        by.runOnMainSync(() -> {
            ((EditText) view0("mailaddress")).setText("erika@nirgends.example");
            view0("mailaddress").requestFocus();
            view0("password").requestFocus();
        });
        until("nothing found is said", () -> text("said").equals(app.getString(R.string.account_found_none, "nirgends.example")));
        assertEquals("", text("host"));
        by.runOnMainSync(() -> {
            ((EditText) view0("mailaddress")).setText("erika@example.org");
            view0("mailaddress").requestFocus();
            view0("password").requestFocus();
        });
        until("found", () -> "localhost".equals(text("host")));
        assertEquals(String.valueOf(post.port()), text("port"));
        assertEquals(Post.USER, text("user"));
        assertEquals(app.getString(R.string.account_found_said, "example.org"), text("said"));
        // leaving the field once more asks nobody again
        by.runOnMainSync(() -> {
            view0("mailaddress").requestFocus();
            view0("password").requestFocus();
        });
        assertEquals(java.util.List.of("erika@nirgends.example", "erika@example.org"), asked);
    }

    /** Who reads from a server chosen by hand sends over that one, whatever the domain of the address names. */
    @Test
    public void aServerChosenByHandIsNotReplacedForSending() throws Exception {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        MainActivity.finder = address -> {
            asked.add(address);
            return new de.schliweb.carrier.core.Setup.Found(address.endsWith("@example.org") ? "imap.example.org" : "localhost", 993, address,
                    "smtp.example.org", 465, true);
        };
        Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint()), Post.PASSWORD);
        start();
        until("listed", () -> rows() == 53);
        click("write");
        until("asked how to send", () -> view0("check") != null);
        // its domain names imap.example.org, the account is at localhost
        leave("erika@example.org");
        until("asked", () -> asked.contains("erika@example.org"));
        until("answered", () -> text("said").isEmpty());
        assertEquals("localhost", text("senderhost"));
        // the domain's own server: then what it says about sending holds
        leave("erika@example.com");
        until("taken", () -> "smtp.example.org".equals(text("senderhost")));
        assertEquals(app.getString(R.string.account_found_said, "example.com"), text("said"));
    }

    /** Writes the address one sends from, and goes on to the next field. */
    private void leave(String address) {
        by.runOnMainSync(() -> {
            ((EditText) view0("address")).setText(address);
            view0("address").requestFocus();
            view0("sendername").requestFocus();
        });
    }

    private View view0(String tag) {
        return screen.findViewById(android.R.id.content).findViewWithTag(tag);
    }
}
