package de.schliweb.carrier;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;
import de.schliweb.carrier.core.CollectorTest;
import de.schliweb.carrier.core.DraftsTest;
import de.schliweb.carrier.core.EnvelopeTest;
import de.schliweb.carrier.core.KeyringTest;
import de.schliweb.carrier.core.LetterTest;
import de.schliweb.carrier.core.ReviewTest;
import de.schliweb.carrier.core.SendTest;
import de.schliweb.carrier.core.SenderTest;
import de.schliweb.carrier.core.ShelfTest;
import de.schliweb.carrier.core.SuitesTest;
import de.schliweb.carrier.core.WkdTest;
import de.schliweb.carrier.pgp.PgpTest;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Result;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;

/**
 * Runs the core's tests on Android, whose TLS, ciphers, character sets and regular expressions are
 * not those of the JDK, and the app's own that need no screen. Written by hand so that JUnit remains the only thing the tests need.
 */
public final class CoreOnAndroid extends Instrumentation {
    /** The app under test, for tests that store something. */
    static Context app;
    /** For tests that start a screen. */
    static Instrumentation instrumentation;

    /** "-e only CollectorTest" or "-e only CollectorTest#aNewLetterComesByItself": nothing else runs. */
    private String only;
    /** "-e demo full" or "-e demo empty": no tests, see {@link Demo}. */
    private String demo;
    /** "-e shots de" or "-e shots en": no tests, but the pictures for the stores, see {@link Shots}. */
    private String shots;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        only = arguments == null ? null : arguments.getString("only");
        demo = arguments == null ? null : arguments.getString("demo");
        shots = arguments == null ? null : arguments.getString("shots");
        if (arguments != null && arguments.getString("megabytes") != null) {
            MeasureTest.megabytes = Integer.parseInt(arguments.getString("megabytes"));
        }
        if (arguments != null && arguments.getString("letters") != null) {
            MeasureTest.letters = Integer.parseInt(arguments.getString("letters"));
        }
        start();
    }

    @Override
    public void onStart() {
        app = getTargetContext();
        instrumentation = this;
        // Where the tests may put their files: Android has no folder for all.
        System.setProperty("java.io.tmpdir", app.getCacheDir().getPath());
        System.setProperty("carrier.keys", "kept"); // no test asks the web for anybody's key
        if (demo != null) {
            Demo.start(this, demo.equals("empty")); // and stays, for somebody to look at the app
            return;
        }
        if (shots != null) {
            Shots.take(this, shots);
            return;
        }
        JUnitCore core = new JUnitCore();
        core.addListener(new RunListener() {
            // Said at once: a test that never ends would otherwise keep all the others' answers.
            @Override
            public void testStarted(Description test) {
                Log.i("CoreOnAndroid", "started " + test.getDisplayName());
            }

            @Override
            public void testFailure(Failure failure) {
                Log.e("CoreOnAndroid", "failed " + failure.getTestHeader() + "\n" + failure.getTrace());
            }
        });
        Result result = core.run(chosen());
        StringBuilder text = new StringBuilder("\n");
        for (Failure failure : result.getFailures()) {
            text.append(failure.getTestHeader()).append('\n').append(failure.getTrace());
        }
        text.append(result.wasSuccessful() ? "OK" : "FAILED")
                .append(": ")
                .append(result.getRunCount())
                .append(" tests, ")
                .append(result.getFailureCount())
                .append(" failed, ")
                .append(result.getIgnoreCount())
                .append(" left out\n");
        Bundle bundle = new Bundle();
        bundle.putString(REPORT_KEY_STREAMRESULT, text.toString());
        finish(result.wasSuccessful() ? Activity.RESULT_OK : Activity.RESULT_CANCELED, bundle);
    }

    private Request chosen() {
        Class<?>[] all = {
            LetterTest.class, ReviewTest.class, ShelfTest.class, SenderTest.class, SuitesTest.class, DraftsTest.class, CollectorTest.class, SendTest.class,
            WkdTest.class, PgpTest.class, EnvelopeTest.class, KeyringTest.class,
            WorkshopTest.class, DeskTest.class, ScreenTest.class, WatchTest.class
        };
        if (only == null) {
            return Request.classes(all);
        }
        String[] parts = only.split("#", 2);
        if (parts[0].equals("MeasureTest")) {
            // only when asked for: it takes minutes
            return parts.length == 1 ? Request.aClass(MeasureTest.class) : Request.method(MeasureTest.class, parts[1]);
        }
        for (Class<?> one : all) {
            if (one.getSimpleName().equals(parts[0])) {
                return parts.length == 1 ? Request.aClass(one) : Request.method(one, parts[1]);
            }
        }
        throw new IllegalArgumentException(only);
    }
}
