package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import org.junit.Test;

public class LetterTest {
    private static byte[] raw(String text) {
        return text.replace("\n", "\r\n").getBytes(StandardCharsets.UTF_8);
    }

    private static Letter letter(String text) {
        return Letter.open(raw(text)).letter();
    }

    private static Letter html(String html) {
        return letter("Content-Type: text/html; charset=utf-8\n\n" + html);
    }

    private static String text(Letter letter) {
        return Block.text(letter.blocks());
    }

    @Test
    public void headersAreReadInTheirCharacterSets() {
        Letter letter = letter("""
                Subject: =?utf-8?Q?Gr=C3=BC=C3?= =?utf-8?Q?=9Fe_aus?=
                 =?iso-8859-1?B?S/ZsbiA=?= =?utf-8?B?4oKs?=
                From: "Musterfrau, Erika" <erika@example.org>
                To: =?utf-8?B?QsO2bGwsIEo=?= <j@example.org>, Freunde: a@example.org, b@example.org;, (Karl) c@example.org
                Date: Mon, 21 Dec 2026 10:00:00 +0100

                Hallo
                """);
        assertEquals("Grüße ausKöln €", letter.subject());
        assertEquals(List.of(new Address("Musterfrau, Erika", "erika@example.org")), letter.from());
        assertEquals("[Böll, J <j@example.org>, a@example.org, b@example.org, Karl <c@example.org>]", letter.to().toString());
        assertEquals("Hallo\n", text(letter));
    }

    @Test
    public void aNameCannotPassForAnAddress() {
        Letter letter = letter("From: =?utf-8?Q?chef=40bank.de_=3Cchef=40bank.de=3E?= <evil@example.net>\nFrom: chef@bank.de\n\nx");
        assertEquals("evil@example.net", letter.from().get(0).address());
        assertEquals("such a name is not shown at all", "evil@example.net", letter.from().get(0).toString());
        assertEquals("the first one counts", 1, letter.from().size());
    }

