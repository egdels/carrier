package de.schliweb.carrier;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/** Only says that nothing is here yet; the core has to pass its tests on Android first. */
public final class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setText(R.string.not_yet);
        int edge = Math.round(24 * getResources().getDisplayMetrics().density);
        text.setPadding(edge, edge, edge, edge);
        text.setFitsSystemWindows(true);
        setContentView(text);
    }
}
