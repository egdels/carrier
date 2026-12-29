package de.schliweb.carrier;

import android.app.AlertDialog;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Smtp;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The screen a letter is written on. It stays until the server has said yes, so that nothing written is lost
 * when sending fails; and what stands there is kept on the device a moment after every change, since the
 * system may end the app whenever it is not in front.
 *
 * <p>It belongs to the process, not to a screen: Android builds the screen anew when the device goes dark or
 * the type gets larger, and the letter, its files and a sending that is under way have to outlive that. What
 * would have to be asked while no screen is there waits until one is.
 */
final class Writing {
    /** Where the letter goes. Never called on the main thread, and it knows of no screen. */
    interface Office {
        void send(Draft draft, String id) throws IOException;

        /** Ends a sending that is under way; does not wait. {@link #send} then fails, with what became of the letter. */
        void stop(String id);

        /** Once more, after {@link Collector.NoCopy}. */
        void copy(Draft draft, String id) throws IOException;

        /** Keeps it on this device, in place of what was kept before. */
        void keep(Draft draft, String id, boolean wasSending) throws IOException;

        /** It is not needed here any more. */
        void drop() throws IOException;

        /** Into the folder for drafts. */
        void toServer(Draft draft, String id) throws IOException;

        /** Those one has written with whose name or address is like what was typed, the likeliest first. */
        List<Address> like(String typed);

        /** Whether there is an OpenPGP key of one's own for the address this is written from. Not on the screen's thread. */
        boolean canSeal(String address);

        /** The addresses this can be written from: where it is no answer, those of all accounts. The one chosen decides which account sends. */
        default List<Address> senders() {
            return List.of();
        }

        /** What is put under a letter from this address; may be empty. */
        default String signature(Address from) {
            return "";
        }

        /** Those of a draft there is no key for. */
        List<String> withoutKey(Draft draft) throws IOException;

        /** Asks the domains of these for their keys and keeps what they offer; waits for them. */
        List<de.schliweb.carrier.pgp.Keys.Found> findKeys(List<String> addresses);

        /** Those of these addresses whose domain has not said yet whether it offers a key. */
        default List<String> unanswered(List<String> addresses) {
            return List.of();
        }
    }

    // ---- Signing and encrypting

    private android.widget.CheckBox sign;
    private android.widget.CheckBox encrypt;
    private LinearLayout seals;
    private TextView sealed;
    private boolean isSigned;
    private boolean isEncrypted;
    /** Null until it is known whether there is a key of one's own to do it with. */
    private Boolean canSeal;
    private String sealedSaid = "";
    private boolean isSealedFine;
    private int askedKeys;
    /** Keys fetched from the domains of those this letter goes to. */
    private final List<de.schliweb.carrier.pgp.Keys.Found> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Beside the keeping: other people's servers are waited for here. */
    private final ExecutorService checking = Executors.newSingleThreadExecutor(run -> new Thread(run, "check keys"));
    /** The last looking for keys; sending waits for it. */
    private volatile Future<?> checked;
    /** The status says that a key is missing: no longer true once the letter is changed. */
    private boolean saysNoKey;

    private void buildSeals(LinearLayout form) {
        seals = new LinearLayout(screen);
        seals.setTag("seals");
        sign = new android.widget.CheckBox(screen);
        sign.setText(R.string.write_sign);
        sign.setTag("sign");
        encrypt = new android.widget.CheckBox(screen);
        encrypt.setText(R.string.write_encrypt);
        encrypt.setTag("encrypt");
        for (android.widget.CheckBox one : List.of(sign, encrypt)) {
            one.setTextSize(16);
            one.setMinHeight(Ui.dp(screen, 48));
            one.setMinimumHeight(Ui.dp(screen, 48));
            one.setPadding(Ui.dp(screen, 4), 0, Ui.dp(screen, 24), 0);
            seals.addView(one);
        }
        sign.setChecked(isSigned);
        encrypt.setChecked(isEncrypted);
        sign.setOnCheckedChangeListener((box, is) -> {
            isSigned = is;
            changed();
            checkKeys();
        });
        encrypt.setOnCheckedChangeListener((box, is) -> {
            if (is == isEncrypted) {
                return;
            }
            if (!is && begun.isEncrypted()) {
                // What is quoted came encrypted: it does not go out readable without a word.
                AlertDialog asked = new Asking(screen).setTitle(R.string.write_unprotect_title).setMessage(R.string.write_unprotect_words)
                        .setNegativeButton(R.string.cancel, (dialog, which) -> encrypt.setChecked(true))
                        .setPositiveButton(R.string.write_unprotect_yes, (dialog, which) -> {
                            isEncrypted = false;
                            changed();
                            checkKeys();
                        }).create();
                asked.setOnCancelListener(dialog -> encrypt.setChecked(true));
                asked.show();
                return;
            }
            isEncrypted = is;
            changed();
            checkKeys();
        });
        form.addView(seals, Ui.wide());
        sealed = Ui.aloud(Ui.text(screen, "", true));
        sealed.setTag("sealed");
        form.addView(sealed, Ui.wide());
        showSeals();
        if (canSeal == null) {
            ownKey();
        }
    }

