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
        assertTrue(all.get(0).toString().endsWith("<x@evil.example>"));
        assertTrue(all.get(0).toString().length() < 150);
    }

    @Test
    public void spacesOfEveryKindCountAsOne() {
        assertEquals("Ihre Bank <x@evil.example>", Clean.line("Ihre Bank\u2003\u2003\u3000\u202f\u2009 \u00a0<x@evil.example>"));
        assertEquals("a b", Clean.line(" a\u2028\u2029b\u3000"));
    }
}
