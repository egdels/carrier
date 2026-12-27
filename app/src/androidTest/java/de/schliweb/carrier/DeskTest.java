package de.schliweb.carrier;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Post;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class DeskTest {
    private static final String ALIAS = "carrier-test";
    private static final Desk.Listener NOBODY = new Desk.Listener() {
        @Override
        public void changed(String account) {}

        @Override
        public void state(String account, Collector.State state) {}
    };
    private static final Digest.Maker HERE = letters -> letters.stream().map(Digest::of).toList();

    private Path folder;
    private Path file;

    @Before
    public void begin() throws Exception {
        folder = CoreOnAndroid.app.getCacheDir().toPath().resolve("desk-test");
        Stored.deleteAll(folder);
        Files.createDirectories(folder);
        file = folder.resolve("secrets.bin");
        Secrets.startAnew(file, ALIAS);
    }

    @After
    public void end() throws Exception {
        Secrets.startAnew(file, ALIAS);
        Stored.deleteAll(folder);
    }

    private static void until(String what, BooleanSupplier reached) throws InterruptedException {
        for (int i = 0; i < 1000; i++) {
            if (reached.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("did not happen: " + what);
    }

    @Test
    public void secretsAreKeptAndCannotBeReadOnTheDisk() throws Exception {
        Secrets secrets = new Secrets(file, ALIAS);
        assertNull(secrets.get("a"));
        assertFalse("nothing is written before there is something", Files.exists(file));
        secrets.put("a", "geheim=ä\n\u0001zwei");
        secrets.put("b", "anderes");
        secrets.remove("b");
        byte[] first = Files.readAllBytes(file);
        assertFalse(new String(first, StandardCharsets.ISO_8859_1).contains("geheim"));
        Secrets again = new Secrets(file, ALIAS);
        assertEquals("geheim=ä\n\u0001zwei", again.get("a"));
        assertNull(again.get("b"));
        again.put("a", "geheim=ä\n\u0001zwei");
        assertFalse("sealed anew each time", java.util.Arrays.equals(first, Files.readAllBytes(file)));
    }

    /** Nothing is begun anew by itself: the key of all letters kept here would be gone for good. */
    @Test
    public void whatCannotBeReadIsNotReplaced() throws Exception {
        new Secrets(file, ALIAS).put("a", "geheim");
        byte[] good = Files.readAllBytes(file);

        byte[] damaged = good.clone();
        damaged[damaged.length - 1] ^= 1;
        Files.write(file, damaged);
        assertThrows(Secrets.Lost.class, () -> new Secrets(file, ALIAS));
        assertEquals(damaged.length, Files.size(file));
        Files.write(file, new byte[] {1, 2, 3});
        assertThrows(Secrets.Lost.class, () -> new Secrets(file, ALIAS));

        Files.write(file, good);
        assertEquals("geheim", new Secrets(file, ALIAS).get("a"));
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        store.deleteEntry(ALIAS);
        assertThrows("the key is gone", Secrets.Lost.class, () -> new Secrets(file, ALIAS));
        assertTrue("and the file is still there", Files.exists(file));
        assertFalse("no new key was made", store.containsAlias(ALIAS));

        Secrets.startAnew(file, ALIAS);
        assertNull(new Secrets(file, ALIAS).get("a"));
    }

    private static byte[] file(String name) throws IOException {
        try (var in = DeskTest.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    private static byte[] encrypted(String message) throws IOException {
        return ("From: Karl <karl@example.org>\r\nTo: erika@example.org\r\nSubject: ...\r\n"
                + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n"
                + new String(file(message), StandardCharsets.UTF_8) + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Keys and messages that GnuPG made, through everything the app has here: the keys kept encrypted, the
     * password in the store Android's key protects, the letter opened in the process that is shut in.
     */
    @Test
    public void lettersEncryptedAndSignedWithOpenPgpAreOpenedAndChecked() throws Exception {
        String said = "Geheim: Gr\u00fc\u00dfe aus K\u00f6ln.";
        try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY);
                Workshop reading = new Workshop(CoreOnAndroid.app, "testSealed")) {
            reading.setKeys(toOpen -> desk.keys().forReading(toOpen));
            de.schliweb.carrier.core.Letter closed = reading.open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NO_KEY, closed.seal().lock());
            assertFalse(de.schliweb.carrier.core.Block.text(closed.blocks()).contains("Geheim"));

            assertEquals(de.schliweb.carrier.pgp.Keys.Problem.WRONG_PASSWORD, assertThrows(de.schliweb.carrier.pgp.Keys.Refused.class,
                    () -> desk.keys().keepOwnKey(file("erika-secret.asc"), "falsch")).problem);
            desk.keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
            de.schliweb.carrier.core.Letter stranger = reading.open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, stranger.seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.UNKNOWN, stranger.seal().proof());
            assertEquals(said, de.schliweb.carrier.core.Block.text(stranger.blocks()).strip());

            desk.keys().keepOtherKeys(file("karl-public.asc"));
            de.schliweb.carrier.core.Letter known = reading.open(encrypted("to-erika-signed.asc"));
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, known.seal().proof());
            assertEquals(List.of("karl@example.org"), known.seal().addresses());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NOT_FOR_US, reading.open(encrypted("to-karl.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.UNSAFE, reading.open(encrypted("to-erika-old.asc")).seal().lock());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, reading.open(encrypted("to-erika-ocb.asc")).seal().lock());
            // the process is lost: what is open is opened again with the keys, for what is attached
            reading.forget();
            assertNull(reading.content(99));
        }
        // Nothing of the key lies there readable, and it is still there the next time, with its password.
        byte[] kept = Files.readAllBytes(folder.resolve("keys.bin"));
        assertFalse(new String(kept, StandardCharsets.ISO_8859_1).contains("PGP"));
        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains("geheim-12345"));
        try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY);
                Workshop reading = new Workshop(CoreOnAndroid.app, "testSealedAgain")) {
            reading.setKeys(toOpen -> desk.keys().forReading(toOpen));
            assertEquals(1, desk.keys().ownKeys().size());
            assertEquals(1, desk.keys().otherKeys().size());
            assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, reading.open(encrypted("to-erika-signed.asc")).seal().proof());
            desk.keys().forgetOwnKey(desk.keys().ownKeys().get(0).fingerprint());
            assertEquals(de.schliweb.carrier.core.Envelope.Lock.NO_KEY, reading.open(encrypted("to-erika-signed.asc")).seal().lock());
        }
    }

    @Test
    public void anAccountIsFetchedKeptAndRemoved() throws Exception {
        try (Post post = new Post()) {
            for (int i = 1; i <= 3; i++) {
                post.put("INBOX", ("Subject: Nummer " + i + "\r\nFrom: a@example.org\r\n\r\nText " + i).getBytes(StandardCharsets.UTF_8),
                        "", java.time.Instant.ofEpochSecond(1_700_000_000L + i));
            }
            Account account = new Account(Desk.newId(), "Test", "localhost", post.port(), Post.USER, post.fingerprint());
            try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY)) {
                assertEquals(List.of(), desk.collectors());
                assertThrows(Desk.AlreadyRunning.class, () -> new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY));
                desk.put(account, Post.PASSWORD);
                Collector collector = desk.collector(account.id());
                until("fetched", () -> collector.state().doing() == Collector.Doing.WAITING);
                assertEquals(3, collector.shelf().list(collector.shelf().folders().get(0).number()).size());
            }
            assertEquals(1, post.logins);
            // Another time: the account, its password and its letters are there without asking the server.
            try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY)) {
                Collector collector = desk.collector(account.id());
                assertNotNull(collector);
                assertEquals(account, collector.account());
                assertEquals(3, collector.shelf().list(collector.shelf().folders().get(0).number()).size());
                until("in again", () -> collector.state().doing() == Collector.Doing.WAITING);
                assertFalse(desk.isChangedElsewhere(account.id()));
                desk.remove(account.id());
                assertEquals(List.of(), desk.collectors());
                assertFalse(Files.exists(folder.resolve("accounts").resolve(account.id())));
            }
            try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY)) {
                assertEquals(List.of(), desk.collectors());
            }
            assertNull(new Secrets(file, ALIAS).get("password:" + account.id()));
        }
    }

    /** Whoever changes the file of the accounts does not get the password sent to another server. */
    @Test
    public void thePasswordGoesOnlyWhereItWasKeptFor() throws Exception {
        try (Post post = new Post(); Post other = new Post()) {
            Account account = new Account(Desk.newId(), "Test", "localhost", post.port(), Post.USER, post.fingerprint());
            try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY)) {
                desk.put(account, Post.PASSWORD);
                until("in", () -> desk.collector(account.id()).state().doing() == Collector.Doing.WAITING);
            }
            // The settings cannot be read on the disk, and what is changed there is not taken.
            Path accounts = folder.resolve("accounts.bin");
            String kept = new String(Files.readAllBytes(accounts), StandardCharsets.ISO_8859_1);
            assertFalse(kept.contains("localhost") || kept.contains(Post.USER) || kept.contains(account.id()));
            // A file as a version before kept it is still taken over, once; put in place of the sealed one it
            // could name another server, and the password must not go there.
            Files.delete(accounts);
            Path open = folder.resolve("accounts.properties");
            Files.write(open, ("0.id=" + account.id() + "\n0.name=Test\n0.host=localhost\n0.port=" + other.port() + "\n0.user=" + Post.USER
                    + "\n0.pin=" + post.fingerprint() + "\n").getBytes(StandardCharsets.ISO_8859_1));
            try (Desk desk = new Desk(folder, new Secrets(file, ALIAS), HERE, NOBODY)) {
                Collector collector = desk.collector(account.id());
                until("asks", () -> collector.state().doing() == Collector.Doing.NO_PASSWORD
                        || collector.state().doing() == Collector.Doing.UNKNOWN_CERTIFICATE);
                assertTrue(desk.isChangedElsewhere(account.id()));
                assertEquals("the accepted certificate does not count there either", "", collector.account().pin());
            }
            assertFalse("taken over and gone", Files.exists(open));
            assertTrue(Files.exists(accounts));
            assertEquals(0, other.logins);
        }
    }
}