    /** That there is no key, and what the domain has to do with it: only what it said is said of it. */
    private String noKey(android.content.Context words, List<String> missing) {
        return words.getString(office.unanswered(missing).isEmpty() ? R.string.write_nokey
                : R.string.write_nokey_unreached, String.join(", ", missing));
    }

    /** The address this is written from. */
    private Address from;

    /** Whether there is a key of one's own for the address this is written from. */
    private void ownKey() {
        Address whose = from;
        checking.execute(() -> {
            boolean can;
            try {
                can = office.canSeal(whose.address());
            } catch (RuntimeException e) {
                can = false;
            }
            boolean is = can;
            MAIN.post(() -> {
                if (whose != from) {
                    return; // another address was chosen meanwhile
                }
                canSeal = is;
                showSeals();
                checkKeys();
            });
        });
    }

    /** Several addresses: written from the one that was written to, or from another. */
    private void chooseFrom(TextView shown, List<Address> senders) {
        if (!isEnabled) {
            return; // it is on its way
        }
        Sheet sheet = new Sheet(screen, screen.getString(R.string.write_from));
        for (int i = 0; i < senders.size(); i++) {
            Address one = senders.get(i);
            sheet.button("from-" + i, one.toString(), () -> {
                if (one != from && isEnabled) {
                    String signed = de.schliweb.carrier.core.Senders.resigned(text.getText().toString(), office.signature(from), office.signature(one), quoted);
                    from = one;
                    if (!signed.contentEquals(text.getText())) {
                        int caret = Math.min(Math.max(text.getSelectionStart(), 0), signed.length());
                        text.getText().replace(0, text.length(), signed);
                        text.setSelection(Math.min(caret, text.length()));
                    }
                    if (!isUnsure) {
                        id = Draft.newId(one); // it names the domain, and the one before is nobody's business
                    }
                    shown.setText(screen.getString(R.string.write_from) + ": " + one + " \u25be");
                    canSeal = null;
                    changed();
                    ownKey();
                }
            });
        }
        sheet.show();
    }

    /** The two are offered once there is a key to do it with; what was begun protected stays in sight without one. */
    private void showSeals() {
        boolean can = Boolean.TRUE.equals(canSeal);
        seals.setVisibility(can || isSigned || isEncrypted ? View.VISIBLE : View.GONE);
        if (Boolean.FALSE.equals(canSeal) && (isSigned || isEncrypted)) {
            saySealed(screen.getString(R.string.write_nokey_own, from.address()), false); // it stays as asked for, and is not sent
        } else {
            saySealed(sealedSaid, isSealedFine);
        }
    }

    private void saySealed(String words, boolean isFine) {
        sealedSaid = words;
        isSealedFine = isFine;
        sealed.setText(words);
        sealed.setVisibility(words.isEmpty() ? View.GONE : View.VISIBLE);
        // What was fetched is something to know, not something that is wrong.
        Ui.bold(sealed, !isFine);
        sealed.setTextColor(screen.getColor(isFine ? R.color.muted : R.color.error));
    }

    /** The addresses in this field that are written to the end: none while the cursor is in it, and nothing that is no address. */
    private static List<Address> written(EditText field, boolean isMeant) {
        return !isMeant && field.isFocused() ? List.of() : read(field).stream().filter(Draft::isGood).toList();
    }

    /** Says while writing whom there is no key for, and asks their domains for one; asked again whenever the draft is kept. */
    private void checkKeys() {
        checkKeys(false);
    }

    /** @param isMeant the letter is being sent: the addresses are written, wherever the cursor still stands */
    private void checkKeys(boolean isMeant) {
        int mine = ++askedKeys;
        if (!Boolean.TRUE.equals(canSeal)) {
            return;
        }
        if (!isEncrypted) {
            saySealed("", false);
            return;
        }
        Draft draft = draft();
        // Whom it goes to as far as that is written: neither asked about nor missed before.
        Draft written = new Draft(draft.from(), written(to, isMeant), written(cc, isMeant), written(bcc, isMeant), "", "", "", List.of(), List.of());
        android.content.Context words = screen.getApplicationContext();
        checked = checking.submit(() -> {
            String said;
            boolean isFine = false;
            try {
                List<String> without = office.withoutKey(written);
                if (!without.isEmpty() && draft.canBeEncrypted()) {
                    List<de.schliweb.carrier.pgp.Keys.Found> offered = office.findKeys(without);
                    if (!offered.isEmpty()) {
                        fetched.addAll(offered);
                        without = office.withoutKey(written);
                    }
                }
                // What was fetched is said for as long as the letter goes to that address: one may want to compare it.
                List<String> all = draft.recipients();
                String taken = fetched.stream().filter(one -> all.stream().anyMatch(to -> to.equalsIgnoreCase(one.address())))
                        .map(one -> words.getString(R.string.write_key_found, one.address(), one.address().substring(one.address().lastIndexOf('@') + 1),
                                Ui.fingerprint(one.fingerprint()))).distinct().collect(java.util.stream.Collectors.joining("\n"));
                isFine = draft.canBeEncrypted() && without.isEmpty();
                said = !draft.canBeEncrypted() ? words.getString(R.string.write_bcc_encrypted)
                        : without.isEmpty() ? taken : noKey(words, without)
                                + (taken.isEmpty() ? "" : "\n" + taken);
            } catch (IOException | RuntimeException e) {
                said = words.getString(R.string.write_nokey_own, draft.from().address());
            }
            String its = said;
            boolean fine = isFine;
            MAIN.post(() -> {
                if (mine == askedKeys && isEncrypted && !isEnded) {
                    saySealed(its, fine);
                }
            });
        });
    }

