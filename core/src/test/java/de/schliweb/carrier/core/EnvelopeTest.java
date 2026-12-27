package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Envelope.Lock;
import de.schliweb.carrier.core.Envelope.Proof;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Where an encrypted or signed letter keeps what; opening and checking themselves are played here. */
public class EnvelopeTest {
    private static final String ENCRYPTED = "From: Karl <karl@example.org>\r\nTo: erika@example.org\r\nSubject: ...\r\n"
            + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
            + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
            + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\nCIPHER\r\n--b--\r\n";
    private static final String BODY = "Content-Type: text/plain; charset=utf-8\r\n\r\nGeheim: Gr\u00fc\u00dfe.\r\n";
    private static final String SIGNED_PART = "Content-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n"
            + "Gr=C3=BC=C3=9Fe, unterschrieben. \r\n\r\nZweite Zeile.\r\n";
    private static final String SIGNED = "From: Karl <karl@example.org>\r\nSubject: Signiert\r\n"
            + "Content-Type: multipart/signed; micalg=pgp-sha512; protocol=\"application/pgp-signature\"; boundary=\"s\"\r\n\r\n"
            + "--s\r\n" + SIGNED_PART + "\r\n--s\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n\r\nSIGNATURE\r\n--s--\r\n";

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Opens everything to {@code inside} and remembers what it was asked. */
    private static class Played implements Envelope.Opener {
        final String inside;
        final Envelope.State state;
        final List<byte[]> asked = new ArrayList<>();

        Played(String inside, Envelope.State state) {
            this.inside = inside;
            this.state = state;
        }

        @Override
        public Envelope.Result open(byte[] message) {
            asked.add(message);
            return new Envelope.Result(inside == null ? null : bytes(inside), state);
        }

        @Override
        public Envelope.State check(byte[] signed, byte[] signature) {
            asked.add(signed);
            asked.add(signature);
            return state;
        }
    }

    private static Envelope.State state(Lock lock, Proof proof) {
        return new Envelope.State(lock, proof, proof == Proof.NONE ? "" : "AB12", proof == Proof.NONE ? List.of() : List.of("Karl <karl@example.org>"));
    }

    private static String text(Letter letter) {
        return Block.text(letter.blocks()).strip();
    }

    @Test
    public void withoutAKeyAnEncryptedLetterIsShownAsBefore() {
        Letter letter = Letter.open(bytes(ENCRYPTED)).letter();
        assertEquals(Lock.NO_KEY, letter.seal().lock());
        assertEquals(Proof.NONE, letter.seal().proof());
        assertEquals("...", letter.subject());
        assertTrue(letter.attachments().stream().anyMatch(a -> a.name().equals("encrypted.asc")));
    }

    /** Anybody can send on what was encrypted to the reader: an answer does not hand them its text. */
    @Test
    public void whatCameEncryptedIsQuotedOnlyToWhoSignedIt() {
        String inside = "Subject: x\r\n" + BODY;
        assertTrue(Draft.mayBeQuoted(Letter.open(bytes(ENCRYPTED), new Played(inside, state(Lock.OPENED, Proof.GOOD))).letter()));
        assertFalse("nobody signed", Draft.mayBeQuoted(Letter.open(bytes(ENCRYPTED), new Played(inside, state(Lock.OPENED, Proof.NONE))).letter()));
        assertFalse("a key not known", Draft.mayBeQuoted(Letter.open(bytes(ENCRYPTED), new Played(inside, state(Lock.OPENED, Proof.UNKNOWN))).letter()));
        String other = ENCRYPTED.replace("From: Karl <karl@example.org>", "From: Karl <mallory@evil.example>");
        assertFalse("signed by Karl, sent by another", Draft.mayBeQuoted(Letter.open(bytes(other), new Played(inside, state(Lock.OPENED, Proof.GOOD))).letter()));
        String elsewhere = "Reply-To: mallory@evil.example\r\n" + ENCRYPTED;
        assertFalse("the answer goes elsewhere", Draft.mayBeQuoted(Letter.open(bytes(elsewhere), new Played(inside, state(Lock.OPENED, Proof.GOOD))).letter()));
        assertTrue("nothing was encrypted", Draft.mayBeQuoted(Letter.open(bytes(SIGNED)).letter()));
        assertTrue(Draft.mayBeQuoted(Letter.open(bytes("From: a@example.org\r\n\r\nText")).letter()));
    }

