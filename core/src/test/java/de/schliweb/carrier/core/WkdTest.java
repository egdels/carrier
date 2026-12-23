package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class WkdTest {
    private static final String HASH = "iy9q119eutrkn8s1mk4r39qejnbu3n5q"; // the example of the specification

    @Test
    public void thePlacesAreThoseOfTheSpecification() {
        assertEquals(List.of(
                URI.create("https://openpgpkey.example.org/.well-known/openpgpkey/example.org/hu/" + HASH + "?l=Joe.Doe"),
                URI.create("https://example.org/.well-known/openpgpkey/hu/" + HASH + "?l=Joe.Doe")), Wkd.places(" Joe.Doe@Example.ORG "));
        assertEquals("openpgpkey.xn--mller-kva.example", Wkd.places("a@müller.example").get(0).getHost());
        assertEquals("?l=a%2Fb%2Bc%3F", Wkd.places("a/b+c?@example.org").get(0).toString().replaceAll(".*\\?", "?"));
    }

    @Test
    public void whatIsNoAddressIsAskedNowhere() throws IOException {
        for (String none : List.of("", "erika", "@example.org", "erika@", "erika@localhost", "erika@example.org/x", "erika@exa mple.org",
                "erika@example.org:8443", "erika@-example.org", "e\nrika@example.org", "erika@[127.0.0.1]")) {
            assertEquals(none, List.of(), Wkd.places(none));
            assertNull(Wkd.find(none, where -> {
                throw new AssertionError(where);
            }));
        }
    }

    @Test
    public void theDomainItselfIsAskedOnlyIfThereIsNoHostForKeys() throws IOException {
        byte[] key = {1, 2, 3};
        List<String> asked = new ArrayList<>();
        assertArrayEquals(key, Wkd.find("erika@example.org", where -> {
            asked.add(where.getHost());
            if (where.getHost().startsWith("openpgpkey.")) {
                throw new UnknownHostException(where.getHost());
            }
            return key;
        }));
        assertEquals(List.of("openpgpkey.example.org", "example.org"), asked);

        asked.clear();
        assertNull(Wkd.find("erika@example.org", where -> {
            asked.add(where.getHost());
            return null; // the host for keys is there and has none: that counts
        }));
        assertEquals(List.of("openpgpkey.example.org"), asked);

        asked.clear();
        assertThrows(IOException.class, () -> Wkd.find("erika@example.org", where -> {
            asked.add(where.getHost());
            throw new IOException("refused");
        }));
        assertEquals(List.of("openpgpkey.example.org"), asked);
        assertThrows(IOException.class, () -> Wkd.get(URI.create("http://example.org/")));
    }
}
