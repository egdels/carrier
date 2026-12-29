package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import org.junit.Test;

public class OrderTest {
    private static Entry entry(long arrived, int size, String from, String subject) {
        return new Entry(1, arrived, arrived, size, 0, from, "", subject, "", null);
    }

    private static final List<Entry> ALL = List.of(
            entry(1, 500, "Zoe <zoe@example.org>", "Re: Angebot"),
            entry(2, 100, "\"Ärger, Anton\" <anton@example.org>", "zebra"),
            entry(3, 900, "bernd@example.org", "AW: Re: angebot"),
            entry(4, 100, "anna <anna@example.org>", "Österreich"),
            entry(5, 300, "Zoe <zoe@example.org>", "Angebot"));

    private static List<Long> order(Order order) {
        return order.sorted(ALL, Function.identity(), Locale.GERMAN).stream().map(Entry::uid).toList();
    }

    @Test
    public void aListIsShownInTheOrderAskedFor() {
        assertEquals(List.of(5L, 4L, 3L, 2L, 1L), order(Order.NEWEST));
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L), order(Order.OLDEST));
        assertEquals("by name, capitals aside, umlauts where they belong; the same sender newest first",
                List.of(4L, 2L, 3L, 5L, 1L), order(Order.SENDER));
        assertEquals("an answer stands with what it answers", List.of(5L, 3L, 1L, 4L, 2L), order(Order.SUBJECT));
        assertEquals(List.of(3L, 1L, 5L, 4L, 2L), order(Order.LARGEST));
        assertEquals("the list given stays as it is", 1L, ALL.get(0).uid());
    }

    @Test
    public void whatWasKeptIsReadAgain() {
        for (Order one : Order.values()) {
            assertEquals(one, Order.of(one.name()));
        }
        assertEquals(Order.NEWEST, Order.of(null));
        assertEquals(Order.NEWEST, Order.of("something else"));
        assertEquals(Order.SENDER, Order.of("sender"));
        assertEquals("Angebot", Order.bare(" Re: AW[2]: Fwd: Angebot "));
        assertEquals("Ärger, Anton", Order.name("\"Ärger, Anton\" <anton@example.org>"));
        assertEquals("bernd@example.org", Order.name("<bernd@example.org>"));
    }
}