    /** No more are offered: the keyboard leaves little room. */
    private static final int MOST_OFFERS = 4;
    /** Under each field for addresses, what is offered for it. */
    private final java.util.Map<EditText, LinearLayout> offers = new java.util.HashMap<>();

    private static final android.os.Handler MAIN = new android.os.Handler(android.os.Looper.getMainLooper());

    /** That long after a change it is kept, and with it what was typed since. The tests have less patience. */
    static volatile long keepAfter = 3000;

    /**
     * All files together. A letter lies in the memory as a whole, more than once while it is sent, and a phone
     * has less of that than a computer; most servers take no more anyway.
     */
    static final long MOST_BYTES = 25L << 20;

    /** As it is shown now; another one after {@link #attach}. */
    View view;
    /** Names it among those kept on the device. */
    final String key;
    private MainActivity screen;
    private final Draft begun;
    private final Office office;
    private EditText to;
    private EditText cc;
    private EditText bcc;
    private EditText subject;
    private EditText text;
    private LinearLayout attached;
    private TextView status;
    /** What could not be attached: stays in sight until the letter is sent, or somebody would miss it. */
    private TextView lost;
    private Button send;
    private View attach;
    private String said = "";
    private boolean isSaidBad;
    private boolean isEnabled = true;
    /** What has to be asked or told once a screen is there again. */
    private Runnable waiting;
    private final Runnable keepSoon = () -> keep(this.isUnsure);
    private boolean isKeepingSoon;
    /** One after the other, so that an older state never replaces a newer one. */
    private final ExecutorService keeping = Executors.newSingleThreadExecutor(run -> new Thread(run, "keep draft"));
    /** Nobody knows whether it was sent already. */
    private boolean isUnsure;
    private final List<Draft.File> files = new ArrayList<>();
    /** The same however often it is tried: many servers then notice a letter that comes twice. */
    private volatile String id;
    /** What stood below the signature at the beginning. */
    private final String quoted;
    private boolean isSending;
    /** The letter is on its way to the server: the button to send is the one to stop it. */
    private boolean isOnItsWay;
    private boolean isStopping;
    private int loading;
    private final List<String> missing = new ArrayList<>();
    private boolean isChanged;
    private boolean isEnded;

    /**
     * @param key see {@link de.schliweb.carrier.core.Drafts.Kept#key}
     * @param before its {@code Message-ID} if it was begun earlier, or null
     * @param isUnsure see {@link de.schliweb.carrier.core.Drafts.Kept#wasSending}
     */
    Writing(MainActivity screen, String key, Draft begun, String before, boolean isUnsure, Office office) {
        this.screen = screen;
        this.key = key;
        this.begun = begun;
        this.office = office;
        this.isUnsure = isUnsure;
        id = before == null ? Draft.newId(begun.from()) : before;
        List<Address> senders = office.senders();
        from = senders.size() < 2 ? begun.from()
                : senders.stream().filter(one -> one.address().equalsIgnoreCase(begun.from().address())).findFirst().orElse(senders.get(0));
        isChanged = before != null;
        quoted = before == null ? de.schliweb.carrier.core.Senders.quoted(begun.text(), office.signature(begun.from())) : "";
        isSigned = begun.isSigned();
        isEncrypted = begun.isEncrypted();

        for (Draft.File one : begun.files()) {
            take(one);
        }
        if (isUnsure) {
            said = screen.getString(R.string.write_unsure_short);
            isSaidBad = true;
        }
        build(begun);
    }

    /** Another screen has come in place of the one before: everything is drawn anew, as it stands. */
    void attach(MainActivity fresh) {
        Draft now = draft();
        screen = fresh;
        build(now);
        Runnable asked = waiting;
        waiting = null;
        if (asked != null) {
            asked.run();
        }
    }

    private boolean isShown() {
        return !screen.isDestroyed() && !screen.isFinishing();
    }

