package de.schliweb.carrier;

import android.app.AlertDialog;
import android.content.Context;
import java.lang.ref.WeakReference;

/** A question to the user. The last one is remembered, so that a test can answer it. */
final class Asking extends AlertDialog.Builder {
    private static volatile WeakReference<AlertDialog> last = new WeakReference<>(null);

    Asking(Context context) {
        super(context);
    }

    @Override
    public AlertDialog create() {
        AlertDialog made = super.create();
        last = new WeakReference<>(made);
        return made;
    }

    /** The question asked last, or null if it is answered or there was none. */
    static AlertDialog last() {
        AlertDialog made = last.get();
        return made != null && made.isShowing() ? made : null;
    }
}
