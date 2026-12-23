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

    /** What the theme has under this name, e.g. the answer of a row to a finger. */
    static int resource(Context context, int attribute) {
        TypedArray found = context.obtainStyledAttributes(new int[] {attribute});
        try {
            return found.getResourceId(0, 0);
        } finally {
            found.recycle();
        }
    }

    static TextView text(Context context, CharSequence words, boolean isSmall) {
        TextView view = new TextView(context);
        view.setTextSize(isSmall ? 14 : 16);
        view.setTextColor(context.getColor(isSmall ? R.color.muted : R.color.text));
        view.setLineSpacing(0, 1.15f);
        view.setText(words);
        return view;
    }

    // ---- The look: round signs to press, one filled button for what a screen is for, quiet ones for the rest

    /** A sign in a circle. It has no words, so it is given some for who listens instead of looking. */
    static android.widget.ImageButton round(Context context, int sign, CharSequence says) {
        android.widget.ImageButton button = new android.widget.ImageButton(context);
        button.setImageResource(sign);
        button.setImageTintList(android.content.res.ColorStateList.valueOf(context.getColor(R.color.accent)));
        button.setBackgroundResource(R.drawable.round_button);
        button.setScaleType(android.widget.ImageView.ScaleType.CENTER);
        button.setContentDescription(says);
        button.setTooltipText(says);
        return button;
    }

    /** How a round sign stands in a line: 48dp, with a little room before it. */
    static LinearLayout.LayoutParams round(Context context) {
        LinearLayout.LayoutParams how = new LinearLayout.LayoutParams(dp(context, 48), dp(context, 48));
        how.setMarginStart(dp(context, 8));
        return how;
    }

    /** The one thing a screen is there for. */
    static android.widget.Button filled(Context context, CharSequence words) {
        android.widget.Button button = new android.widget.Button(context);
        button.setText(words);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(context.getColor(R.color.on_brand));
        button.setBackgroundResource(R.drawable.filled_button);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(context, 52));
        button.setMinimumHeight(dp(context, 52));
        button.setPadding(dp(context, 24), 0, dp(context, 24), 0);
        return button;
    }

    /** Everything else that can be pressed: words in the app's colour, nothing around them. */
    static android.widget.Button quiet(Context context, CharSequence words) {
        android.widget.Button button = new android.widget.Button(context);
        button.setText(words);
        button.setAllCaps(false);
        button.setTextSize(16);
        button.setTextColor(new android.content.res.ColorStateList(new int[][] {{-android.R.attr.state_enabled}, {}},
                new int[] {context.getColor(R.color.outline), context.getColor(R.color.accent)}));
        button.setBackgroundResource(R.drawable.plain_button);
        button.setStateListAnimator(null);
        button.setMinHeight(dp(context, 48));
        button.setMinimumHeight(dp(context, 48));
        button.setMinWidth(dp(context, 48));
        button.setMinimumWidth(dp(context, 48));
        button.setPadding(dp(context, 16), 0, dp(context, 16), 0);
        return button;
    }

    /** A field with a line around it, as those are that stand alone or in a form. */
    static android.widget.EditText boxed(android.widget.EditText field) {
        Context context = field.getContext();
        field.setBackgroundResource(R.drawable.input);
        field.setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12));
        field.setMinHeight(dp(context, 52));
        field.setMinimumHeight(dp(context, 52));
        field.setTextSize(16);
        return field;
    }

    /** A notice on a ground of its own, with round corners. */
    static void card(View view) {
        Context context = view.getContext();
        view.setBackgroundResource(R.drawable.card);
        view.setPadding(dp(context, 16), dp(context, 12), dp(context, 16), dp(context, 12));
    }

    /** With room to the sides of the screen, and above. */
    static LinearLayout.LayoutParams inset(Context context, int topDp) {
        LinearLayout.LayoutParams how = wide(context, topDp);
        how.setMarginStart(dp(context, 16));
        how.setMarginEnd(dp(context, 16));
        return how;
    }

    /** "Name &lt;address&gt;" with the address quieter than the name, but all of it there. */
    static CharSequence sender(Context context, String from, boolean isBold) {
        int at = from.endsWith(">") ? from.lastIndexOf(" <") : -1;
        android.text.SpannableString marked = new android.text.SpannableString(from);
        if (isBold) {
            marked.setSpan(new android.text.style.StyleSpan(Typeface.BOLD), 0, at > 0 ? at : from.length(), 0);
        }
        if (at > 0) {
            marked.setSpan(new android.text.style.ForegroundColorSpan(context.getColor(R.color.muted)), at, from.length(), 0);
            marked.setSpan(new android.text.style.RelativeSizeSpan(0.85f), at, from.length(), 0);
        }
        return marked;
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

    /**
     * A field whose words the keyboard shall not keep, and that no other app fills in. Saying that it is not
     * important for filling in is not enough: newer systems offer their own lists all the same, for anything that
     * looks like an address, and fill every such field at once. A field of no kind is left alone.
     */
    static android.widget.EditText input(Context context) {
        android.widget.EditText field = new android.widget.EditText(context) {
            @Override
            public int getAutofillType() {
                return View.AUTOFILL_TYPE_NONE;
            }
        };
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

    /** A fingerprint in groups of four, as people read them to each other. */
    static String fingerprint(String hex) {
        return hex.replaceAll("(.{4})(?=.)", "$1 ");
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
