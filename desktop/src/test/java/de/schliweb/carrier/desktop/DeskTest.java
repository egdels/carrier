package de.schliweb.carrier.desktop;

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
    public void onlyTextIsLeftWithoutASandbox() {
        Letter letter = Letter.open(("Content-Type: text/html\r\n\r\n<p>eins <a href='https://a.example'>zwei</a></p><img src='cid:x'>"
                + "<table><tr><td>a<td>b</table>").getBytes(java.nio.charset.StandardCharsets.US_ASCII)).letter();
        Letter plain = Workshop.plain(letter);
        assertEquals(1, plain.blocks().size());
        assertEquals(Block.Kind.TEXT, plain.blocks().get(0).kind());
        assertTrue(plain.blocks().get(0).runs().stream().allMatch(run -> run.link().isEmpty()));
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
        } finally {
            s.remove(id);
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
