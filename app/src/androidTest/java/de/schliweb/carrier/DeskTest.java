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
