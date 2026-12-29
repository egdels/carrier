package de.schliweb.carrier;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Office;
import de.schliweb.carrier.core.Post;
import de.schliweb.carrier.pgp.Pgp;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Takes the pictures for the stores, with invented letters from invented servers on the device, see fastlane/shots.sh:
 * "-e shots de" or "-e shots en". They end up in the app's cache, in the folder "shots".
 */
final class Shots {
    private final Instrumentation by;
    private final boolean isGerman;
    private final File into;
    private Activity screen;

    private Shots(Instrumentation by, boolean isGerman) {
        this.by = by;
        this.isGerman = isGerman;
        into = new File(by.getTargetContext().getCacheDir(), "shots");
    }

    static void take(Instrumentation by, String language) {
        Bundle said = new Bundle();
        try {
            new Shots(by, language.equals("de")).take();
            said.putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nOK: shots\n");
            by.finish(Activity.RESULT_OK, said);
        } catch (Exception | AssertionError e) {
            said.putString(Instrumentation.REPORT_KEY_STREAMRESULT, "\nFAILED: " + android.util.Log.getStackTraceString(e) + "\n");
            by.finish(Activity.RESULT_CANCELED, said);
        }
    }

    private String in(String german, String english) {
        return isGerman ? german : english;
    }

    private void take() throws Exception {
        Context app = by.getTargetContext();
        Carrier.folder = app.getCacheDir().toPath().resolve("shots-data");
        Carrier.alias = "carrier-shots";
        Carrier.startAnew(app);
        Carrier.set(app, "screen.open", "true");
        MainActivity.readAfter = 600_000;
        into.mkdirs();
        try (Post own = new Post(); Post club = new Post(); Office office = new Office()) {
            fill(own, club);
            Desk desk = Carrier.desk(app);
            desk.put(new Account(Desk.newId(), in("Privat", "Private"), "localhost", own.port(), Post.USER, own.fingerprint())
                    .withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(), own.fingerprint(), "Erika")),
                    Post.PASSWORD);
            desk.put(new Account(Desk.newId(), in("Verein", "Club"), "localhost", club.port(), Post.USER, club.fingerprint())
                    .withSender(new Account.Sender("Erika Muster", "club@example.org", "localhost", office.port(), own.fingerprint(), "Erika")),
                    Post.PASSWORD);
            desk.keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
            desk.keys().keepOtherKeys(file("karl-public.asc"));
            screen = by.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            until("listed", () -> rows() == 10);
            picture(1);

            open(in("Wanderung am Sonntag", "Hike on Sunday"));
            until("read", () -> view("back") != null);
            picture(2);
            click("back");
            until("back", () -> rows() == 10);

            type("search", in("rechn", "invoi"));
            until("found", () -> rows() > 0 && rows() < 10);
            picture(3);
            type("search", "");
            until("all again", () -> rows() == 10);

            click("title");
            until("folders", () -> Asking.last() != null);
            picture(4);
            by.runOnMainSync(() -> Asking.last().dismiss());

            open(in("Vertraulich: Vertragsentwurf", "Confidential: draft contract"));
            until("opened", () -> view("back") != null);
            picture(6);
            click("back");
            until("back", () -> rows() == 10);

