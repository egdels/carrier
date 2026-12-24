package de.schliweb.carrier;

import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.method.LinkMovementMethod;
import android.text.style.BackgroundColorSpan;
import android.text.style.ClickableSpan;
import android.text.style.LeadingMarginSpan;
import android.text.style.QuoteSpan;
import android.text.style.StrikethroughSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * A letter as it is shown. It is made of what the process that reads letters has handed out and {@code Wire}
 * has checked: texts, styles, and addresses of links that only a tap and a question open. Nothing here can
 * run, and nothing is fetched.
 */
final class Paper {
    /** Points of all pictures of one letter together; a phone has less room than a desk. */
    private static final long MOST_POINTS = 20_000_000;
    /** With more pieces than that the screen would stand still for long; then the letter is shown as one text. */
    static final int MOST_PIECES = 1500;
    private static final int LONGEST_TEXT = 400_000;
    /** More pictures are not asked for: each one is decoded by the other process and comes over as a whole. */
    static final int MOST_PICTURES = 40;

    /** A place that waits for its picture. */
    record Frame(int number, LinearLayout place) {}

    private final MainActivity screen;
    private final Entry entry;
    private final Letter letter;
    /** What was searched for when the letter was found: marked where it stands, and the first one brought into view. */
    private final List<String> terms;
    private final List<Frame> frames = new ArrayList<>();
    private TextView firstHit;
    private int firstAt;
    private long points;
    private boolean isText;
    private LinearLayout body;
    private Button how;

    Paper(MainActivity screen, Entry entry, Letter letter, List<String> terms) {
        this.terms = terms;
        this.screen = screen;
        this.entry = entry;
        this.letter = letter;
    }

    List<Frame> frames() {
        return frames;
    }

