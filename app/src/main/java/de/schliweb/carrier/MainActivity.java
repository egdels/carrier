package de.schliweb.carrier;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import de.schliweb.carrier.core.Account;
import java.util.function.Function;
import java.util.function.Consumer;
import de.schliweb.carrier.core.Drafts;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Clean;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Links;
import de.schliweb.carrier.core.Senders;
import de.schliweb.carrier.core.Setup;
import de.schliweb.carrier.core.Shelf;
import de.schliweb.carrier.core.Tls;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The one screen: the list of letters with its folders and the search, a letter, or the form for an account.
 * It only shows; what it shows belongs to the process, see {@link Carrier}, and outlives it.
 *
 * <p>On the server only that changes which the user does here: a letter that was read is marked as read, one
 * that is deleted goes to the trash, one that is written is sent. Nothing is done twice by itself.
 */
public final class MainActivity extends Activity implements Carrier.Listener {
    private enum Showing { START, FORM, LIST, LETTER, WRITE, SENDER, KEYS }

    private static final int SAVE = 1;
    private static final int ATTACH = 2;
    private static final int KEY_OWN = 3;
    private static final int KEY_OTHERS = 4;
    /** A file that is larger is no key. */
    private static final int LARGEST_KEY = 1 << 20;
    private static final String ACCOUNT = "account";
    private static final String FOLDER = "folder";
    private static final String OPEN_FOLDER = "open.folder";
    private static final String OPEN_UID = "open.uid";

    private FrameLayout root;
    private Showing showing = Showing.START;
    private boolean isBackWatched;
    private final OnBackInvokedCallback back = this::goBack;

    private Desk desk;
    /** The account shown, by its id; null if there is none. */
    private String account;
    /** The folder shown, by its name on the server; null: the inbox. */
    private String folder;
    /** The inboxes of all accounts are shown as one list; it only counts while there is more than one account. */
    private boolean isAll = true;

    // The list
    private TextView title;
    private TextView state;
    private EditText search;
    private TextView nothing;
    private final Letters letters = new Letters();
    /** Counts what the list was asked to show: an answer to an older question is dropped. */
    private final AtomicInteger wanted = new AtomicInteger();
    private final Runnable searchSoon = this::reload;
    private boolean isReloadPlanned;

    /** What was just moved, for a minute: said above the list, with a way back. */
    private final Runnable forgetNotice = () -> {
        Carrier.Told told = Carrier.told;
        if (told != null && told.until() <= System.currentTimeMillis()) {
            Carrier.told = null;
        }
        if (showing == Showing.LIST) {
            showList();
        }
    };

    // The letter
    /** So long a letter has to be looked at to count as read; the tests have less patience, or more. */
    static volatile long readAfter = 2000;
    /** After how many milliseconds what is kept of a letter is shown, if the letter is not there yet. */
    static volatile long earlyAfter = 400;
    /** Counts the letters opened; also looked at by the thread that reads them. */
    private volatile int reading;
    private Paper paper;
    /** Which letter is open, to open it again on a screen built anew; no folder if none is. */
    private int openFolder = -1;
    private long openUid;
    /** The letter that is shown, once it is; null before. */
    private Letter shown;
    private boolean isSeen;
    private boolean isFlagged;
    /** What is being saved, and of which letter. */
    private Letter.Attachment saving;
    private int savingOf;

    // Writing
    private Writing writing;
    /** What was written and neither sent nor put on the server: offered above the list. */
    private List<Unsent> unsent = List.of();

    /** Without what is attached: that is read only when it is gone on with. */
    private record Unsent(String key, String subject, boolean wasSending, long time) {}

    @Override
    protected void onCreate(Bundle before) {
        super.onCreate(before);
        Ui.app = getApplicationContext();
        Carrier.screenCame();
        getWindow().setHideOverlayWindows(true); // no other app lays a window over what is asked here
        if (!Carrier.isShowable(this)) {
            // Letters are in no picture of the screen and not in the overview of the apps, unless the user wants that.
            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        }
        root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        setContentView(root);
        if (before != null) {
            account = before.getString(ACCOUNT);
            folder = before.getString(FOLDER);
            isAll = before.getBoolean("all", true);
            openFolder = before.getInt(OPEN_FOLDER, -1);
            openUid = before.getLong(OPEN_UID, 0);
        }
        open();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(ACCOUNT, account);
        out.putString(FOLDER, folder);
        out.putBoolean("all", isAll);
        out.putInt(OPEN_FOLDER, showing == Showing.LETTER ? openFolder : -1);
        out.putLong(OPEN_UID, openUid);
    }

    @Override
    protected void onStart() {
        super.onStart();
        Carrier.add(this);
        Notify.clear(this); // they are looked at now
        lockIfDue();
        if (desk != null && Carrier.opened() != desk) {
            // Closed while nobody looked, see Carrier.rest: opened again, and shown as it was.
            desk = null;
            open();
            return;
        }
        Carrier.WORK.execute(Carrier::refresh); // a connection may have died while nobody looked
        if (showing == Showing.LIST) {
            reload();
            tell();
        }
    }

