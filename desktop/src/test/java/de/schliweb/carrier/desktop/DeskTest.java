package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Keys;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Letter;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DeskTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private static final Desk.Listener NOBODY = new Desk.Listener() {
        @Override
        public void changed(String account) {}

        @Override
        public void state(String account, Collector.State state) {}
    };

    private static byte[] file(String name) throws IOException {
        try (var in = DeskTest.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    /** A key as a domain hands it out: not in letters. */
    private static byte[] plainKey(String name) throws IOException {
        StringBuilder all = new StringBuilder();
        boolean isIn = false;
        for (String line : new String(file(name), java.nio.charset.StandardCharsets.US_ASCII).split("\\R")) {
            if (line.startsWith("-----") || line.startsWith("=")) {
                isIn = false;
            } else if (isIn) {
                all.append(line.strip());
            } else if (line.isBlank()) {
                isIn = true;
            }
        }
        return java.util.Base64.getDecoder().decode(all.toString());
    }

    /** Whoever one writes to and has no key of is looked up at their domain; what is found there is kept, if it is theirs. */
    @Test
    public void aKeyTheDomainOffersForAnAddressIsFetchedAndKept() throws Exception {
        Path folder = temporary.newFolder().toPath();
        Secrets.Memory secrets = new Secrets.Memory();
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            desk.keepOwnKey(file("erika-secret.asc"), "geheim-12345");
            de.schliweb.carrier.core.Address erika = new de.schliweb.carrier.core.Address("Erika", "erika@example.org");
            de.schliweb.carrier.core.Draft draft = new de.schliweb.carrier.core.Draft(erika,
                    List.of(new de.schliweb.carrier.core.Address("", "Karl@Example.org")), List.of(), List.of(), "s", "t", "", List.of(), List.of(), true, true);
            assertEquals(List.of("Karl@Example.org"), desk.withoutKey(draft));
            assertEquals("no test asks the web", List.of(), desk.findKeys(desk.withoutKey(draft)));

            List<String> asked = new java.util.ArrayList<>();
            java.util.concurrent.atomic.AtomicReference<byte[]> offered = new java.util.concurrent.atomic.AtomicReference<>();
            de.schliweb.carrier.core.Wkd.Web web = where -> {
                asked.add(where.toString());
                if (offered.get() == null) {
                    throw new IOException("no answer");
                }
                return offered.get();
            };
            // nothing that is not this address's public key
            for (byte[] wrong : List.of(new byte[0], plainKey("anna-public.asc"), file("karl-secret.asc"), "<html>none</html>".getBytes(java.nio.charset.StandardCharsets.US_ASCII))) {
                desk.setWeb(web);
                offered.set(wrong.length == 0 ? null : wrong);
                assertEquals(List.of(), desk.findKeys(desk.withoutKey(draft)));
                assertEquals(List.of(), desk.otherKeys());
            }
            assertEquals(4, asked.size());
            assertEquals("https://openpgpkey.example.org/.well-known/openpgpkey/example.org/hu/" + asked.get(0).replaceAll(".*/hu/|\\?.*", "") + "?l=Karl", asked.get(0));
            // it has said what it has to say: not asked again at once
            offered.set(plainKey("karl-public.asc"));
            assertEquals(List.of(), desk.findKeys(desk.withoutKey(draft)));
            assertEquals(4, asked.size());

            desk.setWeb(web);
            List<Keys.Found> found = desk.findKeys(desk.withoutKey(draft));
            assertEquals(1, found.size());
            assertEquals("karl@example.org", found.get(0).address());
            assertEquals(desk.otherKeys().get(0).fingerprint(), found.get(0).fingerprint());
            assertEquals(List.of(), desk.withoutKey(draft));
            assertEquals(5, asked.size());
        }
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            assertEquals("kept", 1, desk.otherKeys().size());
        }
    }

    private static String text(String name) throws IOException {
        return new String(file(name), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] encrypted(String message) throws IOException {
        return ("From: Karl <karl@example.org>\r\nTo: erika@example.org\r\nSubject: ...\r\n"
                + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n" + text(message) + "\r\n--b--\r\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] signed(String body, String signature) throws IOException {
        return ("From: Karl <karl@example.org>\r\nSubject: Signiert\r\n"
                + "Content-Type: multipart/signed; micalg=pgp-sha512; protocol=\"application/pgp-signature\"; boundary=\"s\"\r\n\r\n"
                + "--s\r\n" + body + "\r\n--s\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n\r\n"
                + text(signature) + "\r\n--s--\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Keys and messages that GnuPG made, through everything the app has: the keys kept encrypted, the password
     * with the system, the letter opened in the process that is shut in.
     */
    @Test
    public void lettersEncryptedAndSignedWithOpenPgpAreOpenedAndChecked() throws Exception {
        Path folder = temporary.getRoot().toPath();
        Secrets.Memory secrets = new Secrets.Memory();
        String said = "Geheim: Gr\u00fc\u00dfe aus K\u00f6ln.";
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            // Without any key such letters are shown as before, and say so.
            Letter closed = desk.reading().open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NO_KEY, closed.seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.UNCHECKED,
                    desk.reading().open(signed(text("signed-body.txt"), "signed-body.asc")).seal().proof());

            assertEquals(Keys.Problem.NOT_A_KEY, assertThrows(Keys.Refused.class, () -> desk.keepOwnKey(file("signed-body.txt"), "")).problem);
            assertEquals(Keys.Problem.NOT_PRIVATE, assertThrows(Keys.Refused.class, () -> desk.keepOwnKey(file("erika-public.asc"), "")).problem);
            assertEquals(Keys.Problem.WRONG_PASSWORD, assertThrows(Keys.Refused.class, () -> desk.keepOwnKey(file("erika-secret.asc"), "falsch")).problem);
            assertEquals(Keys.Problem.PRIVATE, assertThrows(Keys.Refused.class, () -> desk.keepOtherKeys(file("karl-secret.asc"))).problem);
            assertEquals(List.of(), desk.ownKeys());
            desk.keepOwnKey(file("erika-secret.asc"), "geheim-12345");
            assertEquals(List.of("Erika Musterfrau <erika@example.org>"), desk.ownKeys().get(0).users());

            // Opened, but who signed is not known here yet.
            Letter stranger = desk.reading().open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, stranger.seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.UNKNOWN, stranger.seal().proof());
            assertEquals(said, Block.text(stranger.blocks()).strip());

            desk.keepOtherKeys(file("karl-public.asc"));
            Letter known = desk.reading().open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, known.seal().proof());
            assertEquals(List.of("karl@example.org"), known.seal().addresses());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NOT_FOR_US, desk.reading().open(encrypted("to-karl.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.UNSAFE, desk.reading().open(encrypted("to-erika-old.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.DAMAGED, desk.reading().open(encrypted("signed-body.txt")).seal().lock());

            Letter good = desk.reading().open(signed(text("signed-body.txt"), "signed-body.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, good.seal().proof());
            assertEquals(said, Block.text(good.blocks()).strip());
            Letter changed = desk.reading().open(signed(text("signed-body.txt").replace("K\u00f6ln", "Bonn"), "signed-body.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.BAD, changed.seal().proof());
            // one's own signature is known without importing anything
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD,
                    desk.reading().open(signed(text("signed-body.txt"), "signed-by-erika.asc")).seal().proof());
        }
        // Nothing of the key lies there readable, and it is still there the next time.
        byte[] kept = java.nio.file.Files.readAllBytes(folder.resolve("keys.bin"));
        assertFalse(new String(kept, java.nio.charset.StandardCharsets.ISO_8859_1).contains("PGP"));
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            assertEquals(1, desk.ownKeys().size());
            assertEquals(1, desk.otherKeys().size());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
            // The password is with the system: without it the letter stays shut, and says why.
            String name = "pgp:" + desk.ownKeys().get(0).fingerprint();
            String password = secrets.get(name);
            secrets.remove(name);
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.PASSWORD, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
            // as the first version kept it, when there was one key: without a name
            secrets.put("pgp", password);
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
            assertNull("it has its name now", secrets.get("pgp"));
            assertEquals(password, secrets.get(name));

            // A second address with its own key and its own password: here none.
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NOT_FOR_US, desk.reading().open(encrypted("to-karl.asc")).seal().lock());
            desk.keepOwnKey(file("karl-secret.asc"), "");
            assertEquals(2, desk.ownKeys().size());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-karl.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-both.asc")).seal().lock());
            desk.keepOwnKey(file("karl-secret.asc"), "");
            assertEquals("the same again is not there twice", 2, desk.ownKeys().size());
            // without the password of one, what is to the other still opens, and what is to it says what is missing
            secrets.remove(name);
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-karl.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, desk.reading().open(encrypted("to-both.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.PASSWORD, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
            secrets.put(name, password);
            desk.forgetOwnKey("4111243B1552EAAD016B4BE9346C8811CB0B47C0");
            assertEquals(1, desk.ownKeys().size());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NOT_FOR_US, desk.reading().open(encrypted("to-karl.asc")).seal().lock());
            desk.forgetOtherKey(desk.otherKeys().get(0).fingerprint());
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.UNKNOWN, desk.reading().open(encrypted("to-erika-signed.asc")).seal().proof());
            desk.forgetOwnKey(desk.ownKeys().get(0).fingerprint());
            assertNull(secrets.get(name));
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NO_KEY, desk.reading().open(encrypted("to-erika.asc")).seal().lock());
        }
    }

    /** A store that counts what it is asked, and can refuse. */
    private static final class Counting extends Secrets.Memory {
        final List<String> read = new java.util.ArrayList<>();
        boolean refusesReading;
        boolean refusesWriting;
        boolean forgetsWriting;
        int written;

        @Override
        public String get(String id) {
            if (refusesReading) {
                throw new java.io.UncheckedIOException(new IOException("not allowed"));
            }
            read.add(id);
            return super.get(id);
        }

        @Override
        public void put(String id, String password) {
            if (refusesWriting) {
                throw new java.io.UncheckedIOException(new IOException("not allowed"));
            }
            written++;
            if (!forgetsWriting) {
                super.put(id, password);
            }
        }
    }

    /** macOS asks about every time the keychain is touched: a start reads it once, and writes nothing. */
    @Test
    public void aStartReadsTheKeychainOnceAndWritesNothing() throws Exception {
        Path folder = temporary.newFolder().toPath();
        Counting system = new Counting();
        try (Desk desk = new Desk(folder, new Secrets.Together(system, "all"), NOBODY)) {
            assertFalse(desk.hasOwnKey("erika@example.org"));
        }
        String kept = new Secrets.Together(system, "all").get("marks");
        system.read.clear();
        system.written = 0;
        Desk desk = new Desk(folder, new Secrets.Together(system, "all"), NOBODY);
        assertEquals(List.of("all"), system.read.stream().filter("all"::equals).toList());
        assertEquals("nothing written at the start", 0, system.written);
        Thread.sleep(5);
        desk.close();
        assertEquals("closing says when", 1, system.written);
        assertFalse(kept.equals(new Secrets.Together(system, "all").get("marks")));
    }

    /** macOS asks about every entry of the keychain on its own: there is to be one. */
    @Test
    public void everythingIsInOneEntryOfTheSystem() throws Exception {
        Counting system = new Counting();
        // what a version before this has left
        system.put("key", "S0VZ");
        system.put("password:1", "bound\nfor\ngeheim=1 \u00e4");
        system.put("marks", "time=1\n");
        Secrets secrets = new Secrets.Together(system, "all");
        assertEquals("S0VZ", secrets.get("key"));
        assertEquals("bound\nfor\ngeheim=1 \u00e4", secrets.get("password:1"));
        assertEquals("time=1\n", secrets.get("marks"));
        assertNull(secrets.get("pgp"));
        assertNull("the old entries are gone", system.get("key"));
        assertNull(system.get("password:1"));
        assertNull(system.get("marks"));
        secrets.put("pgp", "");
        secrets.put("marks", "time=2\n");
        secrets.remove("password:1");

        // The next start: one entry is read, and nothing else that is there.
        system.read.clear();
        Secrets next = new Secrets.Together(system, "all");
        assertEquals("S0VZ", next.get("key"));
        assertEquals("time=2\n", next.get("marks"));
        assertEquals("", next.get("pgp"));
        assertNull(next.get("password:1"));
        assertEquals("only asked for what is not in it", List.of("all", "password:1"), system.read);
        assertFalse("nothing of it is readable in passing", system.get("all").contains("S0VZ"));
        assertTrue(next.lasting() == system.lasting());
    }

    @Test
    public void anEntryThatIsRefusedOrBrokenCostsNothing() throws Exception {
        Counting system = new Counting();
        Secrets secrets = new Secrets.Together(system, "all");
        secrets.put("key", "S0VZ");
        String kept = system.get("all");

        system.refusesReading = true;
        Secrets refused = new Secrets.Together(system, "all");
        assertThrows(RuntimeException.class, () -> refused.get("key"));
        system.refusesReading = false;
        assertEquals("asked again, not taken for empty", "S0VZ", refused.get("key"));

        // what could not be written is not said to be kept
        system.refusesWriting = true;
        assertThrows(RuntimeException.class, () -> secrets.put("marks", "1"));
        system.refusesWriting = false;
        assertNull(secrets.get("marks"));
        system.forgetsWriting = true;
        assertThrows(IOException.class, () -> secrets.put("marks", "1"));
        system.forgetsWriting = false;
        assertNull(secrets.get("marks"));
        assertEquals(kept, system.get("all"));

        // an old entry is only removed when the new one holds it
        system.put("password:1", "p");
        system.forgetsWriting = true;
        assertThrows(IOException.class, () -> secrets.get("password:1"));
        system.forgetsWriting = false;
        assertEquals("p", system.get("password:1"));
        assertEquals("p", secrets.get("password:1"));
        assertNull(system.get("password:1"));

        system.put("all", "not what was written");
        Secrets broken = new Secrets.Together(system, "all");
        assertThrows("not taken for no key at all", IOException.class, () -> broken.get("key"));
        assertEquals("not what was written", system.get("all"));
    }

    /** A keychain that is locked is not an empty one: a new key would make all letters unreadable. */
    @Test
    public void aRefusingKeychainCostsNothing() throws Exception {
        Path folder = temporary.getRoot().toPath();
        Secrets.Memory secrets = new Secrets.Memory();
        Account account = new Account(Desk.newId(), "a", "localhost", 1, "u", "");
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            desk.put(account, "p");
        }
        String key = secrets.get("key");
        Path letters = folder.resolve("accounts").resolve(account.id()).resolve("letters-0.bin");
        byte[] before = java.nio.file.Files.readAllBytes(letters);
        Secrets locked = new Secrets() {
            @Override
            public String get(String id) throws IOException {
                throw new IOException("locked");
            }

            @Override
            public void put(String id, String password) {
                throw new AssertionError("nothing may be replaced");
            }

            @Override
            public void remove(String id) {
                throw new AssertionError("nothing may be removed");
            }

            @Override
            public boolean lasting() {
                return true;
            }
        };
        assertThrows(IOException.class, () -> new Desk(folder, locked, NOBODY));
        assertArrayEquals(before, java.nio.file.Files.readAllBytes(letters));
        assertEquals(key, secrets.get("key"));
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            assertEquals(List.of(account), desk.collectors().stream().map(Collector::account).toList());
            assertThrows("only one at a time", Desk.AlreadyRunning.class, () -> new Desk(folder, secrets, NOBODY));
        }
    }

    /** Where the process cannot be shut in. */
    @Test
    public void onlyTextAndLinksAreLeftWithoutASandbox() {
        Letter letter = Letter.open(("Content-Type: text/html\r\n\r\n<p>eins <a href='https://a.example'>zwei</a></p><img src='cid:x'>"
                + "<blockquote><p>drei<br><b>vier</b></p></blockquote><ul><li>f\u00fcnf <a href='javascript:x'>sechs</a></ul>"
                + "<table><tr><td>a<td>b</table>").getBytes(java.nio.charset.StandardCharsets.US_ASCII)).letter();
        Letter plain = Workshop.plain(letter);
        assertEquals(1, plain.blocks().size());
        assertEquals(Block.Kind.TEXT, plain.blocks().get(0).kind());
        assertEquals(List.of("zwei: https://a.example"), plain.blocks().get(0).runs().stream().filter(run -> !run.link().isEmpty())
                .map(run -> run.text() + ": " + run.link()).toList());
        assertTrue(plain.blocks().get(0).runs().stream().noneMatch(run -> run.bold() || run.italic()));
        assertEquals("not a letter more or less than before", Block.text(letter.blocks().stream().filter(b -> b.kind() != Block.Kind.IMAGE).toList()),
                plain.blocks().get(0).text());
        // too many are text again: every one is a piece to draw
        Letter many = Workshop.plain(Letter.open(("Content-Type: text/html\r\n\r\n" + "<a href='https://a.example'>x</a> y ".repeat(5000))
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII)).letter());
        assertEquals(1000, many.blocks().get(0).runs().stream().filter(run -> !run.link().isEmpty()).count());
        assertEquals(5000, many.blocks().get(0).text().chars().filter(c -> c == 'x').count());
        assertTrue(plain.blocks().get(0).text().contains("eins zwei"));
    }

    /**
     * The system's own store, for real. It writes into the user's keychain, under a name of its own, and takes
     * out again what it put in: only with {@code -Psecrets}.
     */
    @Test
    public void passwordsAreKeptChangedAndRemoved() throws Exception {
        assumeTrue(System.getProperty("secrets") != null && System.getProperty("os.name").startsWith("Mac"));
        Secrets s = new Secrets.Keychain("Carrier-Test");
        String id = "test-" + UUID.randomUUID();
        try {
            assertNull(s.get(id));
            s.put(id, "erstes");
            s.put(id, " Pässwört mit € und 🔑 ");
            assertEquals(" Pässwört mit € und 🔑 ", s.get(id));
            String long_ = "\u0001carrier-2\nx=\n" + "draft.1=2\n".repeat(500);
            s.put(id, long_);
            assertEquals(long_, s.get(id));
            // all in one entry, as the app keeps them
            Secrets together = new Secrets.Together(s, id + "-all");
            together.put("key", "S0VZ");
            together.put("marks", long_);
            assertEquals(long_, new Secrets.Together(s, id + "-all").get("marks"));
            assertEquals("S0VZ", new Secrets.Together(s, id + "-all").get("key"));
        } finally {
            s.remove(id);
            s.remove(id + "-all");
        }
        assertNull(s.get(id));
        assertTrue(s.lasting());
    }

    /** On Linux: with another key all letters kept here would be thrown away. */
    @Test
    public void aKeyringOutOfReachIsNotReplaced() throws Exception {
        Path mark = temporary.getRoot().toPath().resolve("keyring");
        assertTrue(Secrets.instead(mark, null) instanceof Secrets.Memory);
        java.nio.file.Files.createFile(mark);
        assertThrows(IOException.class, () -> Secrets.instead(mark, new IOException("locked")));
    }

    /** On every system: a store that worked once and fails now must not be replaced by an empty one. */
    @Test
    public void aStoreThatWorkedOnceIsNotReplacedByMemory() throws Exception {
        Path mark = temporary.getRoot().toPath().resolve("keyring");
        Secrets.Making broken = () -> {
            throw new UnsatisfiedLinkError("no library");
        };
        assertTrue("never worked: memory", Secrets.lastingOr(mark, broken) instanceof Secrets.Memory);
        assertFalse(java.nio.file.Files.exists(mark));
        Secrets good = new Secrets.Memory();
        assertSame(good, Secrets.lastingOr(mark, () -> good));
        assertTrue(java.nio.file.Files.exists(mark));
        assertThrows(Secrets.Unreachable.class, () -> Secrets.lastingOr(mark, broken));
    }

    @Test
    public void wordsOfJavaAreNotShown() {
        String said = Show.problem(new IllegalStateException("java.lang.Foo: bar"));
        assertFalse(said, said.contains("bar"));
        assertTrue(said, said.contains("IllegalStateException"));
        assertFalse(Show.problem(new Secrets.Unreachable(null)).contains("keyring cannot"));
    }

    @Test
    public void theSizeOfTheWindowIsRemembered() throws Exception {
        Path folder = temporary.newFolder().toPath();
        Secrets secrets = new Secrets.Memory();
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            assertNull(desk.size());
            desk.setSize(900.4, 650);
        }
        try (Desk desk = new Desk(folder, secrets, NOBODY)) {
            assertArrayEquals(new double[] {900, 650}, desk.size(), 0);
            desk.setSize(3, 1e9); // nothing a window could be
            assertNull(desk.size());
        }
    }
}
