package de.schliweb.carrier;

import android.graphics.Bitmap;
import android.graphics.Color;
import de.schliweb.carrier.core.Post;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Base64;

/** Invented letters of every kind, for the tests of the screens and for looking at them. */
final class Samples {
    private Samples() {}

    static String picture(int width, int height) {
        Bitmap image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        image.eraseColor(Color.rgb(0x2F, 0x6F, 0xAB));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        image.compress(Bitmap.CompressFormat.PNG, 90, out);
        image.recycle();
        return Base64.getMimeEncoder().encodeToString(out.toByteArray());
    }

    /** Fifty plain ones in the inbox, then some that show what a letter can hold, and a second folder. */
    static void fill(Post post) {
        Instant now = Instant.now();
        for (int i = 1; i <= 50; i++) {
            post.put("INBOX", "Subject: Rundbrief Nummer " + i + "\nFrom: Verein <verein@example.org>\nTo: erika@example.org\n\n"
                    + "Liebe Mitglieder,\ndies ist der Rundbrief Nummer " + i + ".\n", i % 3 == 0 ? "" : "\\Seen",
                    now.minusSeconds(86400L * (60 - i)));
        }
        post.put("Archiv", "Subject: Alte Rechnung\nFrom: laden@example.org\n\nVielen Dank für den Einkauf in Köln.\n", "\\Seen",
                now.minusSeconds(86400L * 400));
        post.put("INBOX", "Subject: Unterlagen\nFrom: Max Mustermann <max@example.org>\nTo: erika@example.org\n"
                + "Content-Type: multipart/mixed; boundary=x\n\n--x\nContent-Type: text/plain; charset=utf-8\n\n"
                + "Hallo Erika,\nanbei die Unterlagen.\n\n> Kannst du sie mir schicken?\n\nGruß Max\n--x\n"
                + "Content-Type: application/pdf; name=unterlagen.pdf\nContent-Disposition: attachment; filename=unterlagen.pdf\n\n"
                + "kein echtes PDF\n--x--\n", "", now.minusSeconds(7200));
        post.put("INBOX", "Subject: Ihr Konto wurde gesperrt\nFrom: =?utf-8?q?Ihre_Bank_=3Cservice=40bank.example=3E?= <x@evil.example>\n"
                + "To: erika@example.org\nContent-Type: text/html; charset=utf-8\n\n"
                + "<h1>Wichtig</h1><p>Bitte melden Sie sich <b>sofort</b> an: <a href='http://evil.example/login'>www.bank.example</a></p>"
                + "<script>alert(1)</script><img src='http://evil.example/track.gif'>"
                + "<ul><li>erstens</li><li>zweitens</li></ul><blockquote>ein Zitat</blockquote>"
                + "<table><tr><td>Betrag</td><td>100 €</td></tr><tr><td>Frist</td><td>heute</td></tr></table>"
                + "<p>Oder ehrlich: <a href='https://example.org/hilfe'>https://example.org/hilfe</a>, "
                + "<a href='mailto:hilfe@example.org'>hilfe@example.org</a></p>\n", "", now.minusSeconds(3600));
        post.put("INBOX", "Subject: Bild vom Ausflug\nFrom: Anna <anna@example.org>\nTo: erika@example.org\n"
                + "Content-Type: multipart/related; boundary=b\n\n--b\nContent-Type: text/html; charset=utf-8\n\n"
                + "<p>vorher</p><img src='cid:p'><p>nachher</p>\n--b\nContent-Type: image/png\nContent-ID: <p>\n"
                + "Content-Transfer-Encoding: base64\n\n" + picture(300, 200) + "\n--b--\n", "", now.minusSeconds(600));
    }
}
