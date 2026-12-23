package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class KeyringTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void keysAreKeptEncryptedAndReplacedAsAWhole() throws Exception {
        Path file = temporary.getRoot().toPath().resolve("keys.bin");
        byte[] master = new byte[32];
        master[3] = 7;
        Keyring keyring = new Keyring(file, master);
        assertEquals("none yet", 0, keyring.own().size());
        assertEquals(0, keyring.others().length);
        assertFalse(Files.exists(file));
        byte[] own = "-----BEGIN PGP PRIVATE KEY BLOCK-----".getBytes(StandardCharsets.US_ASCII);
        byte[] others = "-----BEGIN PGP PUBLIC KEY BLOCK-----".getBytes(StandardCharsets.US_ASCII);
        keyring.keep(java.util.List.of(own), others);
        assertEquals(1, new Keyring(file, master).own().size());
        assertArrayEquals(own, new Keyring(file, master).own().get(0));
        assertArrayEquals(others, new Keyring(file, master).others());
        assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).contains("PGP"));
        // every address may have its own
        byte[] second = "second".getBytes(StandardCharsets.US_ASCII);
        keyring.keep(java.util.List.of(own, second, own), others);
        assertEquals(3, keyring.own().size());
        assertArrayEquals(second, keyring.own().get(1));
        assertArrayEquals(others, keyring.others());
        keyring.keep(java.util.List.of(), others);
        assertEquals(0, keyring.own().size());
        assertArrayEquals(others, keyring.others());
        try (var left = Files.list(file.getParent())) {
            assertEquals("nothing lies about", 1, left.count());
        }
        // With another key of the store nothing is given, and nothing is taken for "no keys".
        byte[] other = new byte[32];
        assertThrows(IOException.class, () -> new Keyring(file, other).own());
        // A changed file is noticed.
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 5] ^= 1;
        Files.write(file, bytes);
        assertThrows(IOException.class, keyring::others);
    }
}