    @Test
    public void whatIsInsideIsShown() {
        Played opener = new Played("Subject: Das wahre Thema\r\n" + BODY, state(Lock.OPENED, Proof.GOOD));
        Letter letter = Letter.open(bytes(ENCRYPTED), opener).letter();
        assertEquals("CIPHER", new String(opener.asked.get(0), StandardCharsets.UTF_8).strip());
        assertEquals("Geheim: Gr\u00fc\u00dfe.", text(letter));
        assertEquals("the subject from inside", "Das wahre Thema", letter.subject());
        assertEquals("who it is from stays what the servers saw", "karl@example.org", letter.from().get(0).address());
        assertEquals(Lock.OPENED, letter.seal().lock());
        assertEquals(Proof.GOOD, letter.seal().proof());
        assertEquals(List.of("karl@example.org"), letter.seal().addresses());
        assertEquals(List.of(), letter.attachments());
        // without a subject inside, the outer one stays
        assertEquals("...", Letter.open(bytes(ENCRYPTED), new Played(BODY, state(Lock.OPENED, Proof.NONE))).letter().subject());
    }

    @Test
    public void whatCouldNotBeOpenedSaysWhy() {
        for (Lock lock : List.of(Lock.NOT_FOR_US, Lock.PASSWORD, Lock.UNSAFE, Lock.DAMAGED)) {
            Letter letter = Letter.open(bytes(ENCRYPTED), new Played(null, state(lock, Proof.NONE))).letter();
            assertEquals(lock, letter.seal().lock());
            assertEquals("...", letter.subject());
        }
        // Somebody who says "opened" and gives nothing, or gives something and says "not opened": neither is shown as opened.
        assertEquals(Lock.DAMAGED, Letter.open(bytes(ENCRYPTED), new Played(null, state(Lock.OPENED, Proof.GOOD))).letter().seal().lock());
        Letter odd = Letter.open(bytes(ENCRYPTED), new Played("Subject: Falsch\r\n" + BODY, state(Lock.UNSAFE, Proof.NONE))).letter();
        assertEquals(Lock.UNSAFE, odd.seal().lock());
        assertEquals("...", odd.subject());
        assertTrue(text(odd).isEmpty() || !text(odd).contains("Geheim"));
    }

    @Test
    public void exactlyWhatWasSignedIsChecked() {
        Played opener = new Played(null, state(Lock.NONE, Proof.GOOD));
        Letter letter = Letter.open(bytes(SIGNED), opener).letter();
        assertArrayEquals("head and content of the first part, byte for byte, without the line end before the boundary",
                bytes(SIGNED_PART), opener.asked.get(0));
        assertEquals("SIGNATURE", new String(opener.asked.get(1), StandardCharsets.UTF_8).strip());
        assertEquals(Proof.GOOD, letter.seal().proof());
        assertEquals(Lock.NONE, letter.seal().lock());
        assertEquals("AB12", letter.seal().fingerprint());
        assertTrue(text(letter).startsWith("Gr\u00fc\u00dfe, unterschrieben."));
        assertEquals("the signature is nothing to save", List.of(), letter.attachments());
        Letter unchecked = Letter.open(bytes(SIGNED)).letter();
        assertEquals(Proof.UNCHECKED, unchecked.seal().proof());
        assertTrue(text(unchecked).startsWith("Gr\u00fc\u00dfe, unterschrieben."));
        assertEquals(Proof.BAD, Letter.open(bytes(SIGNED), new Played(null, state(Lock.NONE, Proof.BAD))).letter().seal().proof());
    }

    @Test
    public void signedInsideWhatWasEncrypted() {
        String inside = SIGNED.substring(SIGNED.indexOf("Content-Type: multipart/signed"));
        Played opener = new Played(inside, state(Lock.OPENED, Proof.NONE)) {
            @Override
            public Envelope.State check(byte[] signed, byte[] signature) {
                asked.add(signed);
                return state(Lock.NONE, Proof.UNKNOWN);
            }
        };
        Letter letter = Letter.open(bytes(ENCRYPTED), opener).letter();
        assertEquals(Lock.OPENED, letter.seal().lock());
        assertEquals(Proof.UNKNOWN, letter.seal().proof());
        assertArrayEquals(bytes(SIGNED_PART), opener.asked.get(1));
        assertTrue(text(letter).startsWith("Gr\u00fc\u00dfe, unterschrieben."));
    }

