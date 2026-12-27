package de.schliweb.carrier.pgp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.pgp.Pgp.Proof;
import de.schliweb.carrier.pgp.Pgp.Reason;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** Keys and messages were made with GnuPG 2.5, not with the library that reads them here. */
public class PgpTest {
    private static final char[] PASSWORD = "geheim-12345".toCharArray();
    private static final String ERIKA = "C1564E50F77CAF336FEE13507E98D22DCD6423E3";
    private static final String KARL = "4111243B1552EAAD016B4BE9346C8811CB0B47C0";

    @Rule
    public final TemporaryFolder temporary = new TemporaryFolder();

    private static byte[] file(String name) throws Exception {
        try (InputStream in = PgpTest.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    private static Reason refused(org.junit.function.ThrowingRunnable work) {
        return assertThrows(Pgp.Refused.class, work).reason();
    }

    private static byte[] changed(byte[] armored, int back) {
        byte[] other = armored.clone();
        int at = new String(other, StandardCharsets.US_ASCII).lastIndexOf("\n=") - back; // inside the last line of data
        other[at] = (byte) (other[at] == 'A' ? 'B' : 'A');
        return other;
    }

    private static byte[] all(String... names) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (String name : names) {
            out.writeBytes(file(name));
            out.write('\n');
        }
        return out.toByteArray();
    }

    /** What is made here is read here again; that GnuPG reads it too is tried by hand, see README. */
    @Test
    public void whatIsSignedAndEncryptedHereIsReadAgain() throws Exception {
        byte[] data = "Content-Type: text/plain\r\n\r\nGr\u00fc\u00dfe\r\n".getBytes(StandardCharsets.UTF_8);
        Pgp.Signature signature = Pgp.sign(data, file("erika-secret.asc"), PASSWORD);
        assertTrue(signature.micalg(), signature.micalg().matches("pgp-sha(256|384|512)"));
        assertTrue(new String(signature.armored(), StandardCharsets.US_ASCII).startsWith("-----BEGIN PGP SIGNATURE-----"));
        Pgp.Signer signer = Pgp.verify(data, signature.armored(), file("erika-public.asc"));
        assertEquals(Proof.GOOD, signer.proof());
        assertEquals(ERIKA, signer.fingerprint());
        byte[] other = data.clone();
        other[other.length - 4]++;
        assertEquals(Proof.BAD, Pgp.verify(other, signature.armored(), file("erika-public.asc")).proof());
        assertEquals(Reason.WRONG_PASSWORD, refused(() -> Pgp.sign(data, file("erika-secret.asc"), "falsch".toCharArray())));
        assertEquals(Reason.PASSWORD_NEEDED, refused(() -> Pgp.sign(data, file("erika-secret.asc"), null)));
        assertEquals(Reason.NO_USABLE_KEY, refused(() -> Pgp.sign(data, file("erika-public.asc"), null)));

        // to Karl and to oneself, signed inside
        byte[] known = all("erika-secret.asc", "karl-public.asc", "anna-public.asc");
        byte[] message = Pgp.encrypt(data, known, List.of(KARL, ERIKA), file("erika-secret.asc"), PASSWORD);
        String text = new String(message, StandardCharsets.US_ASCII);
        assertTrue(text.startsWith("-----BEGIN PGP MESSAGE-----"));
        assertFalse(text.contains("Content-Type"));
        Pgp.Opened atKarl = Pgp.decrypt(message, file("karl-secret.asc"), null, file("erika-public.asc"));
        assertArrayEquals(data, atKarl.content());
        assertTrue(atKarl.isEncrypted());
        assertEquals(Proof.GOOD, atKarl.signer().proof());
        assertEquals(ERIKA, atKarl.signer().fingerprint());
        assertArrayEquals("one's own copy opens too", data, Pgp.decrypt(message, file("erika-secret.asc"), PASSWORD, new byte[0]).content());
        assertEquals("and nobody else's", Reason.NOT_FOR_THESE_KEYS, refused(() -> Pgp.decrypt(message, file("anna-secret.asc"), null, new byte[0])));
        byte[] touched = message.clone(); // in the middle of the data; there is no checksum line in what is made here
        int at = text.indexOf("-----END") - 70;
        touched[at] = (byte) (touched[at] == 'A' ? 'B' : 'A');
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.decrypt(touched, file("karl-secret.asc"), null, new byte[0])));

