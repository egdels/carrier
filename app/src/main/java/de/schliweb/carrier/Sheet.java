package de.schliweb.carrier;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import de.schliweb.carrier.core.Shelf;

/**
 * Something to choose from, coming up from the lower edge where the thumb is: the folders. Rows with a sign,
 * room around them, and the one that is shown now marked.
 */
final class Sheet {
    private final Activity screen;
    private final LinearLayout rows;
    private AlertDialog shown;

    Sheet(Activity screen, CharSequence title) {
        this.screen = screen;
        rows = Ui.column(screen);
        rows.setPadding(Ui.dp(screen, 12), Ui.dp(screen, 10), Ui.dp(screen, 12), Ui.dp(screen, 20));
        View grip = new View(screen);
        grip.setBackgroundResource(R.drawable.grip);
        grip.setAlpha(0.5f);
        LinearLayout.LayoutParams where = new LinearLayout.LayoutParams(Ui.dp(screen, 36), Ui.dp(screen, 4));
        where.gravity = Gravity.CENTER_HORIZONTAL;
        where.bottomMargin = Ui.dp(screen, 10);
        rows.addView(grip, where);
        TextView head = Ui.heading(Ui.bold(Ui.text(screen, title, false), true));
        head.setTextSize(20);
        head.setPadding(Ui.dp(screen, 12), Ui.dp(screen, 4), Ui.dp(screen, 12), Ui.dp(screen, 8));
        rows.addView(head, Ui.wide());
    }

    /** The sign of what a folder is for. */
    static int sign(Shelf.Folder folder) {
        return switch (folder.role()) {
            case "inbox" -> R.drawable.ic_inbox;
            case "drafts" -> R.drawable.ic_write;
            case "sent" -> R.drawable.ic_sent;
            case "archive" -> R.drawable.ic_archive;
            case "junk" -> R.drawable.ic_junk;
            case "trash" -> R.drawable.ic_delete;
            default -> R.drawable.ic_folder;
        };
    }

    /** A name over the rows that belong to it; with something to press at its end if there is more to it. */
    void group(String name, CharSequence moreSays, Runnable more) {
        LinearLayout line = new LinearLayout(screen);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setPadding(Ui.dp(screen, 12), Ui.dp(screen, 6), 0, 0);
        TextView words = Ui.heading(Ui.bold(Ui.text(screen, name, true), true));
        words.setLetterSpacing(0.04f);
        words.setSingleLine();
        words.setEllipsize(android.text.TextUtils.TruncateAt.END);
        line.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (more != null) {
            android.widget.ImageButton button = new android.widget.ImageButton(screen);
            button.setImageResource(R.drawable.ic_more);
            button.setImageTintList(ColorStateList.valueOf(screen.getColor(R.color.muted)));
            button.setBackgroundResource(R.drawable.plain_button);
            button.setContentDescription(moreSays);
            button.setTooltipText(moreSays);
            button.setTag("more-" + name);
            button.setOnClickListener(v -> leaveFor(more));
            line.addView(button, new LinearLayout.LayoutParams(Ui.dp(screen, 48), Ui.dp(screen, 48)));
        } else {
            line.setMinimumHeight(Ui.dp(screen, 40));
        }
        rows.addView(line, Ui.wide());
    }

    /** One thing to choose; the number, if it is not 0, stands at its end. */
    void row(String tag, int sign, String name, int number, boolean isChosen, Runnable chosen) {
        LinearLayout line = new LinearLayout(screen);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.setMinimumHeight(Ui.dp(screen, 52));
        line.setPadding(Ui.dp(screen, 16), Ui.dp(screen, 6), Ui.dp(screen, 20), Ui.dp(screen, 6));
        line.setBackgroundResource(isChosen ? R.drawable.chosen : R.drawable.plain_button);
        int colour = screen.getColor(isChosen ? R.color.accent : R.color.text);
        ImageView picture = new ImageView(screen);
        picture.setImageResource(sign);
        picture.setImageTintList(ColorStateList.valueOf(screen.getColor(isChosen ? R.color.accent : R.color.muted)));
        line.addView(picture, new LinearLayout.LayoutParams(Ui.dp(screen, 24), Ui.dp(screen, 24)));
        TextView words = Ui.bold(Ui.text(screen, name, false), isChosen);
        words.setTextColor(colour);
        words.setSingleLine();
        words.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams wide = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        wide.setMarginStart(Ui.dp(screen, 16));
        line.addView(words, wide);
        if (number > 0) {
            TextView count = Ui.bold(Ui.text(screen, String.valueOf(number), true), true);
            count.setTextColor(screen.getColor(R.color.accent));
            count.setTag("count-" + tag);
            line.addView(count);
        }
        line.setTag(tag);
        line.setSelected(isChosen);
        line.setFocusable(true);
        line.setContentDescription(number > 0 ? name + ", " + number + " " + screen.getString(R.string.row_unread) : name);
        line.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
                info.setSelected(isChosen);
            }
        });
        line.setOnClickListener(v -> leaveFor(chosen));
        LinearLayout.LayoutParams where = Ui.wide();
        where.topMargin = Ui.dp(screen, 2);
        rows.addView(line, where);
    }

    /** Something else that can be done from here, under the rows. */
    void button(String tag, CharSequence words, Runnable pressed) {
        android.widget.Button button = Ui.quiet(screen, words);
        button.setTag(tag);
        button.setOnClickListener(v -> leaveFor(pressed));
        LinearLayout.LayoutParams where = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        where.topMargin = Ui.dp(screen, 8);
        rows.addView(button, where);
    }

    private void leaveFor(Runnable next) {
        if (shown != null) {
            shown.dismiss();
        }
        next.run();
    }

    void show() {
        if (screen.isDestroyed() || screen.isFinishing()) {
            return;
        }
        ScrollView scroll = new ScrollView(screen);
        scroll.addView(rows);
        shown = new Asking(screen).setView(scroll).create();
        android.view.Window window = shown.getWindow();
        if (window != null) {
            window.setGravity(Gravity.BOTTOM);
            window.setBackgroundDrawableResource(R.drawable.sheet);
            window.setWindowAnimations(android.R.style.Animation_InputMethod); // up from the edge, and down again
            // down to the edge itself, under the bar the system draws there; the rows keep clear of it
            android.view.WindowManager.LayoutParams how = window.getAttributes();
            how.setFitInsetsTypes(0);
            window.setAttributes(how);
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            int below = rows.getPaddingBottom();
            rows.setOnApplyWindowInsetsListener((view, insets) -> {
                view.setPadding(view.getPaddingLeft(), view.getPaddingTop(), view.getPaddingRight(),
                        below + insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom);
                return insets;
            });
        }
        shown.show();
        if (window != null) {
            // as wide as the screen where it is narrow; on a wide one no wider than a hand reaches
            int width = screen.getResources().getDisplayMetrics().widthPixels;
            window.setLayout(Math.min(width, Ui.dp(screen, 560)), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }
}
