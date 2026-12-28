package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Collector.Doing;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class CollectorTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final byte[] key = new byte[32];
    private Post post;
    private Collector collector;
    private final List<Entry> news = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Digest.Maker maker = letters -> letters.stream().map(Digest::of).toList();

    @Before
    public void open() throws Exception {
        post = new Post();
    }

    @After
    public void close() throws IOException {
        Collector.again = 9 * 60_000;
        Collector.inboxEvery = 60_000;
        Collector.idle = 2 * 60_000;
        if (collector != null) {
            collector.close();
        }
        post.close();
    }

    private static String raw(int i) {
        return "From: Absender " + i + " <a" + i + "@example.org>\nTo: erika@example.org\nSubject: Betreff " + i + "\n\nText Nummer " + i + "\n";
    }

    private void put(String box, int from, int to) {
        for (int i = from; i <= to; i++) {
            post.put(box, raw(i), i % 2 == 0 ? "\\Seen" : "", Instant.ofEpochSecond(1_700_000_000L + i));
        }
    }

    private Collector start(String password) throws Exception {
        return start(password, post.account());
    }

    private Collector start(String password, Account account) throws Exception {
        if (collector != null) {
            collector.close();
        }
        collector = new Collector(account, password, folder.getRoot().toPath(), key, maker, new Collector.Listener() {
            @Override
            public void state(Collector.State state) {}

            @Override
            public void changed() {}

            @Override
            public void arrived(List<Entry> fresh) {
                news.addAll(fresh);
            }
        });
        collector.start();
        return collector;
    }

    private void until(String what, BooleanSupplier reached) throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            if (reached.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("did not happen: " + what + "; " + collector.state());
    }

    private void waiting() throws InterruptedException {
        until("waiting", () -> collector.state().doing() == Doing.WAITING);
    }

    private int number(String name) {
        return collector.shelf().folders().stream().filter(f -> f.name().equals(name)).findFirst().orElseThrow().number();
    }

    private void isTheSame() {
        for (var box : post.boxes.entrySet()) {
            assertEquals(box.getKey(), List.copyOf(box.getValue().letters.keySet()),
                    collector.shelf().list(number(box.getKey())).stream().map(Entry::uid).sorted().toList());
            box.getValue().letters.forEach((uid, kept) -> {
                Entry entry = collector.shelf().entry(number(box.getKey()), uid);
                assertEquals(kept.flags.contains("Seen"), entry.is(Entry.SEEN));
                assertTrue(new String(kept.raw, StandardCharsets.UTF_8).contains(entry.subject()));
            });
        }
    }

    private void everythingArrives(String abilities) throws Exception {
        post.abilities = abilities;
        put("INBOX", 1, 250);
        put("Gesendet", 1, 3);
        post.box("Gesendet", "\\Sent");
        post.box("&AMQ-rger/Alt");
        post.box("Alles", "\\All");
        post.boxes.remove("Alles");
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertEquals(List.of("INBOX", "Gesendet", "Ärger / Alt"),
                Collector.order(collector.shelf().folders()).stream().map(Shelf.Folder::shown).toList());
        assertEquals("Betreff 250", collector.shelf().list(number("INBOX")).get(0).subject());
        assertEquals("Text Nummer 250", collector.shelf().list(number("INBOX")).get(0).preview());
        assertEquals(125, collector.shelf().unread(number("INBOX")));

        // While nobody is there everything changes.
        collector.close();
        post.flag("INBOX", 1, "\\Seen");
        post.flag("INBOX", 2, "");
        post.take("INBOX", 3);
        post.take("INBOX", 250);
        put("INBOX", 251, 260);
        post.take("Gesendet", 1);
        post.commands.clear();
        start(Post.PASSWORD);
        waiting();
        isTheSame();

        // And the numbers.
        collector.close();
        post.renumber("INBOX");
        start(Post.PASSWORD);
        waiting();
        isTheSame();
    }

    @Test
    public void everythingArrivesWithQresync() throws Exception {
        everythingArrives("IMAP4rev1 AUTH=PLAIN IDLE ENABLE CONDSTORE QRESYNC");
    }

    @Test
    public void everythingArrivesWithCondstore() throws Exception {
        everythingArrives("IMAP4rev1 AUTH=PLAIN IDLE CONDSTORE");
    }

    @Test
    public void everythingArrivesFromAnOldServer() throws Exception {
        everythingArrives("IMAP4rev1");
    }

    /** A server that keeps count of changes, but does not tell them by itself: it is asked for them alone. */
    @Test
    public void onlyWhatChangedIsAskedForWhereTheServerKeepsCount() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE CONDSTORE MOVE UIDPLUS";
        put("INBOX", 1, 2000);
        start(Post.PASSWORD);
        waiting();
        collector.close();
        // Nothing but a mark has changed.
        post.flag("INBOX", 7, "\\Seen \\Flagged");
        post.commands.clear();
        long before = post.sent.get();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        long forAMark = post.sent.get() - before;
        assertTrue("a mark costs " + forAMark + " bytes", forAMark < 5_000);
        assertTrue(post.commands.toString(), post.commands.contains("UID FETCH 1:* (UID FLAGS RFC822.SIZE INTERNALDATE) (CHANGEDSINCE " + changedSince() + ")"));
        assertFalse("not every mark there is", post.commands.contains("UID FETCH 1:* (UID FLAGS RFC822.SIZE INTERNALDATE)"));
        collector.close();
        // Letters are gone, one is new, marks are other.
        post.take("INBOX", 3);
        post.take("INBOX", 2000);
        post.flag("INBOX", 8, "");
        post.flag("INBOX", 9, "\\Seen");
        put("INBOX", 2001, 2001);
        post.commands.clear();
        before = post.sent.get();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        long forMore = post.sent.get() - before;
        assertTrue(post.commands.toString(), post.commands.contains("UID SEARCH ALL"));
        assertFalse(post.commands.contains("UID FETCH 1:* (UID FLAGS RFC822.SIZE INTERNALDATE)"));
        assertTrue("with letters gone it costs " + forMore + " bytes", forMore < 30_000);
        System.out.println("CONDSTORE, 2000 letters: a mark " + forAMark + " bytes, letters gone " + forMore + " bytes");
    }

    /** A server that says with the list what the folders hold: only those with something new are opened. */
    @Test
    public void aFolderInWhichNothingChangedIsNotOpened() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE CONDSTORE LIST-STATUS MOVE UIDPLUS";
        put("INBOX", 1, 5);
        for (int i = 1; i <= 20; i++) {
            put("Ablage " + i, 1, 3);
        }
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        collector.close();
        post.flag("Ablage 7", 2, "\\Flagged");
        post.take("Ablage 9", 1);
        put("Ablage 11", 4, 4);
        post.commands.clear();
        long before = post.sent.get();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        System.out.println("LIST-STATUS, 21 folders, 3 changed: " + post.commands.size() + " commands, " + (post.sent.get() - before) + " bytes");
        List<String> opened = post.commands.stream().filter(one -> one.startsWith("EXAMINE ")).map(one -> one.split("\"")[1]).distinct().toList();
        assertEquals(post.commands.toString(), Set.of("INBOX", "Ablage 7", "Ablage 9", "Ablage 11"), Set.copyOf(opened));
        assertTrue(post.commands.contains("LIST \"\" \"*\" RETURN (STATUS (MESSAGES UIDVALIDITY HIGHESTMODSEQ))"));
    }

    private String changedSince() {
        return post.commands.stream().filter(one -> one.contains("CHANGEDSINCE")).findFirst().orElse("x)").replaceAll(".*CHANGEDSINCE (\\d+)\\).*", "$1");
    }

    @Test
    public void onlyWhatChangedIsFetched() throws Exception {
        put("INBOX", 1, 50);
        start(Post.PASSWORD);
        waiting();
        collector.close();
        post.commands.clear();
        put("INBOX", 51, 51);
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertTrue(post.commands.toString(), post.commands.stream().noneMatch(c -> c.contains("1:*") && !c.contains("51:*")));
        assertEquals(1, post.commands.stream().filter(c -> c.contains("BODY.PEEK")).count());
    }

    /** Collecting and opening letters: whatever changes something has to be asked for. */
    @Test
    public void readingChangesNothingThere() throws Exception {
        put("INBOX", 1, 5);
        start(Post.PASSWORD);
        waiting();
        for (Entry entry : collector.shelf().list(number("INBOX"))) {
            collector.letter(entry);
        }
        for (String command : post.commands) {
            assertTrue(command, command.matches("CAPABILITY|AUTHENTICATE PLAIN|COMPRESS DEFLATE|ENABLE QRESYNC|LIST .*|EXAMINE .*|IDLE"
                    + "|UID FETCH [0-9:*,]+ \\(UID (FLAGS RFC822.SIZE INTERNALDATE|BODY\\.PEEK\\[\\](<0\\.\\d+>)?)\\)"));
        }
        assertFalse(post.box("INBOX").letters.get(1L).flags.contains("Seen"));
    }

    @Test
    public void aNewLetterComesByItself() throws Exception {
        put("INBOX", 1, 2);
        start(Post.PASSWORD);
        waiting();
        put("INBOX", 3, 3);
        until("arrived", () -> collector.shelf().count(number("INBOX")) == 3);
        waiting();
        post.flag("INBOX", 3, "\\Seen");
        until("read", () -> collector.shelf().entry(number("INBOX"), 3).is(Entry.SEEN));
        // In another folder it is noticed when asked for.
        waiting();
        put("Neu", 1, 1);
        collector.refresh();
        until("folder", () -> collector.shelf().folders().size() == 2 && collector.shelf().count(number("Neu")) == 1);
    }

    @Test
    public void aFolderWithAStrangeNameKeepsNoOtherAway() throws Exception {
        put("INBOX", 1, 2);
        put("Alpha[x", 1, 3);
        post.bare.add("Alpha[x");
        put("Klingel\u0007", 1, 1);
        put("Zeile\rzwei", 1, 1); // this one cannot be asked for
        put("Zuletzt", 1, 1);
        start(Post.PASSWORD);
        waiting();
        assertEquals(1, post.logins);
        assertEquals(1, collector.shelf().count(number("Klingel\u0007")));
        assertEquals(2, collector.shelf().count(number("INBOX")));
        assertEquals(3, collector.shelf().count(number("Alpha[x")));
        assertEquals(1, collector.shelf().count(number("Zuletzt")));
    }

    @Test
    public void aLostConnectionComesBack() throws Exception {
        put("INBOX", 1, 2);
        start(Post.PASSWORD);
        waiting();
        assertEquals(1, post.logins);
        collector.letter(collector.shelf().list(number("INBOX")).get(0));
        post.cut();
        until("offline", () -> collector.state().doing() == Doing.OFFLINE);
        put("INBOX", 3, 3);
        // The line for reading was cut as well, and nobody notices.
        assertTrue(new String(collector.letter(collector.shelf().list(number("INBOX")).get(1)), StandardCharsets.UTF_8).contains("Betreff 1"));
        collector.refresh();
        until("back", () -> collector.shelf().count(number("INBOX")) == 3);
    }

    @Test
    public void aWrongPasswordIsTriedOnlyOnce() throws Exception {
        start("falsch");
        until("refused", () -> collector.state().doing() == Doing.LOGIN_REFUSED);
        Thread.sleep(300);
        assertEquals(1, post.logins);
        collector.tryAgain(Post.PASSWORD);
        waiting();
    }

    @Test
    public void onlyTheAcceptedCertificateIsGood() throws Exception {
        Account none = post.account().withPin("");
        Tls.Unknown unknown = assertThrows(Tls.Unknown.class, () -> Collector.check(none, Post.PASSWORD));
        assertEquals(post.fingerprint(), unknown.fingerprint());
        assertFalse(unknown.isChanged());
        Account other = post.account().withPin(post.fingerprint().replace('A', 'B').replace('0', '1'));
        assertTrue(assertThrows(Tls.Unknown.class, () -> Collector.check(other, Post.PASSWORD)).isChanged());
        assertEquals("no password was sent", 0, post.logins);
        Collector.check(post.account(), Post.PASSWORD);
    }

    /** An authority vouches for it, but for mail.example.org, and "localhost" was asked for. */
    @Test
    public void aWrongNameIsToldFromAnUnknownCertificate() throws Exception {
        java.security.KeyStore store = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        store.load(null, null);
        store.setCertificateEntry("ca", post.certificate());
        Account none = post.account().withPin("");
        assertEquals(List.of(), assertThrows(Tls.Unknown.class, () -> Collector.check(none, Post.PASSWORD)).names());
        Tls.authorities = store;
        try {
            Tls.Unknown wrong = assertThrows(Tls.Unknown.class, () -> Collector.check(none, Post.PASSWORD));
            assertEquals(List.of("mail.example.org"), wrong.names());
            assertEquals("mail.example.org", wrong.likely("example.org"));
            assertEquals("a neighbour may be somebody else", "", wrong.likely("pop.example.org"));
            assertEquals("mail.example.org", wrong.likely("imap.mail.example.org"));
            assertEquals("", wrong.likely("localhost"));
            assertEquals("", wrong.likely("other.org"));
            assertEquals("", wrong.likely("bank.org"));
            assertEquals(0, post.logins);
        } finally {
            Tls.authorities = null;
        }
    }

    @Test
    public void aLetterTheServerCannotReadKeepsNoOtherAway() throws Exception {
        put("INBOX", 1, 10);
        post.broken.add(5L);
        start(Post.PASSWORD);
        waiting();
        assertEquals(10, collector.shelf().count(number("INBOX")));
        assertTrue(collector.shelf().entry(number("INBOX"), 5).is(Entry.UNREADABLE));
        assertFalse(collector.shelf().entry(number("INBOX"), 6).is(Entry.UNREADABLE));
    }

    /** Where the server can, both sides press what they say; where it cannot, or will not, all goes on as before. */
    @Test
    public void whatIsSaidIsPressedWhereTheServerCan() throws Exception {
        long[] bytes = new long[2];
        for (int i = 0; i < 2; i++) {
            post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE CONDSTORE MOVE UIDPLUS" + (i == 0 ? "" : " COMPRESS=DEFLATE");
            post.boxes.clear();
            put("INBOX", 1, 300);
            folder.delete();
            folder.create();
            long before = post.sent.get();
            post.commands.clear();
            start(Post.PASSWORD);
            waiting();
            isTheSame();
            bytes[i] = post.sent.get() - before;
            assertEquals(i == 1, post.commands.contains("COMPRESS DEFLATE"));
            // and what comes while it waits is heard as well
            put("INBOX", 301, 301);
            until("heard while waiting", () -> collector.shelf().count(number("INBOX")) == 301);
            collector.close();
        }
        System.out.println("COMPRESS, 300 letters: " + bytes[1] + " instead of " + bytes[0] + " bytes");
        assertTrue(bytes[1] + " instead of " + bytes[0], bytes[1] < bytes[0] / 2);
    }

    /** Of a letter with a file the file is not fetched for the list; a long text still is, to its end. */
    @Test
    public void ofLargeLettersTheTextsComeAndNotTheFiles() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE CONDSTORE MOVE UIDPLUS"; // not pressed: the same letters over and over would be next to nothing
        String file = "QUJD".repeat(19) + "\r\n";
        for (int i = 1; i <= 20; i++) {
            post.put("INBOX", ("Subject: Mit Datei " + i + "\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\n\r\nSiehe Anhang " + i
                    + "\r\n--b\r\nContent-Type: application/pdf; name=a.pdf\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                    + file.repeat(5_000) + "--b--\r\n").getBytes(StandardCharsets.UTF_8), "", Instant.ofEpochSecond(1_700_000_000L + i));
        }
        post.put("INBOX", ("Subject: Lang\r\n\r\n" + "Zeile um Zeile steht hier.\r\n".repeat(5_000) + "Schlusswort\r\n")
                .getBytes(StandardCharsets.UTF_8), "", Instant.ofEpochSecond(1_700_000_100L));
        post.put("INBOX", ("Subject: Beides\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\nContent-Type: multipart/alternative; boundary=c\r\n\r\n"
                + "--c\r\n\r\n" + "Schlicht.\r\n".repeat(4_000) + "--c\r\nContent-Type: text/html\r\n\r\n" + "<p>Bunt.</p>\r\n".repeat(4_000)
                + "--c--\r\n--b\r\nContent-Type: application/zip; name=b.zip\r\nContent-Disposition: attachment\r\nContent-Transfer-Encoding: base64\r\n\r\n"
                + file.repeat(5_000) + "--b--\r\n").getBytes(StandardCharsets.UTF_8), "", Instant.ofEpochSecond(1_700_000_200L));
        long before = post.sent.get();
        start(Post.PASSWORD);
        waiting();
        long bytes = post.sent.get() - before;
        List<Entry> list = collector.shelf().list(number("INBOX"));
        assertEquals(22, list.size());
        assertEquals("Beides", list.get(0).subject());
        assertTrue(list.get(0).is(Entry.HAS_ATTACHMENTS));
        String both = collector.shelf().text(list.get(0));
        assertTrue(both.length() + " " + Digest.cut(both, 80), both.strip().endsWith("Bunt.") || both.strip().endsWith("Schlicht."));
        assertEquals("Lang", list.get(1).subject());
        assertFalse(list.get(1).is(Entry.HAS_ATTACHMENTS));
        String lang = collector.shelf().text(list.get(1));
        assertTrue("to its end: " + lang.length() + " " + lang.substring(Math.max(0, lang.length() - 60)), lang.strip().endsWith("Schlusswort"));
        for (Entry one : list.subList(2, 22)) {
            assertTrue(one.subject(), one.is(Entry.HAS_ATTACHMENTS));
            assertTrue(one.preview(), one.preview().startsWith("Siehe Anhang"));
            assertFalse(one.is(Entry.UNREADABLE));
        }
        System.out.println("pieces, 22 large letters: " + bytes + " bytes");
        assertTrue(bytes + " bytes", bytes < 700_000);
    }

    /** Head and text come as two pieces of one answer: together they may be more than either alone. */
    @Test
    public void aLetterWithAVeryLongTextAndALongHeadComes() throws Exception {
        String head = "Subject: Sehr lang\r\n" + ("X-Spur: " + "a".repeat(900) + "\r\n").repeat(40);
        for (int size : new int[] {70_000, 180_000, 250_000, 400_000}) {
            post.put("INBOX", (head + "\r\n" + "Zeile um Zeile steht hier.\r\n".repeat(size / 28) + "Schlusswort\r\n")
                    .getBytes(StandardCharsets.UTF_8), "", Instant.ofEpochSecond(1_700_000_000L + size));
        }
        post.put("INBOX", ("Subject: Mit Datei\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\n\r\n" + "Vorweg.\r\n".repeat(27_000)
                + "--b\r\nContent-Type: application/zip; name=a.zip\r\nContent-Transfer-Encoding: base64\r\n\r\n" + ("QUJD".repeat(19) + "\r\n").repeat(5_000)
                + "--b--\r\n").getBytes(StandardCharsets.UTF_8), "", Instant.ofEpochSecond(1_800_000_000L));
        start(Post.PASSWORD);
        waiting();
        List<Entry> list = collector.shelf().list(number("INBOX"));
        assertEquals(5, list.size());
        for (Entry one : list) {
            assertFalse(one.subject() + " " + one.size(), one.is(Entry.UNREADABLE));
            assertTrue(one.subject().startsWith("Sehr lang") || one.subject().equals("Mit Datei"));
        }
        assertTrue(list.get(0).is(Entry.HAS_ATTACHMENTS));
        assertEquals(1, post.logins);
    }

    @Test
    public void largeLettersComeInTheirFirstPieceAndWholeWhenOpened() throws Exception {
        byte[] raw = ("Subject: Dick\r\nContent-Type: multipart/mixed; boundary=b\r\n\r\n--b\r\n\r\nvorne\r\n--b\r\nContent-Type: a/b\r\n\r\n"
                + "x".repeat(2_000_000) + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8);
        post.put("INBOX", raw, "", Instant.now());
        start(Post.PASSWORD);
        waiting();
        Entry entry = collector.shelf().list(number("INBOX")).get(0);
        assertEquals("vorne", entry.preview());
        assertEquals(raw.length, entry.size());
        assertTrue(entry.is(Entry.HAS_ATTACHMENTS));
        assertArrayEquals(raw, collector.letter(entry));
        post.close();
        assertArrayEquals("kept here", raw, collector.letter(entry));
        assertEquals(2_000_000, Letter.open(raw).parts().get(0).content().length);
    }

    /** What a hostile server may say must neither break the app nor fill the memory. */
    @Test(timeout = 60_000)
    public void hostileAnswers() throws Exception {
        for (String answer : List.of("* CAPABILITY {99999999999}\r\n", "* CAPABILITY " + "(".repeat(100_000) + "\r\n",
                "* CAPABILITY {60000000}\r\nab", "* CAPABILITY )\r\n", "* CAPABILITY \"", "\r\n\r\n\r\n", "* ", "",
                "* CAPABILITY " + "a ".repeat(9_000_000))) {
            Imap.timeout = 1_000;
            try {
                talk(answer);
            } catch (IOException e) {
                // as it should be
            } finally {
                Imap.timeout = 60_000;
            }
        }
    }

    private static void talk(String answer) throws Exception {
        try (Post one = new Post()) {
            one.abilities = "X\r\n" + answer;
            Account account = one.account();
            try (Imap imap = new Imap("localhost", one.port(), account.pin(), Post.USER, Post.PASSWORD)) {
                imap.list();
            }
        }
    }

    // ---- Changing

    private List<Long> uids(String box) {
        return List.copyOf(post.box(box).letters.keySet());
    }

    private void settled() throws InterruptedException {
        until("the same", () -> {
            try {
                isTheSame();
                return true;
            } catch (AssertionError e) {
                return false;
            }
        });
    }

    private void lettersAreMoved(String abilities) throws Exception {
        post.abilities = abilities;
        put("INBOX", 1, 20);
        put("Trash", 1, 3);
        post.box("Trash", "\\Trash");
        post.flag("INBOX", 9, "\\Deleted"); // by another program: none of our business
        start(Post.PASSWORD);
        waiting();
        int inbox = number("INBOX");
        int trash = number("Trash");
        Entry before = collector.shelf().entry(inbox, 5);
        assertEquals(12, collector.shelf().unread(inbox) + collector.shelf().unread(trash));
        Collector.Moved moved = collector.move(inbox, List.of(5L, 6L, 7L, 12L), trash);
        assertEquals(List.of(4L, 5L, 6L, 7L), moved.uids().stream().sorted().toList());
        assertEquals("at once", 16, collector.shelf().count(inbox));
        assertEquals("still unread", 12, collector.shelf().unread(inbox) + collector.shelf().unread(trash));
        Entry there = collector.shelf().list(trash).stream().filter(e -> e.subject().equals("Betreff 5")).findFirst().orElseThrow();
        assertEquals(before.arrived(), there.arrived());
        assertEquals("Text Nummer 5", collector.shelf().text(there).strip());
        assertTrue(new String(collector.letter(there), StandardCharsets.UTF_8).contains("Betreff 5"));
        assertEquals(7, collector.shelf().find(Folded.terms("nummer"), () -> false).stream().filter(e -> e.folder() == trash).count());
        assertTrue("not deleted with them", uids("INBOX").contains(9L));
        settled();

        Collector.Moved back = collector.move(trash, moved.uids(), inbox);
        assertEquals(4, back.uids().size());
        assertEquals(3, uids("Trash").size());
        settled();
        // the same after starting anew, and after the server was asked
        start(Post.PASSWORD);
        assertEquals("Text Nummer 5", collector.shelf().text(collector.shelf().list(number("INBOX")).stream()
                .filter(e -> e.subject().equals("Betreff 5")).findFirst().orElseThrow()).strip());
        waiting();
        isTheSame();
        assertEquals(20, uids("INBOX").size());
        assertTrue(post.commands.stream().noneMatch(command -> command.equals("EXPUNGE") || command.startsWith("CLOSE")));
    }

    @Test
    public void lettersAreMovedWithMove() throws Exception {
        lettersAreMoved("IMAP4rev1 AUTH=PLAIN IDLE ENABLE CONDSTORE QRESYNC MOVE UIDPLUS");
    }

    @Test
    public void lettersAreMovedWithoutMove() throws Exception {
        lettersAreMoved("IMAP4rev1 AUTH=PLAIN IDLE UIDPLUS");
    }

    /** It could only delete everything marked, also what others have marked. */
    @Test
    public void whatCannotBeDoneWithoutHarmIsNotDone() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE";
        put("INBOX", 1, 3);
        put("Trash", 1, 1);
        start(Post.PASSWORD);
        waiting();
        assertThrows(Collector.CannotDo.class, () -> collector.move(number("INBOX"), List.of(1L), number("Trash")));
        assertThrows(Collector.CannotDo.class, () -> collector.delete(number("Trash"), List.of(1L)));
        assertThrows("only from the trash", IllegalArgumentException.class, () -> collector.delete(number("INBOX"), List.of(1L)));
        assertEquals(3, uids("INBOX").size());
        assertTrue(post.box("INBOX").letters.values().stream().noneMatch(one -> one.flags.contains("Deleted")));
        settled();
    }

    @Test
    public void onlyTheLettersNamedAreDeleted() throws Exception {
        put("INBOX", 1, 2);
        put("Papierkorb", 1, 1200);
        start(Post.PASSWORD);
        waiting();
        int trash = number("Papierkorb");
        List<Long> all = collector.shelf().list(trash).stream().map(Entry::uid).toList();
        post.take("Papierkorb", 7); // meanwhile, elsewhere
        post.flag("Papierkorb", 1, "\\Deleted");
        put("Papierkorb", 1201, 1201);
        collector.letter(collector.shelf().entry(trash, 2));
        collector.delete(trash, all.stream().filter(uid -> uid != 1 && uid != 600).toList());
        assertEquals("what came later or was not named is still there", List.of(1L, 600L, 1201L), uids("Papierkorb"));
        assertEquals(2, uids("INBOX").size());
        collector.refresh();
        settled();
        assertEquals("1:3,5,7:8", Imap.set(List.of(8L, 1L, 2L, 3L, 5L, 7L, 2L)));
        assertThrows(IOException.class, () -> Imap.set(List.of()));
    }

    @Test
    public void marksAreSetThere() throws Exception {
        put("INBOX", 1, 4);
        post.flag("INBOX", 1, "\\Flagged");
        start(Post.PASSWORD);
        waiting();
        int inbox = number("INBOX");
        collector.flag(inbox, List.of(1L, 3L), Entry.SEEN, true);
        assertEquals("\\Flagged \\Seen", post.box("INBOX").letters.get(1L).flags);
        assertEquals("at once", 0, collector.shelf().unread(inbox));
        assertTrue(collector.shelf().entry(inbox, 1).is(Entry.FLAGGED));
        collector.flag(inbox, List.of(2L), Entry.SEEN, false);
        collector.flag(inbox, List.of(2L), Entry.ANSWERED, true);
        assertEquals("\\Answered", post.box("INBOX").letters.get(2L).flags);
        assertEquals(1, collector.shelf().unread(inbox));
        settled();
    }

    /** Nobody knows then whether it was done; it is not done again, and the next look shows it. */
    @Test
    public void aLineThatBreaksInTheMiddle() throws Exception {
        put("INBOX", 1, 5);
        put("Trash", 1, 1);
        start(Post.PASSWORD);
        waiting();
        post.hangsUpAfter = "UID MOVE";
        assertThrows(IOException.class, () -> collector.move(number("INBOX"), List.of(1L, 2L), number("Trash")));
        post.hangsUpAfter = null;
        assertEquals(1, post.commands.stream().filter(command -> command.startsWith("UID MOVE")).count());
        settled();
        assertEquals(3, collector.shelf().count(number("INBOX")));
        assertEquals(3, collector.shelf().count(number("Trash")));
        // a line cut while nobody used it does not matter
        collector.flag(number("INBOX"), List.of(3L), Entry.SEEN, true);
        post.cut();
        collector.flag(number("INBOX"), List.of(3L), Entry.SEEN, false);
        assertEquals("", post.box("INBOX").letters.get(3L).flags);
    }

    /** After a backup was restored the same numbers are other letters. */
    @Test
    public void lettersWithNewNumbersAreNotMistaken() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN MOVE UIDPLUS"; // nobody tells
        put("INBOX", 1, 5);
        put("Trash", 1, 1);
        start(Post.PASSWORD);
        waiting();
        post.renumber("INBOX");
        assertThrows(Collector.NotToBeHad.class, () -> collector.move(number("INBOX"), List.of(1L), number("Trash")));
        assertEquals(5, uids("INBOX").size());
        settled();
    }

    @Test
    public void aTrashIsMade() throws Exception {
        post.delimiter = ".";
        put("INBOX", 1, 2);
        put("INBOX.Sent", 1, 1);
        start(Post.PASSWORD);
        waiting();
        Shelf.Folder trash = collector.make("trash");
        assertEquals("INBOX.Trash", trash.name());
        assertEquals("trash", trash.role());
        assertEquals(1, collector.move(number("INBOX"), List.of(1L), trash.number()).uids().size());
        assertEquals(1, uids("INBOX.Trash").size());
        settled();
    }

    /** The line for reading sees a folder as it was after its last command. */
    @Test
    public void aLetterThatHasJustComeCanBeOpened() throws Exception {
        put("INBOX", 1, 2);
        start(Post.PASSWORD);
        waiting();
        int inbox = number("INBOX");
        collector.letter(collector.shelf().entry(inbox, 1));
        put("INBOX", 3, 3);
        until("arrived", () -> collector.shelf().count(inbox) == 3);
        assertTrue(new String(collector.letter(collector.shelf().entry(inbox, 3)), StandardCharsets.UTF_8).contains("Betreff 3"));
    }

    @Test
    public void onlyWhatIsNewIsTold() throws Exception {
        for (String abilities : List.of(post.abilities, "IMAP4rev1 AUTH=PLAIN IDLE MOVE UIDPLUS")) {
            post.abilities = abilities;
            post.put("INBOX", raw(1), "", Instant.now());
            post.box("Sent", "\\Sent");
            start(Post.PASSWORD);
            waiting();
            news.clear();
            post.put("INBOX", raw(2), "\\Seen", Instant.now()); // read elsewhere already
            post.put("INBOX", raw(3), "", Instant.now().minusSeconds(3 * 86400)); // old, moved there
            post.put("Sent", raw(4), "", Instant.now());
            post.put("INBOX", raw(5), "", Instant.now());
            collector.refresh();
            settled();
            until("told", () -> !news.isEmpty());
            assertEquals(List.of("Betreff 5"), news.stream().map(Entry::subject).toList());
        }
    }

    @Test
    public void aDraftIsReplacedButNotLost() throws Exception {
        put("INBOX", 1, 1);
        start(Post.PASSWORD);
        waiting();
        Address me = new Address("", "erika@example.org");
        Draft draft = new Draft(me, List.of(), List.of(), List.of(), "Angefangen", "eins", "", List.of(), List.of());
        collector.saveDraft(draft, "<1@x>", Drafts.Spot.NONE);
        assertEquals("\\Draft \\Seen", post.box("Drafts").letters.get(1L).flags);
        until("here", () -> collector.folder("drafts") != null && collector.shelf().count(collector.folder("drafts").number()) == 1);
        Drafts.Spot spot = collector.spot(collector.shelf().list(collector.folder("drafts").number()).get(0));
        collector.saveDraft(draft, "<1@x>", spot);
        assertEquals(List.of(2L), uids("Drafts"));
        assertEquals("the one before", 1, uids("Trash").size());
        collector.dropDraft(spot); // gone already
        collector.dropDraft(new Drafts.Spot("INBOX", 1000, 1)); // no draft
        assertEquals(1, uids("INBOX").size());
        settled();
    }

    @Test
    public void foldersAreMade() throws Exception {
        put("INBOX", 1, 1);
        start(Post.PASSWORD);
        waiting();
        assertEquals("Ärger & Freude", collector.makeFolder(" Ärger & Freude ").shown());
        assertTrue(post.boxes.containsKey("&AMQ-rger &- Freude"));
        assertTrue(post.commands.contains("SUBSCRIBE \"&AMQ-rger &- Freude\""));
        for (String bad : List.of("", " ", "a/b", "a*", "50%", "a\"b", "a\nb")) {
            assertThrows(bad, Collector.BadName.class, () -> collector.makeFolder(bad));
        }
        assertThrows("there is one", IOException.class, () -> collector.makeFolder("Ärger & Freude"));
        assertEquals(2, post.boxes.size());
    }

    @Test
    public void aRenamedFolderKeepsItsLetters() throws Exception {
        put("INBOX", 1, 1);
        put("Alt/Garten", 1, 5);
        put("Alt/Garten/Rosen", 1, 2);
        put("Alt/Gartenzaun", 1, 1);
        start(Post.PASSWORD);
        waiting();
        int garden = number("Alt/Garten");
        int roses = number("Alt/Garten/Rosen");
        post.commands.clear();
        collector.renameFolder(garden, "Büro");
        assertEquals("Alt / Büro", collector.shelf().folder(garden).shown());
        assertEquals("Alt / Büro / Rosen", collector.shelf().folder(roses).shown());
        assertEquals(5, collector.shelf().count(garden));
        collector.refresh();
        until("looked", () -> post.commands.stream().filter(c -> c.startsWith("EXAMINE")).count() >= 4);
        waiting();
        settled();
        assertTrue("not fetched again", post.commands.stream().noneMatch(c -> c.contains("BODY.PEEK")));
        assertThrows(Collector.BadName.class, () -> collector.renameFolder(garden, "a/b"));
        assertThrows("there is one", IOException.class, () -> collector.renameFolder(garden, "Gartenzaun"));
        assertThrows(IllegalArgumentException.class, () -> collector.renameFolder(number("INBOX"), "x"));
        settled();
    }

    @Test
    public void aFolderGoesWithoutItsLetters() throws Exception {
        put("INBOX", 1, 1);
        put("Alt", 1, 700);
        put("Alt/Darin", 1, 1);
        post.box("Sent", "\\Sent");
        start(Post.PASSWORD);
        waiting();
        int old = number("Alt");
        assertThrows(Collector.HasFolders.class, () -> collector.deleteFolder(old));
        assertThrows(IllegalArgumentException.class, () -> collector.deleteFolder(number("Sent")));
        assertThrows(IllegalArgumentException.class, () -> collector.deleteFolder(number("INBOX")));
        assertEquals(700, uids("Alt").size());
        collector.deleteFolder(number("Alt/Darin"));
        put("Alt", 701, 702); // nobody here has seen them yet
        post.comingIn = 1;
        collector.deleteFolder(old);
        assertFalse(post.boxes.containsKey("Alt"));
        assertEquals("nothing went with it", 0, post.lost);
        assertEquals(704, uids("Trash").size());
        settled();
    }

    @Test
    public void aFolderThatDoesNotGetEmptyStays() throws Exception {
        put("INBOX", 1, 1);
        put("Alt", 1, 3);
        start(Post.PASSWORD);
        waiting();
        int old = number("Alt");
        post.comingIn = 100;
        assertThrows(Collector.NotEmpty.class, () -> collector.deleteFolder(old));
        post.comingIn = 0;
        post.hangsUpAfter = "UID MOVE";
        assertThrows(IOException.class, () -> collector.deleteFolder(old));
        post.hangsUpAfter = null;
        post.renumber("Alt"); // or another one by that name
        assertThrows(Collector.NotToBeHad.class, () -> collector.deleteFolder(old));
        assertTrue(post.boxes.containsKey("Alt"));
        assertEquals(0, post.lost);
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE";
        settled();
    }

    // ---- Found by the review of December 2026

    /** Dovecot does not say NO to a letter it cannot read: it hangs up. */
    @Test
    public void aLetterAtWhichTheServerHangsUpKeepsNoOtherAway() throws Exception {
        put("INBOX", 1, 250);
        put("Sent", 1, 3);
        post.deadly.add(120L);
        post.deadly.add(121L);
        start(Post.PASSWORD);
        waiting();
        isThere(250);
        assertTrue("logins " + post.logins, post.logins <= 7);
        assertTrue(collector.shelf().entry(number("INBOX"), 120).is(Entry.UNREADABLE));
        assertFalse(collector.shelf().entry(number("INBOX"), 119).is(Entry.UNREADABLE));
        assertEquals(3, collector.shelf().count(number("Sent")));
        settled();
    }

    /** The line may have broken twice for another reason: such a letter is not given up for good. */
    @Test
    public void aLetterAtWhichTheLineBrokeTwiceIsAskedForAgainLater() throws Exception {
        long before = Collector.hopelessFor;
        long again = Collector.again;
        Collector.hopelessFor = 2_000;
        Collector.again = 0;
        try {
            put("INBOX", 1, 10);
            post.deadly.add(4L);
            start(Post.PASSWORD);
            waiting();
            assertTrue(collector.shelf().entry(number("INBOX"), 4).is(Entry.UNREADABLE));
            post.deadly.clear(); // it was the net
            Thread.sleep(2_100);
            collector.refresh();
            until("it comes after all", () -> !collector.shelf().entry(number("INBOX"), 4).is(Entry.UNREADABLE));
            assertEquals("Betreff 4", collector.shelf().entry(number("INBOX"), 4).subject());
        } finally {
            Collector.hopelessFor = before;
            Collector.again = again;
        }
    }

    private void isThere(int count) {
        assertEquals(count, collector.shelf().count(number("INBOX")));
    }

    /** A router forgets a line that was quiet for long: nothing is closed, and nothing comes any more. */
    @Test
    public void aLineThatDiedWithoutAWordIsNoticedSoon() throws Exception {
        int before = Imap.timeout;
        Imap.timeout = 2000;
        Collector.idle = 300;
        try {
            put("INBOX", 1, 2);
            start(Post.PASSWORD);
            waiting();
            assertEquals(1, post.logins);
            post.dead.set(true);
            until("noticed", () -> collector.state().doing() == Doing.OFFLINE);
            put("INBOX", 3, 3);
            until("back", () -> collector.shelf().count(number("INBOX")) == 3);
            assertEquals(2, post.logins);
        } finally {
            Imap.timeout = before;
        }
    }

    /** A name that leads to several addresses: one that cannot be reached does not keep the others away. */
    @Test
    public void anAddressThatLeadsNowhereDoesNotKeepTheOthersAway() throws Exception {
        Tls.Resolver before = Tls.resolver;
        java.net.InetAddress nowhere = java.net.InetAddress.getByAddress("localhost", new byte[] {(byte) 240, 0, 0, 1});
        try {
            Tls.resolver = host -> {
                List<java.net.InetAddress> all = new ArrayList<>(List.of(nowhere));
                all.addAll(List.of(java.net.InetAddress.getAllByName(host)));
                return all.toArray(new java.net.InetAddress[0]);
            };
            Tls.connect("localhost", post.port(), post.fingerprint(), 2_000).close();
            put("INBOX", 1, 3);
            start(Post.PASSWORD);
            waiting();
            isTheSame();
            Tls.resolver = host -> new java.net.InetAddress[] {nowhere};
            try {
                Tls.connect("localhost", post.port(), post.fingerprint(), 2_000).close();
                org.junit.Assert.fail("reached what cannot be reached");
            } catch (java.io.IOException e) {
                // as it was with the first address alone
            }
        } finally {
            Tls.resolver = before;
        }
    }

    /** A short look, as Android allows it now and then, goes to the inbox alone; the rest comes when it is asked for. */
    @Test
    public void aShortLookGoesToTheInboxAlone() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE MOVE UIDPLUS"; // a server that makes nothing easier
        put("INBOX", 1, 5);
        for (int i = 1; i <= 12; i++) {
            put("Ablage " + i, 1, 2);
        }
        start(Post.PASSWORD);
        waiting();
        collector.close();
        put("INBOX", 6, 6);
        put("Ablage 3", 3, 3);
        post.commands.clear();
        start(Post.PASSWORD);
        waiting();
        int whole = post.commands.size();
        collector.close();
        put("INBOX", 7, 7);
        put("Ablage 4", 3, 3);
        post.commands.clear();
        Collector.brief = true;
        try {
            start(Post.PASSWORD);
        } finally {
            Collector.brief = false;
        }
        waiting();
        List<String> brief = List.copyOf(post.commands);
        assertEquals(7, collector.shelf().count(number("INBOX")));
        assertEquals("not yet", 2, collector.shelf().count(number("Ablage 4")));
        assertFalse(brief.toString(), brief.stream().anyMatch(one -> one.startsWith("LIST") || one.contains("Ablage")));
        System.out.println("a short look: " + brief.size() + " commands instead of " + whole);
        assertTrue(brief.size() + " instead of " + whole, brief.size() * 3 < whole);
        // a glance while it is open looks at the inbox again, and at nothing else
        post.commands.clear();
        collector.glance();
        until("looked", () -> post.commands.stream().filter(one -> one.startsWith("EXAMINE \"INBOX\"")).count() >= 1
                && collector.state().doing() == Doing.WAITING && post.commands.get(post.commands.size() - 1).equals("IDLE"));
        assertFalse(post.commands.toString(), post.commands.stream().anyMatch(one -> one.startsWith("LIST") || one.contains("Ablage")));
        collector.refresh();
        until("the rest when asked for", () -> collector.shelf().count(number("Ablage 4")) == 3);
        isTheSame();
    }

    /** The line letters are opened on is kept for a while. If it died meanwhile, nobody waits a minute for it. */
    @Test
    public void aLetterIsOpenedSoonThoughTheOldLineIsDead() throws Exception {
        long quiet = Collector.readingQuiet;
        int patience = Collector.readingPatience;
        int before = Imap.timeout;
        Collector.readingQuiet = -1; // also when both letters are asked for in the same millisecond
        Collector.readingPatience = 300;
        Imap.timeout = 20_000;
        try {
            put("INBOX", 1, 2);
            start(Post.PASSWORD);
            waiting();
            Entry one = collector.shelf().entry(number("INBOX"), 1);
            Entry two = collector.shelf().entry(number("INBOX"), 2);
            assertArrayEquals(post.boxes.get("INBOX").letters.get(1L).raw, collector.letter(one));
            int logins = post.logins;
            post.deafTo.set("UID FETCH 2 (UID BODY.PEEK[])");
            long start = System.nanoTime();
            assertArrayEquals(post.boxes.get("INBOX").letters.get(2L).raw, collector.letter(two));
            long took = (System.nanoTime() - start) / 1_000_000;
            assertTrue("it took " + took + " ms", took < 5_000);
            assertEquals("on a new line", logins + 1, post.logins);
        } finally {
            Collector.readingQuiet = quiet;
            Collector.readingPatience = patience;
            Imap.timeout = before;
        }
    }

    /** A large folder takes hours the first time. New letters do not wait for it. */
    @Test
    public void theInboxIsLookedAtWhileAnotherFolderIsFetched() throws Exception {
        Collector.inboxEvery = 0;
        put("INBOX", 1, 2);
        put("Archiv", 1, 300);
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        List<String> commands = List.copyOf(post.commands);
        List<Integer> opened = new ArrayList<>();
        for (int i = 0; i < commands.size(); i++) {
            if (commands.get(i).startsWith("EXAMINE \"Archiv\"")) {
                opened.add(i);
            }
        }
        assertTrue(commands.toString(), opened.size() > 1);
        int first = opened.get(0);
        int last = opened.get(opened.size() - 1);
        assertTrue("the inbox in between", commands.subList(first, last).stream().anyMatch(one -> one.startsWith("EXAMINE \"INBOX\"")));
        assertTrue("and then on with the folder", commands.subList(last, commands.size()).stream().anyMatch(one -> one.contains("BODY.PEEK")));
    }

    /** Some servers leave a letter out of their answer and say that all went well. It is there all the same. */
    @Test
    public void aLetterLeftOutWithoutAWordIsShownAndComesLater() throws Exception {
        put("INBOX", 1, 10);
        post.silent.add(5L);
        start(Post.PASSWORD);
        waiting();
        assertEquals(10, collector.shelf().count(number("INBOX")));
        assertTrue(collector.shelf().entry(number("INBOX"), 5).is(Entry.UNREADABLE));
        assertFalse(collector.shelf().entry(number("INBOX"), 6).is(Entry.UNREADABLE));
        post.silent.clear();
        Collector.again = 0;
        collector.close();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertFalse(collector.shelf().entry(number("INBOX"), 5).is(Entry.UNREADABLE));
    }

    @Test
    public void lettersNotHandedOutForAWhileComeLater() throws Exception {
        put("INBOX", 1, 20);
        post.isInTrouble = true;
        start(Post.PASSWORD);
        waiting();
        assertTrue(collector.shelf().list(number("INBOX")).stream().allMatch(e -> e.is(Entry.UNREADABLE)));
        post.isInTrouble = false;
        collector.close();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertTrue(collector.shelf().list(number("INBOX")).stream().noneMatch(e -> e.is(Entry.UNREADABLE)));
        // And without a new start, one at which it had hung up as well.
        post.isInTrouble = true;
        put("INBOX", 21, 22);
        collector.refresh();
        until("came", () -> collector.shelf().count(number("INBOX")) == 22);
        waiting();
        post.isInTrouble = false;
        Collector.again = 0;
        collector.close();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertTrue(collector.shelf().list(number("INBOX")).stream().noneMatch(e -> e.is(Entry.UNREADABLE)));
    }

    /** What is undone or deleted must be the letters that were meant, whatever their numbers mean by now. */
    @Test
    public void undoAfterNewNumbersTouchesNothing() throws Exception {
        put("INBOX", 1, 3);
        put("Trash", 11, 13);
        start(Post.PASSWORD);
        waiting();
        int trash = number("Trash");
        Collector.Moved moved = collector.move(number("INBOX"), List.of(1L), trash);
        waiting();
        post.renumber("Trash");
        collector.refresh();
        until("noticed", () -> collector.shelf().folder(trash) == null);
        waiting();
        assertThrows(Collector.NotToBeHad.class, () -> collector.move(moved.to(), moved.uids(), moved.from()));
        assertThrows(Collector.NotToBeHad.class, () -> collector.delete(trash, List.of(1L)));
        assertEquals(4, uids("Trash").size());
        assertEquals(2, uids("INBOX").size());
        // The folder is a new one for the shelf, and a slow device is still fetching it.
        until("fetched anew", () -> collector.shelf().count(number("Trash")) == 4);
        isTheSame();
    }

    /** The folder goes while its letters are being read: neither the fetching ends nor is anything thrown away. */
    @Test
    public void aFolderGoesWhileItsLettersCome() throws Exception {
        put("INBOX", 1, 5);
        put("Alt", 1, 150);
        var isIn = new java.util.concurrent.CountDownLatch(1);
        var goesOn = new java.util.concurrent.CountDownLatch(1);
        Digest.Maker usual = maker;
        maker = all -> {
            if (all.size() > 5) {
                isIn.countDown();
                try {
                    goesOn.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
            }
            return usual.digest(all);
        };
        start(Post.PASSWORD);
        isIn.await();
        collector.deleteFolder(number("Alt"));
        goesOn.countDown();
        until("goes on", () -> collector.state().doing() == Doing.WAITING);
        assertEquals(150, uids("Trash").size());
        collector.refresh();
        until("all", () -> collector.shelf().count(number("Trash")) == 150);
        waiting();
        maker = usual;
        collector.close();
        post.commands.clear();
        start(Post.PASSWORD);
        waiting();
        isTheSame();
        assertTrue("nothing was thrown away", post.commands.stream().noneMatch(c -> c.contains("BODY.PEEK")));
    }

    @Test
    public void renamedAndThenTheLineIsGone() throws Exception {
        put("INBOX", 1, 1);
        put("Alt", 1, 5);
        put("Alles/Trash", 1, 1);
        post.box("Alles/Trash", "\\Trash");
        put("Alles/x", 1, 1);
        post.box("Alles");
        start(Post.PASSWORD);
        waiting();
        assertThrows(Collector.HasSpecial.class, () -> collector.renameFolder(number("Alles"), "Neu"));
        int old = number("Alt");
        post.commands.clear();
        post.hangsUpAfter = "SUBSCRIBE";
        assertThrows(IOException.class, () -> collector.renameFolder(old, "Neu"));
        post.hangsUpAfter = null;
        assertEquals("Neu", collector.shelf().folder(old).name());
        until("shown", () -> collector.shelf().folder(old).shown().equals("Neu"));
        waiting();
        assertTrue(post.commands.stream().noneMatch(c -> c.contains("BODY.PEEK")));
        isTheSame();
    }

    /** Whoever deletes a letter does not want a copy of it to stay here. */
    @Test
    public void openedCopiesGoWithTheLetter() throws Exception {
        put("INBOX", 1, 3);
        put("Alt", 1, 1);
        start(Post.PASSWORD);
        waiting();
        collector.letter(collector.shelf().entry(number("INBOX"), 1));
        collector.letter(collector.shelf().entry(number("INBOX"), 2));
        collector.letter(collector.shelf().entry(number("Alt"), 1));
        assertEquals(3, opened());
        collector.move(number("INBOX"), List.of(1L), collector.make("trash").number());
        assertEquals(2, opened());
        post.take("INBOX", 2);
        until("noticed", () -> collector.shelf().count(number("INBOX")) == 1);
        assertEquals(1, opened());
        collector.deleteFolder(number("Alt"));
        assertEquals(0, opened());
    }

    private int opened() {
        return java.util.Objects.requireNonNull(folder.getRoot().toPath().resolve("opened").toFile().list()).length;
    }

    @Test
    public void aFolderDeletedElsewhereIsMadeAgain() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN MOVE UIDPLUS";
        put("INBOX", 1, 1);
        put("Drafts", 1, 1);
        start(Post.PASSWORD);
        waiting();
        post.boxes.remove("Drafts");
        Address me = new Address("", "erika@example.org");
        collector.saveDraft(new Draft(me, List.of(), List.of(), List.of(), "x", "eins", "", List.of(), List.of()), "<1@x>", Drafts.Spot.NONE);
        assertEquals(1, uids("Drafts").size());
        settled();
    }

    /** Versions before 1.4.0 have seen nothing of some letters: they are to be found as well. */
    @Test
    public void lettersOfAnOlderVersionAreReadAnew() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE UIDPLUS";
        put("INBOX", 1, 700);
        put("Gesendet", 1, 5);
        start(Post.PASSWORD);
        waiting();
        collector.close();
        try (Shelf shelf = Shelf.open(folder.getRoot().toPath(), key)) {
            for (Shelf.Folder one : shelf.folders()) {
                shelf.add(shelf.list(one.number()).stream().map(e -> new Shelf.Fresh(new Entry(e.folder(), e.uid(), e.arrived(), e.size(),
                        e.flags() & Entry.OF_SERVER, e.from(), e.to(), e.subject(), "", null), "")).toList());
            }
            assertEquals(0, shelf.find(Folded.terms("Nummer 77"), () -> false).size());
        }
        collector = null;
        news.clear();
        start(Post.PASSWORD);
        until("read", () -> collector.shelf().folders().stream().allMatch(f -> collector.shelf().list(f.number()).stream().allMatch(e -> e.is(Entry.READ_WELL))));
        waiting();
        isTheSame();
        for (Shelf.Folder one : collector.shelf().folders()) {
            assertTrue(collector.shelf().list(one.number()).stream().noneMatch(e -> e.preview().isEmpty()));
        }
        assertEquals(1, collector.shelf().find(Folded.terms("Nummer 77"), () -> false).stream().filter(e -> e.uid() == 77).count());
        assertEquals("none of them is new", 0, news.size());
        post.commands.clear();
        start(Post.PASSWORD);
        waiting();
        assertTrue("once only: " + post.commands, post.commands.stream().noneMatch(c -> c.contains("BODY")));
        settled();
    }
}