    private void build(Draft now) {
        LinearLayout all = Ui.column(screen);
        view = all;
        LinearLayout top = new LinearLayout(screen);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(screen, 8), Ui.dp(screen, 8), Ui.dp(screen, 16), Ui.dp(screen, 8));
        View back = Ui.round(screen, R.drawable.ic_back, screen.getString(R.string.back));
        back.setTag("back");
        back.setOnClickListener(v -> close());
        top.addView(back, Ui.round(screen));
        top.addView(new View(screen), new LinearLayout.LayoutParams(0, 1, 1));
        attach = Ui.round(screen, R.drawable.ic_attach, screen.getString(R.string.write_attach));
        attach.setTag("attach");
        attach.setOnClickListener(v -> screen.chooseFiles());
        top.addView(attach, Ui.round(screen));
        send = Ui.filled(screen, screen.getString(R.string.write_send));
        send.setMinHeight(Ui.dp(screen, 48));
        send.setMinimumHeight(Ui.dp(screen, 48));
        send.setTag("send");
        send.setOnClickListener(v -> send());
        LinearLayout.LayoutParams last = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        last.setMarginStart(Ui.dp(screen, 12));
        top.addView(send, last);
        all.addView(top, Ui.wide());

        status = Ui.aloud(Ui.text(screen, "", true));
        status.setTag("status");
        status.setPadding(Ui.dp(screen, 24), Ui.dp(screen, 4), Ui.dp(screen, 24), Ui.dp(screen, 4));
        status.setVisibility(View.GONE);
        all.addView(status, Ui.wide());

