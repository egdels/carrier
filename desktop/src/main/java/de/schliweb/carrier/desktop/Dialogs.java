package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Keys;
import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Links;
import de.schliweb.carrier.core.Setup;
import de.schliweb.carrier.core.Tls;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.PasswordField;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import javafx.stage.Window;

/** Everything the window asks. The tests answer in its place. */
class Dialogs {
    /** What the account dialog gives; the certificate in it is one the user has accepted. */
    record Filled(Account account, String password) {}

    static final ButtonType CANCEL = new ButtonType(text("cancel"), ButtonBar.ButtonData.CANCEL_CLOSE);

    private final Window owner;

    Dialogs(Window owner) {
        this.owner = owner;
    }

    /** The tests fill dialogs in here. */
    <T> Optional<T> show(Dialog<T> dialog) {
        return dialog.showAndWait();
    }

    private <T> Dialog<T> dialog(String title) {
        Dialog<T> dialog = new Dialog<>();
        dialog.initOwner(owner);
        dialog.setTitle(title);
        dialog.setResizable(true);
        if (owner != null && owner.getScene() != null) {
            dialog.getDialogPane().getStylesheets().setAll(owner.getScene().getStylesheets());
            dialog.getDialogPane().setStyle(de.schliweb.carrier.desktop.Window.typed());
            dialog.getDialogPane().getStyleClass().addAll(owner.getScene().getRoot().getStyleClass().stream()
                    .filter(name -> name.equals("dark")).toList());
        }
        return dialog;
    }

    static Label words(String text, String... styles) {
        Label label = new Label(text);
        label.setWrapText(true);
        label.setMinHeight(Label.USE_PREF_SIZE);
        label.setMaxWidth(520);
        label.getStyleClass().addAll(styles);
        return label;
    }

