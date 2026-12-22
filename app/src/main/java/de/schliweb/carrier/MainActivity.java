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
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Links;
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
 * that is deleted goes to the trash. Nothing is done twice by itself. Letters cannot be written yet.
 */
public final class MainActivity extends Activity implements Carrier.Listener {
    private enum Showing { START, FORM, LIST, LETTER }

    private static final int SAVE = 1;
    private static final String ACCOUNT = "account";
    private static final String FOLDER = "folder";

    private FrameLayout root;
    private Showing showing = Showing.START;
    private boolean isBackWatched;
    private final OnBackInvokedCallback back = this::goBack;

    private Desk desk;
    /** The account shown, by its id; null if there is none. */
    private String account;
    /** The folder shown, by its name on the server; null: the inbox. */
    private String folder;

    // The list
    private TextView title;
    private TextView state;
    private EditText search;
    private TextView nothing;
    private final Letters letters = new Letters();
    /** Counts what the list was asked to show: an answer to an older question is dropped. */
    private final AtomicInteger wanted = new AtomicInteger();
    private final Runnable searchSoon = this::reload;

    /** What was just moved, for a minute: said above the list, with a way back. */
    private String notice;
    private Runnable undo;
    private final Runnable forgetNotice = () -> {
        notice = null;
        undo = null;
        if (showing == Showing.LIST) {
            showList();
        }
    };

    // The letter
    /** So long a letter has to be looked at to count as read; the tests have less patience, or more. */
    static volatile long readAfter = 2000;
    private static final long UNDO_FOR = 60_000;
    private int reading;
    private Paper paper;
    private boolean isSeen;
    private boolean isFlagged;
    /** What is being saved, and of which letter. */
    private Letter.Attachment saving;
    private int savingOf;

    @Override
    protected void onCreate(Bundle before) {
        super.onCreate(before);
        root = new FrameLayout(this);
        root.setFitsSystemWindows(true);
        setContentView(root);
        if (before != null) {
            account = before.getString(ACCOUNT);
            folder = before.getString(FOLDER);
        }
        open();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(ACCOUNT, account);
        out.putString(FOLDER, folder);
    }

    @Override
    protected void onStart() {
        super.onStart();
        Carrier.add(this);
        Carrier.WORK.execute(Carrier::refresh); // a connection may have died while nobody looked
        if (showing == Showing.LIST) {
            reload();
            tell();
        }
    }

    @Override
    protected void onStop() {
        Carrier.remove(this);
        super.onStop();
    }