    @Override
    protected void onPause() {
        if (asking != null) {
            asking.cancel(); // asked again when the app comes back
            asking = null;
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        if (writing != null) {
            writing.leftAlone();
        }
        Carrier.remove(this);
        Carrier.leftAt = android.os.SystemClock.elapsedRealtime();
        Carrier.restSoon();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (isChangingConfigurations() && (showing == Showing.FORM || showing == Showing.SENDER || showing == Showing.LIST)) {
            // Built anew at once, for a dark screen or larger type: what was typed is typed there again. It stays
            // in this process and is not handed to the system, since a password may be among it.
            java.util.Map<String, String> typed = new java.util.HashMap<>();
            gather(root, typed);
            Carrier.typed = new Carrier.Typed(showing.name(), formOf, typed);
        } else if (isChangingConfigurations() && showing == Showing.LETTER && search != null && search.length() > 0) {
            // The letter was found by searching: the list behind it is the same afterwards, and so is what is marked.
            Carrier.typed = new Carrier.Typed(showing.name(), null, java.util.Map.of("search", search.getText().toString()));
        }
        Carrier.screenLeft(); // a letter being written stays with the process, see Writing
        super.onDestroy();
    }

    private static void gather(View view, java.util.Map<String, String> typed) {
        if (view instanceof EditText field && field.getTag() instanceof String tag) {
            typed.put(tag, field.getText().toString());
        }
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                gather(group.getChildAt(i), typed);
            }
        }
    }

    /** Which account the form shown is about, null for a new one. */
    private String formOf;

    /** After the screen was built anew: the form that was open, with what was typed into it, or the search. */
    private void typeAgain() {
        Carrier.Typed kept = Carrier.typed;
        Carrier.typed = null;
        if (kept == null || desk == null) {
            return;
        }
        Collector about = kept.account() == null ? null : desk.collector(kept.account());
        if (kept.screen().equals(Showing.FORM.name()) && (about != null || kept.account() == null)) {
            if (showing != Showing.FORM || about != null) {
                showForm(about == null ? null : about.account(), null);
            }
        } else if (kept.screen().equals(Showing.SENDER.name()) && about != null) {
            showSender(about.account(), null);
        } else if (kept.screen().equals(Showing.LETTER.name()) && openFolder >= 0 && search != null) {
            search.setText(kept.typed().getOrDefault("search", "")); // before the letter is there again, which is found beside
            return;
        } else if (!kept.screen().equals(Showing.LIST.name()) || showing != Showing.LIST) {
            return;
        }
        kept.typed().forEach((tag, words) -> {
            if (root.findViewWithTag(tag) instanceof EditText field && !words.equals(field.getText().toString())) {
                field.setText(words);
            }
        });
    }

    /** Turned: only the list is laid out differently then; everything else fits as it is. */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration now) {
        super.onConfigurationChanged(now);
        if (showing == Showing.LIST && desk != null) {
            showList();
        }
    }

    /** Where the list stood when something else was shown over it, and of what it was the list. */
    private int placeFirst;
    private int placeOffset;
    private String placeOf;

    /** Of what the rows of the list are now. */
    private String filledOf;

    private String listed() {
        return (isAll(desk == null ? List.of() : desk.collectors()) ? "all" : account + "\n" + folder) + "\n" + (search == null ? "" : search.getText());
    }

    private void show(Showing what, View view) {
        ListView left = showing == Showing.LIST && what != Showing.LIST ? root.findViewWithTag("list") : null;
        if (left != null && left.getChildCount() > 0) {
            placeFirst = left.getFirstVisiblePosition();
            placeOffset = left.getChildCount() == 0 ? 0 : left.getChildAt(0).getTop();
            placeOf = listed();
        }
        showing = what;
        root.removeAllViews();
        // A screen reader says where one is now.
        view.setAccessibilityPaneTitle(getString(switch (what) {
            case LIST -> R.string.pane_list;
            case LETTER -> R.string.pane_letter;
            case WRITE -> R.string.write_menu;
            case SENDER -> R.string.sender_title;
            case FORM -> R.string.pane_account;
            case KEYS -> R.string.pane_keys;
            default -> R.string.app_name;
        }));
        root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        boolean isMine = what == Showing.LETTER || what == Showing.WRITE || what == Showing.SENDER || what == Showing.KEYS
                || what == Showing.FORM && desk != null && !desk.collectors().isEmpty();
        watchBack(isMine || what == Showing.LIST && search != null && search.length() > 0);
    }

    /** Only while there is somewhere to go back to: otherwise the system closes the app as it always does. */
    private void watchBack(boolean is) {
        if (is == isBackWatched) {
            return;
        }
        isBackWatched = is;
        if (is) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
        } else {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        }
    }

    private void goBack() {
        if (showing == Showing.LIST) {
            search.setText("");
        } else if (showing == Showing.KEYS) {
            showList();
        } else if (showing == Showing.WRITE && writing != null) {
            writing.close(); // asks first; it tells when it has ended
        } else {
            leaveLetter();
            showList();
        }
    }

    /** The letter that was open before Android built the screen anew, if it is still there. */
    private void reopen() {
        int in = openFolder;
        long uid = openUid;
        Collector collector = collector();
        if (in < 0 || collector == null) {
            return;
        }
        Carrier.SEARCH.execute(() -> {
            Entry found = collector.shelf().list(in).stream().filter(one -> one.uid() == uid).findFirst().orElse(null);
            runOnUiThread(() -> {
                if (found != null && showing == Showing.LIST && !isDestroyed() && openFolder == in && openUid == uid) {
                    showLetter(found);
                }
            });
        });
    }

    private void leaveLetter() {
        openFolder = -1;
        reading = reading + 1;
        Carrier.READING.execute(() -> {
            Workshop reads = Carrier.reading();
            if (reads != null && openFolder < 0) {
                reads.forget(); // up to 64 MB that nobody looks at any more
            }
        });
        paper = null;
        shown = null;
    }

    // ---- Opening what is kept

    private void open() {
        TextView wait = Ui.text(this, getString(R.string.starting), true);
        wait.setTextSize(16);
        wait.setGravity(Gravity.CENTER);
        Ui.pad(wait, 32);
        show(Showing.START, wait);
        Carrier.WORK.execute(() -> {
            try {
                Desk opened = Carrier.desk(this);
                runOnUiThread(() -> {
                    if (isDestroyed()) {
                        return;
                    }
                    desk = opened;
                    findUnsent();
                    Writing begun = Carrier.written;
                    if (desk.collectors().isEmpty()) {
                        showForm(null, null);
                        typeAgain();
                    } else if (begun != null) {
                        // Begun on a screen that Android has taken away since: it goes on here, as it stood.
                        writing = begun;
                        begun.attach(this);
                        show(Showing.WRITE, begun.view);
                    } else {
                        showList();
                        reopen();
                        typeAgain();
                    }
                });
            } catch (Secrets.Lost e) {
                runOnUiThread(this::showLost);
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> showFailed(e));
            }
        });
    }

    private void showFailed(Exception e) {
        LinearLayout all = Ui.column(this);
        Ui.pad(all, 24);
        all.addView(Ui.text(this, getString(R.string.failed_start, Ui.why(e)), false), Ui.wide());
        Button again = Ui.filled(this, getString(R.string.again));
        again.setOnClickListener(v -> open());
        all.addView(again, Ui.wide(this, 16));
        show(Showing.START, all);
    }

    /** Nothing is thrown away without the user saying so: the key of everything kept here would be gone for good. */
    private void showLost() {
        LinearLayout all = Ui.column(this);
        Ui.pad(all, 24);
        all.addView(Ui.bold(Ui.text(this, getString(R.string.lost_title), false), true), Ui.wide());
        all.addView(Ui.text(this, getString(R.string.lost), false), Ui.wide(this, 12));
        Button again = Ui.filled(this, getString(R.string.again));
        again.setOnClickListener(v -> open());
        all.addView(again, Ui.wide(this, 16));
        Button anew = Ui.quiet(this, getString(R.string.lost_yes));
        anew.setOnClickListener(v -> new Asking(this).setTitle(R.string.lost_title).setMessage(R.string.lost)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.lost_yes, (dialog, which) -> Carrier.WORK.execute(() -> {
                    try {
                        Carrier.startAnew(this);
                        runOnUiThread(this::open);
                    } catch (IOException | RuntimeException e) {
                        runOnUiThread(() -> showFailed(e));
                    }
                })).show());
        all.addView(anew, Ui.wide(this, 8));
        show(Showing.START, all);
    }

    // ---- An account

    /** Finds the servers of an address; another one in tests, which ask nobody. */
    static volatile java.util.function.Function<String, Setup.Found> finder = Setup::find;

    /**
     * Once an address stands in the field and the field is left, its domain is asked for the servers: only if
     * they are still wanted, and only once for an address.
     */
    private void seek(EditText address, java.util.function.BooleanSupplier isWanted, boolean isEmpty, TextView said,
            java.util.function.Predicate<Setup.Found> fill) {
        String[] asked = {""};
        Runnable seek = () -> {
            String whose = address.getText().toString().trim();
            if (Setup.places(whose).isEmpty() || whose.equals(asked[0]) || !isWanted.getAsBoolean()) {
                return;
            }
            asked[0] = whose;
            String domain = whose.substring(whose.lastIndexOf('@') + 1);
            said.setText(getString(R.string.account_seeking, domain));
            Carrier.WORK.execute(() -> {
                Setup.Found found = finder.apply(whose);
                runOnUiThread(() -> {
                    if (isDestroyed() || !address.isAttachedToWindow() || !whose.equals(address.getText().toString().trim())) {
                        return;
                    }
                    if (found == null || !isWanted.getAsBoolean()) {
                        // where a server already stands, nothing found is nothing to say
                        said.setText(found == null && isEmpty ? getString(R.string.account_found_none, domain) : "");
                        return;
                    }
                    boolean isTaken = fill.test(found);
                    said.setText(isTaken ? getString(found.isSaid() ? R.string.account_found_said : R.string.account_found_usual, domain) : "");
                });
            });
        };
        address.setOnFocusChangeListener((v, has) -> {
            if (!has) {
                seek.run();
            }
        });
        address.setOnEditorActionListener((v, action, event) -> {
            seek.run();
            return false; // the keyboard goes on to the next field as it would
        });
        address.post(seek); // what stands there from the beginning
    }

    private EditText field(LinearLayout form, int label, int hint, String value, int type) {
        TextView named = Ui.text(this, getString(label), true);
        named.setPadding(Ui.dp(this, 4), 0, 0, Ui.dp(this, 6));
        form.addView(named, Ui.wide(this, 16));
        EditText field = Ui.boxed(Ui.input(this));
        field.setId(View.generateViewId());
        named.setLabelFor(field.getId()); // so that a screen reader says what the field is for
        field.setSingleLine();
        field.setInputType(type);
        field.setText(value);
        if (hint != 0) {
            field.setHint(hint);
        }
        // Nothing of it is anybody else's business: not the keyboard's memory, not a password manager's offer.
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        form.addView(field, Ui.wide());
        return field;
    }

    /**
     * @param known the account to change, null for a new one
     * @param words said above the form, or null
     */
    private void showForm(Account known, String words) {
        formOf = known == null ? null : known.id();
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = Ui.column(this);
        Ui.pad(form, 24);
        scroll.addView(form);
        boolean isFirst = desk.collectors().isEmpty();
        TextView head = Ui.heading(Ui.bold(Ui.text(this, getString(known != null ? R.string.account_change : isFirst ? R.string.account_welcome
                : R.string.account_new), false), true));
        head.setTextSize(22);
        form.addView(head, Ui.wide(this, 8));
        if (words != null) {
            form.addView(Ui.text(this, words, true), Ui.wide(this, 8));
        }
        int plain = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        // a new account begins with the address: its domain is asked which servers belong to it
        EditText address = known != null ? null
                : field(form, R.string.account_address, R.string.sender_address_hint, "", plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        EditText name = field(form, R.string.account_name, R.string.account_name_hint, known == null ? "" : known.name(), plain);
        EditText host = field(form, R.string.account_host, 0, known == null ? "" : known.host(), plain | InputType.TYPE_TEXT_VARIATION_URI);
        EditText port = field(form, R.string.account_port, 0, String.valueOf(known == null ? Account.PORT : known.port()),
                InputType.TYPE_CLASS_NUMBER);
        EditText user = field(form, R.string.account_user, R.string.account_user_hint, known == null ? "" : known.user(),
                plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        EditText password = field(form, R.string.account_password, 0, "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        name.setTag("name");
        host.setTag("host");
        port.setTag("port");
        user.setTag("user");
        password.setTag("password");
        TextView said = Ui.aloud(Ui.text(this, "", true));
        said.setTag("said");
        form.addView(said, Ui.wide(this, 12));
        if (address != null) {
            address.setTag("mailaddress");
            seek(address, () -> host.getText().toString().trim().isEmpty(), true, said, found -> {
                host.setText(found.host());
                port.setText(String.valueOf(found.port()));
                if (user.getText().toString().trim().isEmpty()) {
                    user.setText(found.user());
                }
                return true;
            });
        }
        Button connect = Ui.filled(this, getString(R.string.account_connect));
        connect.setTag("connect");
        form.addView(connect, Ui.wide(this, 16));
        if (!isFirst) {
            Button cancel = Ui.quiet(this, getString(R.string.cancel));
            cancel.setOnClickListener(v -> showList());
            form.addView(cancel, Ui.wide(this, 4));
        }
        form.addView(Ui.text(this, getString(R.string.account_readonly), true), Ui.wide(this, 16));
        connect.setOnClickListener(v -> {
            int number;
            try {
                number = Integer.parseInt(port.getText().toString().trim());
            } catch (NumberFormatException e) {
                number = 0;
            }
            String server = host.getText().toString().trim();
            String who = user.getText().toString().trim();
            String secret = password.getText().toString();
            if (server.isEmpty() || who.isEmpty() || number < 1 || number > 65535) {
                said.setText(R.string.account_incomplete);
                (server.isEmpty() ? host : who.isEmpty() ? user : port).requestFocus();
                return;
            }
            if (secret.isEmpty()) {
                said.setText(known == null ? R.string.account_incomplete : R.string.account_password_again);
                password.requestFocus();
                return;
            }
            String shown = name.getText().toString().trim();
            // The accepted certificate counts only for the server it was accepted for.
            boolean isSame = known != null && known.host().equalsIgnoreCase(server) && known.port() == number;
            Account wanted = new Account(known == null ? Desk.newId() : known.id(), shown.isEmpty() ? who : shown, server, number, who,
                    isSame ? known.pin() : "", known == null ? null : known.sender());
            connect(wanted, secret, connect, said, host);
        });
        show(Showing.FORM, scroll);
    }

    private void connect(Account wanted, String secret, Button connect, TextView said, EditText host) {
        connect.setEnabled(false);
        said.setText(R.string.account_trying);
        Carrier.WORK.execute(() -> {
            try {
                Collector.check(wanted, secret);
            } catch (Tls.Unknown e) {
                runOnUiThread(() -> {
                    connect.setEnabled(true);
                    said.setText("");
                    if (!e.names().isEmpty()) {
                        wrongName(e, wanted.host(), said, host);
                    } else {
                        askCertificate(e, wasVouchedFor(wanted), () -> connect(wanted.withPin(e.fingerprint()), secret, connect, said, host));
                    }
                });
                return;
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    connect.setEnabled(true);
                    said.setText(Collector.isLoginRefused(e) ? getString(R.string.account_refused)
                            : getString(R.string.account_failed, Ui.why(e)));
                });
                return;
            }
            try {
                desk.put(wanted, secret);
                runOnUiThread(() -> {
                    account = wanted.id();
                    folder = null;
                    showList();
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    connect.setEnabled(true);
                    said.setText(getString(R.string.account_notkept, Ui.why(e)));
                });
            }
        });
    }

    /** The same server has handed out letters before without a certificate having been accepted by hand. */
    private boolean wasVouchedFor(Account wanted) {
        Collector before = desk == null ? null : desk.collector(wanted.id());
        return before != null && before.account().pin().isEmpty() && before.account().host().equalsIgnoreCase(wanted.host())
                && before.account().port() == wanted.port() && !before.shelf().folders().isEmpty();
    }

    /** An authority vouches for the certificate, but for other names: there is nothing to accept then. */
    private void wrongName(Tls.Unknown e, String asked, TextView said, EditText host) {
        said.setText(getString(R.string.cert_wrongname, String.join(", ", e.names()), asked));
        String likely = e.likely(asked);
        if (!likely.isEmpty()) {
            new Asking(this).setMessage(said.getText())
                    .setPositiveButton(getString(R.string.cert_likely, likely), (dialog, which) -> host.setText(likely))
                    .setNegativeButton(R.string.cancel, null).show();
        }
    }

    /**
     * @param wasVouchedFor the server was there before with a certificate of an authority: that it shows
     *     another one now is as much a warning as a changed one
     */
    private void askCertificate(Tls.Unknown e, boolean wasVouchedFor, Runnable accepted) {
        StringBuilder print = new StringBuilder();
        String all = e.fingerprint().replace(":", "");
        for (int i = 0; i < all.length(); i += 4) {
            print.append(all, i, Math.min(all.length(), i + 4)).append(i % 16 == 12 ? '\n' : ' ');
        }
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 24);
        TextView why = Ui.text(this, getString(e.isChanged() ? R.string.cert_changed_words
                : wasVouchedFor ? R.string.cert_lost_words : R.string.cert_words), true);
        why.setTag("certwhy");
        words.addView(why, Ui.wide());
        words.addView(Ui.bold(Ui.text(this, getString(R.string.cert_fingerprint), true), true), Ui.wide(this, 12));
        TextView shown = Ui.text(this, print.toString().trim(), false);
        shown.setTypeface(Typeface.MONOSPACE);
        shown.setTextIsSelectable(true);
        shown.setTag("fingerprint");
        words.addView(shown, Ui.wide());
        words.addView(Ui.text(this, getString(R.string.cert_subject) + ": " + e.subject() + "\n" + getString(R.string.cert_issuer) + ": "
                + e.issuer() + "\n" + getString(R.string.cert_until) + ": " + e.until(), true), Ui.wide(this, 12));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(words);
        new Asking(this).setTitle(e.isChanged() || wasVouchedFor ? R.string.cert_changed_title : R.string.cert_title).setView(scroll)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.cert_accept, (dialog, which) -> accepted.run()).show();
    }

    // ---- The list

    private Collector collector() {
        Collector chosen = account == null ? null : desk.collector(account);
        if (chosen == null) {
            List<Collector> all = desk.collectors();
            chosen = all.isEmpty() ? null : all.get(0);
            account = chosen == null ? null : chosen.account().id();
            folder = null;
        }
        return chosen;
    }

    /** Whether the inboxes of all accounts are shown as one list. */
    private boolean isAll(List<Collector> all) {
        return isAll && all.size() > 1;
    }

    /** The one chosen, else the inbox; null as long as the server has not said which there are. */
    private static Shelf.Folder folder(Collector collector, String name) {
        List<Shelf.Folder> all = Collector.order(collector.shelf().folders());
        for (Shelf.Folder one : all) {
            if (one.name().equals(name)) {
                return one;
            }
        }
        for (Shelf.Folder one : all) {
            if (one.role().equals("inbox")) {
                return one;
            }
        }
        return all.isEmpty() ? null : all.get(0);
    }

    private void showList() {
        LinearLayout all = Ui.column(this);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(this, 4), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 4));
        title = Ui.bold(Ui.text(this, "", false), true);
        title.setTextSize(getResources().getConfiguration().fontScale > 1.3f ? 16 : 21); // in large type the number has to fit as well
        title.setBackgroundResource(R.drawable.plain_button);
        title.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_down, 0);
        title.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.muted)));
        title.setCompoundDrawablePadding(Ui.dp(this, 4));
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTag("title");
        title.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName()); // it opens the folders, and is said to be something to press
            }
        });
        title.setPadding(Ui.dp(this, 16), Ui.dp(this, 10), Ui.dp(this, 12), Ui.dp(this, 10));
        title.setOnClickListener(v -> chooseFolder());
        // Sideways there is little height: the search stands beside the title there, not under it.
        boolean isWide = getResources().getConfiguration().orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        // As wide as its words, and not wider than the room the signs beside it leave.
        FrameLayout room = new FrameLayout(this);
        room.addView(title, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        top.addView(room, isWide ? new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                : new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (isWide) {
            title.setMaxWidth(getResources().getDisplayMetrics().widthPixels * 2 / 5);
        }
        LinearLayout beside = new LinearLayout(this);
        if (isWide) {
            top.addView(beside, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        View write = Ui.round(this, R.drawable.ic_write, getString(R.string.write_menu));
        write.setTag("write");
        write.setOnClickListener(v -> writeTo(List.of(), ""));
        top.addView(write, Ui.round(this));
        View menu = Ui.round(this, R.drawable.ic_more, getString(R.string.menu));
        menu.setTag("menu");
        menu.setOnClickListener(v -> menu());
        top.addView(menu, Ui.round(this));
        all.addView(top, Ui.wide());

        String asked = search == null ? "" : search.getText().toString();
        search = Ui.boxed(Ui.input(this));
        search.setSingleLine();
        search.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_search, 0, 0, 0);
        search.setCompoundDrawableTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.muted)));
        search.setCompoundDrawablePadding(Ui.dp(this, 10));
        search.setHint(R.string.search_hint);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        search.setTag("search");
        search.setText(asked);
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable text) {
                watchBack(text.length() > 0);
                wanted.incrementAndGet(); // what is being looked for is of no use any more
                root.removeCallbacks(searchSoon);
                root.postDelayed(searchSoon, 300);
            }
        });
        LinearLayout.LayoutParams inner = isWide ? Ui.wide() : Ui.inset(this, 4);
        if (isWide) {
            inner.setMarginStart(Ui.dp(this, 8));
        }
        (isWide ? beside : all).addView(search, inner);

        state = Ui.aloud(Ui.text(this, "", true));
        state.setTag("state");
        state.setPadding(Ui.dp(this, 24), Ui.dp(this, 10), Ui.dp(this, 24), Ui.dp(this, 6));
        state.setGravity(Gravity.CENTER_VERTICAL);
        state.setOnClickListener(v -> help());
        state.setClickable(false); // only while there is something to help with, see tell()
        all.addView(state, Ui.wide());

        Carrier.Told told = Carrier.told;
        root.removeCallbacks(forgetNotice);
        if (told != null && told.until() <= System.currentTimeMillis()) {
            Carrier.told = null;
            told = null;
        }
        if (told != null) {
            Carrier.Told shown = told;
            root.postDelayed(forgetNotice, told.until() - System.currentTimeMillis());
            LinearLayout bar = new LinearLayout(this);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setBackgroundResource(R.drawable.card);
            bar.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
            TextView words = Ui.text(this, told.words(), true);
            words.setTextColor(getColor(R.color.text));
            words.setTag("notice");
            bar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (told.moved() != null) {
                Button again = Ui.quiet(this, getString(R.string.undo));
                again.setTag("undo");
                again.setOnClickListener(v -> {
                    if (Carrier.told != shown) {
                        return; // once
                    }
                    Carrier.told = null;
                    showList();
                    undo(shown);
                });
                bar.addView(again);
            }
            // a notice must be closable: it covers a row otherwise
            android.widget.ImageButton close = Ui.round(this, R.drawable.ic_close, getString(R.string.notice_close));
            close.setBackgroundResource(R.drawable.plain_button);
            close.setImageTintList(android.content.res.ColorStateList.valueOf(getColor(R.color.muted)));
            close.setOnClickListener(v -> {
                Carrier.told = null;
                showList();
            });
            bar.addView(close, new LinearLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48)));
            all.addView(bar, Ui.inset(this, 4));
        }

        if (!getSystemService(android.app.KeyguardManager.class).isDeviceSecure()) {
            // Whoever picks the device up reads everything; the app cannot make up for that.
            TextView open = Ui.text(this, getString(R.string.device_open), true);
            open.setTag("deviceopen");
            open.setTextColor(getColor(R.color.text));
            Ui.card(open);
            all.addView(open, Ui.inset(this, 4));
        }
        for (Unsent one : unsent) {
            String about = one.subject().isBlank() ? getString(R.string.write_new) : one.subject();
            TextView left = Ui.bold(Ui.text(this, getString(one.wasSending() ? R.string.unsent_maybe : R.string.unsent, about,
                    Ui.whenExactly(this, one.time())), true), true);
            left.setTag("unsent");
            left.setTextColor(getColor(R.color.text));
            Ui.card(left);
            left.setOnClickListener(v -> new Asking(this).setTitle(R.string.unsent_title).setMessage(left.getText())
                    .setPositiveButton(R.string.unsent_goon, (dialog, which) -> goOn(one))
                    .setNegativeButton(R.string.write_discard_yes, (dialog, which) -> Carrier.WORK.execute(() -> {
                        try {
                            desk.drafts().remove(one.key());
                        } catch (IOException | RuntimeException e) {
                            runOnUiThread(() -> fail(Ui.why(e)));
                        }
                        findUnsent();
                    }))
                    .setNeutralButton(R.string.cancel, null).show());
            all.addView(left, Ui.inset(this, 6));
        }

        nothing = Ui.aloud(Ui.text(this, "", true));
        nothing.setTextSize(16);
        nothing.setGravity(Gravity.CENTER);
        Ui.pad(nothing, 32);
        nothing.setVisibility(View.GONE);
        all.addView(nothing, Ui.wide());

        // Built anew for a notice that comes or goes: the place in the list stays where it was.
        ListView was = root.findViewWithTag("list");
        // Coming back from a letter as well, as long as it is the list of the same folder or the same search.
        // A list that was built and replaced before it was ever laid out says nothing: where it was to stand holds.
        boolean isBack = listed().equals(placeOf) && (was == null || was.getChildCount() == 0);
        int first = isBack ? placeFirst : was == null ? 0 : was.getFirstVisiblePosition();
        int offset = isBack ? placeOffset : was == null || was.getChildCount() == 0 ? 0 : was.getChildAt(0).getTop();
        placeFirst = first;
        placeOffset = offset;
        placeOf = listed();
        ListView list = new ListView(this);
        list.setTag("list");
        list.setDivider(null);
        list.setClipToPadding(false);
        list.setPadding(0, Ui.dp(this, 4), 0, Ui.dp(this, 24));
        list.setAdapter(letters);
        if (first > 0 || offset != 0) {
            list.setSelectionFromTop(first, offset);
        }
        list.setOnItemClickListener((parent, view, position, id) -> {
            Collector whose = letters.owner(position);
            if (whose != null && !whose.account().id().equals(account)) {
                account = whose.account().id(); // the letter is read, answered and moved in its own mailbox
                folder = null;
            }
            showLetter(letters.entries.get(position));
        });
        // Back to the first letter: only there while the list stands well below it.
        View toTop = Ui.round(this, R.drawable.ic_down, getString(R.string.list_top));
        toTop.setTag("totop");
        toTop.setRotation(180);
        toTop.setBackgroundResource(R.drawable.floating_button);
        toTop.setVisibility(View.INVISIBLE);
        toTop.setOnClickListener(v -> {
            list.smoothScrollBy(0, 0); // it may still be running
            list.setSelection(0);
        });
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            @Override
            public void onScrollStateChanged(android.widget.AbsListView view, int state) {}

            @Override
            public void onScroll(android.widget.AbsListView view, int first, int visible, int total) {
                toTop.setVisibility(visible > 0 && first * 2 > visible ? View.VISIBLE : View.INVISIBLE);
            }
        });
        FrameLayout letterRoom = new FrameLayout(this);
        letterRoom.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(Ui.dp(this, 52), Ui.dp(this, 52), Gravity.BOTTOM | Gravity.END);
        corner.setMargins(0, 0, 0, Ui.dp(this, 20));
        corner.setMarginEnd(Ui.dp(this, 20));
        letterRoom.addView(toTop, corner);
        all.addView(letterRoom, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        show(Showing.LIST, all);
        reload();
        tell();
    }

    /** Asks for what the list shows now; the answer comes later, and only the last one counts. */
    private void reload() {
        if (showing != Showing.LIST) {
            return;
        }
        Collector collector = collector();
        if (collector == null) {
            showForm(null, null);
            return;
        }
        int mine = wanted.incrementAndGet();
        String asked = search.getText().toString();
        String chosen = folder;
        String of = listed();
        List<Collector> every = desk.collectors();
        boolean isOfAll = isAll(every);
        de.schliweb.carrier.core.Order order = Carrier.order(this);
        java.util.Locale language = getResources().getConfiguration().getLocales().get(0);
        Carrier.SEARCH.execute(() -> {
            try {
                Shelf shelf = collector.shelf();
                List<String> terms = Folded.terms(asked);
                Shelf.Folder in = folder(collector, chosen);
                List<Entry> found;
                List<Collector> owners = null;
                String heading;
                int unread;
                if (isOfAll) {
                    // Who has several mailboxes wants to see what has come, not to look into each of them.
                    List<Object[]> both = new ArrayList<>();
                    int count = 0;
                    for (Collector one : every) {
                        Shelf.Folder inbox = one.folder("inbox");
                        count += inbox == null ? 0 : one.shelf().unread(inbox.number());
                        List<Entry> its = !terms.isEmpty() ? one.shelf().find(terms, () -> wanted.get() != mine)
                                : inbox == null ? List.of() : one.shelf().list(inbox.number());
                        its.forEach(entry -> both.add(new Object[] {entry, one}));
                    }
                    List<Object[]> inOrder = order.sorted(both, pair -> (Entry) pair[0], language);
                    found = inOrder.stream().map(pair -> (Entry) pair[0]).toList();
                    owners = inOrder.stream().map(pair -> (Collector) pair[1]).toList();
                    heading = getString(R.string.places_all);
                    unread = count;
                } else {
                    List<Entry> its = !terms.isEmpty() ? shelf.find(terms, () -> wanted.get() != mine) : in == null ? List.of() : shelf.list(in.number());
                    // each folder is kept newest first; another order is made here, for what is shown
                    found = order == de.schliweb.carrier.core.Order.NEWEST ? its : order.sorted(its, java.util.function.Function.identity(), language);
                    heading = in == null ? collector.account().name() : Ui.name(this, in);
                    unread = in == null ? 0 : shelf.unread(in.number());
                }
                List<Collector> whose = owners;
                runOnUiThread(() -> {
                    if (wanted.get() != mine || showing != Showing.LIST) {
                        return;
                    }
                    title.setText((unread > 0 ? heading + " (" + unread + ")" : heading));
                    title.setContentDescription(getString(R.string.title_says, heading, unread));
                    letters.set(found, !terms.isEmpty(), collector, whose);
                    if (!of.equals(filledOf)) { // another folder or another search begins at its top
                        ListView list = root.findViewWithTag("list");
                        if (filledOf != null && list != null) {
                            list.setSelection(0);
                        }
                        filledOf = of;
                    }
                    nothing.setText(terms.isEmpty() ? R.string.list_empty : R.string.search_none);
                    nothing.setVisibility(found.isEmpty() ? View.VISIBLE : View.GONE);
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    if (wanted.get() == mine && showing == Showing.LIST) {
                        nothing.setText(Ui.why(e));
                        nothing.setVisibility(View.VISIBLE);
                    }
                });
            }
        });
    }

    private void tell() {
        if (showing != Showing.LIST) {
            return;
        }
        Collector collector = collector();
        if (collector != null) {
            state.setText(Ui.state(this, collector.state()));
            // Something to touch only while touching it helps, and then large enough for a finger.
            boolean isHelp = Ui.needsHelp(collector.state());
            state.setClickable(isHelp);
            state.setMinHeight(isHelp ? Ui.dp(this, 48) : 0);
        }
    }

    @Override
    public void changed(String id) {
        if (id.equals(account) && showing == Showing.LIST && search.length() == 0 && !isReloadPlanned) {
            // During a first fetch this comes many times a second: the list is read anew twice a second at most.
            isReloadPlanned = true;
            root.postDelayed(() -> {
                isReloadPlanned = false;
                reload();
            }, 500);
        }
    }

    @Override
    public void state(String id, Collector.State now) {
        if (id.equals(account)) {
            tell();
        }
    }

    /** The state says that it goes on only with the user's help. */
    private void help() {
        Collector collector = collector();
        if (collector == null || !Ui.needsHelp(collector.state())) {
            return;
        }
        Account its = collector.account();
        if (collector.state().reason() instanceof Tls.Unknown unknown && !desk.isChangedElsewhere(its.id())) {
            if (!unknown.names().isEmpty()) {
                showForm(its, getString(R.string.cert_wrongname, String.join(", ", unknown.names()), its.host()));
                return;
            }
            askCertificate(unknown, wasVouchedFor(its), () -> Carrier.WORK.execute(() -> {
                try {
                    desk.put(its.withPin(unknown.fingerprint()), null);
                    runOnUiThread(this::showList);
                } catch (IOException | RuntimeException e) {
                    runOnUiThread(() -> fail(getString(R.string.account_notkept, Ui.why(e))));
                }
            }));
            return;
        }
        showForm(its, !desk.isChangedElsewhere(its.id()) ? null
                : getString(R.string.account_changedelsewhere, its.name(), its.host() + ":" + its.port()));
    }

    private void chooseFolder() {
        Sheet sheet = new Sheet(this, getString(R.string.folders));
        Collector shown = collector();
        Shelf.Folder open = shown == null ? null : folder(shown, folder);
        List<Collector> all = desk.collectors();
        boolean isOfAll = isAll(all);
        if (all.size() > 1) {
            sheet.row("folder-all", R.drawable.ic_inbox, getString(R.string.places_all), all.stream().mapToInt(one -> one.folder("inbox") == null ? 0
                    : one.shelf().unread(one.folder("inbox").number())).sum(), isOfAll, () -> {
                        isAll = true;
                        search.setText("");
                        reload();
                        tell();
                    });
        }
        for (Collector one : all) {
            Account its = one.account();
            sheet.group(its.name(), getString(R.string.menu_account, its.name()), () -> accountMenu(its));
            for (Shelf.Folder each : Collector.order(one.shelf().folders())) {
                boolean isOpen = !isOfAll && one == shown && open != null && open.number() == each.number();
                sheet.row("folder-" + (all.size() > 1 ? its.name() + "/" : "") + each.name(), Sheet.sign(each), Ui.name(this, each),
                        one.shelf().unread(each.number()), isOpen, () -> {
                            account = its.id();
                            folder = each.name();
                            isAll = false;
                            search.setText("");
                            reload();
                            tell();
                        });
            }
        }
        sheet.button("account-new", getString(R.string.account_new_menu), () -> showForm(null, null));
        sheet.show();
    }

    /** Everything that is not a folder: the account shown, what holds for all of them, and what this app is. */
    private void menu() {
        Collector shown = collector();
        List<String> names = new ArrayList<>();
        List<Runnable> does = new ArrayList<>();
        if (shown != null) {
            // New letters come by themselves while the app is open; this is for who does not want to wait.
            names.add(getString(R.string.refresh));
            does.add(() -> Carrier.WORK.execute(Carrier::refresh));
            Account its = shown.account();
            names.add(getString(R.string.menu_account, its.name()));
            does.add(() -> accountMenu(its));
            names.add(getString(R.string.order_menu));
            does.add(this::askOrder);
        }
        names.add(getString(R.string.account_new_menu));
        does.add(() -> showForm(null, null));
        names.add(getString(R.string.notice_menu));
        does.add(this::askNotices);
        if (shown != null) {
            names.add(getString(R.string.keys_menu));
            does.add(() -> showKeys(""));
        }
        names.add(getString(R.string.about_menu));
        does.add(this::about);
        new Asking(this).setItems(names.toArray(new String[0]), (dialog, which) -> does.get(which).run()).show();
    }

    /** In which order the lists are shown: chosen once, for all of them, and kept. */
    private void askOrder() {
        de.schliweb.carrier.core.Order[] all = de.schliweb.carrier.core.Order.values();
        int[] names = {R.string.order_newest, R.string.order_oldest, R.string.order_sender, R.string.order_subject, R.string.order_largest};
        String[] shown = new String[all.length];
        for (int i = 0; i < all.length; i++) {
            shown[i] = getString(names[i]);
        }
        new Asking(this).setTitle(R.string.order_title).setSingleChoiceItems(shown, Carrier.order(this).ordinal(), (dialog, which) -> {
            try {
                Carrier.setOrder(this, all[which]);
            } catch (IOException e) {
                fail(Ui.why(e));
            }
            dialog.dismiss();
            filledOf = ""; // another order begins at its top
            reload();
        }).show();
    }

    /** What this is, in which version, what it does with the letters, and under which licence it may be passed on. */
    private void about() {
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 24);
        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            // then without
        }
        TextView which = Ui.text(this, getString(R.string.about_version, version), false);
        which.setTag("version");
        words.addView(which, Ui.wide());
        words.addView(Ui.text(this, getString(R.string.about_words), true), Ui.wide(this, 12));
        TextView licence = Ui.text(this, "", true);
        licence.setTextIsSelectable(true);
        try (java.io.InputStream in = getAssets().open("LICENSE")) {
            licence.setText(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            licence.setText(Ui.why(e));
        }
        words.addView(licence, Ui.wide(this, 16));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(words);
        new Asking(this).setTitle(R.string.about_menu).setView(scroll).setPositiveButton(R.string.close, null)
                .setNeutralButton(R.string.privacy, (dialog, button) -> privacy()).show();
    }

    /** What the app does with data: the same text that stands in the project, PRIVACY.*.md. */
    private void privacy() {
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 24);
        try (java.io.InputStream in = getAssets().open(getString(R.string.privacy_file))) {
            for (String part : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n+")) {
                if (part.startsWith("# ") || part.isBlank()) {
                    continue; // the title stands above
                }
                boolean isHeading = part.startsWith("## ");
                String line = isHeading ? part.substring(3) : part.startsWith("- ") ? "• " + part.substring(2) : part;
                android.text.SpannableStringBuilder shown = new android.text.SpannableStringBuilder();
                String[] pieces = line.split("\\*\\*", -1); // every second one is bold
                for (int i = 0; i < pieces.length; i++) {
                    int start = shown.length();
                    shown.append(pieces[i].replaceAll("[*`<>]", ""));
                    if (i % 2 == 1 || isHeading) {
                        shown.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), start, shown.length(), 0);
                    }
                }
                TextView view = Ui.text(this, shown, !isHeading);
                view.setTextIsSelectable(true);
                view.setAccessibilityHeading(isHeading);
                words.addView(view, Ui.wide(this, isHeading ? 20 : 8));
            }
        } catch (IOException e) {
            words.addView(Ui.text(this, Ui.why(e), true), Ui.wide());
        }
        words.setTag("privacy");
        ScrollView scroll = new ScrollView(this);
        scroll.addView(words);
        new Asking(this).setTitle(R.string.privacy).setView(scroll).setPositiveButton(R.string.close, null).show();
    }

    /** The account new letters come from where none is shown: the one chosen for that, else the first. There has to be one. */
    private Collector usual() {
        Collector chosen = desk.collector(Carrier.usual(this));
        return chosen == null ? desk.collectors().get(0) : chosen;
    }

    private void accountMenu(Account its) {
        List<String> names = new ArrayList<>(List.of(getString(R.string.account_change_menu), getString(R.string.sender_title),
                getString(R.string.account_remove_menu), getString(R.string.notice_menu)));
        if (desk.collectors().size() > 1) {
            names.add(getString(its.id().equals(usual().account().id()) ? R.string.account_usual_is : R.string.account_usual));
        }
        new Asking(this).setTitle(its.name()).setItems(names.toArray(new String[0]), (dialog, which) -> {
            if (which == 4) {
                try {
                    Carrier.setUsual(this, its.id());
                } catch (IOException e) {
                    fail(Ui.why(e));
                }
                return;
            }
            if (which == 0) {
                showForm(its, null);
                return;
            }
            if (which == 1) {
                showSender(its, null);
                return;
            }
            if (which == 3) {
                askNotices();
                return;
            }
            new Asking(this).setTitle(R.string.account_remove)
                    .setMessage(getString(R.string.account_remove_words, its.name()))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.account_remove_yes, (asked, button) -> Carrier.WORK.execute(() -> {
                        try {
                            desk.remove(its.id());
                        } catch (IOException | RuntimeException e) {
                            runOnUiThread(() -> fail(Ui.why(e)));
                        }
                        runOnUiThread(() -> {
                            if (its.id().equals(account)) {
                                account = null;
                            }
                            showList();
                        });
                    })).show();
        }).show();
    }

    /** The rows of the list. */
    private final class Letters extends BaseAdapter {
        private List<Entry> entries = List.of();
        private boolean isSearch;
        private Collector from;

        /** Whose each entry is, where the list shows letters of several accounts; else null. */
        private List<Collector> owners;

        void set(List<Entry> all, boolean found, Collector collector, List<Collector> whose) {
            entries = all;
            isSearch = found;
            from = collector;
            owners = whose;
            notifyDataSetChanged();
        }

        Collector owner(int position) {
            return owners == null || position >= owners.size() ? null : owners.get(position);
        }

        @Override
        public int getCount() {
            return entries.size();
        }

        @Override
        public Object getItem(int position) {
            return entries.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View used, ViewGroup parent) {
            LinearLayout row = (LinearLayout) used;
            if (row == null) {
                row = Ui.column(MainActivity.this);
                row.setMinimumHeight(Ui.dp(MainActivity.this, 64));
                row.setPadding(Ui.dp(MainActivity.this, 24), Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 24), Ui.dp(MainActivity.this, 12));
                LinearLayout first = new LinearLayout(MainActivity.this);
                first.setGravity(Gravity.CENTER_VERTICAL);
                TextView who = Ui.text(MainActivity.this, "", false);
                who.setTextSize(17);
                who.setCompoundDrawablePadding(Ui.dp(MainActivity.this, 8));
                if (getResources().getConfiguration().fontScale > 1.3f) {
                    who.setMaxLines(3); // with large type one line shows too little of the address to tell whose it is
                    who.setEllipsize(TextUtils.TruncateAt.END);
                } else {
                    who.setSingleLine();
                    // The end stays: a name may be made to look like an address, and the real one comes last.
                    who.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                }
                first.addView(who, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView when = Ui.text(MainActivity.this, "", true);
                when.setPadding(Ui.dp(MainActivity.this, 8), 0, 0, 0);
                first.addView(when);
                row.addView(first, Ui.wide());
                TextView subject = Ui.text(MainActivity.this, "", false);
                subject.setTextSize(15);
                subject.setSingleLine();
                subject.setEllipsize(TextUtils.TruncateAt.END);
                subject.setCompoundDrawablePadding(Ui.dp(MainActivity.this, 6));
                row.addView(subject, Ui.wide(MainActivity.this, 2));
                TextView preview = Ui.text(MainActivity.this, "", true);
                preview.setSingleLine();
                preview.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(preview, Ui.wide(MainActivity.this, 2));
            }
            Entry entry = entries.get(position);
            boolean isNew = !entry.is(Entry.SEEN);
            LinearLayout first = (LinearLayout) row.getChildAt(0);
            TextView who = (TextView) first.getChildAt(0);
            who.setText(Ui.sender(MainActivity.this, entry.from().isEmpty() ? getString(R.string.letter_nosender) : entry.from(), isNew));
            who.setCompoundDrawablesRelativeWithIntrinsicBounds(isNew ? R.drawable.dot : 0, 0, 0, 0); // and said in words below
            Collector whose = owner(position);
            Collector its = whose != null ? whose : from;
            Shelf.Folder in = isSearch && its != null ? its.shelf().folder(entry.folder()) : null;
            // Among the letters of several accounts each one says whose it is.
            ((TextView) first.getChildAt(1)).setText((whose == null ? "" : whose.account().name() + " · ")
                    + (in == null ? "" : Ui.name(MainActivity.this, in) + " · ")
                    + Ui.when(MainActivity.this, entry.arrived()));
            TextView subject = (TextView) row.getChildAt(1);
            String about = entry.is(Entry.UNREADABLE) ? getString(R.string.letter_unreadable)
                    : entry.subject().isEmpty() ? getString(R.string.letter_nosubject) : entry.subject();
            subject.setText(about);
            subject.setCompoundDrawablesRelative(sign(entry.is(Entry.FLAGGED) ? R.drawable.ic_star : 0, R.color.star), null,
                    sign(entry.is(Entry.HAS_ATTACHMENTS) ? R.drawable.ic_attach : 0, R.color.muted), null);
            Ui.bold(subject, isNew);
            ((TextView) row.getChildAt(2)).setText(entry.preview());
            // Not only by bold type and signs: said in words to who listens instead of looking.
            List<String> marks = new ArrayList<>();
            if (isNew) {
                marks.add(getString(R.string.row_unread));
            }
            if (entry.is(Entry.FLAGGED)) {
                marks.add(getString(R.string.row_star));
            }
            if (entry.is(Entry.HAS_ATTACHMENTS)) {
                marks.add(getString(R.string.row_attachment));
            }
            row.setStateDescription(String.join(", ", marks));
            subject.setContentDescription(about);
            return row;
        }
    }

    /** A small sign beside the words of a row, or none. */
    private android.graphics.drawable.Drawable sign(int which, int color) {
        if (which == 0) {
            return null;
        }
        android.graphics.drawable.Drawable sign = getDrawable(which).mutate();
        sign.setTint(getColor(color));
        sign.setBounds(0, 0, Ui.dp(this, 16), Ui.dp(this, 16));
        return sign;
    }

    // ---- A letter

    private void showLetter(Entry entry) {
        Collector collector = collector();
        if (collector == null) {
            return;
        }
        int mine = reading + 1;
        reading = mine;
        openFolder = entry.folder();
        openUid = entry.uid();
        paper = null;
        shown = null;
        isSeen = entry.is(Entry.SEEN);
        isFlagged = entry.is(Entry.FLAGGED);
        LinearLayout all = Ui.column(this);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        sign(top, R.drawable.ic_back, "back", getString(R.string.back)).setOnClickListener(v -> goBack());
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        android.widget.ImageButton star = sign(top, isFlagged ? R.drawable.ic_star : R.drawable.ic_star_off, "star",
                getString(isFlagged ? R.string.mark_nostar : R.string.mark_star));
        star.setOnClickListener(v -> {
            boolean wanted = !isFlagged;
            change(() -> collector.flag(entry.folder(), List.of(entry.uid()), Entry.FLAGGED, wanted), R.string.mark_failed, () -> {
                if (mine == reading) {
                    isFlagged = wanted;
                    star.setImageResource(wanted ? R.drawable.ic_star : R.drawable.ic_star_off);
                    star.setContentDescription(getString(wanted ? R.string.mark_nostar : R.string.mark_star));
                    star.setTooltipText(star.getContentDescription());
                }
            });
        });
        // Left unread: the letter is closed, so that it is not marked again while it is looked at.
        sign(top, R.drawable.ic_unread, "unread", getString(R.string.mark_unread_says)).setOnClickListener(v -> {
            leaveLetter();
            change(() -> collector.flag(entry.folder(), List.of(entry.uid()), Entry.SEEN, false), R.string.mark_failed, null);
            showList();
        });
        sign(top, R.drawable.ic_move, "move", getString(R.string.move)).setOnClickListener(v -> chooseTarget(collector, entry));
        sign(top, R.drawable.ic_delete, "delete", getString(R.string.delete)).setOnClickListener(v -> delete(collector, entry));
        // Signs instead of words: they fit in every language and with large type. Each says what it is, also when held.
        all.addView(top, Ui.wide());
        ScrollView scroll = new ScrollView(this);
        TextView wait = Ui.aloud(Ui.text(this, getString(R.string.letter_loading), false));
        wait.setTag("said");
        Ui.pad(wait, 24);
        // Under it, if the letter is long in coming, what is kept of it here: its text, without pictures, links and files.
        LinearLayout coming = new LinearLayout(this);
        coming.setOrientation(LinearLayout.VERTICAL);
        coming.addView(wait);
        TextView kept = Ui.text(this, "", false);
        kept.setTag("kept");
        kept.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), Ui.dp(this, 24));
        kept.setVisibility(View.GONE);
        coming.addView(kept);
        scroll.addView(coming);
        all.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        // Only once the letter is there: an answer needs to know what it answers.
        LinearLayout below = new LinearLayout(this);
        below.setGravity(Gravity.CENTER_VERTICAL);
        below.setPadding(Ui.dp(this, 16), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 12));
        below.setVisibility(View.GONE);
        Shelf.Folder in = collector.shelf().folder(entry.folder());
        // One thing in words, the one most letters are opened for; the others as signs beside it.
        boolean isDraft = in != null && in.role().equals("drafts");
        Button main = Ui.filled(this, getString(isDraft ? R.string.paper_resume : R.string.paper_answer));
        main.setTag(isDraft ? "resume" : "answer");
        main.setOnClickListener(v -> answer(collector, entry, isDraft ? Answer.RESUME : Answer.SENDER));
        below.addView(main, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if (!isDraft) {
            sign(below, R.drawable.ic_reply_all, "answerall", getString(R.string.paper_answerall))
                    .setOnClickListener(v -> answer(collector, entry, Answer.ALL));
            sign(below, R.drawable.ic_forward, "forward", getString(R.string.paper_forward))
                    .setOnClickListener(v -> answer(collector, entry, Answer.FORWARD));
        }
        all.addView(below, Ui.wide());
        show(Showing.LETTER, all);
        root.postDelayed(() -> {
            if (mine != reading || showing != Showing.LETTER || scroll.getChildAt(0) != coming) {
                return; // most letters are there before anybody could read a word
            }
            new Thread(() -> {
                String text;
                try {
                    text = collector.shelf().text(entry);
                } catch (IOException | RuntimeException e) {
                    return;
                }
                int most = 20_000;
                String words = text.length() <= most ? text
                        : text.substring(0, Character.isHighSurrogate(text.charAt(most - 1)) ? most - 1 : most) + "\n…";
                runOnUiThread(() -> {
                    if (mine == reading && showing == Showing.LETTER && scroll.getChildAt(0) == coming && !words.isBlank()) {
                        kept.setText(words);
                        kept.setVisibility(View.VISIBLE);
                    }
                });
            }, "kept").start();
        }, earlyAfter);
        Carrier.READING.execute(() -> {
            if (mine != reading) {
                return; // left already, while another one was read: not fetched for nobody
            }
            String failed = null;
            Letter letter = null;
            try {
                // Fetched without marking it as read: nothing is changed on the server.
                letter = Carrier.reading().open(collector.letter(entry));
                failed = letter == null ? getString(R.string.letter_unreadable) : null;
            } catch (Workshop.NoWorker e) {
                failed = getString(R.string.letter_noworker);
            } catch (Collector.NotToBeHad e) {
                failed = getString(e.isTooLarge() ? R.string.letter_toolarge : R.string.letter_gone);
            } catch (IOException | RuntimeException e) {
                failed = getString(R.string.letter_failed, Ui.why(e));
            } catch (OutOfMemoryError e) {
                failed = getString(R.string.letter_toolarge); // for this device; the app goes on
            }
            String said = failed;
            Letter opened = letter;
            runOnUiThread(() -> {
                if (mine != reading || showing != Showing.LETTER) {
                    return;
                }
                if (opened == null) {
                    wait.setText(said);
                    return;
                }
                scroll.removeAllViews();
                // Found by searching: what was searched for is marked in it.
                paper = new Paper(this, entry, opened, search == null ? List.of() : Folded.terms(search.getText().toString()));
                shown = opened;
                scroll.addView(paper.view());
                below.setVisibility(View.VISIBLE);
                if (!isSeen) {
                    // Only when it was really looked at; who leaves at once leaves it unread.
                    root.postDelayed(() -> {
                        if (mine == reading && showing == Showing.LETTER && !isSeen) {
                            change(() -> collector.flag(entry.folder(), List.of(entry.uid()), Entry.SEEN, true), R.string.mark_failed,
                                    () -> isSeen = mine == reading || isSeen);
                        }
                    }, readAfter);
                }
            });
        });
    }

    /** A round sign at the end of a line of them. */
    private android.widget.ImageButton sign(LinearLayout bar, int which, String tag, String says) {
        android.widget.ImageButton button = Ui.round(this, which, says);
        button.setTag(tag);
        bar.addView(button, Ui.round(this));
        return button;
    }

    private interface Change {
        void run() throws IOException;
    }

    /**
     * Something on the server, once: if it fails it is said and not tried again by itself, since what was
     * half done would be done twice.
     *
     * @param then on the main thread if it worked, or null
     */
    private void change(Change what, int failed, Runnable then) {
        Carrier.WORK.execute(() -> {
            try {
                what.run();
                if (then != null) {
                    runOnUiThread(then);
                }
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> fail(getString(failed, problem(e))));
            }
        });
    }

    private String problem(Exception e) {
        return e instanceof Collector.CannotDo ? getString(R.string.problem_cannot)
                : e instanceof Collector.NotToBeHad ? getString(R.string.letter_gone) : Ui.why(e);
    }

    private void chooseTarget(Collector collector, Entry entry) {
        Sheet sheet = new Sheet(this, getString(R.string.move));
        for (Shelf.Folder one : Collector.order(collector.shelf().folders())) {
            if (one.number() != entry.folder()) {
                sheet.row("target-" + one.name(), Sheet.sign(one), Ui.name(this, one), 0, false,
                        () -> move(collector, entry, c -> one, Ui.name(this, one)));
            }
        }
        sheet.show();
    }

    private interface Target {
        Shelf.Folder of(Collector collector) throws IOException;
    }

    /** The letter goes, the list comes back, and for a minute there is a way back. */
    private void move(Collector collector, Entry entry, Target target, String name) {
        leaveLetter();
        showList();
        Carrier.WORK.execute(() -> {
            try {
                Collector.Moved moved = collector.move(entry.folder(), List.of(entry.uid()), target.of(collector).number());
                // Without its number there the server has not said where it is: then there is no way back from here.
                Carrier.tell(moved.problem() != null ? getString(R.string.move_failed, problem(moved.problem()))
                        : getString(R.string.move_one, name), collector.account().id(), moved.uids().isEmpty() ? null : moved);
                runOnUiThread(this::showNotice);
            } catch (IOException | RuntimeException e) {
                Carrier.tell(getString(R.string.move_failed, problem(e)), null, null);
                runOnUiThread(this::showNotice);
            }
        });
    }

    /** A problem is said in a window that stays until it is closed: a line that fades after seconds is missed, and not read out. */
    private void fail(String words) {
        new Asking(this).setMessage(words).setPositiveButton(R.string.close, null).show();
    }

    private void showNotice() {
        if (showing == Showing.LIST && !isDestroyed()) {
            showList();
        }
    }

    /** Back where it was, once. The account is looked up now: it may have been opened anew. */
    private void undo(Carrier.Told what) {
        Collector collector = desk.collector(what.account());
        Collector.Moved moved = what.moved();
        if (collector == null) {
            return;
        }
        change(() -> {
            Collector.Moved again = collector.move(moved.to(), moved.uids(), moved.from());
            if (again.problem() != null) {
                throw again.problem();
            }
        }, R.string.undo_failed, null);
    }

    /** To the trash; from the trash for good, after a question. */
    private void delete(Collector collector, Entry entry) {
        Shelf.Folder in = collector.shelf().folder(entry.folder());
        if (in != null && in.role().equals("trash")) {
            new Asking(this).setTitle(R.string.delete_title)
                    .setMessage(getString(R.string.delete_one) + " " + getString(R.string.delete_words))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete_yes, (dialog, which) -> {
                        leaveLetter();
                        showList();
                        change(() -> collector.delete(entry.folder(), List.of(entry.uid())), R.string.delete_failed, null);
                    }).show();
            return;
        }
        if (collector.folder("trash") == null) {
            new Asking(this).setTitle(R.string.trash_title)
                    .setMessage(getString(R.string.trash_words, collector.account().name()))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.trash_yes, (dialog, which) ->
                            move(collector, entry, c -> c.make("trash"), getString(R.string.folder_trash))).show();
            return;
        }
        move(collector, entry, c -> c.make("trash"), getString(R.string.folder_trash));
    }

    /** One after the other, in the other process; a letter left in the meantime gets none. */
    void fetchPictures(Paper of) {
        int mine = reading;
        java.util.concurrent.atomic.AtomicBoolean full = new java.util.concurrent.atomic.AtomicBoolean();
        for (Paper.Frame frame : List.copyOf(of.frames())) {
            Carrier.READING.execute(() -> {
                if (mine != reading || full.get()) {
                    return; // the process has another letter open by now, or no more can be shown
                }
                Workshop.Picture picture;
                try {
                    picture = Carrier.reading().picture(frame.number());
                } catch (IOException | RuntimeException e) {
                    picture = null;
                }
                Workshop.Picture decoded = picture;
                runOnUiThread(() -> {
                    if (mine == reading && paper == of && of.frames().contains(frame)) {
                        of.show(frame, decoded);
                        full.set(of.isFull());
                    }
                });
            });
        }
    }

    /** Only saved, never opened from here; where to, the user says in the system's own dialog. */
    void save(Letter.Attachment attachment) {
        saving = attachment;
        savingOf = reading;
        Intent where = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, attachment.name());
        try {
            startActivityForResult(where, SAVE);
        } catch (ActivityNotFoundException e) {
            fail(getString(R.string.save_failed, Ui.why(e)));
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == ATTACH) {
            if (result == RESULT_OK && data != null) {
                attach(data);
            }
            return;
        }
        if (request == KEY_OWN || request == KEY_OTHERS) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                readKey(data.getData(), request == KEY_OWN);
            }
            return;
        }
        Letter.Attachment what = saving;
        int of = savingOf;
        saving = null;
        if (request != SAVE || result != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (what == null) { // the screen was built anew while the place was chosen
            fail(getString(R.string.save_failed, getString(R.string.save_again)));
            return;
        }
        Uri where = data.getData();
        if (!"content".equals(where.getScheme())) {
            return; // a path of a file could be one of the app's own
        }
        Carrier.READING.execute(() -> {
            String said;
            try {
                // Bound to the letter it was asked of, not to the one that happens to be open now.
                byte[] content = of != reading ? null : Carrier.reading().content(what.number());
                if (content == null) {
                    throw new IOException(getString(R.string.letter_gone));
                }
                try (OutputStream out = getContentResolver().openOutputStream(where, "wt")) {
                    if (out == null) {
                        throw new IOException("no file");
                    }
                    out.write(content);
                }
                said = getString(R.string.saved); // only now: it is written
            } catch (IOException | RuntimeException e) {
                said = getString(R.string.save_failed, Ui.why(e));
            } catch (OutOfMemoryError e) {
                said = getString(R.string.save_failed, getString(R.string.letter_toolarge));
            }
            String words = said;
            runOnUiThread(() -> fail(words));
        });
    }

    /** A link was tapped: it is said where it really leads, and only then opened. */
    void ask(String text, String link) {
        if (link.toLowerCase(Locale.ROOT).startsWith("mailto:")) {
            String address = link.substring(7).split("\\?", 2)[0];
            new Asking(this).setTitle(R.string.mail_title).setMessage(address + "\n\n" + getString(R.string.mail_words))
                    .setPositiveButton(R.string.mail_write, (dialog, which) -> writeTo(link))
                    .setNeutralButton(R.string.link_copy, (dialog, which) -> Ui.copy(this, address))
                    .setNegativeButton(R.string.close, null).show();
            return;
        }
        String host = Links.host(link);
        StringBuilder words = new StringBuilder(getString(R.string.link_leads)).append("\n\n").append(host).append("\n\n").append(link);
        if (Links.isMisleading(text, link)) {
            words.insert(0, getString(R.string.link_misleading, text.strip(), host) + "\n\n");
        }
        if (host.contains("xn--")) {
            words.append("\n\n").append(getString(R.string.link_foreign));
        }
        if (link.toLowerCase(Locale.ROOT).startsWith("http://")) {
            words.append("\n\n").append(getString(R.string.link_unencrypted));
        }
        new Asking(this).setTitle(R.string.link_title).setMessage(words)
                .setPositiveButton(R.string.link_open, (dialog, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE));
                    } catch (ActivityNotFoundException | SecurityException e) {
                        fail(Ui.why(e));
                    }
                })
                .setNeutralButton(R.string.link_copy, (dialog, which) -> Ui.copy(this, link))
                .setNegativeButton(R.string.cancel, null).show();
    }

    // ---- A lock of its own

    private android.os.CancellationSignal asking;

    /**
     * If the user wants it: after a minute away, and at every start, nothing is shown until the device's own
     * lock was opened again. It guards the screen against who has the unlocked device in hand; the letters'
     * key is not bound to it.
     */
    private void lockIfDue() {
        boolean isDue = Carrier.isLocking(this) && (!Carrier.isUnlocked
                || android.os.SystemClock.elapsedRealtime() - Carrier.leftAt > Carrier.LOCK_AFTER);
        if (!isDue || !getSystemService(android.app.KeyguardManager.class).isDeviceSecure()) {
            Carrier.isUnlocked = true; // without a lock on the device there is nothing to ask for; the list says so
            root.setVisibility(View.VISIBLE);
            return;
        }
        Carrier.isUnlocked = false;
        root.setVisibility(View.INVISIBLE);
        if (asking != null) {
            return; // asked already
        }
        asking = new android.os.CancellationSignal();
        new android.hardware.biometrics.BiometricPrompt.Builder(this).setTitle(getString(R.string.app_name))
                .setSubtitle(getString(R.string.lock_words))
                .setAllowedAuthenticators(android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK
                        | android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                .build().authenticate(asking, getMainExecutor(), new android.hardware.biometrics.BiometricPrompt.AuthenticationCallback() {
                    @Override
                    public void onAuthenticationSucceeded(android.hardware.biometrics.BiometricPrompt.AuthenticationResult result) {
                        asking = null;
                        Carrier.isUnlocked = true;
                        root.setVisibility(View.VISIBLE);
                    }

                    @Override
                    public void onAuthenticationError(int code, CharSequence words) {
                        asking = null;
                        if (isDestroyed() || isFinishing()) {
                            return;
                        }
                        // Given up: it stays shut, with a way to try again.
                        new Asking(MainActivity.this).setMessage(R.string.lock_shut).setCancelable(false)
                                .setPositiveButton(R.string.lock_open, (dialog, which) -> lockIfDue())
                                .setNegativeButton(R.string.close, (dialog, which) -> finish()).show();
                    }
                });
    }

    // ---- Being told of new letters

    private static final int NOTICES = 3;

    /** For all accounts. What the system allows is said as it is: now and then, not at once. */
    private void askNotices() {
        boolean[] wanted = {Carrier.isWatching(this), Carrier.isTellingMore(this)};
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 24);
        android.widget.CheckBox watch = new android.widget.CheckBox(this);
        watch.setText(R.string.notice_watch);
        watch.setChecked(wanted[0]);
        watch.setTag("watch");
        android.widget.CheckBox more = new android.widget.CheckBox(this);
        more.setText(R.string.notice_more);
        more.setChecked(wanted[1]);
        more.setEnabled(wanted[0]);
        watch.setOnCheckedChangeListener((box, is) -> more.setEnabled(is));
        words.addView(watch, Ui.wide());
        words.addView(more, Ui.wide());
        words.addView(Ui.text(this, getString(R.string.notice_words), true), Ui.wide(this, 12));
        android.widget.CheckBox pictures = new android.widget.CheckBox(this);
        pictures.setText(R.string.screen_open);
        pictures.setChecked(Carrier.isShowable(this));
        pictures.setTag("showable");
        words.addView(pictures, Ui.wide(this, 16));
        words.addView(Ui.text(this, getString(R.string.screen_words), true), Ui.wide(this, 4));
        android.widget.CheckBox lock = new android.widget.CheckBox(this);
        lock.setText(R.string.lock_setting);
        lock.setChecked(Carrier.isLocking(this));
        lock.setTag("lock");
        words.addView(lock, Ui.wide(this, 16));
        words.addView(Ui.text(this, getString(R.string.lock_setting_words), true), Ui.wide(this, 4));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(words);
        new Asking(this).setTitle(R.string.settings_title).setView(scroll).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.notice_keep, (dialog, which) -> {
                    boolean isOther = pictures.isChecked() != Carrier.isShowable(this);
                    try {
                        Carrier.set(this, "screen.open", String.valueOf(pictures.isChecked()));
                        Carrier.set(this, "lock", String.valueOf(lock.isChecked()));
                    } catch (IOException | RuntimeException e) {
                        fail(Ui.why(e));
                    }
                    setNotices(watch.isChecked(), more.isChecked());
                    if (isOther) {
                        if (pictures.isChecked()) {
                            getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
                        } else {
                            getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
                        }
                    }
                }).show();
    }

    private void setNotices(boolean watch, boolean more) {
        try {
            Carrier.set(this, watch, more);
        } catch (IOException | RuntimeException e) {
            fail(Ui.why(e));
            return;
        }
        Watch.plan(this, watch);
        if (watch && !Notify.isAllowed(this)) {
            requestPermissions(new String[] {android.Manifest.permission.POST_NOTIFICATIONS}, NOTICES);
        }
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] asked, int[] given) {
        super.onRequestPermissionsResult(request, asked, given);
        if (request == NOTICES && !Notify.isAllowed(this)) {
            // Looking without telling would only cost energy.
            setNotices(false, Carrier.isTellingMore(this));
            say(getString(R.string.notice_title), getString(R.string.notice_denied));
        }
    }

    // ---- Writing

    void say(String title, String words) {
        new Asking(this).setTitle(title).setMessage(words).setPositiveButton(R.string.close, null).show();
    }

    /** What a missing connection or the end of the app has left behind. */
    private void findUnsent() {
        Desk from = desk;
        Carrier.WORK.execute(() -> {
            List<Unsent> found = new ArrayList<>();
            try {
                for (Drafts.Kept one : from.drafts().all()) {
                    found.add(new Unsent(one.key(), one.draft().subject(), one.wasSending(), one.time()));
                }
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                // then fewer are offered; they stay where they are
            }
            found.removeIf(one -> Carrier.WRITING.contains(one.key())); // still open, or on its way
            runOnUiThread(() -> {
                boolean isNew = !found.equals(unsent);
                unsent = found;
                if (isNew && showing == Showing.LIST) {
                    showList();
                }
            });
        });
    }

    private void goOn(Unsent which) {
        Desk from = desk;
        Carrier.WORK.execute(() -> {
            Drafts.Kept found = null;
            String problem = null;
            try {
                for (Drafts.Kept one : from.drafts().all()) {
                    found = one.key().equals(which.key()) ? one : found;
                }
            } catch (IOException | RuntimeException e) {
                problem = Ui.why(e);
            } catch (OutOfMemoryError e) {
                problem = getString(R.string.letter_toolarge);
            }
            Drafts.Kept one = found;
            String why = problem;
            runOnUiThread(() -> {
                Collector collector = one == null ? null : from.collector(one.account());
                if (isDestroyed() || showing != Showing.LIST || from != desk) {
                    return;
                }
                if (collector == null) {
                    fail(why != null ? why : getString(R.string.write_noaccount));
                    findUnsent();
                    return;
                }
                write(collector.account(), one.answered(), one.replaced(), one, account -> one.draft(), null);
            });
        });
    }

    /**
     * @param answered the letter that is marked so once the answer is sent
     * @param replaced the draft on the server this goes on with
     * @param kept the one on this device this goes on with, or null
     * @param then with the screen once it is there, or null
     */
    private void write(Account account, Drafts.Spot answered, Drafts.Spot replaced, Drafts.Kept kept,
            Function<Account, Draft> begin, Consumer<Writing> then) {
        if (account.sender() == null) {
            showSender(account, known -> write(known, answered, replaced, kept, begin, then));
            return;
        }
        String key = kept == null ? Desk.newId() : kept.key();
        Desk from = desk;
        Writing made = new Writing(this, key, begin.apply(account), kept == null ? null : kept.id(), kept != null && kept.wasSending(),
                new Counter(desk, account, key, answered, replaced, getString(R.string.write_noaccount)));
        writing = made;
        Carrier.written = made;
        Carrier.WRITING.add(key);
        unsent = unsent.stream().filter(other -> !other.key().equals(key)).toList();
        show(Showing.WRITE, writing.view);
        if (then != null) {
            then.accept(writing);
        }
    }

    /** The letter has gone, was saved or thrown away. */
    void writingEnded(Writing which) {
        if (writing == which) {
            writing = null;
        }
        leaveLetter();
        if (showing == Showing.WRITE) {
            showList();
        }
        findUnsent(); // also if it is not kept: it may have been found just before
    }

    /** Where a letter goes. It knows the accounts, and no screen: a screen may be gone before the letter is. */
    private static final class Counter implements Writing.Office {
        private final Desk from;
        private final Account account;
        private final String key;
        private final Drafts.Spot answered;
        private final Drafts.Spot replaced;
        private final String noAccount;

        /** Those one has written with; null until they are gathered, which is not done on the screen's thread. */
        private volatile de.schliweb.carrier.core.Contacts contacts;

        @Override
        public boolean canSeal(String address) {
            return from.keys().hasOwnKey(address);
        }

        @Override
        public List<Address> senders() {
            return Senders.of(account, all());
        }

        @Override
        public String signature(Address from) {
            Account whose = whose(from);
            return whose.sender() == null ? "" : whose.sender().signature();
        }

        /** An answer comes from the account the letter is in, and a draft on a server stays with that server. */
        private List<Account> all() {
            return answered.equals(Drafts.Spot.NONE) && replaced.equals(Drafts.Spot.NONE)
                    ? from.collectors().stream().map(Collector::account).toList() : List.of();
        }

        private Account whose(Address sender) {
            return Senders.account(sender, account, all());
        }

        @Override
        public List<String> withoutKey(Draft draft) throws IOException {
            return from.keys().withoutKey(draft);
        }

        @Override
        public List<String> unanswered(List<String> addresses) {
            return from.keys().unanswered(addresses);
        }

        @Override
        public List<de.schliweb.carrier.pgp.Keys.Found> findKeys(List<String> addresses) {
            return from.keys().findKeys(addresses);
        }

        @Override
        public List<Address> like(String typed) {
            de.schliweb.carrier.core.Contacts known = contacts;
            return known == null ? List.of() : known.like(typed, 8);
        }

        Counter(Desk from, Account account, String key, Drafts.Spot answered, Drafts.Spot replaced, String noAccount) {
            List<String> own = from.collectors().stream().map(one -> one.account().sender()).filter(java.util.Objects::nonNull)
                    .flatMap(one -> one.addresses().stream()).toList();
            List<de.schliweb.carrier.core.Shelf> shelves = from.collectors().stream().map(Collector::shelf).toList();
            Thread gathering = new Thread(() -> {
                try {
                    contacts = new de.schliweb.carrier.core.Contacts(shelves, own);
                } catch (RuntimeException e) {
                    // then nothing is offered
                }
            }, "contacts");
            gathering.setDaemon(true);
            gathering.setPriority(Thread.MIN_PRIORITY);
            gathering.start();
            this.from = from;
            this.account = account;
            this.key = key;
            this.answered = answered;
            this.replaced = replaced;
            this.noAccount = noAccount;
        }

        /** The account may have been opened anew meanwhile. */
        private Collector collector(Draft draft) throws IOException {
            Collector collector = from.collector(whose(draft.from()).id());
            if (collector == null) {
                throw new IOException(noAccount);
            }
            return collector;
        }

        @Override
        public void stop(String id) {
            from.collectors().forEach(one -> one.stopSending(id)); // only one of them knows it
        }

        @Override
        public void send(Draft draft, String id) throws IOException {
            Collector collector = collector(draft);
            try {
                collector.send(draft, id);
            } catch (Collector.NoCopy e) {
                sent(collector);
                throw e;
            }
            sent(collector);
        }

        @Override
        public void copy(Draft draft, String id) throws IOException {
            collector(draft).copy(draft, id);
        }

        private void sent(Collector collector) {
            try {
                collector.markAnswered(answered);
                collector.dropDraft(replaced);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                // the letter is sent: that counts, and it is never said otherwise
            }
        }

        @Override
        public void keep(Draft draft, String id, boolean wasSending) throws IOException {
            from.drafts().save(new Drafts.Kept(key, whose(draft.from()).id(), id, draft, answered, replaced, wasSending, System.currentTimeMillis()));
        }

        @Override
        public void drop() throws IOException {
            from.drafts().remove(key);
        }

        @Override
        public void toServer(Draft draft, String id) throws IOException {
            collector(draft).saveDraft(draft, id, replaced);
        }
    }

    /** From the account that is shown; where the inboxes of all are shown, from the usual one. */
    private void writeTo(List<Address> to, String subject) {
        Collector collector = isAll(desk.collectors()) ? usual() : collector();
        if (collector == null) {
            return;
        }
        write(collector.account(), Drafts.Spot.NONE, Drafts.Spot.NONE, null, account -> new Draft(account.sender().from(), to,
                List.of(), List.of(), subject, "", "", List.of(), List.of()).signed(account.sender().signature()), null);
    }

    /** Only the address and the subject: what else such a link could bring, nobody might notice. */
    private void writeTo(String link) {
        String[] parts = link.substring("mailto:".length()).split("\\?", 2);
        String subject = "";
        for (String one : parts.length < 2 ? new String[0] : parts[1].split("&")) {
            if (one.toLowerCase(Locale.ROOT).startsWith("subject=")) {
                subject = unescaped(one.substring(8));
            }
        }
        // One: a second address in such a link would get the letter without anybody having typed it.
        writeTo(Draft.addresses(unescaped(parts[0])).stream().filter(Draft::isGood).limit(1).toList(), Clean.line(subject));
    }

    private static String unescaped(String text) {
        try {
            return java.net.URLDecoder.decode(text.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    private enum Answer { SENDER, ALL, FORWARD, RESUME }

    private void answer(Collector collector, Entry entry, Answer kind) {
        Letter letter = shown;
        if (letter == null) {
            return;
        }
        // What was protected on its way here must not go out readable. With a key of one's own for the address
        // that answers, the answer is encrypted too; without one nothing of the letter is quoted.
        boolean cameEncrypted = kind != Answer.RESUME && letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.OPENED;
        if (!cameEncrypted) {
            answer(collector, entry, kind, letter, false, false);
            return;
        }
        int asked = reading;
        Desk from = desk;
        Account.Sender sender = collector.account().sender();
        Carrier.WORK.execute(() -> {
            boolean isSealed = sender != null && from.keys().hasOwnKey(sender.answering(letter).address());
            runOnUiThread(() -> {
                if (isDestroyed() || asked != reading || shown != letter || showing != Showing.LETTER) {
                    return;
                }
                if (isSealed || sender == null) { // without a sender it is asked for first, and then looked at again
                    answer(collector, entry, kind, letter, isSealed, sender == null);
                    return;
                }
                new Asking(this).setTitle(R.string.seal_answer_title)
                        .setMessage(getString(R.string.seal_answer_words, sender.answering(letter).address()))
                        .setNegativeButton(R.string.cancel, null)
                        .setNeutralButton(R.string.seal_answer_keys, (dialog, which) -> showKeys(""))
                        .setPositiveButton(R.string.seal_answer_yes, (dialog, which) -> answer(collector, entry, kind, letter, false, true)).show();
            });
        });
    }

    /**
     * @param isSealed the answer is signed and encrypted from the start
     * @param isBare the letter came encrypted and the answer does not go out so: nothing of it is quoted or attached
     */
    private void answer(Collector collector, Entry entry, Answer kind, Letter whole, boolean isSealed, boolean isBare) {
        // Nor is it quoted to somebody who only sent it on, see Draft.mayBeQuoted.
        boolean isHeldBack = !isBare && (kind == Answer.SENDER || kind == Answer.ALL) && !Draft.mayBeQuoted(whole);
        Letter letter = !isBare && !isHeldBack ? whole : new Letter(whole.subject(), whole.from(), whole.to(), whole.cc(), whole.bcc(),
                whole.replyTo(), whole.messageId(), whole.references(), whole.date(), List.of(), List.of(), 0, false, "");
        int mine = reading;
        Drafts.Spot spot = collector.spot(entry);
        String from = Draft.written(letter.from());
        String when = Ui.whenExactly(this, entry.arrived());
        boolean isResumed = kind == Answer.RESUME;
        boolean isAnswer = kind == Answer.SENDER || kind == Answer.ALL;
        write(collector.account(), isAnswer ? spot : Drafts.Spot.NONE, isResumed ? spot : Drafts.Spot.NONE, null, account -> isResumed
                ? Draft.resumed(letter, account.sender().answering(letter)) : (isAnswer
                ? Draft.answer(letter, account.sender().answering(letter), kind == Answer.ALL, getString(R.string.write_intro, when, from),
                        account.sender().addresses())
                : Draft.forward(letter, account.sender().from(), getString(R.string.write_forwarded, from, when, letter.subject(),
                        Draft.written(letter.to())))).signed(account.sender().signature()).sealed(isSealed, isSealed), made -> {
            if (isHeldBack) {
                made.say(getString(R.string.write_notquoted));
            }
            if (isAnswer || isBare) {
                return;
            }
            // What is attached goes along; it is fetched from the letter that is still open in the other process.
            for (Letter.Attachment one : letter.attachments()) {
                made.await(one.name());
                Carrier.READING.execute(() -> {
                    byte[] content = null;
                    try {
                        content = mine == reading ? Carrier.reading().content(one.number()) : null;
                    } catch (IOException | RuntimeException | OutOfMemoryError e) {
                        // said as not attached
                    }
                    byte[] got = content;
                    runOnUiThread(() -> made.arrived(one.name(), one.type(), got, null));
                });
            }
        });
    }

    /** The user chooses files in the system's own chooser; only those can be read then. */
    void chooseFiles() {
        Intent which = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(which, ATTACH);
        } catch (ActivityNotFoundException e) {
            fail(Ui.why(e));
        }
    }

    private void attach(Intent chosen) {
        Writing to = Carrier.written; // also if this screen was built anew while the files were chosen
        if (to == null) {
            return;
        }
        List<Uri> all = new ArrayList<>();
        if (chosen.getClipData() != null) {
            for (int i = 0; i < chosen.getClipData().getItemCount(); i++) {
                all.add(chosen.getClipData().getItemAt(i).getUri());
            }
        } else if (chosen.getData() != null) {
            all.add(chosen.getData());
        }
        long room = to.room();
        for (Uri one : all) {
            if (one == null || !"content".equals(one.getScheme())) {
                continue; // a path of a file could be one of the app's own
            }
            to.await("…");
            // Another app answers here, in its own time: not on the main thread, and not where the server is asked.
            Carrier.FILES.execute(() -> {
                // Its name and type come from that app: they are only what stands in the letter then.
                String told = null;
                String type = null;
                byte[] content = null;
                String problem = null;
                try {
                    try (android.database.Cursor cursor = getContentResolver().query(one,
                            new String[] {android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                        if (cursor != null && cursor.moveToFirst()) {
                            told = cursor.getString(0);
                        }
                    }
                    type = getContentResolver().getType(one);
                    try (java.io.InputStream in = getContentResolver().openInputStream(one)) {
                        if (in == null) {
                            throw new IOException("no file");
                        }
                        byte[] read = in.readNBytes((int) Math.min(Math.max(room, 0) + 1, Integer.MAX_VALUE - 8));
                        if (read.length > room) {
                            problem = getString(R.string.write_toomuch,
                                    android.text.format.Formatter.formatShortFileSize(this, Writing.MOST_BYTES));
                        } else {
                            content = read;
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    problem = Ui.why(e);
                } catch (OutOfMemoryError e) {
                    problem = getString(R.string.letter_toolarge);
                }
                String name = Clean.fileName(told == null ? "" : told);
                String kind = type == null ? "application/octet-stream" : type;
                byte[] got = content;
                String why = problem;
                runOnUiThread(() -> to.arrived(name, kind, got, why));
            });
        }
    }

    // ---- OpenPGP keys

    /** One's own keys and those of others: what is there, reading more in from files, forgetting them. */
    private void showKeys(String said) {
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = Ui.column(this);
        Ui.pad(form, 24);
        scroll.addView(form);
        LinearLayout all = Ui.column(this);
        LinearLayout top = new LinearLayout(this);
        top.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        View back = Ui.round(this, R.drawable.ic_back, getString(R.string.back));
        back.setTag("keys-back");
        back.setOnClickListener(v -> goBack());
        top.addView(back, Ui.round(this));
        all.addView(top, Ui.wide());
        all.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        form.setPadding(Ui.dp(this, 24), 0, Ui.dp(this, 24), Ui.dp(this, 24));
        TextView head = Ui.heading(Ui.bold(Ui.text(this, getString(R.string.keys_title), false), true));
        head.setTextSize(22);
        form.addView(head, Ui.wide());
        TextView told = Ui.aloud(Ui.text(this, said, true));
        told.setTag("keys-said");
        told.setTextColor(getColor(R.color.text));
        Ui.card(told);
        told.setVisibility(said.isEmpty() ? View.GONE : View.VISIBLE);
        form.addView(told, Ui.wide(this, 12));

        form.addView(Ui.heading(Ui.bold(Ui.text(this, getString(R.string.keys_own), false), true)), Ui.wide(this, 24));
        LinearLayout own = Ui.column(this);
        own.setTag("keys-own");
        form.addView(own, Ui.wide());
        android.widget.Button takeOwn = Ui.quiet(this, getString(R.string.keys_own_take));
        takeOwn.setTag("keys-own-take");
        takeOwn.setOnClickListener(v -> chooseKey(KEY_OWN));
        form.addView(takeOwn, Ui.wide(this, 8));

        form.addView(Ui.heading(Ui.bold(Ui.text(this, getString(R.string.keys_others), false), true)), Ui.wide(this, 24));
        LinearLayout others = Ui.column(this);
        others.setTag("keys-others");
        form.addView(others, Ui.wide());
        android.widget.Button takeOthers = Ui.quiet(this, getString(R.string.keys_others_take));
        takeOthers.setTag("keys-others-take");
        takeOthers.setOnClickListener(v -> chooseKey(KEY_OTHERS));
        form.addView(takeOthers, Ui.wide(this, 8));
        form.addView(Ui.text(this, getString(R.string.keys_hint), true), Ui.wide(this, 24));
        show(Showing.KEYS, all);

        Desk from = desk;
        Carrier.WORK.execute(() -> {
            List<de.schliweb.carrier.pgp.Pgp.Key> mine = new ArrayList<>();
            List<de.schliweb.carrier.pgp.Pgp.Key> theirs = new ArrayList<>();
            String problem = null;
            try {
                mine.addAll(from.keys().ownKeys());
                theirs.addAll(from.keys().otherKeys());
            } catch (IOException | RuntimeException e) {
                problem = Ui.why(e);
            }
            String why = problem;
            runOnUiThread(() -> {
                if (isDestroyed() || showing != Showing.KEYS || own.getParent() == null) {
                    return;
                }
                if (why != null) {
                    told.setText(why);
                    told.setVisibility(View.VISIBLE);
                }
                listKeys(own, mine, true);
                listKeys(others, theirs, false);
            });
        });
    }

    private void listKeys(LinearLayout rows, List<de.schliweb.carrier.pgp.Pgp.Key> keys, boolean isOwn) {
        rows.removeAllViews();
        if (keys.isEmpty()) {
            rows.addView(Ui.text(this, getString(isOwn ? R.string.keys_own_none : R.string.keys_others_none), true), Ui.wide(this, 8));
            return;
        }
        for (de.schliweb.carrier.pgp.Pgp.Key key : keys) {
            String who = key.users().isEmpty() ? getString(R.string.keys_nouser) : String.join("\n", key.users());
            // Always with the whole address and the fingerprint: a name can be anything.
            TextView names = Ui.text(this, who, false);
            names.setTextIsSelectable(true);
            rows.addView(names, Ui.wide(this, 12));
            TextView print = Ui.text(this, Ui.fingerprint(key.fingerprint()), true);
            print.setTypeface(android.graphics.Typeface.MONOSPACE);
            print.setTextIsSelectable(true);
            rows.addView(print, Ui.wide(this, 2));
            android.widget.Button forget = Ui.quiet(this, getString(R.string.keys_forget));
            forget.setContentDescription(getString(R.string.keys_forget_which, who.replace('\n', ' ')));
            forget.setTag("keys-forget");
            forget.setOnClickListener(v -> new Asking(this).setTitle(getString(R.string.keys_forget_which, who.replace('\n', ' ')))
                    .setMessage(R.string.keys_forget_ask).setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.keys_forget, (dialog, which) -> forgetKey(key.fingerprint(), isOwn)).show());
            LinearLayout.LayoutParams small = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rows.addView(forget, small);
        }
    }

    private void forgetKey(String fingerprint, boolean isOwn) {
        Desk from = desk;
        Carrier.WORK.execute(() -> {
            String said;
            try {
                if (isOwn) {
                    from.keys().forgetOwnKey(fingerprint);
                } else {
                    from.keys().forgetOtherKey(fingerprint);
                }
                said = getString(R.string.keys_forgotten);
            } catch (IOException | RuntimeException e) {
                said = Ui.why(e);
            }
            keysSay(said);
        });
    }

    /** On the screen for keys if it is still there, else in a window of its own: it is not lost. */
    private void keysSay(String said) {
        runOnUiThread(() -> {
            if (isDestroyed()) {
                return;
            }
            if (showing == Showing.KEYS) {
                showKeys(said);
            } else {
                say(getString(R.string.keys_title), said);
            }
        });
    }

    /** The user chooses the file in the system's own chooser; only that one can be read then. */
    private void chooseKey(int which) {
        Intent file = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(file, which);
        } catch (ActivityNotFoundException e) {
            fail(Ui.why(e));
        }
    }

    private void readKey(Uri file, boolean isOwn) {
        if (!"content".equals(file.getScheme())) {
            return; // a path of a file could be one of the app's own
        }
        Carrier.FILES.execute(() -> {
            byte[] read;
            try (java.io.InputStream in = getContentResolver().openInputStream(file)) {
                if (in == null) {
                    throw new IOException("no file");
                }
                read = in.readNBytes(LARGEST_KEY + 1);
            } catch (IOException | RuntimeException e) {
                keysSay(Ui.why(e));
                return;
            }
            if (read.length > LARGEST_KEY) {
                keysSay(getString(R.string.keys_toolarge));
                return;
            }
            if (isOwn) {
                keepKey(read, true, "");
            } else {
                offerKey(read);
            }
        });
    }

    /** Not on the screen's thread. Before a key of somebody else is kept: whom it names, since from then on it is the key of all of them. */
    void offerKey(byte[] file) {
        List<de.schliweb.carrier.pgp.Pgp.Key> offered;
        try {
            offered = de.schliweb.carrier.pgp.Keys.offered(file);
        } catch (de.schliweb.carrier.pgp.Keys.Refused e) {
            keysSay(getString(e.problem == de.schliweb.carrier.pgp.Keys.Problem.PRIVATE ? R.string.keys_refused_private : R.string.keys_refused_not_a_key));
            return;
        }
        runOnUiThread(() -> {
            if (isDestroyed()) {
                return;
            }
            LinearLayout words = Ui.column(this);
            Ui.pad(words, 24);
            for (de.schliweb.carrier.pgp.Pgp.Key key : offered) {
                words.addView(Ui.text(this, key.users().isEmpty() ? getString(R.string.keys_nouser) : String.join("\n", key.users()), false), Ui.wide(this, 8));
                words.addView(Ui.text(this, Ui.fingerprint(key.fingerprint()), true), Ui.wide());
            }
            List<String> named = de.schliweb.carrier.pgp.Keys.addresses(offered);
            TextView counts = Ui.text(this, named.isEmpty() ? getString(R.string.keys_take_nobody)
                    : getString(R.string.keys_take_for, String.join(", ", named)), false);
            counts.setTag("keys-take-for");
            words.addView(counts, Ui.wide(this, 12));
            words.addView(Ui.text(this, getString(R.string.keys_hint), true), Ui.wide(this, 8));
            ScrollView scroll = new ScrollView(this);
            scroll.addView(words);
            AlertDialog asked = new Asking(this).setTitle(R.string.keys_take_title).setView(scroll)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.keys_take_yes, (dialog, which) -> Carrier.WORK.execute(() -> keepKey(file, false, ""))).create();
            asked.setCanceledOnTouchOutside(false);
            asked.show();
        });
    }

    /** Not on the screen's thread. A key of one's own is tried without a password first, and asks for it if it has one. */
    void keepKey(byte[] file, boolean isOwn, String password) {
        try {
            Desk from = Carrier.desk(this);
            if (isOwn) {
                from.keys().keepOwnKey(file, password);
            } else {
                from.keys().keepOtherKeys(file);
            }
            keysSay(getString(isOwn ? R.string.keys_own_taken : R.string.keys_taken));
        } catch (de.schliweb.carrier.pgp.Keys.Refused e) {
            if (isOwn && password.isEmpty() && e.problem == de.schliweb.carrier.pgp.Keys.Problem.WRONG_PASSWORD) {
                runOnUiThread(() -> askKeyPassword(file));
                return;
            }
            keysSay(getString(switch (e.problem) {
                case NOT_A_KEY -> R.string.keys_refused_not_a_key;
                case NOT_PRIVATE -> R.string.keys_refused_not_private;
                case PRIVATE -> R.string.keys_refused_private;
                case WRONG_PASSWORD -> R.string.keys_refused_wrong_password;
                case CANNOT_DECRYPT -> R.string.keys_refused_cannot_decrypt;
            }));
        } catch (IOException | RuntimeException e) {
            keysSay(Ui.why(e));
        }
    }

    private void askKeyPassword(byte[] file) {
        if (isDestroyed()) {
            return;
        }
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 24);
        words.addView(Ui.text(this, getString(R.string.keys_password), false), Ui.wide());
        EditText password = Ui.boxed(Ui.input(this));
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setTag("key-password");
        password.setHint(R.string.keys_password_title);
        words.addView(password, Ui.wide(this, 12));
        words.addView(Ui.text(this, getString(R.string.keys_password_kept), true), Ui.wide(this, 8));
        AlertDialog asked = new Asking(this).setTitle(R.string.keys_password_title).setView(words)
                .setNegativeButton(R.string.cancel, (dialog, which) -> keysSay(getString(R.string.keys_refused_nopassword)))
                .setPositiveButton(R.string.keys_password_yes, (dialog, which) -> {
                    String typed = password.getText().toString();
                    if (typed.isEmpty()) {
                        keysSay(getString(R.string.keys_refused_nopassword));
                    } else {
                        Carrier.WORK.execute(() -> keepKey(file, true, typed));
                    }
                }).create();
        asked.setCanceledOnTouchOutside(false);
        asked.setOnCancelListener(dialog -> keysSay(getString(R.string.keys_refused_nopassword)));
        asked.show();
    }

    // ---- Sending is set up

    /** @param then with the account as it is kept then, or null */
    private void showSender(Account its, Consumer<Account> then) {
        formOf = its.id();
        Account.Sender known = its.sender();
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = Ui.column(this);
        Ui.pad(form, 24);
        scroll.addView(form);
        TextView head = Ui.heading(Ui.bold(Ui.text(this, getString(R.string.sender_title), false), true));
        head.setTextSize(22);
        form.addView(head, Ui.wide(this, 8));
        form.addView(Ui.text(this, getString(R.string.sender_words, its.name()), true), Ui.wide(this, 8));
        int plain = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        EditText name = field(form, R.string.sender_name, R.string.sender_name_hint, known == null ? "" : known.name(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PERSON_NAME | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        EditText address = field(form, R.string.sender_address, R.string.sender_address_hint,
                known != null ? known.address() : its.user().contains("@") ? its.user() : "", plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        EditText host = field(form, R.string.sender_host, 0, known == null ? its.host() : known.host(), plain | InputType.TYPE_TEXT_VARIATION_URI);
        EditText port = field(form, R.string.sender_port, 0, String.valueOf(known == null ? Account.Sender.PORT : known.port()),
                InputType.TYPE_CLASS_NUMBER);
        // Only where the server for sending knows its users by other names: empty, it is the login for reading.
        EditText own = field(form, R.string.sender_user, R.string.sender_user_hint, known == null ? "" : known.user(), plain);
        EditText ownPassword = field(form, R.string.account_password, known != null && known.hasOwnLogin() ? R.string.sender_password_kept : 0, "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        own.setTag("senderuser");
        ownPassword.setTag("senderpassword");
        ownPassword.setEnabled(known != null && known.hasOwnLogin());
        own.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence text, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence text, int start, int before, int count) {}

            @Override
            public void afterTextChanged(android.text.Editable text) {
                ownPassword.setEnabled(!text.toString().trim().isEmpty());
            }
        });
        // Further addresses of the same mailbox, to write from: the server decides whether it lets them through.
        EditText others = field(form, R.string.sender_others, R.string.sender_others_hint, known == null ? "" : String.join(", ", known.others()),
                plain | InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS);
        others.setTag("senderothers");
        EditText signature = field(form, R.string.sender_signature, R.string.sender_signature_hint, known == null ? "" : known.signature(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        signature.setMinLines(2);
        name.setTag("sendername");
        address.setTag("address");
        host.setTag("senderhost");
        port.setTag("senderport");
        signature.setTag("signature");
        form.addView(Ui.text(this, getString(R.string.sender_login), true), Ui.wide(this, 12));
        TextView said = Ui.aloud(Ui.text(this, "", true));
        said.setTag("said");
        form.addView(said, Ui.wide(this, 12));
        // As long as the guess stands there, what the domain says is better; but only for its own server: who reads
        // from another one, chosen by hand, sends over that one too.
        if (known == null) {
            seek(address, () -> host.getText().toString().trim().equals(its.host()), false, said, found -> {
                if (found.sendHost().isEmpty() || !found.host().equalsIgnoreCase(its.host())) {
                    return false;
                }
                host.setText(found.sendHost());
                port.setText(String.valueOf(found.sendPort()));
                return true;
            });
        }
        Button check = Ui.filled(this, getString(R.string.sender_check));
        check.setTag("check");
        form.addView(check, Ui.wide(this, 16));
        Button cancel = Ui.quiet(this, getString(R.string.cancel));
        cancel.setOnClickListener(v -> goBack());
        form.addView(cancel, Ui.wide(this, 4));
        check.setOnClickListener(v -> {
            int number;
            try {
                number = Integer.parseInt(port.getText().toString().trim());
            } catch (NumberFormatException e) {
                number = 0;
            }
            String server = host.getText().toString().trim();
            Address from = new Address(Clean.line(name.getText().toString()).strip(), address.getText().toString().trim());
            if (!Draft.isGood(from) || server.isEmpty() || number < 1 || number > 65535) {
                said.setText(R.string.sender_incomplete);
                return;
            }
            // The accepted certificate counts only for the server it was accepted for.
            boolean isSame = known != null && known.host().equalsIgnoreCase(server) && known.port() == number;
            List<String> further = java.util.Arrays.stream(others.getText().toString().split("[,;\\s]+")).map(String::trim)
                    .filter(one -> !one.isEmpty() && !one.equalsIgnoreCase(from.address())).distinct().toList();
            if (further.stream().anyMatch(one -> !Draft.isGood(new Address("", one)))) {
                said.setText(R.string.sender_others_bad);
                return;
            }
            String user = own.getText().toString().trim();
            String secret = user.isEmpty() || ownPassword.getText().length() == 0 ? null : ownPassword.getText().toString();
            if (!user.isEmpty() && secret == null && !(isSame && known.user().equals(user))) {
                said.setText(R.string.sender_password_missing); // the one kept is for another login
                return;
            }
            checkSender(its.withSender(new Account.Sender(from.name(), from.address(), server, number, isSame ? known.pin() : "",
                    signature.getText().toString().strip(), user, further)), secret, check, said, host, then);
        });
        show(Showing.SENDER, scroll);
    }

    /** @param secret for a server with a login of its own, if one was typed; else null */
    private void checkSender(Account wanted, String secret, Button check, TextView said, EditText host, Consumer<Account> then) {
        check.setEnabled(false);
        said.setText(R.string.sender_trying);
        Carrier.WORK.execute(() -> {
            try {
                desk.checkSender(wanted, secret);
            } catch (Tls.Unknown e) {
                runOnUiThread(() -> {
                    check.setEnabled(true);
                    said.setText("");
                    if (!e.names().isEmpty()) {
                        wrongName(e, wanted.sender().host(), said, host);
                    } else {
                        Account.Sender before = desk.collector(wanted.id()) == null ? null : desk.collector(wanted.id()).account().sender();
                        boolean wasGood = before != null && before.pin().isEmpty() && before.host().equalsIgnoreCase(wanted.sender().host())
                                && before.port() == wanted.sender().port();
                        askCertificate(e, wasGood, () -> checkSender(wanted.withSender(wanted.sender().withPin(e.fingerprint())), secret, check, said, host, then));
                    }
                });
                return;
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    check.setEnabled(true);
                    said.setText(Collector.isLoginRefused(e) ? getString(R.string.sender_refused) : getString(R.string.sender_failed, Ui.why(e)));
                });
                return;
            }
            try {
                desk.put(wanted, null, secret);
                runOnUiThread(() -> {
                    if (showing != Showing.SENDER) {
                        return;
                    }
                    if (then != null) {
                        then.accept(wanted);
                    } else {
                        showList();
                    }
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> {
                    check.setEnabled(true);
                    said.setText(getString(R.string.account_notkept, Ui.why(e)));
                });
            }
        });
    }
}