    /** Plays signing and encrypting, and remembers what it was given. */
    private static final class Sealing implements Envelope.Sealer {
        byte[] signed;
        byte[] encrypted;
        List<String> to;
        boolean wasSignedInside;

        @Override
        public Envelope.Signature sign(Address from, byte[] part) {
            signed = part;
            return new Envelope.Signature(bytes("-----BEGIN PGP SIGNATURE-----\n\nabc\n-----END PGP SIGNATURE-----\n"), "pgp-sha512");
        }

        @Override
        public byte[] encrypt(Address from, List<String> to, boolean isSigned, byte[] part) {
            encrypted = part;
            this.to = to;
            wasSignedInside = isSigned;
            return bytes("-----BEGIN PGP MESSAGE-----\n\nxyz\n-----END PGP MESSAGE-----\n");
        }
    }

    private static Draft draft(List<Draft.File> files) {
        return new Draft(new Address("Erika", "erika@example.org"), List.of(new Address("Karl", "karl@example.org")),
                List.of(new Address("", "anna@example.org")), List.of(), "Gr\u00fc\u00dfe", "Hallo Karl,\n\nbis morgen.  \nFrom hier\n", "",
                List.of(), files);
    }

    /** What is signed when sending is what is checked when reading, byte for byte. */
    @Test
    public void aSignedLetterIsBuiltAsItIsRead() throws Exception {
        for (List<Draft.File> files : List.of(List.<Draft.File>of(), List.of(new Draft.File("a.txt", "text/plain", bytes("Inhalt\n"))))) {
            Sealing sealing = new Sealing();
            byte[] raw = draft(files).sealed(true, false).message("<1@example.org>", java.time.Instant.now(), false, sealing, false);
            String text = new String(raw, StandardCharsets.US_ASCII);
            assertTrue(text, text.contains("Content-Type: multipart/signed; micalg=pgp-sha512;\r\n protocol=\"application/pgp-signature\""));
            assertFalse("only line ends as letters have them", text.replace("\r\n", "").contains("\n"));
            Played opener = new Played(null, state(Lock.NONE, Proof.GOOD));
            Letter letter = Letter.open(raw, opener).letter();
            assertArrayEquals(sealing.signed, opener.asked.get(0));
            assertTrue(new String(opener.asked.get(1), StandardCharsets.US_ASCII).startsWith("-----BEGIN PGP SIGNATURE-----\r\n\r\nabc\r\n"));
            assertEquals(Proof.GOOD, letter.seal().proof());
            assertTrue(text(letter), text(letter).startsWith("Hallo Karl,"));
            assertEquals(files.size(), letter.attachments().size());
            assertEquals("Gr\u00fc\u00dfe", letter.subject());
        }
    }

    @Test
    public void anEncryptedLetterIsBuiltAsItIsRead() throws Exception {
        Sealing sealing = new Sealing();
        Draft draft = draft(List.of(new Draft.File("a.txt", "text/plain", bytes("Inhalt\n")))).sealed(true, true);
        byte[] raw = draft.message("<1@example.org>", java.time.Instant.now(), false, sealing, false);
        String text = new String(raw, StandardCharsets.US_ASCII);
        assertTrue(text, text.contains("Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\""));
        assertFalse("nothing of the text or the files outside", text.contains("Hallo") || text.contains("a.txt") || text.contains("SW5oYWx0"));
        assertEquals(List.of("karl@example.org", "anna@example.org"), sealing.to);
        assertTrue(sealing.wasSignedInside);
        assertEquals("signed inside, in one: no signature of its own", null, sealing.signed);
        // what was encrypted is a letter's part: read as if it had been opened
        Played opener = new Played(new String(sealing.encrypted, StandardCharsets.US_ASCII), state(Lock.OPENED, Proof.GOOD));
        Letter letter = Letter.open(raw, opener).letter();
        assertTrue(new String(opener.asked.get(0), StandardCharsets.US_ASCII).startsWith("-----BEGIN PGP MESSAGE-----\r\n"));
        assertTrue(text(letter), text(letter).startsWith("Hallo Karl,"));
        assertEquals("a.txt", letter.attachments().get(0).name());
        assertEquals(Lock.OPENED, letter.seal().lock());

        // A draft that is kept is for oneself; and what was encrypted goes on encrypted.
        Sealing own = new Sealing();
        byte[] kept = draft.message("<1@example.org>", java.time.Instant.now(), true, own, true);
        assertEquals(List.of(), own.to);
        Letter again = Letter.open(kept, new Played(new String(own.encrypted, StandardCharsets.US_ASCII), state(Lock.OPENED, Proof.GOOD))).letter();
        Draft resumed = Draft.resumed(again, draft.from());
        assertTrue(resumed.isEncrypted());
        assertTrue(resumed.isSigned());
        assertEquals(draft.to(), resumed.to());
        assertFalse(Draft.resumed(Letter.open(draft(List.of()).message("<1@example.org>", java.time.Instant.now(), true)).letter(), draft.from()).isEncrypted());
    }