    private void show(Showing what, View view) {
        showing = what;
        root.removeAllViews();
        root.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        boolean isMine = what == Showing.LETTER || what == Showing.FORM && desk != null && !desk.collectors().isEmpty();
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
        } else {
            reading++;
            paper = null;
            showList();
        }
    }

    // ---- Opening what is kept

    private void open() {
        TextView wait = Ui.text(this, getString(R.string.starting), false);
        Ui.pad(wait, 24);
        show(Showing.START, wait);
        Carrier.WORK.execute(() -> {
            try {
                Desk opened = Carrier.desk(this);
                runOnUiThread(() -> {
                    desk = opened;
                    if (desk.collectors().isEmpty()) {
                        showForm(null, null);
                    } else {
                        showList();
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
        Button again = new Button(this);
        again.setText(R.string.again);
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
        Button again = new Button(this);
        again.setText(R.string.again);
        again.setOnClickListener(v -> open());
        all.addView(again, Ui.wide(this, 16));
        Button anew = new Button(this);
        anew.setText(R.string.lost_yes);
        anew.setOnClickListener(v -> new AlertDialog.Builder(this).setTitle(R.string.lost_title).setMessage(R.string.lost)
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

    private EditText field(LinearLayout form, int label, int hint, String value, int type) {
        form.addView(Ui.text(this, getString(label), true), Ui.wide(this, 12));
        EditText field = new EditText(this);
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
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = Ui.column(this);
        Ui.pad(form, 20);
        scroll.addView(form);
        boolean isFirst = desk.collectors().isEmpty();
        form.addView(Ui.bold(Ui.text(this, getString(known != null ? R.string.account_change : isFirst ? R.string.account_welcome
                : R.string.account_new), false), true), Ui.wide());
        if (words != null) {
            form.addView(Ui.text(this, words, true), Ui.wide(this, 8));
        }
        int plain = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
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
        TextView said = Ui.text(this, "", true);
        said.setTag("said");
        form.addView(said, Ui.wide(this, 12));
        Button connect = new Button(this);
        connect.setText(R.string.account_connect);
        connect.setTag("connect");
        form.addView(connect, Ui.wide(this, 8));
        if (!isFirst) {
            Button cancel = new Button(this);
            cancel.setText(R.string.cancel);
            cancel.setOnClickListener(v -> showList());
            form.addView(cancel, Ui.wide());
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
            if (server.isEmpty() || who.isEmpty() || secret.isEmpty() || number < 1 || number > 65535) {
                said.setText(R.string.account_incomplete);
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
                        askCertificate(e, () -> connect(wanted.withPin(e.fingerprint()), secret, connect, said, host));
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

    /** An authority vouches for the certificate, but for other names: there is nothing to accept then. */
    private void wrongName(Tls.Unknown e, String asked, TextView said, EditText host) {
        said.setText(getString(R.string.cert_wrongname, String.join(", ", e.names()), asked));
        String likely = e.likely(asked);
        if (!likely.isEmpty()) {
            new AlertDialog.Builder(this).setMessage(said.getText())
                    .setPositiveButton(getString(R.string.cert_likely, likely), (dialog, which) -> host.setText(likely))
                    .setNegativeButton(R.string.cancel, null).show();
        }
    }

    private void askCertificate(Tls.Unknown e, Runnable accepted) {
        StringBuilder print = new StringBuilder();
        String all = e.fingerprint().replace(":", "");
        for (int i = 0; i < all.length(); i += 4) {
            print.append(all, i, Math.min(all.length(), i + 4)).append(i % 16 == 12 ? '\n' : ' ');
        }
        LinearLayout words = Ui.column(this);
        Ui.pad(words, 20);
        words.addView(Ui.text(this, getString(e.isChanged() ? R.string.cert_changed_words : R.string.cert_words), true), Ui.wide());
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
        new AlertDialog.Builder(this).setTitle(e.isChanged() ? R.string.cert_changed_title : R.string.cert_title).setView(scroll)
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
        title = Ui.bold(Ui.text(this, "", false), true);
        title.setTextSize(20);
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setTag("title");
        Ui.pad(title, 16);
        title.setOnClickListener(v -> chooseFolder());
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button refresh = new Button(this);
        refresh.setText("⟳");
        refresh.setTextSize(20);
        refresh.setContentDescription(getString(R.string.refresh));
        refresh.setBackground(null);
        refresh.setOnClickListener(v -> Carrier.WORK.execute(Carrier::refresh));
        top.addView(refresh, new LinearLayout.LayoutParams(Ui.dp(this, 56), ViewGroup.LayoutParams.WRAP_CONTENT));
        all.addView(top, Ui.wide());

        String asked = search == null ? "" : search.getText().toString();
        search = new EditText(this);
        search.setSingleLine();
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
        LinearLayout.LayoutParams inner = Ui.wide();
        inner.leftMargin = Ui.dp(this, 12);
        inner.rightMargin = Ui.dp(this, 12);
        all.addView(search, inner);

        state = Ui.text(this, "", true);
        state.setTag("state");
        state.setPadding(Ui.dp(this, 16), Ui.dp(this, 4), Ui.dp(this, 16), Ui.dp(this, 4));
        state.setOnClickListener(v -> help());
        all.addView(state, Ui.wide());

        if (notice != null) {
            LinearLayout bar = new LinearLayout(this);
            bar.setGravity(Gravity.CENTER_VERTICAL);
            bar.setPadding(Ui.dp(this, 16), 0, Ui.dp(this, 4), 0);
            TextView words = Ui.text(this, notice, true);
            words.setTag("notice");
            bar.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (undo != null) {
                Button again = new Button(this);
                again.setText(R.string.undo);
                again.setAllCaps(false);
                again.setBackground(null);
                again.setTag("undo");
                again.setOnClickListener(v -> {
                    Runnable how = undo;
                    root.removeCallbacks(forgetNotice);
                    notice = null;
                    undo = null;
                    showList();
                    if (how != null) {
                        how.run();
                    }
                });
                bar.addView(again);
            }
            Button close = new Button(this); // a notice must be closable: it covers a row otherwise
            close.setText("✕");
            close.setBackground(null);
            close.setContentDescription(getString(R.string.notice_close));
            close.setOnClickListener(v -> {
                root.removeCallbacks(forgetNotice);
                forgetNotice.run();
            });
            bar.addView(close, new LinearLayout.LayoutParams(Ui.dp(this, 48), ViewGroup.LayoutParams.WRAP_CONTENT));
            all.addView(bar, Ui.wide());
        }

        nothing = Ui.text(this, "", true);
        Ui.pad(nothing, 16);
        nothing.setVisibility(View.GONE);
        all.addView(nothing, Ui.wide());

        ListView list = new ListView(this);
        list.setTag("list");
        list.setAdapter(letters);
        list.setOnItemClickListener((parent, view, position, id) -> showLetter(letters.entries.get(position)));
        all.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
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
        Carrier.SEARCH.execute(() -> {
            try {
                Shelf shelf = collector.shelf();
                List<String> terms = Folded.terms(asked);
                Shelf.Folder in = folder(collector, chosen);
                List<Entry> found = !terms.isEmpty() ? shelf.find(terms, () -> wanted.get() != mine)
                        : in == null ? List.of() : shelf.list(in.number());
                String heading = in == null ? collector.account().name() : Ui.name(this, in);
                int unread = in == null ? 0 : shelf.unread(in.number());
                runOnUiThread(() -> {
                    if (wanted.get() != mine || showing != Showing.LIST) {
                        return;
                    }
                    title.setText((unread > 0 ? heading + " (" + unread + ")" : heading) + " ▾");
                    letters.set(found, !terms.isEmpty(), collector);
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
        }
    }

    @Override
    public void changed(String id) {
        if (id.equals(account) && showing == Showing.LIST && search.length() == 0) {
            reload();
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
            askCertificate(unknown, () -> Carrier.WORK.execute(() -> {
                try {
                    desk.put(its.withPin(unknown.fingerprint()), null);
                    runOnUiThread(this::showList);
                } catch (IOException | RuntimeException e) {
                    runOnUiThread(() -> Toast.makeText(this, getString(R.string.account_notkept, Ui.why(e)), Toast.LENGTH_LONG).show());
                }
            }));
            return;
        }
        showForm(its, !desk.isChangedElsewhere(its.id()) ? null
                : getString(R.string.account_changedelsewhere, its.name(), its.host() + ":" + its.port()));
    }

    private void chooseFolder() {
        List<String> names = new ArrayList<>();
        List<Runnable> does = new ArrayList<>();
        for (Collector one : desk.collectors()) {
            Account its = one.account();
            names.add("— " + its.name() + " —");
            does.add(() -> accountMenu(its));
            for (Shelf.Folder each : Collector.order(one.shelf().folders())) {
                int unread = one.shelf().unread(each.number());
                names.add("    " + Ui.name(this, each) + (unread > 0 ? " (" + unread + ")" : ""));
                does.add(() -> {
                    account = its.id();
                    folder = each.name();
                    search.setText("");
                    reload();
                    tell();
                });
            }
        }
        names.add(getString(R.string.account_new_menu));
        does.add(() -> showForm(null, null));
        new AlertDialog.Builder(this).setTitle(R.string.folders)
                .setItems(names.toArray(new String[0]), (dialog, which) -> does.get(which).run()).show();
    }

    private void accountMenu(Account its) {
        String[] names = {getString(R.string.account_change_menu), getString(R.string.account_remove_menu)};
        new AlertDialog.Builder(this).setTitle(its.name()).setItems(names, (dialog, which) -> {
            if (which == 0) {
                showForm(its, null);
                return;
            }
            new AlertDialog.Builder(this).setTitle(R.string.account_remove)
                    .setMessage(getString(R.string.account_remove_words, its.name()))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.account_remove_yes, (asked, button) -> Carrier.WORK.execute(() -> {
                        try {
                            desk.remove(its.id());
                        } catch (IOException | RuntimeException e) {
                            runOnUiThread(() -> Toast.makeText(this, Ui.why(e), Toast.LENGTH_LONG).show());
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

        void set(List<Entry> all, boolean found, Collector collector) {
            entries = all;
            isSearch = found;
            from = collector;
            notifyDataSetChanged();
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
                row.setPadding(Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 10), Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 10));
                LinearLayout first = new LinearLayout(MainActivity.this);
                TextView who = Ui.text(MainActivity.this, "", false);
                who.setSingleLine();
                // The end stays: a name may be made to look like an address, and the real one comes last.
                who.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                first.addView(who, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                TextView when = Ui.text(MainActivity.this, "", true);
                when.setPadding(Ui.dp(MainActivity.this, 8), 0, 0, 0);
                first.addView(when);
                row.addView(first, Ui.wide());
                TextView subject = Ui.text(MainActivity.this, "", false);
                subject.setSingleLine();
                subject.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(subject, Ui.wide());
                TextView preview = Ui.text(MainActivity.this, "", true);
                preview.setSingleLine();
                preview.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(preview, Ui.wide());
            }
            Entry entry = entries.get(position);
            boolean isNew = !entry.is(Entry.SEEN);
            LinearLayout first = (LinearLayout) row.getChildAt(0);
            TextView who = (TextView) first.getChildAt(0);
            who.setText(entry.from().isEmpty() ? getString(R.string.letter_nosender) : entry.from());
            Ui.bold(who, isNew);
            Shelf.Folder in = isSearch && from != null ? from.shelf().folder(entry.folder()) : null;
            ((TextView) first.getChildAt(1)).setText((in == null ? "" : Ui.name(MainActivity.this, in) + " · ")
                    + Ui.when(MainActivity.this, entry.arrived()));
            TextView subject = (TextView) row.getChildAt(1);
            String about = entry.is(Entry.UNREADABLE) ? getString(R.string.letter_unreadable)
                    : entry.subject().isEmpty() ? getString(R.string.letter_nosubject) : entry.subject();
            subject.setText((entry.is(Entry.FLAGGED) ? "★ " : "") + (entry.is(Entry.HAS_ATTACHMENTS) ? "📎 " : "") + about);
            Ui.bold(subject, isNew);
            ((TextView) row.getChildAt(2)).setText(entry.preview());
            return row;
        }
    }

    // ---- A letter

    private void showLetter(Entry entry) {
        Collector collector = collector();
        if (collector == null) {
            return;
        }
        int mine = ++reading;
        paper = null;
        isSeen = entry.is(Entry.SEEN);
        isFlagged = entry.is(Entry.FLAGGED);
        LinearLayout all = Ui.column(this);
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        Button close = action(top, "‹ " + getString(R.string.back), "back", null);
        close.setOnClickListener(v -> goBack());
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        Button star = action(top, isFlagged ? "★" : "☆", "star", getString(isFlagged ? R.string.mark_nostar : R.string.mark_star));
        star.setOnClickListener(v -> {
            boolean wanted = !isFlagged;
            change(() -> collector.flag(entry.folder(), List.of(entry.uid()), Entry.FLAGGED, wanted), R.string.mark_failed, () -> {
                if (mine == reading) {
                    isFlagged = wanted;
                    star.setText(wanted ? "★" : "☆");
                    star.setContentDescription(getString(wanted ? R.string.mark_nostar : R.string.mark_star));
                }
            });
        });
        // Left unread: the letter is closed, so that it is not marked again while it is looked at.
        action(top, getString(R.string.mark_unread), "unread", null).setOnClickListener(v -> {
            reading++;
            change(() -> collector.flag(entry.folder(), List.of(entry.uid()), Entry.SEEN, false), R.string.mark_failed, null);
            paper = null;
            showList();
        });
        action(top, getString(R.string.move), "move", null).setOnClickListener(v -> chooseTarget(collector, entry));
        action(top, getString(R.string.delete), "delete", null).setOnClickListener(v -> delete(collector, entry));
        // In other languages the words are longer than a narrow screen: then the line can be pushed aside.
        android.widget.HorizontalScrollView line = new android.widget.HorizontalScrollView(this);
        line.setFillViewport(true);
        line.setHorizontalScrollBarEnabled(false);
        line.addView(top);
        all.addView(line, Ui.wide());
        ScrollView scroll = new ScrollView(this);
        TextView wait = Ui.text(this, getString(R.string.letter_loading), false);
        wait.setTag("said");
        Ui.pad(wait, 16);
        scroll.addView(wait);
        all.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        show(Showing.LETTER, all);
        Carrier.READING.execute(() -> {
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
                paper = new Paper(this, entry, opened);
                scroll.addView(paper.view());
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

    private Button action(LinearLayout bar, String words, String tag, String says) {
        Button button = new Button(this);
        button.setText(words);
        button.setAllCaps(false);
        button.setBackground(null);
        button.setMinWidth(0);
        button.setMinimumWidth(Ui.dp(this, 48));
        button.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0);
        button.setTag(tag);
        if (says != null) {
            button.setContentDescription(says);
        }
        bar.addView(button, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
                runOnUiThread(() -> Toast.makeText(this, getString(failed, problem(e)), Toast.LENGTH_LONG).show());
            }
        });
    }

    private String problem(Exception e) {
        return e instanceof Collector.CannotDo ? getString(R.string.problem_cannot)
                : e instanceof Collector.NotToBeHad ? getString(R.string.letter_gone) : Ui.why(e);
    }

    private void chooseTarget(Collector collector, Entry entry) {
        List<Shelf.Folder> others = Collector.order(collector.shelf().folders()).stream()
                .filter(one -> one.number() != entry.folder()).toList();
        String[] names = others.stream().map(one -> Ui.name(this, one)).toArray(String[]::new);
        new AlertDialog.Builder(this).setTitle(R.string.move)
                .setItems(names, (dialog, which) -> move(collector, entry, c -> others.get(which), Ui.name(this, others.get(which))))
                .setNegativeButton(R.string.cancel, null).show();
    }

    private interface Target {
        Shelf.Folder of(Collector collector) throws IOException;
    }

    /** The letter goes, the list comes back, and for a minute there is a way back. */
    private void move(Collector collector, Entry entry, Target target, String name) {
        reading++;
        paper = null;
        showList();
        Carrier.WORK.execute(() -> {
            try {
                Collector.Moved moved = collector.move(entry.folder(), List.of(entry.uid()), target.of(collector).number());
                runOnUiThread(() -> {
                    // Without its number there the server has not said where it is: then there is no way back from here.
                    Runnable back = moved.uids().isEmpty() ? null : () -> change(() -> {
                        Collector.Moved again = collector.move(moved.to(), moved.uids(), moved.from());
                        if (again.problem() != null) {
                            throw again.problem();
                        }
                    }, R.string.undo_failed, null);
                    tell(moved.problem() != null ? getString(R.string.move_failed, problem(moved.problem()))
                            : getString(R.string.move_one, name), back);
                });
            } catch (IOException | RuntimeException e) {
                runOnUiThread(() -> tell(getString(R.string.move_failed, problem(e)), null));
            }
        });
    }

    private void tell(String words, Runnable back) {
        notice = words;
        undo = back;
        root.removeCallbacks(forgetNotice);
        root.postDelayed(forgetNotice, UNDO_FOR);
        if (showing == Showing.LIST) {
            showList();
        }
    }

    /** To the trash; from the trash for good, after a question. */
    private void delete(Collector collector, Entry entry) {
        Shelf.Folder in = collector.shelf().folder(entry.folder());
        if (in != null && in.role().equals("trash")) {
            new AlertDialog.Builder(this).setTitle(R.string.delete_title)
                    .setMessage(getString(R.string.delete_one) + " " + getString(R.string.delete_words))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete_yes, (dialog, which) -> {
                        reading++;
                        paper = null;
                        showList();
                        change(() -> collector.delete(entry.folder(), List.of(entry.uid())), R.string.delete_failed, null);
                    }).show();
            return;
        }
        if (collector.folder("trash") == null) {
            new AlertDialog.Builder(this).setTitle(R.string.trash_title)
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
        for (Paper.Frame frame : List.copyOf(of.frames())) {
            Carrier.READING.execute(() -> {
                if (mine != reading) {
                    return; // the process has another letter open by now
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
            Toast.makeText(this, getString(R.string.save_failed, Ui.why(e)), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Letter.Attachment what = saving;
        int of = savingOf;
        saving = null;
        if (request != SAVE || result != RESULT_OK || data == null || data.getData() == null || what == null) {
            return;
        }
        Uri where = data.getData();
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
            runOnUiThread(() -> Toast.makeText(this, words, Toast.LENGTH_LONG).show());
        });
    }

    /** A link was tapped: it is said where it really leads, and only then opened. */
    void ask(String text, String link) {
        if (link.toLowerCase(Locale.ROOT).startsWith("mailto:")) {
            String address = link.substring(7).split("\\?", 2)[0];
            new AlertDialog.Builder(this).setTitle(R.string.mail_title).setMessage(address + "\n\n" + getString(R.string.mail_words))
                    .setPositiveButton(R.string.link_copy, (dialog, which) -> Ui.copy(this, address))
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
        new AlertDialog.Builder(this).setTitle(R.string.link_title).setMessage(words)
                .setPositiveButton(R.string.link_open, (dialog, which) -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(link)).addCategory(Intent.CATEGORY_BROWSABLE));
                    } catch (ActivityNotFoundException | SecurityException e) {
                        Toast.makeText(this, Ui.why(e), Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton(R.string.link_copy, (dialog, which) -> Ui.copy(this, link))
                .setNegativeButton(R.string.cancel, null).show();
    }
}
