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
import java.util.List;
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
    private final Digest.Maker maker = letters -> letters.stream().map(Digest::of).toList();

    @Before
    public void open() throws Exception {
        post = new Post();
    }

    @After
    public void close() throws IOException {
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
            assertTrue(command, command.matches("CAPABILITY|AUTHENTICATE PLAIN|ENABLE QRESYNC|LIST .*|EXAMINE .*|IDLE"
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
        java.nio.file.Path trusted = folder.getRoot().toPath().resolve("trusted.p12");
        java.security.KeyStore store = java.security.KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("ca", post.certificate());
        try (var out = java.nio.file.Files.newOutputStream(trusted)) {
            store.store(out, "geheim".toCharArray());
        }
        Account none = post.account().withPin("");
        assertEquals(List.of(), assertThrows(Tls.Unknown.class, () -> Collector.check(none, Post.PASSWORD)).names());
        System.setProperty("javax.net.ssl.trustStore", trusted.toString());
        System.setProperty("javax.net.ssl.trustStorePassword", "geheim");
        try {
            Tls.Unknown wrong = assertThrows(Tls.Unknown.class, () -> Collector.check(none, Post.PASSWORD));
            assertEquals(List.of("mail.example.org"), wrong.names());
            assertEquals("mail.example.org", wrong.likely("example.org"));
            assertEquals("mail.example.org", wrong.likely("pop.example.org"));
            assertEquals("", wrong.likely("localhost"));
            assertEquals("", wrong.likely("other.org"));
            assertEquals("", wrong.likely("bank.org"));
            assertEquals(0, post.logins);
        } finally {
            System.clearProperty("javax.net.ssl.trustStore");
            System.clearProperty("javax.net.ssl.trustStorePassword");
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
}