    /** Never less protected than asked for. */
    @Test
    public void whatCannotBeProtectedIsNotBuilt() throws Exception {
        java.time.Instant now = java.time.Instant.now();
        Draft draft = draft(List.of());
        assertThrows(java.io.IOException.class, () -> draft.sealed(true, false).message("<1@example.org>", now, false, null, false));
        assertThrows(java.io.IOException.class, () -> draft.sealed(false, true).message("<1@example.org>", now, false, null, false));
        assertThrows(IllegalStateException.class, () -> draft.sealed(false, true).message("<1@example.org>", now, false));
        Envelope.Sealer failing = new Envelope.Sealer() {
            @Override
            public Envelope.Signature sign(Address from, byte[] part) throws java.io.IOException {
                throw new Envelope.NoKey(List.of(from.address()), true);
            }

            @Override
            public byte[] encrypt(Address from, List<String> to, boolean isSigned, byte[] part) throws java.io.IOException {
                throw new Envelope.NoKey(to, false);
            }
        };
        assertTrue(assertThrows(Envelope.NoKey.class, () -> draft.sealed(true, false).message("<1@example.org>", now, false, failing, false)).isOwn());
        assertEquals(List.of("karl@example.org", "anna@example.org"),
                assertThrows(Envelope.NoKey.class, () -> draft.sealed(false, true).message("<1@example.org>", now, false, failing, false)).addresses());
        // who gets a blind copy would be named by the keys
        Draft blind = new Draft(draft.from(), draft.to(), List.of(), List.of(new Address("", "geheim@example.org")), "x", "y", "", List.of(), List.of(), false, true);
        assertFalse(blind.canBeEncrypted());
        assertThrows(java.io.IOException.class, () -> blind.message("<1@example.org>", now, false, new Sealing(), false));
        // what does not look like OpenPGP is not put into a letter
        Envelope.Sealer odd = new Envelope.Sealer() {
            @Override
            public Envelope.Signature sign(Address from, byte[] part) {
                return new Envelope.Signature(bytes("-----BEGIN PGP SIGNATURE-----\nabc"), "pgp-sha512\r\nBcc: x@example.org");
            }

            @Override
            public byte[] encrypt(Address from, List<String> to, boolean isSigned, byte[] part) {
                return part; // the text itself
            }
        };
        assertThrows(java.io.IOException.class, () -> draft.sealed(true, false).message("<1@example.org>", now, false, odd, false));
        assertThrows(java.io.IOException.class, () -> draft.sealed(false, true).message("<1@example.org>", now, false, odd, false));
    }

    @Test
    public void anOrdinaryLetterIsNeither() {
        Letter letter = Letter.open(bytes("Subject: Hallo\r\n\r\nText\r\n"), new Played(null, state(Lock.OPENED, Proof.GOOD))).letter();
        assertEquals(Envelope.State.NONE, letter.seal());
        // looking like it is not enough: the second part has to be a signature, and there have to be two parts
        String one = SIGNED.replace("application/pgp-signature; name", "application/octet-stream; name");
        assertEquals(Proof.NONE, Letter.open(bytes(one), new Played(null, state(Lock.NONE, Proof.GOOD))).letter().seal().proof());
    }

    @Test
    public void whatIsSaidAboutALetterGoesThroughTheWire() throws Exception {
        Letter letter = Letter.open(bytes(ENCRYPTED), new Played(BODY, state(Lock.OPENED, Proof.BAD))).letter();
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        Wire.write(new DataOutputStream(bytes), letter);
        Letter back = Wire.letter(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertEquals(letter.seal(), back.seal());
        assertEquals(letter, back);
    }
}