        // without a signature
        byte[] plainly = Pgp.encrypt(data, known, List.of(KARL), null, null);
        assertEquals(Proof.NONE, Pgp.decrypt(plainly, file("karl-secret.asc"), null, new byte[0]).signer().proof());
        // Never to fewer than were asked for: a key that is missing ends it.
        assertEquals(Reason.NO_USABLE_KEY, refused(() -> Pgp.encrypt(data, file("karl-public.asc"), List.of(KARL, ERIKA), null, null)));
        assertEquals(Reason.NO_USABLE_KEY, refused(() -> Pgp.encrypt(data, known, List.of(), null, null)));
        assertEquals(Reason.WRONG_PASSWORD, refused(() -> Pgp.encrypt(data, known, List.of(KARL), file("erika-secret.asc"), "falsch".toCharArray())));
    }

    @Test
    public void keysAreNamed() throws Exception {
        List<Pgp.Key> secret = Pgp.keys(file("erika-secret.asc"));
        assertEquals(1, secret.size());
        assertEquals(ERIKA, secret.get(0).fingerprint());
        assertEquals(List.of("Erika Musterfrau <erika@example.org>"), secret.get(0).users());
        assertTrue(secret.get(0).isSecret() && secret.get(0).isLocked() && secret.get(0).canDecrypt());
        Pgp.Key open = Pgp.keys(file("karl-secret.asc")).get(0);
        assertTrue(open.isSecret() && !open.isLocked());
        Pgp.Key shown = Pgp.keys(file("karl-public.asc")).get(0);
        assertEquals(KARL, shown.fingerprint());
        assertFalse(shown.isSecret() || shown.isLocked());
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.keys("no key".getBytes(StandardCharsets.UTF_8))));
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.keys(new byte[0])));
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.keys(file("to-erika.asc"))));
    }

    @Test
    public void keysAreKeptTogetherWithoutTheirPrivatePart() throws Exception {
        assertTrue(Pgp.opens(file("erika-secret.asc"), PASSWORD));
        assertFalse(Pgp.opens(file("erika-secret.asc"), "falsch".toCharArray()));
        assertFalse(Pgp.opens(file("erika-secret.asc"), null));
        assertTrue(Pgp.opens(file("karl-secret.asc"), null));
        byte[] one = Pgp.together(null, file("karl-secret.asc"));
        assertFalse("no private part is kept for others", new String(one, StandardCharsets.US_ASCII).contains("PRIVATE"));
        assertFalse(Pgp.keys(one).get(0).isSecret());
        byte[] two = Pgp.together(one, file("erika-public.asc"));
        byte[] again = Pgp.together(two, file("karl-public.asc"));
        assertEquals(List.of(KARL, ERIKA), Pgp.keys(again).stream().map(Pgp.Key::fingerprint).toList());
        assertEquals(List.of(ERIKA), Pgp.keys(Pgp.without(again, KARL)).stream().map(Pgp.Key::fingerprint).toList());
        assertEquals(0, Pgp.without(one, KARL).length);
        // a signature is still checked with what was kept
        assertEquals(Proof.GOOD, Pgp.verify(file("signed-body.txt"), file("signed-body.asc"), again).proof());
    }

    /** A key that is read in once more is joined with the one that is there: what was revoked stays revoked. */
    @Test
    public void aRevokedKeyIsNotMadeGoodByAnOlderCopy() throws Exception {
        byte[] good = file("rita-public.asc");
        byte[] revoked = file("rita-revoked.asc");
        assertTrue(Pgp.keys(good).get(0).canDecrypt());
        assertFalse(Pgp.keys(revoked).get(0).canDecrypt());
        assertFalse("the older copy comes later", Pgp.keys(Pgp.together(revoked, good)).get(0).canDecrypt());
        assertFalse("the revoking comes later", Pgp.keys(Pgp.together(good, revoked)).get(0).canDecrypt());
        assertEquals(1, Pgp.keys(Pgp.together(revoked, good)).size());
        Keys keys = new Keys(new de.schliweb.carrier.core.Keyring(temporary.getRoot().toPath().resolve("keys.bin"), new byte[32]), null);
        keys.keepOtherKeys(revoked);
        keys.setWeb(where -> good);
        keys.findKeys(List.of("rita@example.org"));
        assertFalse(keys.otherKeys().stream().anyMatch(Pgp.Key::canDecrypt));
    }

    @Test
    public void whatWasEncryptedToTheKeyIsOpened() throws Exception {
        byte[] body = file("signed-body.txt");
        for (String name : List.of("to-erika.asc", "to-erika-ocb.asc", "to-both.asc")) {
            Pgp.Opened opened = Pgp.decrypt(file(name), file("erika-secret.asc"), PASSWORD, null);
            assertArrayEquals(name, body, opened.content());
            assertTrue(name, opened.isEncrypted());
            assertEquals(name, Proof.NONE, opened.signer().proof());
        }
        // a key without a password, and the classic form
        assertArrayEquals(body, Pgp.decrypt(file("to-karl.asc"), file("karl-secret.asc"), null, null).content());
        assertArrayEquals(body, Pgp.decrypt(file("to-anna-signed.asc"), file("anna-secret.asc"), null, null).content());
    }

    @Test
    public void whyNothingWasOpenedIsSaid() throws Exception {
        byte[] secret = file("erika-secret.asc");
        assertEquals(Reason.PASSWORD_NEEDED, refused(() -> Pgp.decrypt(file("to-erika.asc"), secret, null, null)));
        assertEquals(Reason.WRONG_PASSWORD, refused(() -> Pgp.decrypt(file("to-erika.asc"), secret, "falsch".toCharArray(), null)));
        assertEquals(Reason.NOT_FOR_THESE_KEYS, refused(() -> Pgp.decrypt(file("to-karl.asc"), secret, PASSWORD, null)));
        assertEquals(Reason.NOT_FOR_THESE_KEYS, refused(() -> Pgp.decrypt(file("to-erika.asc"), file("erika-public.asc"), PASSWORD, null)));
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.decrypt("Hallo".getBytes(StandardCharsets.UTF_8), secret, PASSWORD, null)));
        assertEquals(Reason.DAMAGED, refused(() -> Pgp.decrypt(new byte[0], secret, PASSWORD, null)));
    }

    @Test
    public void whatDoesNotNoticeChangesIsNotOpened() throws Exception {
        assertEquals(Reason.NOT_PROTECTED_AGAINST_CHANGES,
                refused(() -> Pgp.decrypt(file("to-erika-old.asc"), file("erika-secret.asc"), PASSWORD, null)));
    }

    @Test
    public void aChangedMessageIsNotOpened() throws Exception {
        for (int back : new int[] {20, 60, 150}) { // not in the last characters: there a change may change no byte
            assertEquals(Reason.DAMAGED, refused(() -> Pgp.decrypt(changed(file("to-erika.asc"), back), file("erika-secret.asc"), PASSWORD, null)));
            assertEquals(Reason.DAMAGED, refused(() -> Pgp.decrypt(changed(file("to-anna-signed.asc"), back), file("anna-secret.asc"), null, null)));
        }
    }

    @Test
    public void whoSignedIsSaid() throws Exception {
        for (String[] one : new String[][] {{"to-erika-signed.asc", "erika-secret.asc"}, {"to-anna-signed.asc", "anna-secret.asc"}}) {
            Pgp.Opened known = Pgp.decrypt(file(one[0]), file(one[1]), PASSWORD, file("karl-public.asc"));
            assertEquals(one[0], Proof.GOOD, known.signer().proof());
            assertEquals(KARL, known.signer().fingerprint());
            assertEquals(List.of("Karl Beispiel <karl@example.org>"), known.signer().users());
            Pgp.Opened stranger = Pgp.decrypt(file(one[0]), file(one[1]), PASSWORD, null);
            assertEquals(one[0], Proof.UNKNOWN, stranger.signer().proof());
            assertEquals(List.of(), stranger.signer().users());
            Pgp.Opened other = Pgp.decrypt(file(one[0]), file(one[1]), PASSWORD, file("erika-public.asc"));
            assertEquals(one[0], Proof.UNKNOWN, other.signer().proof());
        }
    }

    @Test
    public void aSignatureBesideALetterIsChecked() throws Exception {
        byte[] body = file("signed-body.txt");
        byte[] both = (new String(file("karl-public.asc"), StandardCharsets.US_ASCII) + new String(file("erika-public.asc"), StandardCharsets.US_ASCII))
                .getBytes(StandardCharsets.US_ASCII);
        assertEquals(Proof.GOOD, Pgp.verify(body, file("signed-body.asc"), file("karl-public.asc")).proof());
        assertEquals(KARL, Pgp.verify(body, file("signed-body.asc"), both).fingerprint());
        assertEquals(ERIKA, Pgp.verify(body, file("signed-by-erika.asc"), both).fingerprint());
        assertEquals(Proof.GOOD, Pgp.verify(body, file("signed-by-erika.asc"), file("erika-secret.asc")).proof());
        assertEquals(Proof.UNKNOWN, Pgp.verify(body, file("signed-body.asc"), file("erika-public.asc")).proof());
        assertEquals(Proof.UNKNOWN, Pgp.verify(body, file("signed-body.asc"), null).proof());
        byte[] other = body.clone();
        other[other.length - 5]++;
        Pgp.Signer bad = Pgp.verify(other, file("signed-body.asc"), file("karl-public.asc"));
        assertEquals(Proof.BAD, bad.proof());
        assertEquals(KARL, bad.fingerprint());
        assertEquals(Proof.NONE, Pgp.verify(body, new byte[0], file("karl-public.asc")).proof());
        // what is no key is none: nothing can be said then
        assertEquals(Proof.UNKNOWN, Pgp.verify(body, file("signed-body.asc"), "kein Schlüssel".getBytes(StandardCharsets.UTF_8)).proof());
    }

    /** Without a connection the domain has said nothing: it is asked again soon, but not with every word that is written. */
    @Test
    public void aDomainThatCouldNotBeReachedIsAskedAgainSoonerThanOneThatHasNoKey() throws Exception {
        Keys keys = new Keys(new de.schliweb.carrier.core.Keyring(temporary.getRoot().toPath().resolve("keys.bin"), new byte[32]), null);
        long[] now = {1_000_000_000L};
        int[] asked = {0};
        boolean[] isReached = {false};
        byte[][] offered = {null};
        keys.setWeb(where -> {
            asked[0]++;
            if (!isReached[0]) {
                now[0] += 6000; // as long as it waits for an answer
                throw new java.net.SocketTimeoutException();
            }
            return offered[0];
        });
        keys.clock = () -> now[0];
        List<String> karl = List.of("karl@example.org");
        assertEquals(List.of(), keys.findKeys(karl));
        assertEquals(1, asked[0]);
        now[0] += 59_000;
        assertEquals(List.of(), keys.findKeys(karl));
        assertEquals("not at once", 1, asked[0]);
        now[0] += 1000;
        assertEquals(List.of(), keys.findKeys(karl));
        assertEquals("still no connection", 2, asked[0]);

        now[0] += 60_000;
        isReached[0] = true; // and there is no key
        assertEquals(List.of(), keys.findKeys(karl));
        assertEquals(3, asked[0]);
        offered[0] = file("karl-public.asc");
        now[0] += 10 * 60_000 - 1;
        assertEquals(List.of(), keys.findKeys(karl));
        assertEquals("it has said that it has none", 3, asked[0]);
        now[0]++;
        assertEquals(List.of(new Keys.Found("karl@example.org", KARL)), keys.findKeys(karl));
        assertEquals(4, asked[0]);
    }

    /** A letter that is only signed is checked with public keys: nothing private goes to where it is read. */
    @Test
    public void aSignedLetterIsCheckedWithoutPrivateKeys() throws Exception {
        java.util.Map<String, String> passwords = new java.util.HashMap<>();
        int[] asked = {0};
        Keys keys = new Keys(new de.schliweb.carrier.core.Keyring(temporary.getRoot().toPath().resolve("keys.bin"), new byte[32]), new Keys.Passwords() {
            @Override
            public String get(String name) {
                asked[0]++;
                return passwords.get(name);
            }

            @Override
            public void put(String name, String value) {
                passwords.put(name, value);
            }

            @Override
            public void remove(String name) {
                passwords.remove(name);
            }
        });
        keys.keepOwnKey(file("erika-secret.asc"), new String(PASSWORD));
        keys.keepOtherKeys(file("karl-public.asc"));
        asked[0] = 0;
        Seals signed = keys.forReading(false);
        assertEquals("no password is fetched", 0, asked[0]);
        assertEquals(1, signed.own().size());
        assertEquals(0, signed.own().get(0).password().length);
        assertTrue(Pgp.keys(signed.own().get(0).key()).stream().noneMatch(Pgp.Key::isSecret));
        assertFalse(new String(signed.own().get(0).key(), StandardCharsets.US_ASCII).contains("PRIVATE"));
        // What one has signed oneself is still known, and so is what others have.
        byte[] data = "Text\r\n".getBytes(StandardCharsets.UTF_8);
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD,
                signed.check(data, Pgp.sign(data, file("erika-secret.asc"), PASSWORD).armored()).proof());
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD,
                signed.check(data, Pgp.sign(data, file("karl-secret.asc"), PASSWORD).armored()).proof());

        Seals locked = keys.forReading(true);
        assertTrue(Pgp.keys(locked.own().get(0).key()).stream().allMatch(Pgp.Key::isSecret));
        assertArrayEquals(PASSWORD, locked.own().get(0).password());
    }

    /** A key nobody has seen is not used: sending asks no domain, it says whom there is no key for. */
    @Test
    public void sendingFetchesNoKey() throws Exception {
        java.util.Map<String, String> passwords = new java.util.HashMap<>();
        Keys keys = new Keys(new de.schliweb.carrier.core.Keyring(temporary.getRoot().toPath().resolve("keys.bin"), new byte[32]), new Keys.Passwords() {
            @Override
            public String get(String name) {
                return passwords.get(name);
            }

            @Override
            public void put(String name, String value) {
                passwords.put(name, value);
            }

            @Override
            public void remove(String name) {
                passwords.remove(name);
            }
        });
        keys.keepOwnKey(file("erika-secret.asc"), new String(PASSWORD));
        int[] asked = {0};
        byte[] karl = file("karl-public.asc");
        keys.setWeb(where -> {
            asked[0]++;
            return karl;
        });
        de.schliweb.carrier.core.Address erika = new de.schliweb.carrier.core.Address("Erika", "erika@example.org");
        try {
            keys.sealer().encrypt(erika, List.of("karl@example.org"), false, "Text".getBytes(StandardCharsets.UTF_8));
            org.junit.Assert.fail("encrypted to a key that was never shown");
        } catch (de.schliweb.carrier.core.Envelope.NoKey e) {
            // as it should be
        }
        assertEquals("no domain is asked while sending", 0, asked[0]);
        assertEquals(List.of(), keys.otherKeys());
        // Asked for while writing, where it is shown, it is there for sending.
        assertEquals(List.of(new Keys.Found("karl@example.org", KARL)), keys.findKeys(List.of("karl@example.org")));
        assertTrue(keys.sealer().encrypt(erika, List.of("karl@example.org"), false, "Text".getBytes(StandardCharsets.UTF_8)).length > 0);
    }

    /** A key can name anybody. What a domain offers is a key for the address that was asked about, and for no other it names. */
    @Test
    public void aKeyFetchedForOneAddressIsNotOneForTheOthersItNames() throws Exception {
        Keys keys = new Keys(new de.schliweb.carrier.core.Keyring(temporary.getRoot().toPath().resolve("keys.bin"), new byte[32]), null);
        byte[] two = file("mallory-public.asc"); // names mallory@falsch.example, and karl@example.org as well
        byte[] inOne = file("doppelt-public.asc"); // one name that reads as two addresses
        keys.setWeb(where -> where.toString().contains("?l=mallory") ? two : inOne);
        assertEquals(1, keys.findKeys(List.of("mallory@falsch.example")).size());
        assertEquals(List.of("Mallory Falsch <mallory@falsch.example>"), keys.otherKeys().get(0).users());
        de.schliweb.carrier.core.Address erika = new de.schliweb.carrier.core.Address("Erika", "erika@example.org");
        de.schliweb.carrier.core.Draft draft = new de.schliweb.carrier.core.Draft(erika,
                List.of(new de.schliweb.carrier.core.Address("", "karl@example.org"), new de.schliweb.carrier.core.Address("", "mallory@falsch.example")),
                List.of(), List.of(), "s", "t", "", List.of(), List.of(), true, true);
        assertEquals("nobody but his own domain says which key is Karl's", List.of("karl@example.org"), keys.withoutKey(draft));

        assertEquals(List.of(), keys.findKeys(List.of("zwei@falsch.example")));
        assertEquals(1, keys.otherKeys().size());

        // the same key without the names that are not asked for is still one to encrypt to
        byte[] hers = Pgp.withUsers(two, user -> user.contains("mallory@"));
        assertEquals(List.of("Mallory Falsch <mallory@falsch.example>"), Pgp.keys(hers).get(0).users());
        assertTrue(Pgp.keys(hers).get(0).canDecrypt());
        assertEquals(Pgp.keys(two).get(0).fingerprint(), Pgp.keys(hers).get(0).fingerprint());
        assertEquals(0, Pgp.withUsers(two, user -> false).length);
    }
}
