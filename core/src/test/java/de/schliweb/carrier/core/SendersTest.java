package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;

import java.util.List;
import org.junit.Test;

public class SendersTest {
    private static Account account(String id, String address, String... others) {
        return new Account(id, id, "imap.example.org", 993, id, "", new Account.Sender("Name " + id, address, "smtp.example.org", 465, "", "", "",
                List.of(others)));
    }

    private final Account a = account("a", "a@example.org", "shared@example.org");
    private final Account b = account("b", "b@example.net", "Shared@example.org");
    private final Account mute = new Account("m", "m", "imap.example.org", 993, "m", "");

    @Test
    public void theAddressDecidesAboutTheAccount() {
        List<Account> all = List.of(a, mute, b);
        assertEquals(List.of("b@example.net", "Shared@example.org", "a@example.org"), Senders.of(b, all).stream().map(Address::address).toList());
        assertEquals("Name a", Senders.of(b, all).get(2).name());
        assertEquals("a", Senders.account(new Address("", "A@example.org"), b, all).id());
        assertEquals("its own first", "b", Senders.account(new Address("", "shared@example.org"), b, all).id());
        assertEquals("nobody's", "b", Senders.account(new Address("", "x@example.org"), b, all).id());
        assertEquals("only its own", 2, Senders.of(a, List.of(a)).size());
    }

    @Test
    public void theSignatureGoesWithTheAccount() {
        Draft begun = new Draft(new Address("", "a@example.org"), List.of(), List.of(), List.of(), "", "\n> quoted", "", List.of(), List.of());
        String text = begun.signed("Anna").text();
        String quoted = Senders.quoted(text, "Anna");
        assertEquals("\n> quoted", quoted);
        String typed = "Hello" + text;
        String other = Senders.resigned(typed, "Anna", "Club\nBoard", quoted);
        assertEquals("Hello" + begun.signed("Club\nBoard").text(), other);
        String none = Senders.resigned(other, "Club\nBoard", " ", quoted);
        assertEquals("Hello\n> quoted", none);
        assertEquals("and back above what is quoted", typed, Senders.resigned(none, "", "Anna", quoted));
        assertEquals("changed by hand", "Hello\n\n-- \nAnn\n", Senders.resigned("Hello\n\n-- \nAnn\n", "Anna", "Club", ""));
        assertEquals("Hello\n\n-- \nClub\n", Senders.resigned("Hello", "", "Club", ""));
    }
}
