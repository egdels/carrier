package de.schliweb.carrier;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import java.lang.ref.WeakReference;

/**
 * A question to the user. It is not put on a screen that has gone: that would end the app. The last one is
 * remembered, so that a test can answer it.
 */
final class Asking extends AlertDialog.Builder {
    private static volatile WeakReference<AlertDialog> last = new WeakReference<>(null);
    private static volatile WeakReference<Context> lastOn = new WeakReference<>(null);
    private final Context context;

    Asking(Context context) {
        super(context);
        this.context = context;
    }

    @Override
    public AlertDialog create() {
        AlertDialog made = super.create();
        if (made.getWindow() != null) {
            made.getWindow().setHideOverlayWindows(true); // what is asked here must be what is seen
            if (context instanceof Activity screen
                    && (screen.getWindow().getAttributes().flags & android.view.WindowManager.LayoutParams.FLAG_SECURE) != 0) {
                made.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
            }
        }
        last = new WeakReference<>(made);
        lastOn = new WeakReference<>(context);
        return made;
    }

    @Override
    public AlertDialog show() {
        if (context instanceof Activity screen && (screen.isDestroyed() || screen.isFinishing())) {
            return create();
        }
        return super.show();
    }

    /** The question asked last, or null if it is answered or there was none. */
    static AlertDialog last() {
        AlertDialog made = last.get();
        // One whose screen is gone still says that it shows, but nobody sees it and nothing can be pressed on it.
        boolean isGone = lastOn.get() instanceof Activity screen && screen.isDestroyed();
        return made != null && made.isShowing() && !isGone ? made : null;
    }
}