    /** What this is, in which version, what it does with the letters, and under which licence it may be passed on. */
    void about() {
        Dialog<ButtonType> dialog = dialog(text("menu.about"));
        dialog.getDialogPane().getButtonTypes().add(new ButtonType(text("ok"), ButtonBar.ButtonData.OK_DONE));
        java.lang.module.ModuleDescriptor module = Dialogs.class.getModule().getDescriptor();
        String version = module == null ? "" : module.rawVersion().orElse("");
        javafx.scene.control.TextArea licence = new javafx.scene.control.TextArea();
        licence.setEditable(false);
        licence.setPrefRowCount(14);
        licence.setAccessibleText(text("about.licence"));
        try (java.io.InputStream in = Dialogs.class.getResourceAsStream("LICENSE")) {
            licence.setText(in == null ? "GNU General Public License, version 3" : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            licence.setText("GNU General Public License, version 3");
        }
        Label which = words(("Carrier " + version).strip(), "strong");
        which.setId("version");
        VBox box = new VBox(12, which, words(text("about.words")), words(text("about.keys")), words(text("about.licence"), "quiet"), licence);
        box.setPrefWidth(560);
        dialog.getDialogPane().setContent(box);
        show(dialog);
    }

    private boolean ask(String title, String yes, Node... content) {
        Dialog<ButtonType> dialog = dialog(title);
        ButtonType ok = new ButtonType(yes, ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        // Return must not say yes to something nobody has read
        ((Button) dialog.getDialogPane().lookupButton(ok)).setDefaultButton(false);
        ((Button) dialog.getDialogPane().lookupButton(CANCEL)).setDefaultButton(true);
        VBox box = new VBox(12, content);
        box.setPrefWidth(520);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button);
        return show(dialog).filter(button -> button == ok).isPresent();
    }

    void message(String title, String words) {
        Dialog<ButtonType> dialog = dialog(title);
        dialog.getDialogPane().getButtonTypes().add(new ButtonType(text("ok"), ButtonBar.ButtonData.OK_DONE));
        dialog.getDialogPane().setContent(new VBox(words(words)));
        show(dialog);
    }

    private static TextArea fixed(String text, int rows) {
        TextArea area = new TextArea(text);
        area.setEditable(false);
        area.setWrapText(true);
        area.setPrefRowCount(rows);
        area.getStyleClass().add("mono");
        return area;
    }

    /** Whether to open a link: where it leads stands there in full. */
    boolean open(String shown, String link) {
        VBox box = new VBox(12);
        if (Links.isMisleading(shown, link)) {
            box.getChildren().add(words(text("link.misleading", shown.strip(), Links.host(link)), "warning"));
        }
        box.getChildren().addAll(words(text("link.leads")), words(Links.host(link), "host"));
        if (Links.host(link).contains("xn--")) {
            box.getChildren().add(words(text("link.foreign"), "warning"));
        }
        if (link.toLowerCase(java.util.Locale.ROOT).startsWith("http:")) {
            box.getChildren().add(words(text("link.unencrypted")));
        }
        box.getChildren().add(fixed(link, 3));
        return ask(text("link.title"), text("link.open"), box);
    }

    /** The certificate is good, but for other servers. */
    private static String otherName(String host, Tls.Unknown unknown) {
        String names = String.join(", ", unknown.names().stream().limit(5).toList()) + (unknown.names().size() > 5 ? " …" : "");
        String likely = unknown.likely(host);
        return likely.isEmpty() ? text("certificate.othername", names, host)
                : text("certificate.othername.likely", names, host, likely);
    }

    /** @param isKnown one was there before with a certificate that an authority vouched for */
    boolean certificate(String host, Tls.Unknown unknown, boolean isKnown) {
        boolean isChanged = isKnown || unknown.isChanged();
        if (!unknown.names().isEmpty()) {
            message(text("certificate.title"), otherName(host, unknown));
            return false;
        }
        String all = unknown.fingerprint();
        String print = all.substring(0, 48) + "\n" + all.substring(48); // 16 bytes in a line
        return ask(text("certificate.title"), text("certificate.accept"),
                words(isChanged ? text("certificate.changed", host) : text("certificate.unknown", host),
                        isChanged ? "warning" : "strong"),
                words(text("certificate.compare")), fixed(print, 2),
                words(text("certificate.details", unknown.subject(), unknown.issuer(), unknown.until()), "quiet"),
                words(text("certificate.how"), "quiet"));
    }

    /** Before answering or forwarding a letter that came encrypted. */
    Unprotected unprotected(String address) {
        Dialog<Unprotected> dialog = dialog(text("seal.answer.title"));
        ButtonType bare = new ButtonType(text("seal.answer.yes"), ButtonBar.ButtonData.OK_DONE);
        ButtonType keys = new ButtonType(text("seal.answer.keys"), ButtonBar.ButtonData.LEFT);
        dialog.getDialogPane().getButtonTypes().addAll(bare, keys, CANCEL);
        // Return must not say yes to something nobody has read
        ((Button) dialog.getDialogPane().lookupButton(bare)).setDefaultButton(false);
        ((Button) dialog.getDialogPane().lookupButton(CANCEL)).setDefaultButton(true);
        VBox box = new VBox(words(text("seal.answer.words", address)));
        box.setPrefWidth(560);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button == bare ? Unprotected.BARE : button == keys ? Unprotected.KEYS : Unprotected.STAY);
        return show(dialog).orElse(Unprotected.STAY);
    }

    enum Unprotected { BARE, KEYS, STAY }

    /** Before the encryption is taken from a letter that quotes one that came encrypted. */
    boolean unprotect() {
        return ask(text("write.unprotect.title"), text("write.unprotect.yes"), words(text("write.unprotect.words")));
    }

    boolean remove(Account account) {
        return ask(text("account.remove"), text("account.remove.yes"),
                words(text("account.remove.words", account.name())));
    }

