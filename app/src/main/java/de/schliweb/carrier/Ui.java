package de.schliweb.carrier;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Typeface;
import android.text.format.DateFormat;
import android.text.format.DateUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Shelf;
import java.util.Date;

/** Small things all screens need. */
final class Ui {
    private Ui() {}

    static int dp(Context context, float dp) {
        return Math.round(dp * context.getResources().getDisplayMetrics().density);
    }

    /** A colour of the system's look, so that light and dark both fit. */
    static int color(Context context, int attribute) {
        TypedArray found = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return found.getColor(0, 0xFF808080);
        } finally {
            found.recycle();
        }
    }

    static TextView text(Context context, CharSequence words, boolean isSmall) {
        TextView view = new TextView(context);
        view.setTextAppearance(isSmall ? android.R.style.TextAppearance_DeviceDefault_Small
                : android.R.style.TextAppearance_DeviceDefault_Medium);
        view.setText(words);
        return view;
    }

    /** What is written into it later is also said by a screen reader, without the user having to look for it. */
    static TextView aloud(TextView view) {
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return view;
    }

    /** Set once by whatever part of the app comes first; for words that are needed where no screen is at hand. */
    static volatile Context app;

    /** The line a screen begins with: a screen reader can jump to it. */
    static TextView heading(TextView view) {
        view.setAccessibilityHeading(true);
        return view;
    }

    static TextView bold(TextView view, boolean is) {
        view.setTypeface(Typeface.DEFAULT, is ? Typeface.BOLD : Typeface.NORMAL);
        return view;
    }

    static LinearLayout column(Context context) {
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    static LinearLayout.LayoutParams wide() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams wide(Context context, int topDp) {
        LinearLayout.LayoutParams how = wide();
        how.topMargin = dp(context, topDp);
        return how;
    }

    /** A field whose words the keyboard shall not keep, and that no other app fills in. */
    static android.widget.EditText input(Context context) {
        android.widget.EditText field = new android.widget.EditText(context);
        field.setImeOptions(field.getImeOptions() | android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }

    static void pad(View view, int dp) {
        int edge = dp(view.getContext(), dp);
        view.setPadding(edge, edge, edge, edge);
    }

    /** Today the time, else the day. */
    static String when(Context context, long millis) {
        Date date = new Date(millis);
        return DateUtils.isToday(millis) ? DateFormat.getTimeFormat(context).format(date)
                : DateFormat.getDateFormat(context).format(date);
    }

    static String whenExactly(Context context, long millis) {
        Date date = new Date(millis);
        return DateFormat.getLongDateFormat(context).format(date) + ", " + DateFormat.getTimeFormat(context).format(date);
    }

    static void copy(Context context, String text) {
        context.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", text));
    }

    /** What a folder is for says how it is called here; the others keep the server's name. */
    static String name(Context context, Shelf.Folder folder) {
        int known = switch (folder.role()) {
            case "inbox" -> R.string.folder_inbox;
            case "drafts" -> R.string.folder_drafts;
            case "sent" -> R.string.folder_sent;
            case "archive" -> R.string.folder_archive;
            case "junk" -> R.string.folder_junk;
            case "trash" -> R.string.folder_trash;
            default -> 0;
        };
        return known == 0 ? folder.shown() : context.getString(known);
    }

    /** In words somebody can do something with, as far as that goes. */
    static String why(Exception reason) {
        if (reason == null) {
            return "";
        }
        // What the system says of a network is English and for programmers: the common cases in the user's words.
        Context here = app;
        if (here != null) {
            if (reason instanceof java.net.UnknownHostException) {
                return here.getString(R.string.why_nohost);
            }
            if (reason instanceof java.net.SocketTimeoutException) {
                return here.getString(R.string.why_timeout);
            }
            if (reason instanceof java.net.ConnectException || reason instanceof java.net.NoRouteToHostException) {
                return here.getString(R.string.why_noconnection);
            }
            if (reason instanceof java.io.EOFException || reason instanceof java.net.SocketException) {
                return here.getString(R.string.why_broken);
            }
        }
        String said = reason.getLocalizedMessage();
        String kind = reason.getClass().getSimpleName();
        return said == null || said.isBlank() ? kind : said;
    }

    static String state(Context context, Collector.State state) {
        return switch (state.doing()) {
            case CONNECTING -> context.getString(R.string.state_connecting);
            case FETCHING -> context.getString(R.string.state_fetching, state.folder(), state.done(), state.total());
            case READING_ANEW -> context.getString(R.string.state_anew, state.done(), state.total());
            case WAITING -> context.getString(R.string.state_waiting);
            case OFFLINE -> context.getString(R.string.state_offline, why(state.reason()));
            case LOGIN_REFUSED -> context.getString(R.string.state_refused);
            case NO_PASSWORD -> context.getString(R.string.state_nopassword);
            case UNKNOWN_CERTIFICATE -> context.getString(R.string.state_certificate);
            case FAILED -> context.getString(R.string.state_failed, why(state.reason()));
        };
    }

    static boolean needsHelp(Collector.State state) {
        return switch (state.doing()) {
            case LOGIN_REFUSED, NO_PASSWORD, UNKNOWN_CERTIFICATE -> true;
            default -> false;
        };
    }
}