            click("write");
            until("writing", () -> view("send") != null);
            type("to", "Karl Beispiel <karl@example.org>");
            type("subject", in("Unterlagen für Freitag", "Papers for Friday"));
            type("text", in("Hallo Karl,\n\ndie Unterlagen für Freitag sind fertig. Ich bringe sie ausgedruckt mit.\n\nPasst dir 10 Uhr?\n\n-- \nErika\n",
                    "Hello Karl,\n\nthe papers for Friday are ready. I will bring them printed.\n\nDoes 10 o'clock suit you?\n\n-- \nErika\n"));
            by.runOnMainSync(() -> {
                for (String tag : new String[] {"sign", "encrypt"}) {
                    if (view(tag) instanceof android.widget.CompoundButton box && !box.isChecked()) {
                        box.performClick();
                    }
                }
            });
            picture(5);
            by.runOnMainSync(screen::finish);
            Carrier.startAnew(app);
        }
    }

    private static byte[] file(String name) throws IOException {
        try (var in = Shots.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    private void put(Post post, String box, String from, String subject, String words, boolean isRead, Instant when) {
        post.put(box, ("From: " + from + "\r\nTo: erika@example.org\r\nSubject: " + word(subject) + "\r\nContent-Type: text/plain; charset=utf-8\r\n\r\n"
                + words + "\r\n").getBytes(StandardCharsets.UTF_8), isRead ? "\\Seen" : "", when);
    }

    /** A header holds ASCII only. */
    private static String word(String text) {
        return "=?utf-8?b?" + Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP) + "?=";
    }

    /** Signed by Karl and encrypted to Erika, as it would come. */
    private byte[] sealed(String words) throws Exception {
        return Pgp.encrypt(("Content-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: 8bit\r\n\r\n" + words).getBytes(StandardCharsets.UTF_8),
                file("erika-public.asc"), List.of("C1564E50F77CAF336FEE13507E98D22DCD6423E3"), file("karl-secret.asc"), null);
    }

    private void fill(Post own, Post club) throws Exception {
        Instant now = Instant.now();
        own.put("INBOX", ("From: Karl Beispiel <karl@example.org>\r\nTo: erika@example.org\r\nSubject: "
                + word(in("Vertraulich: Vertragsentwurf", "Confidential: draft contract")) + "\r\n"
                + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n"
                + new String(sealed(in("Hallo Erika,\r\n\r\nhier ist der Entwurf für den Vertrag. Bitte sieh dir vor allem den dritten Absatz an.\r\n\r\n"
                        + "Bis Freitag brauche ich deine Antwort.\r\n\r\nViele Grüße\r\nKarl\r\n",
                        "Hello Erika,\r\n\r\nhere is the draft of the contract. Please look at the third paragraph in particular.\r\n\r\n"
                        + "I need your answer by Friday.\r\n\r\nKind regards\r\nKarl\r\n")), StandardCharsets.UTF_8) + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8),
                "", now.minusSeconds(600));
        club.put("INBOX", ("From: Anna Beispiel <anna@example.org>\r\nTo: club@example.org\r\nSubject: "
                + word(in("Wanderung am Sonntag", "Hike on Sunday")) + "\r\nContent-Type: multipart/related; boundary=b\r\n\r\n"
                + "--b\r\nContent-Type: text/html; charset=utf-8\r\n\r\n"
                + in("<p>Liebe Wandergruppe,</p><p>am <b>Sonntag</b> geht es auf den Aussichtsberg. Das Wetter soll gut werden.</p>",
                        "<p>Dear hikers,</p><p>on <b>Sunday</b> we walk up to the viewpoint. The weather should be fine.</p>")
                + "<img src='cid:p'>"
                + in("<ul><li>Treffpunkt: 9 Uhr am Bahnhof</li><li>Strecke: 12 km</li><li>Mitbringen: Regenjacke und Brotzeit</li></ul>"
                        + "<p>Die Karte steht auf <a href='https://example.org/karte'>https://example.org/karte</a>.</p><p>Bis Sonntag!<br>Anna</p>",
                        "<ul><li>Meeting point: 9 am at the station</li><li>Distance: 12 km</li><li>Bring: a rain jacket and a snack</li></ul>"
                        + "<p>The map is at <a href='https://example.org/map'>https://example.org/map</a>.</p><p>See you on Sunday!<br>Anna</p>")
                + "\r\n--b\r\nContent-Type: image/png\r\nContent-ID: <p>\r\nContent-Transfer-Encoding: base64\r\n\r\n" + hills()
                + "\r\n--b--\r\n").getBytes(StandardCharsets.UTF_8), "", now.minusSeconds(2400));
        put(own, "INBOX", in("Stadtwerke", "City Utilities") + " <service@example.com>", in("Ihre Rechnung für Dezember", "Your invoice for December"),
                in("Guten Tag, Ihre neue Rechnung liegt bereit.", "Hello, your new invoice is ready."), true, now.minusSeconds(9000));
        put(club, "INBOX", "Jonas Muster <jonas@example.org>", in("Protokoll der Sitzung", "Minutes of the meeting"),
                in("Hallo zusammen, hier ist das Protokoll von gestern.", "Hello everyone, here are yesterday's minutes."), false, now.minusSeconds(86_400));
        put(own, "INBOX", in("Buchladen", "Bookshop") + " <shop@example.com>", in("Ihre Bestellung ist da", "Your order has arrived"),
                in("Das Buch liegt für Sie zur Abholung bereit.", "Your book is ready to be collected."), true, now.minusSeconds(100_000));
        put(own, "INBOX", "Mia Muster <mia@example.org>", in("Kommst du zum Essen?", "Coming for dinner?"),
                in("Wir kochen am Samstag, ab 18 Uhr.", "We are cooking on Saturday, from 6 pm."), true, now.minusSeconds(180_000));
        put(club, "INBOX", in("Kasse", "Treasurer") + " <money@example.org>", in("Rechnung für die Hütte", "Invoice for the cabin"),
                in("Die Rechnung für das Wochenende ist bezahlt.", "The invoice for the weekend is paid."), true, now.minusSeconds(260_000));
        put(own, "INBOX", in("Zahnarztpraxis", "Dental Practice") + " <office@example.com>", in("Erinnerung an Ihren Termin", "Reminder of your appointment"),
                in("Wir freuen uns auf Ihren Besuch.", "We look forward to your visit."), true, now.minusSeconds(350_000));
        put(club, "INBOX", in("Verein", "Hiking Club") + " <club@example.org>", in("Rundbrief zum Jahresende", "End of year newsletter"),
                in("Liebe Mitglieder, ein gutes Jahr geht zu Ende.", "Dear members, a good year comes to its end."), true, now.minusSeconds(440_000));
        put(own, "INBOX", in("Bibliothek", "Library") + " <info@example.com>", in("Leihfrist verlängert", "Loan extended"),
                in("Ihre Medien sind bis Januar verlängert.", "Your loans are extended until January."), true, now.minusSeconds(520_000));
        put(own, in("Archiv", "Archive"), in("Werkstatt", "Bike Workshop") + " <info@example.com>", in("Rechnung Fahrradreparatur", "Invoice for the bicycle repair"),
                in("Vielen Dank für Ihren Auftrag.", "Thank you for your order."), true, now.minusSeconds(4_000_000));
        put(own, in("Reisen", "Travel"), in("Bahn", "Railway") + " <info@example.com>", in("Ihre Fahrkarte", "Your ticket"), "…", true, now.minusSeconds(5_000_000));
        put(club, in("Vorstand", "Board"), "Jonas Muster <jonas@example.org>", in("Termine", "Dates"), "…", false, now.minusSeconds(700_000));
    }

    /** A drawn landscape, so that no foreign picture is needed. */
    private static String hills() {
        Bitmap image = Bitmap.createBitmap(900, 460, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(image);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setShader(new LinearGradient(0, 0, 0, 460, Color.rgb(0x6F, 0xB1, 0xE4), Color.rgb(0xFD, 0xEB, 0xCB), Shader.TileMode.CLAMP));
        canvas.drawRect(0, 0, 900, 460, paint);
        paint.setShader(null);
        paint.setColor(Color.rgb(0xFF, 0xF6, 0xD6));
        canvas.drawCircle(690, 120, 46, paint);
        int[] colors = {Color.rgb(0x8F, 0xAE, 0xC4), Color.rgb(0x5E, 0x8F, 0x86), Color.rgb(0x3B, 0x6E, 0x54)};
        float[][] tops = {{260, 120, 250, 150, 270}, {330, 250, 340, 240, 310}, {400, 370, 330, 390, 360}};
        for (int i = 0; i < colors.length; i++) {
            Path hill = new Path();
            hill.moveTo(0, tops[i][0]);
            for (int k = 1; k < 5; k++) {
                float before = (k - 1) * 225f;
                hill.cubicTo(before + 110, tops[i][k - 1], before + 115, tops[i][k], before + 225, tops[i][k]);
            }
            hill.lineTo(900, 460);
            hill.lineTo(0, 460);
            hill.close();
            paint.setColor(colors[i]);
            canvas.drawPath(hill, paint);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        image.compress(Bitmap.CompressFormat.PNG, 90, out);
        return Base64.encodeToString(out.toByteArray(), Base64.CRLF);
    }

    private View view(String tag) {
        return screen.findViewById(android.R.id.content).findViewWithTag(tag);
    }

    private int rows() {
        return view("list") instanceof ListView list ? list.getAdapter().getCount() : -1;
    }

    private void click(String tag) {
        by.runOnMainSync(() -> view(tag).performClick());
    }

    private void type(String tag, String words) {
        by.runOnMainSync(() -> ((EditText) view(tag)).setText(words));
    }

    private void open(String subject) {
        by.runOnMainSync(() -> {
            ListView list = (ListView) view("list");
            for (int i = 0; i < list.getAdapter().getCount(); i++) {
                if (((Entry) list.getAdapter().getItem(i)).subject().equals(subject)) {
                    list.performItemClick(null, i, i);
                    return;
                }
            }
            throw new AssertionError("no letter: " + subject);
        });
    }

    private void until(String what, Callable<Boolean> reached) throws Exception {
        for (int i = 0; i < 1000; i++) {
            AtomicReference<Boolean> is = new AtomicReference<>(false);
            by.runOnMainSync(() -> {
                try {
                    is.set(reached.call());
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            if (is.get()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("did not happen: " + what);
    }

    private void picture(int number) throws Exception {
        by.runOnMainSync(() -> {
            if (view("list") != null) {
                view("list").setVerticalScrollBarEnabled(false);
            }
            if (screen.getCurrentFocus() instanceof EditText field) {
                field.setCursorVisible(false);
            }
        });
        Thread.sleep(2500); // letters are read in a process of their own, and what moves comes to rest
        Bitmap seen = by.getUiAutomation().takeScreenshot();
        try (FileOutputStream out = new FileOutputStream(new File(into, number + ".png"))) {
            seen.compress(Bitmap.CompressFormat.PNG, 100, out);
        }
    }
}
