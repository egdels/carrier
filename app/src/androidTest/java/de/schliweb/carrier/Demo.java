package de.schliweb.carrier;

import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Office;
import de.schliweb.carrier.core.Post;

/**
 * For looking at the app without a mail server: starts an invented one on the device with invented letters,
 * and the app with an account for it, kept apart from the user's own. It runs until the app is stopped:
 * {@code adb shell am instrument -e demo full de.schliweb.carrier.test/de.schliweb.carrier.CoreOnAndroid};
 * "-e demo empty" leaves the account out, to try the form. The port is in the log.
 */
final class Demo {
    private Demo() {}

    private static byte[] file(String name) throws java.io.IOException {
        try (var in = Demo.class.getResourceAsStream("/" + name)) {
            return in.readAllBytes();
        }
    }

    static void start(Instrumentation by, boolean isEmpty) {
        try {
            Context app = by.getTargetContext();
            Carrier.folder = app.getCacheDir().toPath().resolve("demo");
            Carrier.alias = "carrier-demo";
            Carrier.startAnew(app);
            Carrier.set(app, "screen.open", "true"); // so that pictures of the screen can be taken to look at it
            Post post = new Post();
            Samples.fill(post);
            Office office = new Office(); // takes what is sent, and passes nothing on
            Log.i("Demo", "port " + post.port() + ", for sending " + office.port() + ", fingerprint " + post.fingerprint());
            if (!isEmpty) {
                Carrier.desk(app).put(new Account(Desk.newId(), "Erika", "localhost", post.port(), Post.USER, post.fingerprint())
                        .withSender(new Account.Sender("Erika Muster", "erika@example.org", "localhost", office.port(),
                                post.fingerprint(), "Erika Muster")), Post.PASSWORD);
                // One letter that came encrypted and signed, with the keys for it, made with GnuPG for the tests.
                Carrier.desk(app).keys().keepOwnKey(file("erika-secret.asc"), "geheim-12345");
                Carrier.desk(app).keys().keepOtherKeys(file("karl-public.asc"));
                post.put("INBOX", ("From: Karl Beispiel <karl@example.org>\r\nTo: erika@example.org\r\nSubject: Vertraulich\r\n"
                        + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                        + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                        + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n"
                        + new String(file("to-erika-signed.asc"), java.nio.charset.StandardCharsets.UTF_8) + "\r\n--b--\r\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8), "", java.time.Instant.now().plusSeconds(60));
            }
            by.startActivitySync(new Intent(app, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            Log.e("Demo", "failed", e);
            by.finish(0, new Bundle());
        }
    }
}