    View view() {
        LinearLayout all = Ui.column(screen);
        all.setPadding(Ui.dp(screen, 24), Ui.dp(screen, 8), Ui.dp(screen, 24), Ui.dp(screen, 24));
        TextView subject = Ui.bold(Ui.text(screen, letter.subject().isEmpty() ? screen.getString(R.string.letter_nosubject)
                : letter.subject(), false), true);
        subject.setTextSize(22);
        subject.setTag("subject");
        subject.setText(marked(subject.getText()));
        subject.setTextIsSelectable(true);
        subject.setAccessibilityHeading(true);
        all.addView(subject, Ui.wide());
        // Always with the whole address: a name can be anything, also somebody else's address.
        people(all, R.string.letter_from, letter.from(), R.string.letter_nosender);
        people(all, R.string.letter_to, letter.to(), 0);
        people(all, R.string.letter_cc, letter.cc(), 0);
        if (!letter.replyTo().isEmpty() && !letter.replyTo().equals(letter.from())) {
            people(all, R.string.letter_replyto, letter.replyTo(), 0);
        }
        all.addView(Ui.text(screen, Ui.whenExactly(screen, entry.arrived()), true), Ui.wide(screen, 4));
        sealed(all);
        if (letter.remoteImages() > 0) {
            note(all, screen.getResources().getQuantityString(R.plurals.letter_remote, letter.remoteImages(), letter.remoteImages()));
        }
        if (letter.isCut()) {
            note(all, screen.getString(R.string.letter_cut));
        }
        how = Ui.quiet(screen, screen.getString(R.string.letter_astext));
        how.setPadding(0, 0, Ui.dp(screen, 16), 0);
        how.setOnClickListener(v -> {
            isText = !isText;
            fill();
        });
        LinearLayout.LayoutParams small = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        small.topMargin = Ui.dp(screen, 4);
        all.addView(how, small);
        View line = new View(screen);
        line.setBackgroundColor(screen.getColor(R.color.soft));
        LinearLayout.LayoutParams thin = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(screen, 2));
        thin.topMargin = Ui.dp(screen, 4);
        thin.bottomMargin = Ui.dp(screen, 16);
        all.addView(line, thin);
        body = Ui.column(screen);
        body.setTag("body");
        all.addView(body, Ui.wide());
        fill();
        List<Letter.Attachment> attached = letter.attachments().stream().filter(one -> !one.isShown()).toList();
        if (!attached.isEmpty()) {
            all.addView(Ui.bold(Ui.text(screen, screen.getString(R.string.letter_attachments), true), true), Ui.wide(screen, 24));
            for (Letter.Attachment one : attached) {
                Button save = Ui.quiet(screen, one.name() + " (" + android.text.format.Formatter.formatShortFileSize(screen, one.size()) + ")");
                save.setBackgroundResource(R.drawable.input);
                save.setTextColor(screen.getColor(R.color.text));
                save.setGravity(android.view.Gravity.CENTER_VERTICAL | android.view.Gravity.START);
                save.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_attach, 0, 0, 0);
                save.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(screen.getColor(R.color.accent)));
                save.setCompoundDrawablePadding(Ui.dp(screen, 12));
                save.setMinHeight(Ui.dp(screen, 52));
                save.setMinimumHeight(Ui.dp(screen, 52));
                save.setContentDescription(screen.getString(R.string.letter_save_named, one.name()));
                save.setOnClickListener(v -> screen.save(one));
                all.addView(save, Ui.wide(screen, 8));
            }
        }
        return all;
    }

    /** Something to know about this letter, on a ground of its own. */
    private TextView note(LinearLayout all, String words) {
        TextView note = Ui.text(screen, words, true);
        note.setTextColor(screen.getColor(R.color.text));
        Ui.card(note);
        all.addView(note, Ui.wide(screen, 12));
        return note;
    }

    /** What is to be said about a letter that was encrypted or signed. Nothing is claimed that was not checked. */
    private void sealed(LinearLayout all) {
        de.schliweb.carrier.core.Envelope.State seal = letter.seal();
        int lock = switch (seal.lock()) {
            case NONE -> 0;
            case OPENED -> R.string.seal_opened;
            case NO_KEY -> R.string.seal_nokey;
            case NOT_FOR_US -> R.string.seal_notforus;
            case PASSWORD -> R.string.seal_password;
            case UNSAFE -> R.string.seal_unsafe;
            case DAMAGED -> R.string.seal_damaged;
        };
        if (lock != 0) {
            boolean isBad = seal.lock() == de.schliweb.carrier.core.Envelope.Lock.PASSWORD
                    || seal.lock() == de.schliweb.carrier.core.Envelope.Lock.UNSAFE || seal.lock() == de.schliweb.carrier.core.Envelope.Lock.DAMAGED;
            warn(note(all, screen.getString(lock)), isBad).setTag("seal-lock");
        }
        String who = seal.users().isEmpty() ? screen.getString(R.string.seal_nouser) : String.join(", ", seal.users());
        String print = Ui.fingerprint(seal.fingerprint());
        switch (seal.proof()) {
            case NONE -> { }
            case GOOD -> {
                // The key says who signed. Whether that is who the letter claims to be from is another question.
                boolean isSender = letter.from().stream().anyMatch(a -> seal.addresses().contains(a.address().toLowerCase(java.util.Locale.ROOT)));
                warn(note(all, isSender ? screen.getString(R.string.seal_good, who, print)
                        : screen.getString(R.string.seal_good_other, who, print, de.schliweb.carrier.core.Draft.written(letter.from()))), !isSender)
                        .setTag("seal-proof");
            }
            case BAD -> warn(note(all, screen.getString(R.string.seal_bad, who)), true).setTag("seal-proof");
            case UNKNOWN -> note(all, print.isEmpty() ? screen.getString(R.string.seal_unknown)
                    : screen.getString(R.string.seal_unknown_key, print)).setTag("seal-proof");
            case UNCHECKED -> note(all, screen.getString(R.string.seal_unchecked)).setTag("seal-proof");
        }
    }

    /** Something is wrong: bold and in the colour for that, not by colour alone. */
    private TextView warn(TextView note, boolean isBad) {
        if (isBad) {
            Ui.bold(note, true).setTextColor(screen.getColor(R.color.error));
        }
        return note;
    }

    private void people(LinearLayout all, int label, List<Address> who, int ifNone) {
        if (who.isEmpty() && ifNone == 0) {
            return;
        }
        String names = who.isEmpty() ? screen.getString(ifNone)
                : who.stream().limit(50).map(Address::toString).collect(Collectors.joining(", ")) + (who.size() > 50 ? " …" : "");
        // Who it is from decides whether to believe it: as plain to read as the text itself.
        TextView line = Ui.text(screen, screen.getString(label) + ": " + names, label != R.string.letter_from);
        line.setTextIsSelectable(true);
        all.addView(line, Ui.wide(screen, label == R.string.letter_from ? 12 : 4));
    }

    /** How many views the letter would take as it is formatted. */
    private long pieces() {
        long count = 0;
        for (Block block : letter.blocks()) {
            count += 1 + block.rows().size();
        }
        return count;
    }

    /** The words with what was searched for marked. Words can be spread over runs, so it is done on the whole. */
    private SpannableStringBuilder marked(CharSequence words) {
        SpannableStringBuilder all = words instanceof SpannableStringBuilder is ? is : new SpannableStringBuilder(words);
        if (!terms.isEmpty()) {
            for (int[] hit : Folded.places(all.toString(), terms)) {
                all.setSpan(new BackgroundColorSpan(screen.getColor(R.color.hit)), hit[0], hit[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                all.setSpan(new StyleSpan(Typeface.BOLD), hit[0], hit[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return all;
    }

    /** Remembers the first place in the text that is marked. */
    private TextView hit(TextView view) {
        if (firstHit == null && view.getText() instanceof Spanned text) {
            BackgroundColorSpan[] hits = text.getSpans(0, text.length(), BackgroundColorSpan.class);
            int first = -1;
            for (BackgroundColorSpan one : hits) {
                first = first < 0 ? text.getSpanStart(one) : Math.min(first, text.getSpanStart(one));
            }
            if (first >= 0) {
                firstHit = view;
                firstAt = first;
            }
        }
        return view;
    }

    /** Once the letter is laid out: the first hit a little below the upper edge, if it is not in view anyway. */
    private void showHit() {
        TextView view = firstHit;
        int at = firstAt;
        if (view == null) {
            return;
        }
        view.post(() -> {
            android.view.ViewParent around = view.getParent();
            while (around != null && !(around instanceof android.widget.ScrollView)) {
                around = around.getParent();
            }
            if (!(around instanceof android.widget.ScrollView scroll) || view.getLayout() == null) {
                return;
            }
            android.graphics.Rect place = new android.graphics.Rect();
            int line = view.getLayout().getLineForOffset(Math.min(at, view.length()));
            place.set(0, view.getLayout().getLineTop(line), view.getWidth(), view.getLayout().getLineBottom(line));
            scroll.offsetDescendantRectToMyCoords(view, place);
            if (place.bottom > scroll.getScrollY() + scroll.getHeight() || place.top < scroll.getScrollY()) {
                scroll.scrollTo(0, Math.max(0, place.top - scroll.getHeight() / 4));
            }
        });
    }

    private void fill() {
        firstHit = null;
        try {
            fillIn();
        } finally {
            showHit();
        }
    }

    private void fillIn() {
        body.removeAllViews();
        frames.clear();
        points = 0;
        String whole = null;
        if (!isText && (pieces() > MOST_PIECES || (whole = Block.text(letter.blocks())).length() > LONGEST_TEXT)) {
            // Whoever sends ten thousand paragraphs gets them shown as one.
            isText = true;
            how.setEnabled(false);
            TextView why = Ui.text(screen, screen.getString(R.string.letter_long), true);
            why.setTag("long");
            body.addView(why, Ui.wide());
        }
        how.setText(isText ? R.string.letter_formatted : R.string.letter_astext);
        if (isText) {
            String all = whole != null ? whole : Block.text(letter.blocks());
            if (all.length() > LONGEST_TEXT) {
                all = all.substring(0, LONGEST_TEXT) + "\n…\n" + screen.getString(R.string.letter_cut);
            }
            // Another type, so that one sees which of the two it is.
            TextView plain = Ui.text(screen, marked(all), false);
            plain.setTypeface(Typeface.MONOSPACE);
            plain.setTextIsSelectable(true);
            body.addView(hit(plain), Ui.wide());
            return;
        }
        for (Block block : letter.blocks()) {
            switch (block.kind()) {
                case RULE -> {
                    View rule = new View(screen);
                    rule.setBackgroundColor(screen.getColor(R.color.outline));
                    LinearLayout.LayoutParams thin = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, Ui.dp(screen, 1));
                    thin.topMargin = Ui.dp(screen, 8);
                    thin.bottomMargin = Ui.dp(screen, 8);
                    body.addView(rule, thin);
                }
                case IMAGE -> {
                    LinearLayout place = Ui.column(screen);
                    body.addView(place, Ui.wide(screen, 6));
                    if (frames.size() < MOST_PICTURES) {
                        frames.add(new Frame(block.image(), place));
                    } else {
                        place.addView(Ui.text(screen, screen.getString(R.string.picture_many), true));
                    }
                }
                case TABLE -> {
                    for (List<List<Block.Run>> row : block.rows()) {
                        SpannableStringBuilder cells = new SpannableStringBuilder();
                        for (List<Block.Run> cell : row) {
                            if (cells.length() > 0) {
                                cells.append("  |  ");
                            }
                            append(cells, cell);
                        }
                        body.addView(paragraph(cells, block), Ui.wide(screen, 2));
                    }
                }
                default -> {
                    SpannableStringBuilder words = new SpannableStringBuilder(block.bullet().isEmpty() ? "" : block.bullet() + " ");
                    append(words, block.runs());
                    TextView paragraph = paragraph(words, block);
                    if (block.kind() == Block.Kind.HEADING) {
                        Ui.bold(paragraph, true).setTextSize(18);
                    } else if (block.kind() == Block.Kind.PRE) {
                        paragraph.setTypeface(Typeface.MONOSPACE);
                    }
                    body.addView(paragraph, Ui.wide(screen, 6));
                }
            }
        }
        screen.fetchPictures(this);
    }

    private TextView paragraph(SpannableStringBuilder words, Block block) {
        if (words.length() > 0) {
            int margin = Ui.dp(screen, 12) * block.indent();
            if (margin > 0) {
                words.setSpan(new LeadingMarginSpan.Standard(margin), 0, words.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
            }
            for (int i = 0; i < Math.min(block.quote(), 6); i++) {
                words.setSpan(new QuoteSpan(Ui.color(screen, android.R.attr.textColorSecondary), Ui.dp(screen, 2), Ui.dp(screen, 8)),
                        0, words.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
            }
        }
        TextView paragraph = hit(Ui.text(screen, marked(words), false));
        if (block.quote() > 0) {
            paragraph.setTextColor(Ui.color(screen, android.R.attr.textColorSecondary));
        }
        paragraph.setTextIsSelectable(true); // first: it sets a way of moving of its own, which knows no links
        paragraph.setMovementMethod(LinkMovementMethod.getInstance());
        return paragraph;
    }

    private void append(SpannableStringBuilder words, List<Block.Run> runs) {
        for (Block.Run run : runs) {
            int start = words.length();
            words.append(run.text());
            int end = words.length();
            if (start == end) {
                continue;
            }
            if (run.bold() || run.italic()) {
                words.setSpan(new StyleSpan(run.bold() && run.italic() ? Typeface.BOLD_ITALIC : run.bold() ? Typeface.BOLD : Typeface.ITALIC),
                        start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (run.mono()) {
                words.setSpan(new TypefaceSpan("monospace"), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (run.struck()) {
                words.setSpan(new StrikethroughSpan(), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            if (!run.link().isEmpty()) {
                words.setSpan(new ClickableSpan() {
                    @Override
                    public void onClick(View widget) {
                        screen.ask(run.text(), run.link()); // never opened by the tap alone
                    }

                    @Override
                    public void updateDrawState(TextPaint paint) {
                        super.updateDrawState(paint);
                        paint.setUnderlineText(true);
                    }
                }, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
    }

    /** No more can be shown: the rest need not be decoded. On the main thread. */
    boolean isFull() {
        return points >= MOST_POINTS;
    }

    /** On the main thread, with what the other process has decoded; null if it is no picture. */
    void show(Frame frame, Workshop.Picture picture) {
        frame.place().removeAllViews();
        if (picture == null) {
            frame.place().addView(Ui.text(screen, screen.getString(R.string.picture_none), true));
            return;
        }
        long its = (long) picture.width() * picture.height();
        if (points + its > MOST_POINTS) {
            frame.place().addView(Ui.text(screen, screen.getString(R.string.picture_many), true));
            return;
        }
        points += its;
        ImageView view = new ImageView(screen);
        view.setImageBitmap(Bitmap.createBitmap(picture.pixels(), picture.width(), picture.height(), Bitmap.Config.ARGB_8888));
        view.setAdjustViewBounds(true);
        view.setScaleType(ImageView.ScaleType.FIT_START);
        view.setTag("picture");
        frame.place().addView(view, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
    }
}
