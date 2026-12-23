package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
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
