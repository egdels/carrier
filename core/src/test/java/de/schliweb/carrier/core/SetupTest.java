package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.Test;

public class SetupTest {
    private static final String SAID = """
            <?xml version="1.0"?>
            <clientConfig version="1.1">
              <emailProvider id="example.org">
                <domain>example.org</domain>
                <!-- <incomingServer type="imap"><hostname>old.example.org</hostname><port>993</port><socketType>SSL</socketType></incomingServer> -->
                <incomingServer type="pop3"><hostname>pop.example.org</hostname><port>995</port><socketType>SSL</socketType></incomingServer>
                <incomingServer type="imap">
                  <hostname>imap.example.org</hostname><port>143</port><socketType>STARTTLS</socketType>
                  <username>%EMAILADDRESS%</username>
                </incomingServer>
                <incomingServer type="imap">
                  <hostname>Post.%EMAILDOMAIN%</hostname>
                  <port> 993 </port>
                  <socketType>SSL</socketType>
                  <username>%EMAILLOCALPART%</username>
                  <authentication>password-cleartext</authentication>
                </incomingServer>
                <outgoingServer type="smtp"><hostname>smtp.example.org</hostname><port>587</port><socketType>STARTTLS</socketType></outgoingServer>
                <outgoingServer type="smtp"><hostname>send.example.org</hostname><port>465</port><socketType>SSL</socketType></outgoingServer>
              </emailProvider>
            </clientConfig>
            """;

    @Test
    public void whatTheDomainSaysIsTaken() {
        List<URI> asked = new ArrayList<>();
        Setup.Found found = Setup.find(" rita@Example.org ", where -> {
            asked.add(where);
            if (where.getHost().startsWith("autoconfig.")) {
                throw new UnknownHostException(where.getHost());
            }
            return SAID.getBytes(StandardCharsets.UTF_8);
        }, host -> {
            throw new AssertionError("the names are not tried when the domain has spoken: " + host);
        });
        assertEquals(new Setup.Found("post.example.org", 993, "rita", "send.example.org", 465, true), found);
        assertEquals(List.of("https://autoconfig.example.org/mail/config-v1.1.xml",
                "https://example.org/.well-known/autoconfig/mail/config-v1.1.xml"), asked.stream().map(URI::toString).toList());
    }

    /** Nobody but the domain of the address is asked, and it is not told the address. */
    @Test
    public void onlyTheDomainItselfIsAsked() {
        for (URI place : Setup.places("rita.meier@example.org")) {
            assertTrue(place.toString(), place.getHost().endsWith("example.org"));
            assertEquals("https", place.getScheme());
            assertFalse(place.toString(), place.toString().contains("rita"));
        }
    }

    @Test
    public void whereTheDomainSaysNothingTheUsualNamesAreTried() {
        Set<String> there = Set.of("mail.example.org");
        Setup.Found found = Setup.find("rita@example.org", where -> null, there::contains);
        assertEquals(new Setup.Found("mail.example.org", 993, "rita@example.org", "mail.example.org", 465, false), found);
        assertEquals(new Setup.Found("imap.example.org", 993, "rita@example.org", "", 465, false),
                Setup.find("rita@example.org", where -> "<html>no such page</html>".getBytes(StandardCharsets.UTF_8), Set.of("imap.example.org")::contains));
        assertNull(Setup.find("rita@example.org", where -> null, host -> false));
    }

    @Test
    public void whatIsNoAddressAsksNobody() {
        for (String none : new String[] {"", "rita", "rita@", "@example.org", "rita@localhost", "rita@exa mple.org", "rita@example.org/x", "rita@1.2.3.4:25"}) {
            assertNull(none, Setup.find(none, where -> {
                throw new AssertionError(where);
            }, host -> {
                throw new AssertionError(host);
            }));
        }
    }

    /** A description may not lead anywhere but to a server's name, and only to one that is encrypted at once. */
    @Test
    public void aDescriptionThatCannotBeUsedIsNotTaken() {
        String open = "<incomingServer type=\"imap\"><hostname>imap.example.org</hostname><port>143</port><socketType>plain</socketType></incomingServer>";
        assertNull(Setup.read(open, "rita@example.org"));
        for (String host : new String[] {"imap.example.org/x", "imap.example.org:1", "a b", "", "localhost", "imap.example.org\nx", "%EMAILSERVER%"}) {
            assertNull(host, Setup.read("<incomingServer type=\"imap\"><hostname>" + host
                    + "</hostname><port>993</port><socketType>SSL</socketType></incomingServer>", "rita@example.org"));
        }
        for (String port : new String[] {"0", "65536", "99x", "", "-1"}) {
            assertNull(port, Setup.read("<incomingServer type=\"imap\"><hostname>imap.example.org</hostname><port>" + port
                    + "</port><socketType>SSL</socketType></incomingServer>", "rita@example.org"));
        }
        Setup.Found found = Setup.read("<incomingServer type='imap'><hostname>imap.example.org</hostname><port>993</port>"
                + "<socketType>ssl</socketType><username>%UNKNOWN%</username></incomingServer>", "rita@example.org");
        assertEquals(new Setup.Found("imap.example.org", 993, "rita@example.org", "", 465, true), found);
    }
}
