package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.Test;

/** What the review of December 2026 has found about letters, each as it was found. */
public class ReviewTest {
    private static final Address ME = new Address("Erika", "erika@example.org");

    private static Letter letter(String raw) {
        return Letter.open(raw.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8)).letter();
    }

    private static String html(String body) {
        return Block.text(letter("Content-Type: text/html; charset=utf-8\n\n" + body).blocks()).strip();
    }

    private static Draft draft(String to, String bcc, String text, Draft.File... files) {
        return new Draft(ME, Draft.addresses(to), List.of(), Draft.addresses(bcc), "x", text, "", List.of(), List.of(files));
    }

    private static String sent(Draft draft) {
        return new String(draft.message("<1@x>", Instant.EPOCH, false), StandardCharsets.ISO_8859_1);
    }

    @Test
    public void size0AroundIsNotSize0Inside() {
        assertEquals("Ihr Code 123456", html("<table><tr><td style=\"font-size:0px;text-align:center\">"
                + "<div style=\"font-size:13px\">Ihr Code 123456</div></td></tr></table>"));
        assertEquals("a", html("<div style='font-size:0'>weg<p style='font-size:14px'>a<span style='font-size:0;'>weg</span></p></div>"));
        assertEquals("a", html("<div style='font-size:0'><i style='font-size:100%'>weg</i><b style='font-size: 1rem'>a</b></div>"));
        assertEquals("0.9 ist nicht 0", "a", html("<div style='font-size:0.9em'>a</div>"));
        assertEquals("a", html("<p style='display:none;max-height:0;overflow:hidden'>weg</p><p style='max-height:0'>a</p><p style='opacity:0'>weg</p>"));
        assertEquals("a\nb", html("<table><tr style='font-size:0'><td style='font-size:9px'>a</td><td style='font-size:9px'>b</td><td>weg</td></tr></table>").strip());
        Letter all = letter("Content-Type: text/html\n\n<div style='display:none'>nur versteckt</div>");
        assertTrue("said, at least", all.isCut());
        Letter other = letter("Content-Type: multipart/alternative; boundary=b\n\n--b\nContent-Type: text/plain\n\nals Text\n--b\n"
                + "Content-Type: text/html\n\n<div style='display:none'>nur versteckt</div>\n--b--\n");
        assertEquals("als Text", Block.text(other.blocks()).strip());
    }

    @Test
    public void nobodyIsLeftOutSilently() {
        for (String bad : List.of("Anna <a@example.org>Bert <b@example.org>", "Anna <a@example.org> b@example.org",
                "a@example.org (Arbeit, b@example.org", "b@example.org Anna <a@example.org>", "a@example.org (b@example.org)",
                "Anna <a@example.org, b@example.org", "\"Anna <a@example.org>, b@example.org", "<a@example.org> \"B\" <b@example.org>",
                "a@example.org, ".repeat(501))) {
            assertFalse(bad, Draft.unclear(bad).isEmpty());
        }
        for (String good : List.of("", "a@example.org", "a@example.org,", "a@example.org; b@example.org", "Anna <a@example.org>, ",
                "\"Böll, J.\" <a@example.org>, Bert (Arbeit) <b@example.org>", "\"x@y\" <a@example.org>", "a@example.org (Arbeit)")) {
            assertEquals("", Draft.unclear(good));
        }
        assertEquals("Anna <a@example.org> b@example.org", Draft.unclear("c@example.org, Anna <a@example.org> b@example.org, d@example.org"));
        List<Address> odd = List.of(new Address("a \"b\" (c) <d@e>, f", "x@example.org"), new Address("", "y@example.org"));
        assertEquals("", Draft.unclear(Draft.written(odd)));
    }

    /** By the old rules these two were one, by the ones of today they may belong to two people. */
    @Test
    public void straßeIsNotStrasse() {
        assertEquals("info@xn--strae-oqa.example", Draft.exact("info@straße.example"));
        assertEquals("ma@www.xn--fa-hia.example", Draft.exact("ma@www.Faß.example"));
        assertEquals("ma@xn--mller-kva.example", Draft.exact("ma@müller.example"));
        assertEquals("xn--strae-oqa.example", Links.host("https://straße.example/x"));
        assertEquals("xn--mnchen-3ya", "xn--" + Hosts.punycode("münchen"));
        assertEquals("ihqwcrb4cv8a8dqg056pqjye", Hosts.punycode("他们为什么不说中文"));
        assertEquals("", Draft.exact("ma@stra ße.example"));
    }

    @Test
    public void attachmentsBesideTheTextAreListed() {
        Letter a = letter("Content-Type: multipart/alternative; boundary=b\n\n--b\nContent-Type: text/plain\n\nHallo\n--b\nContent-Type: text/html\n\n<p>Hallo\n"
                + "--b\nContent-Type: text/plain\nContent-Disposition: attachment; filename=log.txt\n\nlog\n--b--\n");
        assertEquals("Hallo", Block.text(a.blocks()).strip());
        assertEquals("log.txt", a.attachments().get(0).name());
        Letter b = letter("Content-Type: multipart/alternative; boundary=b\n\n--b\nContent-Type: text/plain\n\nHallo\n"
                + "--b\nContent-Type: text/plain\nContent-Disposition: attachment; filename=log.txt\n\nlog\n--b--\n");
        assertEquals("Hallo", Block.text(b.blocks()).strip());
        assertEquals(1, b.attachments().size());
        Letter c = letter("Content-Type: multipart/alternative; boundary=b\n\n--b\nContent-Type: multipart/mixed; boundary=c\n\n--c\nContent-Type: text/plain\n\nHallo\n"
                + "--c\nContent-Type: application/pdf; name=r.pdf\n\nx\n--c--\n--b\nContent-Type: text/html\n\n<p>Hallo\n--b--\n");
        assertEquals("r.pdf", c.attachments().get(0).name());
        assertEquals(1, c.attachments().size());
    }

    @Test
    public void linksArePassedOn() {
        Letter letter = letter("Content-Type: text/html\n\n<p>bitte <a href='https://example.org/c?t=1'>hier <b>klicken</b></a>. "
                + "<a href='https://example.org/'>example.org</a> <a href='mailto:a@example.org'>a@example.org</a></p>");
        assertTrue(Draft.forward(letter, ME, "").text().contains("bitte hier klicken <https://example.org/c?t=1>. example.org a@example.org"));
        assertFalse("not for the search", Block.text(letter.blocks()).contains("t=1"));
    }

    @Test
    public void whatServersSayOfTheirSigns() {
        for (String set : List.of("ANSI_X3.4-1968", "us-ascii", "646", "iso-ir-6")) {
            assertEquals("Prüfung", Codes.text("Prüfung".getBytes(StandardCharsets.UTF_8), set));
        }
        assertEquals("朱镕基", Codes.text("朱镕基".getBytes(java.nio.charset.Charset.forName("GB18030")), "gb2312"));
        assertEquals("Hallo", Block.text(letter("Content-Transfer-Encoding: base64;\n\nSGFsbG8=").blocks()).strip());
        assertEquals("Hallo", Block.text(letter("Content-Type: text/html charset=utf-8\n\n<p>Hallo").blocks()).strip());
    }

    @Test
    public void aDraftStaysAsItIsHoweverOften() {
        String text = "Hallo\n\n> eins\n>\n>> tief\n\nNachsatz\n\n\n> zwei\n\nEnde https://example.org/x";
        Draft draft = draft("a@example.org", "", text);
        for (int i = 0; i < 4; i++) {
            draft = Draft.resumed(Letter.open(draft.message("<1@x>", Instant.EPOCH, true)).letter(), ME);
            assertEquals(text, draft.text());
        }
        // One of another program, whose text was read as any letter is.
        Letter other = letter("Received: x\n\n> zwei\n\nNachsatz");
        assertEquals("> zwei\n\nNachsatz\n", Block.text(other.blocks()));
    }

    @Test
    public void namesWithSignsThatDoNotBelongThere() {
        assertEquals(List.of(new Address("Müller, Anna", "anna@example.org")), Address.list("=?utf-8?Q?M=C3=BCller,_Anna?= <anna@example.org>"));
        assertEquals(List.of(new Address("Info: Müller (Shop)", "i@example.org")), Address.list("=?UTF-8?Q?Info:_M=C3=BCller_(Shop)?= <i@example.org>"));
    }

    @Test
    public void whatIsSentSaysWhatItIs() {
        String all = sent(draft("a@example.org", "", "x", new Draft.File("a.txt", "text/plain", "ä".getBytes(StandardCharsets.UTF_8)),
                new Draft.File("b.txt", "text/plain", new byte[] {(byte) 0xE4})));
        assertTrue(all.contains("Content-Type: text/plain; charset=utf-8;\r\n name=\"a.txt\"\r\nContent-Disposition: attachment;\r\n filename=\"a.txt\""));
        assertTrue(all.contains("Content-Type: application/octet-stream;\r\n name=\"b.txt\"\r\nContent-Disposition: attachment;\r\n filename=\"b.txt\""));
        assertTrue(sent(draft("", "b@example.org", "x")).contains("To: undisclosed-recipients:;\r\n"));
        assertFalse(sent(draft("a@example.org", "b@example.org", "x")).contains("undisclosed"));
        assertEquals(List.of(), Address.list("undisclosed-recipients:;"));
    }

    @Test(timeout = 10_000)
    public void aHostileLinkHoldsNothingUp() {
        assertEquals("(siehe http://a.example/b_(c)).", html("(siehe http://a.example/b_(c))."));
        Digest.of(("\r\nhttp://a.example/" + ")".repeat(255_000)).getBytes(StandardCharsets.US_ASCII));
        Digest.of(("\r\nhttp://a.example/" + "(".repeat(100_000) + ")".repeat(150_000)).getBytes(StandardCharsets.US_ASCII));
    }

    @Test
    public void nothingUnseenInNames() {
        assertEquals("Bank", Clean.line("Ba\u2800nk\u3164\u115f\u1160\uffa0" + " \u2800".repeat(700)));
    }
}