    Optional<String> password(Account account) {
        Dialog<String> dialog = dialog(text("password.title"));
        ButtonType ok = new ButtonType(text("ok"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        PasswordField password = new PasswordField();
        password.setId("password");
        password.setAccessibleText(text("password.for", account.user(), account.host()));
        dialog.getDialogPane().lookupButton(ok).disableProperty().bind(password.textProperty().isEmpty());
        dialog.getDialogPane().setContent(new VBox(12, words(text("password.for", account.user(), account.host())), password));
        dialog.setResultConverter(button -> button == ok ? password.getText() : null);
        Platform.runLater(password::requestFocus);
        return show(dialog);
    }

    /**
     * A file to read; null if none was chosen. The tests answer here.
     *
     * @param over the window that asks: the chooser belongs to it, or it would open behind a dialog and wait there unseen
     */
    File pick(String title, Window over) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(title);
        return chooser.showOpenDialog(over == null ? owner : over);
    }

    private Optional<String> keyPassword() {
        Dialog<String> dialog = dialog(text("keys.password.title"));
        ButtonType ok = new ButtonType(text("ok"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        PasswordField password = new PasswordField();
        password.setId("key-password");
        password.setAccessibleText(text("keys.password"));
        dialog.getDialogPane().lookupButton(ok).disableProperty().bind(password.textProperty().isEmpty());
        VBox box = new VBox(12, words(text("keys.password")), password, words(text("keys.password.kept"), "quiet"));
        box.setPrefWidth(480);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button == ok ? password.getText() : null);
        Platform.runLater(password::requestFocus);
        return show(dialog);
    }

    /** One's own OpenPGP key and those of others: shown, read from a file, forgotten. */
    void keys(Desk desk) {
        Dialog<ButtonType> dialog = dialog(text("keys.title"));
        dialog.getDialogPane().getButtonTypes().add(new ButtonType(text("keys.close"), ButtonBar.ButtonData.OK_DONE));
        VBox box = new VBox(10);
        box.setPrefWidth(580);
        Label said = words("");
        said.setId("keys-said");
        Runnable[] fill = new Runnable[1];
        fill[0] = () -> {
            box.getChildren().clear();
            try {
                box.getChildren().add(words(text("keys.own"), "strong"));
                List<de.schliweb.carrier.pgp.Pgp.Key> own = desk.ownKeys();
                for (de.schliweb.carrier.pgp.Pgp.Key key : own) {
                    box.getChildren().add(keyLine(key, () -> {
                        try {
                            desk.forgetOwnKey(key.fingerprint());
                            tell(said, text("keys.forgotten"), false);
                        } catch (IOException problem) {
                            tell(said, text("keys.problem", Show.problem(problem)), true);
                        }
                        fill[0].run();
                    }));
                }
                if (own.isEmpty()) {
                    box.getChildren().add(words(text("keys.own.none"), "quiet"));
                }
                Button take = new Button(text(own.isEmpty() ? "keys.own.take" : "keys.own.more"));
                take.setId("keys-own");
                take.setOnAction(e -> {
                    File chosen = pick(text("keys.own.take"), dialog.getDialogPane().getScene().getWindow());
                    if (chosen != null) {
                        takeOwn(desk, chosen, said);
                        fill[0].run();
                    }
                });
                box.getChildren().add(take);
                Label others = words(text("keys.others"), "strong");
                others.setPadding(new Insets(10, 0, 0, 0));
                box.getChildren().add(others);
                List<de.schliweb.carrier.pgp.Pgp.Key> known = desk.otherKeys();
                for (de.schliweb.carrier.pgp.Pgp.Key key : known) {
                    box.getChildren().add(keyLine(key, () -> {
                        try {
                            desk.forgetOtherKey(key.fingerprint());
                        } catch (IOException problem) {
                            tell(said, text("keys.problem", Show.problem(problem)), true);
                        }
                        fill[0].run();
                    }));
                }
                if (known.isEmpty()) {
                    box.getChildren().add(words(text("keys.others.none"), "quiet"));
                }
                Button add = new Button(text("keys.others.take"));
                add.setId("keys-others");
                add.setOnAction(e -> {
                    File chosen = pick(text("keys.others.take"), dialog.getDialogPane().getScene().getWindow());
                    if (chosen != null) {
                        try {
                            byte[] file = keyFile(chosen);
                            if (takes(Keys.offered(file))) {
                                desk.keepOtherKeys(file);
                                tell(said, text("keys.taken"), false);
                            } else {
                                tell(said, "", false);
                            }
                        } catch (Keys.Refused refused) {
                            tell(said, refused(refused.problem), true);
                        } catch (IOException problem) {
                            tell(said, text("keys.problem", Show.problem(problem)), true);
                        }
                        fill[0].run();
                    }
                });
                box.getChildren().addAll(add, words(text("keys.hint"), "quiet"), said);
            } catch (IOException problem) {
                box.getChildren().add(words(text("keys.problem", Show.problem(problem)), "warning"));
            }
        };
        fill[0].run();
        dialog.getDialogPane().setContent(box);
        show(dialog);
    }

    private static String refused(Keys.Problem problem) {
        return switch (problem) {
            case NOT_A_KEY -> text("keys.refused.not_a_key");
            case NOT_PRIVATE -> text("keys.refused.not_private");
            case PRIVATE -> text("keys.refused.private");
            case WRONG_PASSWORD -> text("keys.refused.wrong_password");
            case CANNOT_DECRYPT -> text("keys.refused.cannot_decrypt");
        };
    }

    /** Before a key of somebody else is kept: whom it names, since from then on it is the key of all of them. */
    private boolean takes(List<de.schliweb.carrier.pgp.Pgp.Key> offered) {
        List<Node> content = new java.util.ArrayList<>();
        for (de.schliweb.carrier.pgp.Pgp.Key key : offered) {
            Label users = words(key.users().isEmpty() ? text("keys.nouser") : String.join("\n", key.users()));
            content.add(new VBox(2, users, words(fingerprint(key.fingerprint()), "mono", "quiet")));
        }
        List<String> named = Keys.addresses(offered);
        Label counts = words(named.isEmpty() ? text("keys.take.nobody") : text("keys.take.for", String.join(", ", named)));
        counts.setId("keys-take-for");
        content.add(counts);
        content.add(words(text("keys.hint"), "quiet"));
        return ask(text("keys.take.title"), text("keys.take.yes"), content.toArray(Node[]::new));
    }

    /** No key is that large; a file picked by mistake may be. */
    private static byte[] keyFile(File chosen) throws IOException {
        if (chosen.length() > Worker.MOST_KEYS / 4) {
            throw new IOException(text("keys.toolarge"));
        }
        return java.nio.file.Files.readAllBytes(chosen.toPath());
    }

    private void takeOwn(Desk desk, File chosen, Label said) {
        String password = "";
        while (true) {
            try {
                desk.keepOwnKey(keyFile(chosen), password);
                tell(said, text("keys.own.taken"), false);
                return;
            } catch (Keys.Refused refused) {
                if (refused.problem == Keys.Problem.WRONG_PASSWORD) {
                    Optional<String> typed = keyPassword();
                    if (typed.isPresent()) {
                        password = typed.get();
                        continue;
                    }
                    tell(said, text("keys.refused.nopassword"), true);
                    return;
                }
                tell(said, refused(refused.problem), true);
                return;
            } catch (IOException problem) {
                tell(said, text("keys.problem", Show.problem(problem)), true);
                return;
            }
        }
    }

    /** Whom a key names, and its fingerprint in groups of four: that is what one compares by telephone. */
    private static Node keyLine(de.schliweb.carrier.pgp.Pgp.Key key, Runnable forget) {
        Label users = words(key.users().isEmpty() ? text("keys.nouser") : String.join(", ", key.users()));
        Label print = words(fingerprint(key.fingerprint()), "mono", "quiet");
        VBox both = new VBox(2, users, print);
        HBox.setHgrow(both, javafx.scene.layout.Priority.ALWAYS);
        HBox line = new HBox(8, both);
        line.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        line.getStyleClass().add("note");
        if (forget != null) {
            Button gone = new Button(text("keys.forget"));
            gone.setAccessibleText(text("keys.forget.which", String.join(", ", key.users())));
            gone.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
            gone.setOnAction(e -> forget.run());
            line.getChildren().add(gone);
        }
        return line;
    }

    static String fingerprint(String hex) {
        return hex.replaceAll("(.{4})(?=.)", "$1 ");
    }

    File save(String name) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(text("save.title"));
        chooser.setInitialFileName(name);
        File downloads = new File(System.getProperty("user.home"), "Downloads");
        if (downloads.isDirectory()) {
            chooser.setInitialDirectory(downloads);
        }
        return chooser.showSaveDialog(owner);
    }

    /** Asks for an account, and only gives one the server has let in. */
    Optional<Filled> account(Account before, boolean isFirst, boolean keepsPasswords) {
        Dialog<Filled> dialog = dialog(before == null ? text("account.new") : text("account.change"));
        ButtonType ok = new ButtonType(text("account.connect"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        TextField address = field("address", "", text("sender.address.hint"));
        TextField name = field("name", before == null ? "" : before.name(), text("account.name.hint"));
        TextField host = field("host", before == null ? "" : before.host(), "mail.example.org");
        TextField port = field("port", before == null ? "993" : String.valueOf(before.port()), "");
        TextField user = field("user", before == null ? "" : before.user(), text("account.user.hint"));
        PasswordField password = new PasswordField();
        password.setId("password");
        password.setPromptText(before == null ? "" : text("account.password.again"));
        port.setPrefColumnCount(5);
        port.setMaxWidth(80);
        // a new account begins with the address: its domain is asked which servers belong to it
        GridPane grid = before != null
                ? grid(new String[] {"account.name", "account.host", "account.port", "account.user", "account.password"},
                        name, host, port, user, password)
                : grid(new String[] {"account.address", "account.host", "account.port", "account.user", "account.password", "account.name"},
                        address, host, port, user, password, name);
        Label said = words("");
        said.setId("said");
        AtomicBoolean isGone = new AtomicBoolean();
        if (before == null) {
            seek(address, () -> host.getText().isBlank(), true, said, isGone, found -> {
                host.setText(found.host());
                port.setText(String.valueOf(found.port()));
                if (user.getText().isBlank()) {
                    user.setText(found.user());
                }
                return true;
            });
        }
        VBox box = new VBox(12);
        if (isFirst) {
            box.getChildren().add(words(text("account.welcome")));
        }
        box.getChildren().addAll(grid, words(text("account.readonly"), "quiet"));
        if (!keepsPasswords) {
            box.getChildren().add(words(text("account.memory"), "warning"));
        }
        box.getChildren().add(said);
        box.setPrefWidth(520);
        dialog.getDialogPane().setContent(box);

        Button connect = (Button) dialog.getDialogPane().lookupButton(ok);
        Filled[] result = {null};
        dialog.setResultConverter(button -> button == ok ? result[0] : null);
        dialog.setOnHidden(e -> isGone.set(true));
        connect.addEventFilter(ActionEvent.ACTION, event -> {
            if (result[0] != null) {
                return; // the server has said yes
            }
            event.consume();
            int number = port(port);
            String where = host.getText().strip();
            if (where.isEmpty() || user.getText().isBlank() || password.getText().isEmpty() || number == 0) {
                tell(said, text("account.incomplete"), true);
                return;
            }
            Account wanted = new Account(before == null ? Desk.newId() : before.id(),
                    name.getText().isBlank() ? user.getText().strip() : name.getText().strip(), where, number,
                    user.getText().strip(), before != null && before.host().equalsIgnoreCase(where)
                            && before.port() == number ? before.pin() : "", before == null ? null : before.sender());
            grid.setDisable(true);
            connect.setDisable(true);
            tell(said, text("account.trying"), false);
            attempt(where, wanted.pin(), before != null && before.pin().isEmpty() && before.host().equalsIgnoreCase(where)
                    && before.port() == wanted.port(), pin -> Collector.check(wanted.withPin(pin), password.getText()), isGone, new Outcome() {
                @Override
                public void good(String pin) {
                    if (!Setup.places(address.getText()).isEmpty()) {
                        addresses.put(wanted.id(), address.getText().strip()); // for sending, which is asked next
                    }
                    result[0] = new Filled(wanted.withPin(pin), password.getText());
                    dialog.setResult(result[0]);
                    dialog.close();
                }

                @Override
                public void bad(String words) {
                    grid.setDisable(false);
                    connect.setDisable(false);
                    tell(said, words, true);
                }
            });
        });
        Platform.runLater(() -> (before == null ? address : password).requestFocus());
        return show(dialog);
    }

    /** The addresses given with new accounts, by the account's id: the user name need not be one. */
    private final java.util.Map<String, String> addresses = new java.util.concurrent.ConcurrentHashMap<>();

    /** Finds the servers of an address; another one in trials, which ask nobody. */
    static volatile java.util.function.Function<String, Setup.Found> finder = Setup::find;

    /**
     * Once an address stands in the field and the field is left, its domain is asked for the servers: only if
     * they are still wanted, and only once for an address.
     */
    private static void seek(TextField address, java.util.function.BooleanSupplier isWanted, boolean isEmpty, Label said, AtomicBoolean isGone,
            java.util.function.Predicate<Setup.Found> fill) {
        String[] asked = {""};
        Runnable seek = () -> {
            String whose = address.getText().strip();
            if (Setup.places(whose).isEmpty() || whose.equals(asked[0]) || !isWanted.getAsBoolean()) {
                return;
            }
            asked[0] = whose;
            String domain = whose.substring(whose.lastIndexOf('@') + 1);
            tell(said, text("account.seeking", domain), false);
            Thread thread = new Thread(() -> {
                Setup.Found found = finder.apply(whose);
                Platform.runLater(() -> {
                    if (isGone.get() || !whose.equals(address.getText().strip())) {
                        return;
                    }
                    if (found == null || !isWanted.getAsBoolean()) {
                        // where a server already stands, nothing found is nothing to say
                        tell(said, found == null && isEmpty ? text("account.found.none", domain) : "", false);
                        return;
                    }
                    boolean isTaken = fill.test(found);
                    tell(said, isTaken ? text(found.isSaid() ? "account.found.said" : "account.found.usual", domain) : "", false);
                });
            }, "setup");
            thread.setDaemon(true);
            thread.start();
        };
        address.focusedProperty().addListener((it, was, is) -> {
            if (!is) {
                seek.run();
            }
        });
        address.setOnAction(e -> seek.run());
        Platform.runLater(seek); // what stands there from the beginning
    }

    private interface Outcome {
        void good(String pin);

        void bad(String words);
    }

    /** Fails with what is in the way. */
    interface Check {
        void check(String pin) throws Exception;
    }

    /** Asks about the certificate if need be, and then once more with the one that was accepted. */
    private void attempt(String host, String pin, boolean isKnown, Check check, AtomicBoolean isGone, Outcome outcome) {
        Thread thread = new Thread(() -> {
            Exception problem = null;
            try {
                check.check(pin);
            } catch (Exception e) {
                problem = e;
            }
            Exception e = problem;
            Platform.runLater(() -> {
                if (isGone.get()) {
                    return;
                }
                if (e == null) {
                    outcome.good(pin);
                } else if (e instanceof Tls.Unknown unknown && !unknown.names().isEmpty()) {
                    outcome.bad(otherName(host, unknown));
                } else if (e instanceof Tls.Unknown unknown) {
                    if (certificate(host, unknown, isKnown)) {
                        attempt(host, unknown.fingerprint(), false, check, isGone, outcome);
                    } else {
                        outcome.bad(text("certificate.refused"));
                    }
                } else {
                    outcome.bad(text("account.failed", Show.problem(e)));
                }
            });
        }, "check");
        thread.setDaemon(true);
        thread.start();
    }

    interface SenderCheck {
        /** @param password for a server with a login of its own; null: the one that is kept */
        void check(Account account, String password) throws Exception;
    }

    /** @param password for a server with a login of its own, if one was typed; else null */
    record Sending(Account account, String password) {}

    /** Asks how letters are sent, and only gives it once the server has let in. */
    Optional<Sending> sender(Account account, SenderCheck check) {
        Dialog<Sending> dialog = dialog(text("sender.title"));
        ButtonType ok = new ButtonType(text("sender.check"), ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        Account.Sender before = account.sender();
        TextField name = field("name", before == null ? "" : before.name(), text("sender.name.hint"));
        TextField address = field("address", before != null ? before.address() : account.user().contains("@") ? account.user() : addresses.getOrDefault(account.id(), ""),
                text("sender.address.hint"));
        String guessed = account.host().replaceFirst("^imap\\.", "smtp.");
        TextField host = field("host", before != null ? before.host() : guessed, "");
        TextField port = field("port", before != null ? String.valueOf(before.port()) : "465", "");
        GridPane grid = grid(new String[] {"sender.name", "sender.address", "sender.host", "account.port"}, name, address, host, port);
        port.setMaxWidth(80);
        TextArea signature = new TextArea(before == null ? "" : before.signature());
        signature.setId("signature");
        signature.setPrefRowCount(3);
        signature.setPromptText(text("sender.signature.hint"));
        // Only where the server for sending knows its users by other names: empty, it is the login for reading.
        TextField user = field("senderuser", before == null ? "" : before.user(), text("sender.user.hint"));
        PasswordField password = new PasswordField();
        password.setId("senderpassword");
        password.disableProperty().bind(user.textProperty().map(String::isBlank));
        password.setPromptText(before != null && before.hasOwnLogin() ? text("sender.password.kept") : "");
        Label userLabel = new Label(text("sender.user"));
        userLabel.setLabelFor(user);
        Label passwordLabel = new Label(text("account.password"));
        passwordLabel.setLabelFor(password);
        grid.addRow(4, userLabel, user);
        grid.addRow(5, passwordLabel, password);
        // Further addresses of the same mailbox, to write from: the server decides whether it lets them through.
        TextField others = field("senderothers", before == null ? "" : String.join(", ", before.others()), text("sender.others.hint"));
        Label othersLabel = new Label(text("sender.others"));
        othersLabel.setLabelFor(others);
        grid.addRow(6, othersLabel, others);
        GridPane.setHgrow(others, Priority.ALWAYS);
        Label its = new Label(text("sender.signature"));
        its.setLabelFor(signature);
        grid.addRow(7, its, signature);
        Label said = words("");
        said.setId("said");
        VBox box = new VBox(12, words(text("sender.words", account.name())), grid, words(text("sender.login"), "quiet"), said);
        box.setPrefWidth(520);
        dialog.getDialogPane().setContent(box);
        Button connect = (Button) dialog.getDialogPane().lookupButton(ok);
        AtomicBoolean isGone = new AtomicBoolean();
        // As long as the guess stands there, what the domain says is better; but only for its own server: who reads
        // from another one, chosen by hand, sends over that one too.
        if (before == null) {
            seek(address, () -> host.getText().strip().equals(guessed), false, said, isGone, found -> {
                if (found.sendHost().isEmpty() || !found.host().equalsIgnoreCase(account.host())) {
                    return false;
                }
                host.setText(found.sendHost());
                port.setText(String.valueOf(found.sendPort()));
                return true;
            });
        }
        Sending[] result = {null};
        dialog.setResultConverter(button -> button == ok ? result[0] : null);
        dialog.setOnHidden(e -> isGone.set(true));
        connect.addEventFilter(ActionEvent.ACTION, event -> {
            if (result[0] != null) {
                return;
            }
            event.consume();
            int number = port(port);
            String where = host.getText().strip();
            String who = address.getText().strip();
            List<String> further = java.util.Arrays.stream(others.getText().split("[,;\\s]+")).map(String::strip)
                    .filter(one -> !one.isEmpty() && !one.equalsIgnoreCase(who)).distinct().toList();
            if (further.stream().anyMatch(one -> !Draft.isGood(new Address("", one)))) {
                tell(said, text("sender.others.bad"), true);
                return;
            }
            String own = user.getText().strip();
            String secret = own.isEmpty() || password.getText().isEmpty() ? null : password.getText();
            boolean isSameLogin = before != null && before.user().equals(own) && before.host().equalsIgnoreCase(where) && before.port() == number;
            if (!own.isEmpty() && secret == null && !isSameLogin) {
                tell(said, text("sender.password.missing"), true); // the one kept is for another login
                return;
            }
            if (where.isEmpty() || number == 0 || !Draft.isGood(new Address("", who))) {
                tell(said, text("sender.incomplete"), true);
                return;
            }
            Account.Sender wanted = new Account.Sender(name.getText().strip(), who, where, number, "",
                    signature.getText().strip(), own, further);
            String pin = before != null && before.host().equalsIgnoreCase(where) && before.port() == number ? before.pin() : "";
            grid.setDisable(true);
            connect.setDisable(true);
            tell(said, text("account.trying"), false);
            attempt(where, pin, before != null && before.pin().isEmpty() && before.host().equalsIgnoreCase(where) && before.port() == number, now -> check.check(account.withSender(wanted.withPin(now)), secret), isGone, new Outcome() {
                @Override
                public void good(String accepted) {
                    result[0] = new Sending(account.withSender(wanted.withPin(accepted)), secret);
                    dialog.setResult(result[0]);
                    dialog.close();
                }

                @Override
                public void bad(String words) {
                    grid.setDisable(false);
                    connect.setDisable(false);
                    tell(said, words, true);
                }
            });
        });
        Platform.runLater(name::requestFocus);
        return show(dialog);
    }

    boolean withoutFiles(String missing) {
        return ask(text("write.missing.title"), text("write.missing.yes"), words(missing, "warning"), words(text("write.missing")));
    }

    /** Whether to try once more. */
    boolean copy(String problem) {
        Dialog<Boolean> dialog = dialog(text("write.sent"));
        ButtonType again = new ButtonType(text("write.copy.yes"), ButtonBar.ButtonData.OK_DONE);
        ButtonType without = new ButtonType(text("write.copy.no"), ButtonBar.ButtonData.CANCEL_CLOSE);
        dialog.getDialogPane().getButtonTypes().addAll(again, without);
        VBox box = new VBox(12, words(problem), words(text("write.copy")));
        box.setPrefWidth(520);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button == again);
        return show(dialog).orElse(false);
    }

    enum Leave { SAVE, DISCARD, STAY }

    /** What becomes of a letter that is not sent. */
    Leave leave() {
        Dialog<Leave> dialog = dialog(text("write.leave.title"));
        ButtonType save = new ButtonType(text("write.leave.save"), ButtonBar.ButtonData.OK_DONE);
        ButtonType discard = new ButtonType(text("write.discard.yes"), ButtonBar.ButtonData.NO);
        dialog.getDialogPane().getButtonTypes().addAll(save, discard, CANCEL);
        VBox box = new VBox(words(text("write.leave")));
        box.setPrefWidth(520);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button == save ? Leave.SAVE : button == discard ? Leave.DISCARD : Leave.STAY);
        return show(dialog).orElse(Leave.STAY);
    }

    boolean discard() {
        return ask(text("write.discard.title"), text("write.discard.yes"), words(text("write.discard")));
    }

    Optional<String> folder(Account account) {
        return named(text("folder.new"), text("folder.new.words", account.name()), "", text("folder.new.yes"));
    }

    Optional<String> renamed(String before) {
        return named(text("folder.rename"), text("folder.rename.words", before), before, text("folder.rename.yes"));
    }

    private Optional<String> named(String title, String words, String before, String yes) {
        Dialog<String> dialog = dialog(title);
        ButtonType ok = new ButtonType(yes, ButtonBar.ButtonData.OK_DONE);
        dialog.getDialogPane().getButtonTypes().addAll(ok, CANCEL);
        TextField name = field("folder", before, "");
        name.setAccessibleText(words);
        VBox box = new VBox(10, words(words), name);
        box.setPrefWidth(420);
        dialog.getDialogPane().setContent(box);
        dialog.setResultConverter(button -> button == ok && !name.getText().isBlank() ? name.getText().strip() : null);
        Platform.runLater(name::requestFocus);
        return show(dialog);
    }

    /** @param count of the letters in it, as far as known */
    boolean deleteFolder(String name, int count) {
        return ask(text("folder.delete"), text("folder.delete.yes"), words(text("folder.delete.words", name)),
                words(count == 0 ? text("folder.delete.empty") : count == 1 ? text("folder.delete.one") : text("folder.delete.many", count)));
    }

    /** From the trash, for good. */
    boolean delete(int count) {
        return ask(text("delete.title"), text("delete.yes"),
                words(count == 1 ? text("delete.one") : text("delete.many", count), "warning"), words(text("delete.words")));
    }

    boolean makeTrash(Account account) {
        return ask(text("trash.title"), text("trash.yes"), words(text("trash.words", account.name())));
    }

    boolean withoutSubject() {
        return ask(text("write.send"), text("write.nosubject.yes"), words(text("write.nosubject")));
    }

    java.util.List<File> files() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(text("write.attach"));
        return chooser.showOpenMultipleDialog(owner);
    }

    /** 0 if it is none. */
    private static int port(TextField field) {
        try {
            int number = Integer.parseInt(field.getText().strip());
            return number < 1 || number > 65535 ? 0 : number;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static GridPane grid(String[] labels, Node... fields) {
        GridPane grid = new GridPane();
        grid.setHgap(10);
        grid.setVgap(8);
        for (int i = 0; i < fields.length; i++) {
            Label label = new Label(text(labels[i]));
            label.setMinWidth(Label.USE_PREF_SIZE);
            label.setLabelFor(fields[i]);
            grid.addRow(i, label, fields[i]);
            GridPane.setHgrow(fields[i], Priority.ALWAYS);
        }
        return grid;
    }

    private static void tell(Label label, String words, boolean isBad) {
        label.setText(words);
        label.getStyleClass().remove("warning");
        if (isBad) {
            label.getStyleClass().add("warning");
        }
        if (label.getScene() != null && label.getScene().getWindow() != null) {
            label.getScene().getWindow().sizeToScene();
        }
    }

    private static TextField field(String id, String text, String prompt) {
        TextField field = new TextField(text);
        field.setId(id);
        field.setPromptText(prompt);
        return field;
    }
}
