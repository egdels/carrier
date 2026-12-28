package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SendTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private static final Address ME = new Address("Erika Müller", "erika@example.org");
    private Post post;
    private Office office;

    @Before
    public void open() throws Exception {
        post = new Post();
        office = new Office();
    }

    @After
    public void close() throws IOException {
        post.close();
        office.close();
    }

    private Account account() throws Exception {
        return post.account().withSender(new Account.Sender(ME.name(), ME.address(), "localhost", office.port(), post.fingerprint()));
    }

    private static Draft draft(String to, String subject, String text, Draft.File... files) {
        return new Draft(ME, Draft.addresses(to), List.of(), List.of(), subject, text, "", List.of(), List.of(files));
    }

    private static Letter.Opened opened(Draft draft) {
        byte[] raw = draft.message(Draft.newId(ME), Instant.EPOCH, false);
        int length = 0;
        for (int i = 0; i < raw.length; i++) {
            assertTrue("ASCII only", raw[i] > 0);
            length = raw[i] == '\n' ? 0 : length + 1;
            assertTrue("no long lines", length <= 200);
            assertTrue("CR and LF only together", raw[i] != '\n' || raw[i - 1] == '\r');
            assertTrue("CR and LF only together", raw[i] != '\r' || raw[i + 1] == '\n');
        }
        return Letter.open(raw);
    }

    @Test
    public void whatIsWrittenArrives() {
        byte[] content = new byte[100_000];
        new Random(1).nextBytes(content);
        String text = "Grüße aus Köln = schön \n.\n..zwei\nFrom hier\nhinten Platz   \n\n" + "sehr langes Wort ".repeat(50) + "\n👩‍💻 Ende";
        String subject = "Überweisung für März: " + "👍 größer ".repeat(12);
        Letter.Opened opened = opened(new Draft(ME, Draft.addresses("\"Böll, J.\" <j@example.org>, k@bücher.example"),
                List.of(new Address("Karl \"der\\Große", "c@example.org")), List.of(new Address("", "geheim@example.org")), subject, text,
                "<a@b>", List.of("<x@y>", "<a@b>"), List.of(new Draft.File("../Übersicht für " + "sehr ".repeat(30) + "lang.pdf", "application/pdf", content),
                        new Draft.File("a\"b.txt", "multipart/mixed", new byte[0]))));
        Letter letter = opened.letter();
        assertEquals(subject.strip(), letter.subject());
        assertEquals(List.of(ME), letter.from());
        assertEquals("[Böll, J. <j@example.org>, k@xn--bcher-kva.example]", letter.to().toString());
        assertEquals("Karl \"der\\Große", letter.cc().get(0).name());
        assertEquals(text, letter.blocks().stream().map(Block::text).reduce((a, b) -> a + "\n" + b).orElseThrow().replaceAll("\n$", ""));
        assertEquals(List.of("<x@y>", "<a@b>"), letter.references());
        assertTrue(letter.attachments().get(0).name(), letter.attachments().get(0).name().contains("bersicht für sehr"));
        assertArrayEquals(content, opened.content(0));
        assertEquals("application/octet-stream", letter.attachments().get(1).type());
        String raw = new String(new Draft(ME, List.of(ME), List.of(), List.of(new Address("", "geheim@example.org")), "", "", "", List.of(), List.of())
                .message(Draft.newId(ME), Instant.EPOCH, false), StandardCharsets.US_ASCII);
        assertFalse("nobody sees who else gets it", raw.contains("geheim"));
        assertTrue(raw.contains("Date: Thu, 1 Jan 1970 00:00:00 +0000\r\n"));
    }

    /** Nothing a stranger writes may add a header or a recipient to an answer. */
    @Test
    public void nothingIsSmuggledIn() {
        Letter hostile = Letter.open(("From: =?utf-8?Q?x=0D=0ABcc:_y@evil.example?= <a@example.org>\r\nReply-To: <a@example.org>\r\nMessage-ID: <a b>\r\n <ok@x>\r\n"
                + "References: <r1@x> junk <r2\u0001@x>\r\nSubject: =?utf-8?Q?a=0D=0ABcc:_z@evil.example=0D=0A=0D=0Atext?=\r\n\r\nHallo\r\n.\r\nQUIT").getBytes(StandardCharsets.UTF_8)).letter();
        Draft answer = Draft.answer(hostile, ME, true, "schrieb\r\nBcc: q@evil.example");
        String raw = new String(answer.message(Draft.newId(ME), Instant.now(), false), StandardCharsets.US_ASCII);
        String head = raw.substring(0, raw.indexOf("\r\n\r\n"));
        assertFalse(head, head.toLowerCase(java.util.Locale.ROOT).contains("\nbcc"));
        assertTrue(head, head.contains("In-Reply-To: <ok@x>"));
        assertEquals(List.of("a@example.org"), answer.recipients());
        for (String bad : List.of("a@b>\r\nRCPT TO:<c@d", "a b@c", "@x", "a@", "a@b c", "ä@example.org", "a@-x.example", "a@b..c", "a<b@c")) {
            assertFalse(bad, Draft.isGood(new Address("", bad)));
        }
        for (String good : List.of("a@b", "a.b+c@example.org", "o'neil@example.org", "a@münchen.example")) {
            assertTrue(good, Draft.isGood(new Address("", good)));
        }
        assertFalse(Draft.addresses("nur ein Name").stream().allMatch(Draft::isGood));
    }

    @Test
    public void answersGoWhereTheyBelong() {
        String head = "From: Karl <karl@example.org>\r\nTo: Erika <ERIKA@example.org>, b@example.org, \"C, D\" <c@example.org>\r\nCc: karl@example.org, d@example.org\r\n"
                + "Subject: Termin\r\nMessage-ID: <2@x>\r\nReferences: <1@x>\r\n";
        String body = "\r\nPasst es?\r\n> alt\r\n";
        Letter letter = Letter.open((head + body).getBytes(StandardCharsets.UTF_8)).letter();
        Draft one = Draft.answer(letter, ME, false, "Karl schrieb:");
        assertEquals("[Karl <karl@example.org>]", one.to().toString());
        assertEquals(List.of(), one.cc());
        assertEquals("Re: Termin", one.subject());
        assertEquals("\n\nKarl schrieb:\n> Passt es?\n>> alt\n", one.text());
        assertEquals("<2@x>", one.answered());
        assertEquals(List.of("<1@x>", "<2@x>"), one.references());
        Draft all = Draft.answer(letter, ME, true, "");
        assertEquals("[b@example.org, C, D <c@example.org>, d@example.org]", all.cc().toString());
        assertEquals(all.cc(), Draft.addresses(Draft.written(all.cc())));
        Letter list = Letter.open((head + "Reply-To: liste@example.org\r\n" + body).getBytes(StandardCharsets.UTF_8)).letter();
        assertEquals("[liste@example.org]", Draft.answer(list, ME, false, "").to().toString());
        Letter mine = Letter.open(("From: erika@example.org\r\nTo: karl@example.org\r\nSubject: AW: x" + "\r\n" + body).getBytes(StandardCharsets.UTF_8)).letter();
        assertEquals("[karl@example.org]", Draft.answer(mine, ME, false, "").to().toString());
        assertEquals("AW: x", Draft.answer(mine, ME, false, "").subject());
        assertEquals("Fwd: Termin", Draft.forward(letter, ME, "Von: Karl").subject());
        assertEquals(List.of(), Draft.forward(letter, ME, "").to());
    }

    /** Who has several addresses answers from the one that was written to, and gets no copy at any of them. */
    @Test
    public void anAnswerComesFromTheAddressThatWasWrittenTo() throws Exception {
        Account.Sender sender = new Account.Sender(ME.name(), ME.address(), "localhost", 465, "", "", "",
                List.of("Verein@example.org", "erika@example.org", "e.mueller@example.net"));
        assertEquals(List.of("erika@example.org", "Verein@example.org", "e.mueller@example.net"), sender.addresses());
        assertTrue(sender.isOwn(" verein@EXAMPLE.org "));
        assertFalse(sender.isOwn("karl@example.org"));
        assertEquals(new Address(ME.name(), "Verein@example.org"), sender.from("verein@example.org"));
        assertEquals(ME, sender.from("karl@example.org"));
        Letter letter = Letter.open(("From: Karl <karl@example.org>\r\nTo: b@example.org, verein@example.org\r\n"
                + "Cc: E.Mueller@example.net, erika@example.org, d@example.org\r\nSubject: Termin\r\n\r\nPasst es?\r\n").getBytes(StandardCharsets.UTF_8)).letter();
        Address me = sender.answering(letter);
        assertEquals(new Address(ME.name(), "Verein@example.org"), me);
        Draft all = Draft.answer(letter, me, true, "", sender.addresses());
        assertEquals(me, all.from());
        assertEquals("[Karl <karl@example.org>]", all.to().toString());
        assertEquals("[b@example.org, d@example.org]", all.cc().toString());
        // a letter of one's own, written from another address: it goes on from there
        Letter mine = Letter.open("From: e.mueller@example.net\r\nTo: karl@example.org\r\nSubject: x\r\n\r\ny\r\n".getBytes(StandardCharsets.UTF_8)).letter();
        assertEquals("e.mueller@example.net", sender.answering(mine).address());
        assertEquals("[karl@example.org]", Draft.answer(mine, sender.answering(mine), true, "", sender.addresses()).to().toString());
        // to none of them: from the usual one
        Letter other = Letter.open("From: karl@example.org\r\nTo: liste@example.org\r\nSubject: x\r\n\r\ny\r\n".getBytes(StandardCharsets.UTF_8)).letter();
        assertEquals(ME, sender.answering(other));
    }

    /** The server is told the address the letter is written from, and only an address of this account. */
    @Test
    public void aLetterGoesOutFromTheAddressItIsWrittenFrom() throws Exception {
        post.box("Sent Items");
        Account own = post.account().withSender(new Account.Sender(ME.name(), ME.address(), "localhost", office.port(), post.fingerprint(), "", "",
                List.of("verein@example.org")));
        try (Collector collector = new Collector(own, Post.PASSWORD, folder.newFolder().toPath(), new byte[32],
                letters -> letters.stream().map(Digest::of).toList(), new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {}

                    @Override
                    public void changed() {}
                })) {
            collector.start();
            until(() -> collector.state().doing() == Collector.Doing.WAITING);
            Address club = own.sender().from("verein@example.org");
            collector.send(new Draft(club, Draft.addresses("b@example.org"), List.of(), List.of(), "Vom Verein", "Hallo", "", List.of(), List.of()),
                    Draft.newId(club));
            assertEquals("verein@example.org", office.taken.get(0).from());
            assertTrue(new String(office.taken.get(0).raw(), StandardCharsets.UTF_8).contains("<verein@example.org>"));
            int before = office.commands.size();
            Address strange = new Address("Erika Müller", "chef@example.com");
            IOException none = org.junit.Assert.assertThrows(IOException.class, () -> collector.send(
                    new Draft(strange, Draft.addresses("b@example.org"), List.of(), List.of(), "x", "y", "", List.of(), List.of()), Draft.newId(strange)));
            assertEquals("not an address of this account", none.getMessage());
            assertEquals("nobody was asked", before, office.commands.size());
            assertEquals(1, office.taken.size());
        }
    }

    /** The copy is written like the letter: a server that takes none of it must not hold the window for ever. */
    @Test
    public void aCopyTheServerDoesNotTakeIsGivenUpAndCanBeStopped() throws Exception {
        office.abilities = "AUTH PLAIN"; // no limit for the size
        post.put("INBOX", "Subject: x\n\nx", "", Instant.now());
        post.box("Sent Items");
        byte[] much = new byte[20_000_000]; // more than the system keeps on the way
        new java.util.Random(1).nextBytes(much);
        int before = Imap.timeout;
        try (Collector collector = new Collector(account(), Post.PASSWORD, folder.newFolder().toPath(), new byte[32],
                letters -> letters.stream().map(Digest::of).toList(), new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {}

                    @Override
                    public void changed() {}
                })) {
            collector.start();
            until(() -> collector.state().doing() == Collector.Doing.WAITING);
            Draft draft = new Draft(ME, Draft.addresses("a@example.org"), List.of(), List.of(), "Viel", "Text", "", List.of(),
                    List.of(new Draft.File("viel.bin", "application/octet-stream", much)));
            post.takesNothing = true;
            // Nobody says stop: it is given up when nothing moves for as long as an answer may take.
            Imap.timeout = 400;
            String first = Draft.newId(ME);
            long start = System.nanoTime();
            Collector.NoCopy given = assertThrows(Collector.NoCopy.class, () -> collector.send(draft, first));
            assertTrue(String.valueOf(given.getCause()), given.getCause() instanceof java.net.SocketTimeoutException);
            assertTrue("soon", System.nanoTime() - start < 30_000_000_000L);
            assertEquals("sent all the same", 1, office.taken.size());
            // Somebody says stop while the copy hangs.
            Imap.timeout = 600_000;
            String second = Draft.newId(ME);
            int appends = (int) post.commands.stream().filter(c -> c.startsWith("APPEND")).count();
            Thread stopping = new Thread(() -> {
                try {
                    until(() -> post.commands.stream().filter(c -> c.startsWith("APPEND")).count() > appends);
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    return;
                }
                collector.stopSending(second);
            });
            stopping.start();
            start = System.nanoTime();
            assertThrows(Collector.NoCopy.class, () -> collector.send(draft, second));
            assertTrue("at once", System.nanoTime() - start < 30_000_000_000L);
            assertEquals(2, office.taken.size());
            stopping.join();
            assertEquals(0, post.box("Sent Items").letters.size());
        } finally {
            Imap.timeout = before;
            post.takesNothing = false;
        }
    }

    /** Some programs know a file's name only from the old place for it, beside its kind. */
    @Test
    public void aFileIsNamedInTheOldPlaceAsWell() throws Exception {
        String long1 = "Übersicht der Kosten für das dritte Quartal, vorläufige Fassung mit Anmerkungen.pdf";
        Draft draft = new Draft(ME, List.of(ME), List.of(), List.of(), "x", "x", "", List.of(),
                List.of(new Draft.File(long1, "application/pdf", new byte[10]), new Draft.File("a b c.txt", "text/plain", "x".getBytes(StandardCharsets.UTF_8)),
                        new Draft.File("einfach.txt", "text/plain", "x".getBytes(StandardCharsets.UTF_8))));
        String raw = new String(draft.message(Draft.newId(ME), Instant.EPOCH, false), StandardCharsets.US_ASCII);
        assertTrue(raw, raw.contains("Content-Type: application/pdf;\r\n name=\"=?utf-8?B?"));
        assertTrue(raw, raw.contains("Content-Type: text/plain; charset=utf-8;\r\n name=\"a b c.txt\""));
        assertTrue(raw, raw.contains(" name=\"einfach.txt\""));
        for (String line : raw.substring(0, raw.lastIndexOf("Content-Transfer-Encoding: base64")).split("\r\n")) {
            assertTrue(line, line.length() <= 76);
        }
        // Read without the newer place, as such a program does.
        String old = raw.replaceAll("Content-Disposition: attachment;(\r\n [^\r]*)+", "Content-Disposition: attachment");
        assertFalse(old.contains("filename"));
        Letter letter = Letter.open(old.getBytes(StandardCharsets.US_ASCII)).letter();
        assertEquals(List.of(long1, "a b c.txt", "einfach.txt"), letter.attachments().stream().map(Letter.Attachment::name).toList());
        assertEquals(List.of(long1, "a b c.txt", "einfach.txt"),
                Letter.open(raw.getBytes(StandardCharsets.US_ASCII)).letter().attachments().stream().map(Letter.Attachment::name).toList());
    }

    private void whole(String abilities) throws Exception {
        office.abilities = abilities;
        post.put("INBOX", "Subject: x\n\nx", "", Instant.now());
        post.box("Sent Items");
        try (Collector collector = new Collector(account(), Post.PASSWORD, folder.newFolder().toPath(), new byte[32],
                letters -> letters.stream().map(Digest::of).toList(), new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {}

                    @Override
                    public void changed() {}
                })) {
            collector.start();
            until(() -> collector.state().doing() == Collector.Doing.WAITING);
            Draft draft = new Draft(ME, Draft.addresses("a@example.org, b@example.org"), List.of(), Draft.addresses("zoe@example.org, A@example.org"), "Hallo",
                    ".\nText", "", List.of(), List.of());
            String id = Draft.newId(ME);
            collector.send(draft, id);
            assertEquals(1, office.taken.size());
            assertEquals("erika@example.org", office.taken.get(0).from());
            assertEquals(List.of("a@example.org", "b@example.org", "zoe@example.org", "A@example.org"), office.taken.get(0).to());
            assertEquals(".\nText\n", Block.text(Letter.open(office.taken.get(0).raw()).letter().blocks()));
            assertFalse(new String(office.taken.get(0).raw(), StandardCharsets.US_ASCII).contains("zoe@example.org"));
            Post.Kept copy = post.box("Sent Items").letters.get(1L);
            assertEquals("\\Seen", copy.flags);
            assertTrue(new String(copy.raw, StandardCharsets.US_ASCII).contains("Bcc: zoe@example.org"));
            assertTrue(new String(copy.raw, StandardCharsets.US_ASCII).contains(id));
            Shelf.Folder sent = collector.shelf().folders().stream().filter(f -> f.role().equals("sent")).findFirst().orElseThrow();
            until(() -> collector.shelf().count(sent.number()) == 1);
            assertEquals("only added", 1, post.box("INBOX").letters.size());
            assertEquals(1, post.commands.stream().filter(c -> c.startsWith("APPEND")).count());

            post.hangsUpAfter = "CAPABILITY"; // nobody gets in there any more
            Collector.NoCopy noCopy = assertThrows(Collector.NoCopy.class, () -> collector.send(draft, id));
            assertFalse(noCopy.hasNoFolder());
            assertEquals("sent all the same, once", 2, office.taken.size());
            post.hangsUpAfter = null;
            post.boxes.remove("Sent Items"); // deleted elsewhere: then another one is made
            collector.copy(draft, id);
            assertEquals(1, post.box("Sent").letters.size());
            assertEquals("only the copy", 2, office.taken.size());
        }
    }

    private static void until(java.util.function.BooleanSupplier reached) throws InterruptedException {
        for (int i = 0; i < 1000 && !reached.getAsBoolean(); i++) {
            Thread.sleep(20);
        }
        assertTrue(reached.getAsBoolean());
    }

    /** A server for sending may know its users by other names and passwords than the one for reading. */
    @Test
    public void theServerForSendingMayHaveALoginOfItsOwn() throws Exception {
        office.letsIn = "versand";
        office.withPassword = "ein anderes";
        post.box("Sent Items");
        Account own = account().withSender(new Account.Sender(ME.name(), ME.address(), "localhost", office.port(), post.fingerprint(), "", "versand"));
        assertEquals(own.sender(), own.sender().withPin(post.fingerprint()));
        org.junit.Assert.assertThrows(Imap.LoginRefused.class, () -> Smtp.check(own, Post.PASSWORD));
        org.junit.Assert.assertThrows(Imap.LoginRefused.class, () -> Smtp.check(account(), Post.PASSWORD));
        Smtp.check(own, "ein anderes");
        try (Collector collector = new Collector(own, Post.PASSWORD, folder.newFolder().toPath(), new byte[32],
                letters -> letters.stream().map(Digest::of).toList(), new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {}

                    @Override
                    public void changed() {}
                })) {
            collector.start();
            until(() -> collector.state().doing() == Collector.Doing.WAITING);
            Draft draft = draft("b@example.org", "Eigener Zugang", "Hallo");
            int before = office.commands.size();
            IOException none = org.junit.Assert.assertThrows(IOException.class, () -> collector.send(draft, Draft.newId(ME)));
            assertEquals("the password for reading is not tried there", "no password", none.getMessage());
            assertEquals("nobody was asked", before, office.commands.size());
            collector.setSendPassword("ein anderes");
            collector.send(draft, Draft.newId(ME));
            assertEquals(1, office.taken.size());
            // back to the login for reading: the other password is not used any more
            collector.setSender(account().sender());
            org.junit.Assert.assertThrows(Imap.LoginRefused.class, () -> collector.send(draft, Draft.newId(ME)));
            assertEquals(1, office.taken.size());
        }
    }

    @Test
    public void aLetterIsSentAndKept() throws Exception {
        whole("SIZE 1000000|AUTH PLAIN LOGIN");
    }

    @Test
    public void aLetterIsSentWithTheOldLogin() throws Exception {
        whole("AUTH LOGIN");
    }

    @Test
    public void toAllOrToNobody() throws Exception {
        office.unknown.add("weg@example.org");
        byte[] message = draft("a@b", "x", "x").message(Draft.newId(ME), Instant.now(), false);
        Smtp.Refused refused = assertThrows(Smtp.Refused.class,
                () -> Smtp.send(account(), Post.PASSWORD, List.of("a@example.org", "weg@example.org"), message));
        assertEquals("weg@example.org", refused.recipient());
        assertTrue(refused.getMessage(), refused.getMessage().contains("Recipient address rejected"));
        Smtp.TooLarge large = assertThrows(Smtp.TooLarge.class,
                () -> Smtp.send(account(), Post.PASSWORD, List.of("a@example.org"), new byte[1_000_001]));
        assertEquals(1_000_000, large.most());
        assertTrue(Collector.isLoginRefused(assertThrows(IOException.class, () -> Smtp.check(account(), "falsch"))));
        assertThrows(IOException.class, () -> Smtp.send(account(), Post.PASSWORD, List.of("a@b>\r\nRCPT TO:<c@d"), message));
        assertEquals(0, office.taken.size());
        Smtp.check(account(), Post.PASSWORD);
    }

    /** The two are told apart: one may be sent again without a thought, the other not. */
    @Test
    public void aBrokenLineBeforeAndAfterTheEnd() throws Exception {
        // More than the system keeps on the way: a letter that fits in there can be handed over as a whole before the
        // broken line is noticed, and then nobody knows.
        byte[] large = new byte[30_000_000];
        java.util.Arrays.fill(large, (byte) 'x');
        large[1] = '\r'; // the server goes after the first line
        large[2] = '\n';
        office.abilities = "AUTH PLAIN"; // no limit for the size
        office.hangsUpInBetween = true;
        IOException before = assertThrows(IOException.class, () -> Smtp.send(account(), Post.PASSWORD, List.of("a@b"), large));
        office.hangsUpInBetween = false;
        assertEquals(0, office.taken.size());
        assertFalse(before instanceof Smtp.Unsure);
        byte[] message = draft("a@b", "x", "x").message(Draft.newId(ME), Instant.now(), false);
        office.hangsUpAtTheEnd = true;
        assertThrows(Smtp.Unsure.class, () -> Smtp.send(account(), Post.PASSWORD, List.of("a@b"), message));
        assertEquals(1, office.taken.size());
    }

    /** A write has no end of its own: without somebody watching, the app would say "sending" for ever. */
    @Test
    public void aServerThatTakesNothingAnyMoreIsLeft() throws Exception {
        byte[] message = new byte[30_000_000]; // more than the system keeps on the way, and not too much for a phone
        java.util.Arrays.fill(message, (byte) 'x');
        office.abilities = "AUTH PLAIN";
        office.takesNothing = true;
        int before = Smtp.timeout;
        Smtp.timeout = 400;
        try {
            long start = System.nanoTime();
            IOException e = assertThrows(IOException.class, () -> Smtp.send(account(), Post.PASSWORD, List.of("a@b"), message));
            assertTrue(e.toString(), e instanceof java.net.SocketTimeoutException);
            assertTrue("soon", System.nanoTime() - start < 20_000_000_000L);
            assertEquals(0, office.taken.size());
        } finally {
            Smtp.timeout = before;
            office.takesNothing = false;
        }
    }

    @Test
    public void sendingCanBeStopped() throws Exception {
        post.box("Sent Items");
        office.abilities = "AUTH PLAIN";
        office.takesNothing = true;
        try (Collector collector = new Collector(account(), Post.PASSWORD, folder.newFolder().toPath(), new byte[32],
                letters -> letters.stream().map(Digest::of).toList(), new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {}

                    @Override
                    public void changed() {}
                })) {
            collector.start();
            until(() -> collector.state().doing() == Collector.Doing.WAITING);
            byte[] content = new byte[20_000_000];
            Draft draft = draft("a@example.org", "x", "x", new Draft.File("a.bin", "application/octet-stream", content));
            String id = Draft.newId(ME);
            java.util.concurrent.atomic.AtomicReference<Throwable> said = new java.util.concurrent.atomic.AtomicReference<>();
            Thread sender = new Thread(() -> {
                try {
                    collector.send(draft, id);
                    said.set(new AssertionError("sent"));
                } catch (Throwable e) {
                    said.set(e);
                }
            });
            sender.start();
            until(() -> office.commands.contains("DATA"));
            Thread.sleep(300); // it hangs in the letter by now
            assertTrue(sender.isAlive());
            collector.stopSending("another one"); // means nothing to this one
            Thread.sleep(100);
            assertTrue(sender.isAlive());
            long start = System.nanoTime();
            collector.stopSending(id);
            sender.join(10_000);
            assertFalse("it ends at once", sender.isAlive());
            assertTrue("did not wait", System.nanoTime() - start < 5_000_000_000L);
            assertTrue(String.valueOf(said.get()), said.get() instanceof Smtp.Stopped);
            assertEquals(0, office.taken.size());
            assertEquals("no copy of what was not sent", 0, post.commands.stream().filter(c -> c.startsWith("APPEND")).count());
            // and the same letter goes afterwards
            office.takesNothing = false;
            collector.send(draft("a@example.org", "x", "x"), id);
            assertEquals(1, office.taken.size());
        } finally {
            office.takesNothing = false;
        }
    }

    @Test
    public void onlyTheAcceptedCertificateIsGoodForSendingToo() throws Exception {
        Account strange = account().withSender(account().sender().withPin(""));
        assertThrows(Tls.Unknown.class, () -> Smtp.check(strange, Post.PASSWORD));
        assertEquals("nothing was said", List.of(), office.commands);
    }

    /** Only what needs it is encoded, and no line of the head is longer than 76 signs. */
    @Test
    public void aLongSubjectStaysReadableAndNoLineIsTooLong() throws Exception {
        String plain = "Protokoll der Sitzung vom Montag, mit allen Anlagen und den Anmerkungen aus der Runde danach, bitte lesen";
        String umlauts = "Gr\u00fc\u00dfe aus K\u00f6ln und eine ganze Reihe weiterer W\u00f6rter, damit es \u00fcber mehrere Zeilen geht \ud83d\ude00 Ende";
        Address longNamed = new Address("Abteilung fuer besonders lange Namen und Bezeichnungen in der Verwaltung, Zimmer 12", "amt@example.org");
        for (String subject : List.of(plain, umlauts, "kurz", "x".repeat(150), "a  b", "Re: =?utf-8?Q?nicht_so?= gemeint")) {
            Draft draft = new Draft(ME, List.of(longNamed, new Address("J\u00fcrgen " + "M\u00fcller ".repeat(8), "j@example.org")),
                    List.of(), List.of(), subject, "Text", "", List.of(), List.of());
            String message = new String(draft.message("<1@example.org>", java.time.Instant.now(), false, null, false), StandardCharsets.UTF_8);
            String head = message.substring(0, message.indexOf("\r\n\r\n"));
            for (String line : head.split("\r\n")) {
                assertTrue(line.length() + ": " + line, line.length() <= 76 || subject.startsWith("xxx") && line.length() < 998);
            }
            Letter read = Letter.open(message.getBytes(StandardCharsets.UTF_8)).letter();
            assertEquals(Clean.line(subject), read.subject());
            assertEquals(longNamed, read.to().get(0));
            assertEquals(2, read.to().size());
            if (subject.equals(plain)) {
                assertTrue(head, head.contains("Subject: Protokoll der Sitzung"));
                assertFalse(head, head.contains("=?utf-8?B?UHJvdG9rb2xs"));
                assertTrue(head, head.contains("\"Abteilung fuer"));
            }
        }
    }
}