    @Test
    public void partsAttachmentsAndPictures() {
        String picture = Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4});
        byte[] raw = raw("""
                Content-Type: multipart/mixed; boundary="a b"

                Not shown
                --a b
                Content-Type: multipart/alternative; boundary=c

                --c
                Content-Type: text/plain; charset=utf-8

                nur Text
                --c
                Content-Type: multipart/related; boundary=d

                --d
                Content-Type: text/html; charset=utf-8
                Content-Transfer-Encoding: quoted-printable

                <p>Sch=C3=B6n <img src=3D"cid:Bild@x">hier=
                </p><img src=3D"https://spy.example/x.gif">
                --d
                Content-Type: image/png
                Content-ID: <bild@x>
                Content-Transfer-Encoding: base64

                %s
                --d--
                --c--
                --a b
                Content-Type: application/pdf
                Content-Disposition: attachment; filename*0*=utf-8''Rechnung%%20f%%C3%%BCr;
                 filename*1=" 2026.pdf"
                Content-Transfer-Encoding: base64

                AQID
                --a b--
                """.formatted(picture));
        Letter.Opened opened = Letter.open(raw);
        Letter letter = opened.letter();
        assertEquals("Schön\nhier\n", text(letter));
        assertEquals(1, letter.remoteImages());
        assertEquals(2, letter.attachments().size());
        assertTrue(letter.attachments().get(0).isShown());
        assertEquals("Rechnung für 2026.pdf", letter.attachments().get(1).name());
        assertFalse(letter.attachments().get(1).isShown());
        assertArrayEquals(new byte[] {1, 2, 3, 4}, opened.parts().get(0).content());
        assertArrayEquals(new byte[] {1, 2, 3}, opened.parts().get(1).content());
        // Only the first piece was fetched: what is there is shown.
        for (int cut = 0; cut <= raw.length; cut++) {
            Letter.open(java.util.Arrays.copyOf(raw, cut));
        }
    }

    @Test
    public void characterSetsThatAreMissingOrWrong() {
        for (String set : List.of("iso-8859-1", "windows-1252", "utf-8", "iso-8859-15")) {
            byte[] body = "Grüße".getBytes(Charset.forName(set));
            for (String head : List.of("text/plain; charset=" + set, "text/plain", "text/plain; charset=quatsch", "text/plain; charset=us-ascii")) {
                byte[] start = ("Content-Type: " + head + "\r\nContent-Transfer-Encoding: 8bit\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
                byte[] raw = java.util.Arrays.copyOf(start, start.length + body.length);
                System.arraycopy(body, 0, raw, start.length, body.length);
                assertEquals(set + " " + head, "Grüße\n", text(Letter.open(raw).letter()));
            }
        }
    }

    @Test
    public void nothingOfHtmlRunsOrIsFetched() {
        Letter letter = html("""
                <style>p{color:red}</style><script>alert('<p>x')</script>
                <p onclick="x()">Hallo <a href=" java&#115;cript:alert(1)">klick</a>
                <a href="file:///etc/passwd">Datei</a> <a href="https://example.org/a?b=1&amp;c=2">gut</a></p>
                <iframe src="https://example.org">drin</iframe><img src="//x.example/1.gif"><img src="http://x.example/2.gif" alt="Logo">
                <form action="https://example.org"><input value="Passwort"><textarea>feld</textarea></form>
                <div style="display: none">versteckt</div><span style="font-size:0px">klein</span><span style="color:white">weiß</span>
                <object data="x">o</object><svg><text>s</text></svg>Ende""");
        assertEquals("Hallo klick Datei gut\n[Logo]\nweiß Ende\n", text(letter).replace("weiß Ende", "weiß Ende"));
        List<String> links = letter.blocks().stream().flatMap(b -> b.runs().stream()).map(Block.Run::link).filter(l -> !l.isEmpty()).toList();
        assertEquals(List.of("https://example.org/a?b=1&c=2"), links);
        assertEquals(2, letter.remoteImages());
    }

    @Test
    public void listsQuotesTablesAndHeadings() {
        Letter letter = html("""
                <h2>Titel</h2><ol start=3><li>drei<li>vier <b>fett</b><ul><li>innen</ul></ol>
                <blockquote>Zitat<blockquote>älter</blockquote></blockquote>
                <table><tr><th>Posten<th>Preis<tr><td>Brot<td>2,50&nbsp;&euro;</table>
                <table><tr><td><p>Ein</p><img src="http://a.example/b"></td><td><table><tr><td>Zwei</table></table>
                <pre>a
                  b</pre><p>eins<br>zwei</p>""");
        assertEquals("""
                Titel
                3. drei
                4. vier fett
                • innen
                > Zitat
                > > älter
                Posten\tPreis\t
                Brot\t2,50\u00a0€\t

                Ein
                Zwei
                a
                  b
                eins
                zwei
                """, text(letter).replace("\r", ""));
        assertEquals(1, letter.blocks().stream().filter(b -> b.kind() == Block.Kind.TABLE).count());
        assertEquals(Block.Kind.HEADING, letter.blocks().get(0).kind());
    }

    @Test
    public void signsThatDeceiveAreTakenOut() {
        assertEquals("Rechnung_exe.pdf", Clean.fileName("Rechnung_\u202Eexe.pdf"));
        assertEquals("_.._x.txt", Clean.fileName("../../x.txt").replace("_.._x", "_.._x"));
        assertEquals("a_b.pdf", Clean.fileName("a/b.pdf"));
        assertEquals("_con.txt", Clean.fileName("con.txt"));
        assertEquals("attachment", Clean.fileName(" ..\u200b. "));
        assertEquals("a b", Clean.line("a\r\n\u0000 \u2066b\uDB40\uDC41"));
        assertEquals("👩‍💻", Clean.text("👩‍💻"));
        assertTrue(Clean.fileName("ü".repeat(500) + ".pdf").endsWith("ü.pdf"));
    }

    @Test
    public void linksSayWhereTheyLead() {
        assertEquals("evil.example", Links.host("https://www.bank.de@evil.example/x"));
        assertEquals("evil.example", Links.host("https://evil.example?x=//bank.de/"));
        assertTrue(Links.host("https://p\u0430ypal.com/").startsWith("xn--"));
        assertTrue(Links.isMisleading("www.bank.de", "https://evil.example/"));
        assertTrue(Links.isMisleading("https://bank.de/login", "http://bank.de.evil.example/login"));
        assertFalse(Links.isMisleading("bank.de", "https://login.bank.de/"));
        assertFalse(Links.isMisleading("Hier klicken", "https://evil.example/"));
        Letter letter = letter("Subject: x\n\nSiehe (https://example.org/a_(b)), www.example.net. Und javascript:x");
        assertEquals(List.of("https://example.org/a_(b)", "https://www.example.net"),
                letter.blocks().get(0).runs().stream().map(Block.Run::link).filter(l -> !l.isEmpty()).toList());
    }

    @Test
    public void quotesAndLinesThatGoOnInPlainText() {
        Letter letter = letter("Content-Type: text/plain; format=flowed\n\n> alt \n> weiter\n>> noch älter\nneu \nweiter\n\n-- \nErika");
        assertEquals(List.of(1, 2, 0), letter.blocks().stream().map(Block::quote).toList());
        assertEquals("alt weiter", letter.blocks().get(0).text());
        assertEquals("neu weiter\n\n-- \nErika", letter.blocks().get(2).text());
    }

    /** Whatever comes, nothing breaks, and nothing takes for ever. */
    @Test(timeout = 60_000)
    public void hostileLetters() {
        String[] bits = {"<", ">", "</", "<table>", "<tr>", "<td>", "</div>", "<div style='", "\"", "'", "=", "&#", "&#x110000;",
            "&", ";", "--a", "\r\n", "\n\n", "Content-Type: multipart/mixed; boundary=a", "Content-Type: text/html", "=?utf-8?Q?",
            "?=", "=?x?B?", "\u202e", "x", " ", "<li>", "<p>", "<!--", "-->", "<script>", "font-size:0", "cid:", "<img src=",
            "filename*0*=", "%C3", "From: ", "(", "<a@b>", ",", "Content-Transfer-Encoding: base64", "https://", "@", ":"};
        Random random = new Random(7);
        for (int i = 0; i < 6000; i++) {
            StringBuilder text = new StringBuilder(i % 2 == 0 ? "Content-Type: text/html\r\n\r\n" : "");
            for (int k = random.nextInt(120); k > 0; k--) {
                text.append(bits[random.nextInt(bits.length)]);
            }
            Digest.of(text.toString().getBytes(StandardCharsets.UTF_8));
        }
        for (String one : List.of("<div>", "<table><tr><td>", "<b>", "<ul><li>", "<blockquote>", "</p>", "&", "<", "<a ", "x=\"")) {
            Digest.of(("Content-Type: text/html\r\n\r\n" + one.repeat(1_000_000 / one.length())).getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder nested = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            nested.append("Content-Type: multipart/mixed; boundary=b").append(i).append("\r\n\r\n--b").append(i).append("\r\n");
        }
        Digest.of(nested.toString().getBytes(StandardCharsets.UTF_8));
        Digest.of(("Content-Type: multipart/mixed; boundary=b\r\n\r\n" + "--b\r\n\r\n".repeat(100_000)).getBytes(StandardCharsets.UTF_8));
        Digest.of(("From: " + "(".repeat(100_000) + "\r\nTo: " + "a@b,".repeat(100_000) + "\r\nSubject: " + "=?".repeat(100_000)
                + "\r\nCc: " + "=?utf-8?Q?a?=".repeat(20_000) + "\r\n\r\nx").getBytes(StandardCharsets.UTF_8));
    }
}
