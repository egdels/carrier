package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/** A sender's name is whatever a stranger wants it to be; the address after it has to stay in sight. */
public class SenderTest {
    @Test
    public void aNameCannotPushTheAddressOutOfSight() {
        String name = "Sparkasse <service@sparkasse.example> " + "x".repeat(5000);
        List<Address> all = Address.list("\"" + name + "\" <x@evil.example>");
        assertEquals(1, all.size());
        assertEquals("x@evil.example", all.get(0).address());
        assertTrue(all.get(0).name().length() <= Address.LONGEST_NAME);
        assertTrue(all.get(0).name().endsWith("…"));
        assertEquals("a name with an address in it is not shown", "x@evil.example", all.get(0).toString());
        Address longNamed = Address.list("\"" + "x".repeat(5000) + "\" <x@evil.example>").get(0);
        assertTrue(longNamed.toString().endsWith("<x@evil.example>"));
        assertTrue(longNamed.toString().length() < 150);
    }

    /** A name that holds an address is there to be taken for the sender: only the real address is shown then. */
    @Test
    public void aNameCannotPassForTheAddress() {
        byte[] raw = "From: \"Bank <service@bank.example>,\" <echt@evil.example>\nSubject: x\n\nText\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Letter letter = Letter.open(raw).letter();
        assertEquals(1, letter.from().size());
        assertEquals("echt@evil.example", letter.from().get(0).toString());
        // What the list and a notification get, and what they make of it when they read it again.
        String kept = Digest.of(raw).from();
        assertEquals("echt@evil.example", kept);
        assertEquals(List.of(new Address("", "echt@evil.example")), Draft.addresses(kept));
        assertEquals("x@evil.example", new Address("service@bank.example", "x@evil.example").toString());
        // An ordinary name stays, with its comma.
        assertEquals("B\u00f6ll, J. <j@example.org>", new Address("B\u00f6ll, J.", "j@example.org").toString());
        assertEquals("nur ein Name", new Address("nur ein Name", "").toString());
    }

    @Test
    public void spacesOfEveryKindCountAsOne() {
        assertEquals("Ihre Bank <x@evil.example>", Clean.line("Ihre Bank\u2003\u2003\u3000\u202f\u2009 \u00a0<x@evil.example>"));
        assertEquals("a b", Clean.line(" a\u2028\u2029b\u3000"));
    }

    /** A server's name in letters that only look Latin is shown the way the net spells it; umlauts stay. */
    @Test
    public void aNameThatOnlyLooksLikeAKnownOneIsShownAsItIs() {
        assertEquals("Bank <service@xn--bnk-6cd.de>", new Address("Bank", "service@b\u0430nk.de").toString());
        assertEquals("service@m\u00fcller.example", new Address("", "service@m\u00fcller.example").toString());
        assertEquals("anna@example.org", new Address("", "anna@example.org").toString());
        assertTrue(new Address("", "x@\u0440\u0430\u0441\u0441\u0430.com").toString().startsWith("x@xn--"));
    }

    /** Latin is more than the letters of the languages here: some of the others look just like them. */
    @Test
    public void lettersThatOnlyLookLikeOursAreShownAsTheNetSpellsThem() {
        assertTrue(new Address("", "x@p\u0251ypal.com").toString(), new Address("", "x@p\u0251ypal.com").toString().startsWith("x@xn--"));
        assertTrue(new Address("", "x@\u0180ank.example").toString().startsWith("x@xn--"));
        assertEquals("x@stra\u00dfe.example", new Address("", "x@stra\u00dfe.example").toString());
        assertEquals("x@\u0142\u00f3d\u017a.example", new Address("", "x@\u0142\u00f3d\u017a.example").toString());
    }

    /** What cannot be seen does not stay in a name, and no name is a device of Windows. */
    @Test
    public void whatIsNotSeenAndWhatWindowsTakesForADevice() {
        assertEquals("Bank", Clean.line("B\u034Fa\uFE00n\u180Bk\u17B4\u17B5\u180F"));
        assertEquals("Bank", Clean.line("Ba" + new String(Character.toChars(0x1D173)) + "nk" + new String(Character.toChars(0x1BCA0))));
        assertEquals("an emoji keeps what makes it one", "\u2764\uFE0F", Clean.line("\u2764\uFE0F"));
        assertEquals("_CON .txt", Clean.fileName("CON .txt"));
        assertEquals("_COM\u00b9.txt", Clean.fileName("COM\u00b9.txt"));
        assertEquals("_conin$", Clean.fileName("conin$"));
        assertEquals("_LPT\u00b3.tar.gz", Clean.fileName("LPT\u00b3.tar.gz"));
        assertEquals("Konto.txt", Clean.fileName("Konto.txt"));
        assertEquals("comet.txt", Clean.fileName("comet.txt"));
    }

    /** Every part of an answer has its limit, and so have all of them together. */
    @Test
    public void anAnswerOfVeryManyPartsIsNotReadToTheEnd() throws Exception {
        java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(head);
        out.writeInt(0); // no subject
        out.writeInt(300_000); // and that many senders, each with a long name
        java.io.ByteArrayOutputStream one = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream part = new java.io.DataOutputStream(one);
        part.writeInt(2000);
        part.write(new byte[2000]);
        part.writeInt(0);
        byte[] again = one.toByteArray();
        long[] read = {0};
        java.io.InputStream endless = new java.io.InputStream() {
            @Override
            public int read() {
                return again[(int) (read[0]++ % again.length)] & 0xff;
            }
        };
        java.io.DataInputStream in = new java.io.DataInputStream(new java.io.BufferedInputStream(
                new java.io.SequenceInputStream(new java.io.ByteArrayInputStream(head.toByteArray()), endless)));
        try {
            Wire.letter(in);
            org.junit.Assert.fail("read to the end");
        } catch (java.io.IOException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("too large"));
        }
        assertTrue("stopped in time: " + read[0], read[0] < Wire.MOST_BYTES + (1 << 20));
    }
}