        ScrollView scroll = new ScrollView(screen);
        scroll.setFillViewport(true);
        LinearLayout form = Ui.column(screen);
        form.setPadding(Ui.dp(screen, 24), 0, Ui.dp(screen, 24), Ui.dp(screen, 16));
        scroll.addView(form);
        List<Address> senders = office.senders();
        TextView shown = Ui.text(screen, screen.getString(R.string.write_from) + ": " + from + (senders.size() > 1 ? " \u25be" : ""), true);
        shown.setPadding(0, Ui.dp(screen, 4), 0, Ui.dp(screen, 8));
        shown.setTag("from");
        if (senders.size() > 1) {
            shown.setMinHeight(Ui.dp(screen, 48)); // large enough for a finger
            shown.setGravity(android.view.Gravity.CENTER_VERTICAL);
            shown.setContentDescription(screen.getString(R.string.write_from_choose, from.toString()));
            shown.setOnClickListener(v -> chooseFrom(shown, senders));
        }
        form.addView(shown, Ui.wide());
        buildSeals(form);
        int people = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        to = field(form, R.string.write_to, written(now.to()), people, "to");
        cc = field(form, R.string.write_cc, written(now.cc()), people, "cc");
        bcc = field(form, R.string.write_bcc, written(now.bcc()), people, "bcc");
        subject = field(form, R.string.write_subject, now.subject(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, "subject");
        attached = Ui.column(screen);
        form.addView(attached, Ui.wide());
        lost = Ui.aloud(Ui.text(screen, "", true));
        lost.setTag("lost");
        lost.setVisibility(View.GONE);
        form.addView(lost, Ui.wide());
        text = Ui.input(screen);
        text.setBackground(null);
        text.setPadding(0, Ui.dp(screen, 16), 0, Ui.dp(screen, 16));
        text.setTextSize(16);
        text.setLineSpacing(0, 1.15f);
        text.setHint(R.string.write_text);
        text.setTag("text");
        text.setGravity(Gravity.TOP | Gravity.START);
        text.setMinLines(8);
        text.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        text.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        text.setText(now.text());
        form.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        all.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        files.forEach(this::show);
        lost.setText(String.join("\n", missing));
        lost.setVisibility(missing.isEmpty() ? View.GONE : View.VISIBLE);

        TextWatcher watcher = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence was, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence is, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable is) {
                changed();
            }
        };
        for (EditText one : List.of(to, cc, bcc, subject, text)) {
            one.addTextChangedListener(watcher);
        }
        tell(said, isSaidBad);
        enable(isEnabled);
        (now.to().isEmpty() ? to : text).requestFocus();
        text.setSelection(0);
    }

    /** What could not be read for sure was kept as it stood: it is put back the same. */
    private static String written(List<Address> all) {
        return all.size() == 1 && all.get(0).name().isEmpty() && !Draft.isGood(all.get(0)) ? all.get(0).address() : Draft.written(all);
    }

    /** A line of the letter's head: what it is stands before it and stays there, then a thin line. */
    private EditText field(LinearLayout form, int hint, String value, int type, String tag) {
        EditText field = Ui.input(screen);
        field.setId(View.generateViewId());
        field.setBackground(null);
        field.setPadding(0, Ui.dp(screen, 12), 0, Ui.dp(screen, 12));
        field.setTextSize(16);
        field.setMinHeight(Ui.dp(screen, 48));
        field.setMinimumHeight(Ui.dp(screen, 48));
        TextView label = Ui.text(screen, screen.getString(hint), true);
        label.setLabelFor(field.getId());
        label.setMinWidth(Ui.dp(screen, 72));
        label.setPadding(0, 0, Ui.dp(screen, 8), 0);
        LinearLayout line = new LinearLayout(screen);
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(label);
        line.addView(field, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        form.addView(line, Ui.wide());
        View rule = new View(screen);
        rule.setBackgroundColor(screen.getColor(R.color.soft));
        form.addView(rule, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(screen, 2)));
        field.setInputType(type);
        // Over several lines: a name can be made as long as it takes to push the real address out of sight.
        field.setHorizontallyScrolling(false);
        field.setMaxLines(6);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setText(value);
        field.setTag(tag);
        if ((type & InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS) != 0) {
            LinearLayout offered = Ui.column(screen);
            offered.setTag("offers-" + tag);
            form.addView(offered, Ui.wide());
            offers.put(field, offered);
            field.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence was, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence is, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable is) {
                    field.post(() -> offer(field)); // once the caret has moved as well
                }
            });
            field.setOnFocusChangeListener((view, has) -> {
                if (!has) {
                    offered.removeAllViews();
                    checkKeys(); // the address is written: is there a key for it
                }
            });
        }
        return field;
    }

    // ---- Addresses one has written with before

    /** Where the address begins that the caret is in; commas within quotes are part of a name. */
    private static int start(EditText field) {
        int start = 0;
        boolean isQuoted = false;
        String text = field.getText().toString();
        for (int i = 0; i < Math.min(Math.max(field.getSelectionEnd(), 0), text.length()); i++) {
            isQuoted ^= text.charAt(i) == '"';
            start = text.charAt(i) == ',' && !isQuoted ? i + 1 : start;
        }
        return start;
    }

    private void offer(EditText field) {
        LinearLayout offered = offers.get(field);
        offered.removeAllViews();
        if (!field.isFocused() || !field.isEnabled()) {
            return;
        }
        String text = field.getText().toString();
        int start = start(field);
        String typed = text.substring(start, Math.min(Math.max(field.getSelectionEnd(), start), text.length())).strip();
        // A whole address needs no offer, and the only ones left would be longer ones that begin like it.
        List<Address> whole = Draft.addresses(typed);
        if (typed.length() < 2 || typed.contains(">") || whole.size() == 1 && Draft.isGood(whole.get(0))) {
            return;
        }
        office.like(typed).stream().filter(one -> !one.address().equalsIgnoreCase(typed)).limit(MOST_OFFERS).forEach(one -> {
            // The name and, always and whole, the address: a name can be anything.
            LinearLayout row = Ui.column(screen);
            row.setMinimumHeight(Ui.dp(screen, 56));
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(Ui.dp(screen, 72), Ui.dp(screen, 8), 0, Ui.dp(screen, 8)); // under the field, not under what it is called
            row.setBackgroundResource(Ui.resource(screen, android.R.attr.selectableItemBackground));
            row.setTag("offer");
            row.setFocusable(true);
            row.setContentDescription(Draft.written(List.of(one)));
            if (!one.name().isEmpty()) {
                row.addView(Ui.text(screen, one.name(), false), Ui.wide());
            }
            row.addView(Ui.text(screen, one.address(), !one.name().isEmpty()), Ui.wide());
            row.setOnClickListener(view -> take(field, one));
            offered.addView(row, Ui.wide());
        });
    }

    /** In place of what was typed of it; what stands behind the caret up to the next comma belongs to it. */
    private void take(EditText field, Address one) {
        Editable text = field.getText();
        int start = start(field);
        int end = Math.max(start, Math.min(Math.max(field.getSelectionEnd(), 0), text.length()));
        while (end < text.length() && text.charAt(end) != ',') {
            end++;
        }
        String its = (start == 0 ? "" : " ") + Draft.written(List.of(one)) + (end == text.length() ? ", " : "");
        text.replace(start, end, its);
        field.setSelection(Math.min(start + its.length(), field.length()));
        offers.get(field).removeAllViews();
    }

    // ---- Keeping

    private void changed() {
        if (saysNoKey && !isSending) {
            saysNoKey = false;
            tell("", false);
        }
        isChanged = true;
        if (!isKeepingSoon && !isEnded) {
            isKeepingSoon = true;
            MAIN.postDelayed(keepSoon, keepAfter);
        }
    }

    /** What cannot be read for sure stays as it stands there. */
    private static List<Address> read(EditText field) {
        String written = field.getText().toString();
        return Draft.unclear(written).isEmpty() ? Draft.addresses(written) : List.of(new Address("", written.strip()));
    }

    /** As it stands there now, finished or not. */
    private Draft draft() {
        return new Draft(from, read(to), read(cc), read(bcc), subject.getText().toString(), text.getText().toString(),
                begun.answered(), begun.references(), List.copyOf(files), isSigned, isEncrypted);
    }

    /** Gives what went wrong, or null if it is kept. */
    private Future<Exception> keep(boolean wasSending) {
        MAIN.removeCallbacks(keepSoon);
        isKeepingSoon = false;
        Draft draft = draft();
        checkKeys();
        return keeping.submit(() -> {
            try {
                office.keep(draft, id, wasSending);
                return null;
            } catch (IOException | RuntimeException e) {
                MAIN.post(() -> tell(screen.getString(R.string.write_notkept, Ui.why(e)), true));
                return e;
            }
        });
    }

    /** The app is not in front any more, and may be ended without a word. */
    void leftAlone() {
        if (isKeepingSoon && !isEnded) {
            keep(isUnsure);
        }
    }

    /** After everything that is being kept: otherwise a letter that was sent would be offered again. */
    private void drop() {
        try {
            keeping.submit(() -> {
                try {
                    office.drop();
                } catch (IOException | RuntimeException e) {
                    Carrier.complain("a draft stays", e);
                }
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | RuntimeException e) {
            Carrier.complain("a draft stays", e);
        }
    }

    /**
     * @param isSent it is on its way
     */
    private void end(boolean isSent) {
        isEnded = true;
        waiting = null;
        MAIN.removeCallbacks(keepSoon);
        keeping.shutdown();
        Carrier.ended(this, isSent ? screen.getString(R.string.write_sent) : null);
        if (isShown()) {
            screen.writingEnded(this);
        }
    }

    /** Not on the main thread, where nothing waits for a file. */
    private void dropAndEnd(boolean isSent) {
        isSending = true; // nothing else is begun meanwhile
        enable(false);
        MAIN.removeCallbacks(keepSoon);
        new Thread(() -> {
            drop();
            MAIN.post(() -> {
                isSending = false;
                end(isSent);
            });
        }, "drop draft").start();
    }

    /** It is being sent or saved. */
    boolean isBusy() {
        return isSending;
    }

    /** The way back: nothing written goes without a question. */
    void close() {
        if (isEnded) {
            return;
        }
        if (isSending) {
            tell(screen.getString(R.string.write_wait), false);
            return;
        }
        if (!isChanged && files.isEmpty() && loading == 0) {
            dropAndEnd(false);
            return;
        }
        new Asking(screen).setTitle(R.string.write_leave_title).setMessage(R.string.write_leave)
                .setPositiveButton(R.string.write_leave_save, (dialog, which) -> {
                    if (loading > 0) {
                        tell(screen.getString(R.string.write_stillloading), true);
                    } else if (!isSending && !isEnded) {
                        save();
                    }
                })
                .setNegativeButton(R.string.write_discard_yes, (dialog, which) -> {
                    if (!isSending && !isEnded) {
                        dropAndEnd(false);
                    }
                })
                .setNeutralButton(R.string.write_stay, null).show();
    }

    private void save() {
        isSending = true;
        enable(false);
        tell(screen.getString(R.string.write_saving), false);
        Draft draft = draft();
        Future<Exception> kept = keep(isUnsure);
        new Thread(() -> {
            Exception problem = null;
            Exception notHere = null;
            try {
                notHere = kept.get();
                office.toServer(draft, id);
                drop();
            } catch (Throwable e) {
                problem = known(e);
            }
            Exception e = problem;
            Exception here = notHere;
            MAIN.post(() -> {
                isSending = false;
                if (e != null && here != null) { // neither there nor here: only the screen has it
                    enable(true);
                    tell(screen.getString(R.string.write_savednowhere, Ui.why(e), Ui.why(here)), true);
                    return;
                }
                if (e != null && isShown()) {
                    screen.say(screen.getString(R.string.write_leave_title), screen.getString(R.string.write_savedhere, Ui.why(e)));
                }
                end(false); // if it is kept here, it is offered above the list
            });
        }, "save draft").start();
    }

    // ---- Files

    /** One that still has to be fetched: from the letter that is passed on, or from another app. */
    void await(String name) {
        loading++;
        send.setEnabled(false);
        tell(screen.getString(R.string.write_fetching, name), false);
    }

    /**
     * @param content null if it cannot be had
     * @param problem why not, or null
     */
    void arrived(String name, String type, byte[] content, String problem) {
        loading--;
        if (isEnded) {
            return;
        }
        if (content == null) {
            miss(screen.getString(R.string.write_notattached, name, problem != null ? problem : screen.getString(R.string.save_unreadable)));
        } else {
            add(new Draft.File(name, type, content));
        }
        if (loading == 0 && !isSending) {
            tell(isUnsure ? screen.getString(R.string.write_unsure_short) : "", isUnsure);
            send.setEnabled(true);
        }
    }

    /** How much may still be attached, in bytes. */
    long room() {
        return MOST_BYTES - files.stream().mapToLong(one -> one.content().length).sum();
    }

    private void miss(String words) {
        missing.add(words);
        lost.setText(String.join("\n", missing));
        lost.setVisibility(View.VISIBLE);
    }

    /** False if it is too much; that is said then. */
    private boolean take(Draft.File file) {
        if (file.content().length > room()) {
            missing.add(screen.getString(R.string.write_notattached, file.name(),
                    screen.getString(R.string.write_toomuch, Formatter.formatShortFileSize(screen, MOST_BYTES))));
            return false;
        }
        files.add(file);
        return true;
    }

    private void add(Draft.File file) {
        if (take(file)) {
            show(file);
            changed();
        } else {
            lost.setText(String.join("\n", missing));
            lost.setVisibility(View.VISIBLE);
        }
    }

    private void show(Draft.File file) {
        Button chip = Ui.quiet(screen, file.name() + " (" + Formatter.formatShortFileSize(screen, file.content().length) + ")");
        chip.setBackgroundResource(R.drawable.input);
        chip.setTextColor(screen.getColor(R.color.text));
        chip.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        chip.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_attach, 0, R.drawable.ic_close, 0);
        chip.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(screen.getColor(R.color.muted)));
        chip.setCompoundDrawablePadding(Ui.dp(screen, 12));
        chip.setContentDescription(screen.getString(R.string.write_detach, file.name()));
        chip.setTag("file");
        chip.setOnClickListener(v -> {
            if (!isSending) {
                // Asked first: one touch at the wrong place would take a file out that is missed only by who gets the letter.
                new Asking(screen).setMessage(screen.getString(R.string.write_detach, file.name())).setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.write_detach_yes, (dialog, which) -> {
                            if (!isSending && files.remove(file)) {
                                attached.removeView(chip);
                                changed();
                            }
                        }).show();
            }
        });
        attached.addView(chip, Ui.wide(screen, 8));
    }

    // ---- Sending

    private void send() {
        if (isOnItsWay) {
            if (!isStopping) {
                isStopping = true;
                enable(false);
                tell(screen.getString(R.string.write_stopping), false);
                Thread stopping = new Thread(() -> office.stop(id), "stop sending");
                stopping.setDaemon(true);
                stopping.start();
            }
            return;
        }
        if (isSending || loading > 0 || isEnded) {
            return;
        }
        if (isUnsure) {
            new Asking(screen).setTitle(R.string.write_unsure_title).setMessage(R.string.write_unsure)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.write_send, (dialog, which) -> checkAndSend()).show();
            return;
        }
        checkAndSend();
    }

    private void checkAndSend() {
        List<Address> all = new ArrayList<>();
        for (EditText field : List.of(to, cc, bcc)) {
            String written = field.getText().toString();
            String unclear = Draft.unclear(written);
            if (!unclear.isEmpty()) {
                tell(screen.getString(R.string.write_unclear, unclear), true);
                field.requestFocus();
                return;
            }
            all.addAll(Draft.addresses(written));
        }
        if (all.isEmpty()) {
            tell(screen.getString(R.string.write_nobody), true);
            to.requestFocus();
            return;
        }
        List<Address> bad = all.stream().filter(one -> !Draft.isGood(one)).toList();
        if (!bad.isEmpty()) {
            tell(screen.getString(R.string.write_badaddress, bad.get(0).toString()), true);
            return;
        }
        if (isEncrypted && !read(bcc).isEmpty()) {
            tell(screen.getString(R.string.write_bcc_encrypted), true);
            return;
        }
        if (!missing.isEmpty()) {
            new Asking(screen).setTitle(R.string.write_missing_title)
                    .setMessage(String.join("\n", missing) + "\n\n" + screen.getString(R.string.write_missing))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.write_missing_yes, (dialog, which) -> askSubject()).show();
            return;
        }
        askSubject();
    }

    private void askSubject() {
        if (subject.getText().toString().isBlank()) {
            new Asking(screen).setMessage(R.string.write_nosubject)
                    .setNegativeButton(R.string.cancel, (dialog, which) -> subject.requestFocus())
                    .setPositiveButton(R.string.write_nosubject_yes, (dialog, which) -> reallySend()).show();
            return;
        }
        reallySend();
    }

    private void reallySend() {
        if (isSending || isEnded) {
            return;
        }
        Draft draft = draft();
        isChanged = true; // what was to be sent is not thrown away without a word
        Future<Exception> kept = keep(true); // if the app ends now, nobody knows whether it was sent
        checkKeys(true);
        isSending = true;
        isOnItsWay = true;
        isStopping = false;
        enable(false);
        tell(screen.getString(R.string.write_sending), false);
        // Once, and never again by itself. Not a daemon: a letter on its way is not cut off.
        new Thread(() -> {
            Exception problem = null;
            try {
                Exception notKept = kept.get();
                if (notKept != null) {
                    // Without that mark a letter that may have gone would later be offered as one that has not.
                    throw new IOException(screen.getString(R.string.write_notkept, Ui.why(notKept)));
                }
                // A key that is being fetched right now is there for the letter that is about to go.
                Future<?> last = checked;
                try {
                    if (last != null) {
                        last.get();
                    }
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                    // then it goes with the keys there are, or says which is missing
                }
                office.send(draft, id);
                drop();
            } catch (Throwable e) {
                problem = known(e);
            }
            Exception e = problem;
            MAIN.post(() -> sent(draft, e));
        }, "send").start();
    }

    /** What is thrown when the memory is full is no {@link Exception}. */
    private static Exception known(Throwable e) {
        return e instanceof ExecutionException inner && inner.getCause() instanceof Exception cause ? cause
                : e instanceof Exception known ? known : new IOException(e);
    }

    private void copy(Draft draft) {
        new Thread(() -> {
            Exception problem = null;
            try {
                office.copy(draft, id);
                drop();
            } catch (Throwable e) {
                problem = new Collector.NoCopy(e instanceof IOException known ? known : new IOException(e));
            }
            Exception e = problem;
            MAIN.post(() -> sent(draft, e));
        }, "copy").start();
    }

    private void sent(Draft draft, Exception problem) {
        if (isOnItsWay) { // what comes now, the copy, is after the sending
            isOnItsWay = false;
            enable(false);
        }
        if (problem != null && !isShown()) {
            // Nobody is there to be told or asked. It stays as it is, marked as being sent if nobody knows,
            // and is said when a screen comes; if the app ends before, it is offered above the list.
            isUnsure |= problem instanceof Smtp.Unsure;
            if (!(problem instanceof Collector.NoCopy)) {
                keep(isUnsure);
            }
            waiting = () -> sent(draft, problem);
            return;
        }
        if (problem instanceof Collector.NoCopy copy) {
            // The text is only here now: it goes when somebody says so.
            String why = copy.hasNoFolder() ? screen.getString(R.string.write_nofolder)
                    : screen.getString(R.string.write_nocopy, Ui.why((Exception) copy.getCause()));
            tell(why, true);
            AlertDialog asked = new Asking(screen).setMessage(why + "\n\n" + screen.getString(R.string.write_copy))
                    .setPositiveButton(R.string.write_copy_yes, (dialog, which) -> copy(draft))
                    .setNegativeButton(R.string.write_copy_no, (dialog, which) -> {
                        isSending = false;
                        dropAndEnd(true);
                    }).create();
            asked.setCancelable(false);
            asked.show();
            return;
        }
        isSending = false;
        if (problem == null) {
            end(true);
            return;
        }
        enable(true);
        isUnsure |= problem instanceof Smtp.Unsure;
        keep(isUnsure);
        if (problem instanceof Smtp.Unsure) {
            tell(screen.getString(R.string.write_unsure_short), true);
            screen.say(screen.getString(R.string.write_unsure_title), screen.getString(R.string.write_unsure));
        } else if (problem instanceof Smtp.Stopped) {
            tell(screen.getString(R.string.write_stopped), false);
        } else if (problem instanceof de.schliweb.carrier.core.Envelope.NoKey none) {
            saysNoKey = true;
            tell(screen.getString(R.string.write_failed, none.isOwn() ? screen.getString(R.string.write_nokey_own, from.address())
                    : noKey(screen, none.addresses())), true);
        } else {
            tell(screen.getString(R.string.write_failed, problem instanceof Smtp.Refused refused && !refused.recipient().isEmpty()
                    ? screen.getString(R.string.write_refused, refused.recipient(), refused.getMessage())
                    : problem instanceof Smtp.TooLarge large
                            ? screen.getString(R.string.write_toolarge, Formatter.formatShortFileSize(screen, large.most() * 7 / 10))
                    : Collector.isLoginRefused(problem) ? screen.getString(R.string.sender_refused)
                    : Ui.why(problem)), true);
        }
    }

    private void enable(boolean is) {
        isEnabled = is;
        for (EditText one : List.of(to, cc, bcc, subject, text)) {
            one.setEnabled(is);
        }
        for (int i = 0; i < attached.getChildCount(); i++) {
            attached.getChildAt(i).setEnabled(is);
        }
        send.setEnabled(isOnItsWay ? !isStopping : is && loading == 0);
        send.setText(screen.getString(isOnItsWay ? R.string.write_stop : R.string.write_send));
        sign.setEnabled(is);
        encrypt.setEnabled(is);
        attach.setEnabled(is);
    }

    /** Something to know about how this letter was begun. */
    void say(String words) {
        tell(words, false);
    }

    private void tell(String words, boolean isBad) {
        said = words;
        isSaidBad = isBad;
        status.setText(words);
        status.setVisibility(words.isEmpty() ? View.GONE : View.VISIBLE);
        Ui.bold(status, isBad);
        status.setTextColor(screen.getColor(isBad ? R.color.error : R.color.muted)); // bold as well: not by colour alone
    }
}
