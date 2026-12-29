package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Keys;
import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Smtp;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;

/**
 * The window a letter is written in. It stays until the server has said yes, so that nothing written is lost
 * when sending fails.
 */
final class Writing {
    /** Where the letter goes. Only {@link #like}, {@link #stays} and {@link #ended} are called on JavaFX's thread. */
    interface Office {
        void send(Draft draft, String id) throws IOException;

        /** Ends a sending that is under way; does not wait. {@link #send} then fails, with what became of the letter. */
        void stop(String id);

        /** Once more, after {@link Collector.NoCopy}. */
        void copy(Draft draft, String id) throws IOException;

        /** Keeps it on this computer, in place of what was kept before. */
        void keep(Draft draft, String id, boolean wasSending) throws IOException;

        /** It is not needed here any more. */
        void drop() throws IOException;

        /** Into the folder for drafts. */
        void toServer(Draft draft, String id) throws IOException;

        List<Address> like(String typed);

        /** Whether what is sent from this address can be signed and encrypted: there is a key of one's own for it. */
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
        List<Keys.Found> findKeys(List<String> addresses);

        /** Those of these addresses whose domain has not said yet whether it offers a key. */
        default List<String> unanswered(List<String> addresses) {
            return List.of();
        }

        /** It could not be sent or saved, and stays open. */
        void stays();

        /** @param isKept on this computer, to go on with */
        void ended(boolean isKept);
    }

    /** That long after a change it is kept, and with it what was typed since. */
    private static final double KEEP_AFTER = 3;

    /** All files together. With more a draft could not be opened again: see {@link Collector#LARGEST}. */
    private static final long MOST_BYTES = 45L << 20;

    final Stage stage = new Stage();
    final People to = new People();
    final People cc = new People();
    final People bcc = new People();
    final TextField subject = new TextField();
    final TextArea text = new TextArea();
    final FlowPane attached = new FlowPane(8, 6);
    final Label status = new Label();
    /** What could not be attached: stays in sight until the letter is sent, or somebody would miss it. */
    final Label lost = new Label();
    final Button send = new Button(text("write.send"));
    final Button attach = new Button(text("write.attach"));
    /** Only there if there is a key of one's own for the sender. */
    final javafx.scene.control.ToggleButton sign = new javafx.scene.control.ToggleButton(text("write.sign"));
    final javafx.scene.control.ToggleButton encrypt = new javafx.scene.control.ToggleButton(text("write.encrypt"));
    /** Why it would not be sent encrypted as it stands. */
    final Label sealed = new Label();
    private int asked;
    /** Only there while a letter is on its way. */
    final Button stop = new Button(text("write.stop"));
    private final BorderPane root = new BorderPane();
    private final GridPane head = new GridPane();
    private final Dialogs dialogs;
    private final Draft begun;
    private final Office office;
    private final javafx.animation.PauseTransition keepSoon =
            new javafx.animation.PauseTransition(javafx.util.Duration.seconds(KEEP_AFTER));
    /** One after the other, so that an older state never replaces a newer one. */
    private final java.util.concurrent.ExecutorService keeping = java.util.concurrent.Executors.newSingleThreadExecutor(run -> {
        Thread thread = new Thread(run, "keep draft");
        thread.setDaemon(true);
        return thread;
    });
    /**
     * Asking domains for keys takes as long as their servers do. Not with the keeping: closing the window waits
     * for that, on the thread that draws it.
     */
    private final java.util.concurrent.ExecutorService checking = java.util.concurrent.Executors.newSingleThreadExecutor(run -> {
        Thread thread = new Thread(run, "check keys");
        thread.setDaemon(true);
        return thread;
    });
    /** The last looking for keys; sending waits for it. */
    private volatile java.util.concurrent.Future<?> checked;
    final List<Suggest> suggests = new ArrayList<>();
    /** Nobody knows whether it was sent already. */
    private boolean isUnsure;
    private final List<Draft.File> files = new ArrayList<>();
    /** The same however often it is tried: many servers then notice a letter that comes twice. */
    private volatile String id;
    /** What stood below the signature at the beginning. */
    private final String quoted;
    private boolean isSending;
    private int loading;
    private final List<String> missing = new ArrayList<>();
    private boolean isChanged;
    private long stayed;
    private boolean isEnded;

    /**
     * @param before its {@code Message-ID} if it was begun earlier, or null
     * @param isUnsure see {@link de.schliweb.carrier.core.Drafts.Kept#wasSending}
     */
    Writing(Draft begun, String before, boolean isUnsure, Office office, java.util.function.Function<Stage, Dialogs> dialogs, boolean isDark) {
        this.begun = begun;
        this.office = office;
        this.isUnsure = isUnsure;
        this.dialogs = dialogs.apply(stage);
        id = before == null ? Draft.newId(begun.from()) : before;
        isChanged = before != null;
        quoted = before == null ? de.schliweb.carrier.core.Senders.quoted(begun.text(), office.signature(begun.from())) : "";
        keepSoon.setOnFinished(e -> keep(this.isUnsure));
        head.setHgap(10);
        head.setVgap(6);
        head.setPadding(new Insets(16, 16, 10, 16));
        from = begun.from();
        List<Address> senders = office.senders();
        if (senders.size() > 1) {
            // several addresses: written from the one that was written to, or from another
            javafx.scene.control.ChoiceBox<Address> choice = new javafx.scene.control.ChoiceBox<>();
            choice.setId("from");
            choice.getItems().setAll(senders);
            from = senders.stream().filter(one -> one.address().equalsIgnoreCase(begun.from().address())).findFirst().orElse(senders.get(0));
            choice.setValue(from);
            choice.setMaxWidth(Double.MAX_VALUE);
            choice.valueProperty().addListener((it, was, is) -> {
                if (is != null) {
                    from = is;
                    String signed = de.schliweb.carrier.core.Senders.resigned(text.getText(), office.signature(was), office.signature(is), quoted);
                    if (!signed.equals(text.getText())) {
                        int caret = Math.min(text.getCaretPosition(), signed.length());
                        text.replaceText(0, text.getLength(), signed); // so that it can be undone
                        text.positionCaret(caret);
                    }
                    if (!this.isUnsure) {
                        id = Draft.newId(is); // it names the domain, and the one before is nobody's business
                    }
                    changed();
                    ownKey();
                }
            });
            Label label = label("write.from");
            label.setLabelFor(choice);
            head.addRow(0, label, choice);
        } else {
            Label shown = new Label(from.toString());
            shown.setMinWidth(0);
            head.addRow(0, label("write.from"), shown);
        }
        TextField[] fields = {to, cc, bcc, subject};
        String[] names = {"write.to", "write.cc", "write.bcc", "write.subject"};
        for (int i = 0; i < fields.length; i++) {
            Label label = label(names[i]);
            label.setLabelFor(fields[i]);
            head.addRow(i + 1, label, fields[i]);
            GridPane.setHgrow(fields[i], Priority.ALWAYS);
        }
        to.setPromptText(text("write.to.hint"));
        to.setText(Draft.written(begun.to()));
        cc.setText(Draft.written(begun.cc()));
        bcc.setText(Draft.written(begun.bcc()));
        subject.setText(begun.subject());
        text.setText(begun.text());
        text.setWrapText(true);
        text.setAccessibleText(text("write.text"));
        text.getStyleClass().add("writing");
        send.getStyleClass().add("filled"); // what the window is for; not the default: Return belongs to the text
        begun.files().forEach(this::add);
        attached.setPadding(new Insets(0, 16, 10, 16));
        attached.managedProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(attached.getChildren()));
        for (TextField field : fields) {
            field.textProperty().addListener((o, was, is) -> changed());
        }
        text.textProperty().addListener((o, was, is) -> changed());

        for (TextField field : List.of(to, cc, bcc)) {
            suggests.add(new Suggest(field, office::like));
            // Once an address is written: whether there is a key for it, and not for every letter of it.
            field.focusedProperty().addListener((o, was, is) -> {
                if (!is) {
                    checkKeys();
                }
            });
        }
        send.setOnAction(e -> send());
        send.setTooltip(new Tooltip(text("write.send.tip")));
        attach.setOnAction(e -> attachFiles(this.dialogs.files()));
        send.setMinWidth(Region.USE_PREF_SIZE);
        attach.setMinWidth(Region.USE_PREF_SIZE);
        status.setWrapText(true);
        status.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(status, Priority.ALWAYS);
        stop.setVisible(false);
        stop.managedProperty().bind(stop.visibleProperty());
        stop.setMinWidth(javafx.scene.layout.Region.USE_PREF_SIZE);
        stop.setOnAction(e -> {
            stop.setDisable(true);
            tell(text("write.stopping"), false);
            Thread stopping = new Thread(() -> office.stop(id), "stop sending");
            stopping.setDaemon(true);
            stopping.start();
        });
        HBox bottom = new HBox(10, sign, encrypt, status, stop, attach, send);
        bottom.setAlignment(Pos.CENTER_RIGHT);
        bottom.setPadding(new Insets(12, 16, 12, 16));
        for (var one : List.of(sign, encrypt)) {
            one.setVisible(false);
            one.managedProperty().bind(one.visibleProperty());
            one.setMinWidth(Region.USE_PREF_SIZE);
        }
        sign.setTooltip(new Tooltip(text("write.sign.tip")));
        encrypt.setTooltip(new Tooltip(text("write.encrypt.tip")));
        sign.setSelected(begun.isSigned());
        encrypt.setSelected(begun.isEncrypted());
        sign.selectedProperty().addListener((o, was, is) -> changed());
        encrypt.selectedProperty().addListener((o, was, is) -> {
            // What was quoted from an encrypted letter would go out readable: only if somebody says so.
            if (!is && begun.isEncrypted() && !isAsking) {
                isAsking = true;
                boolean isMeant = this.dialogs.unprotect();
                isAsking = false;
                if (!isMeant) {
                    encrypt.setSelected(true);
                    return;
                }
            }
            changed();
            checkKeys();
        });
        sealed.setWrapText(true);
        sealed.setMinHeight(Region.USE_PREF_SIZE);
        sealed.setPadding(new Insets(8, 16, 0, 16));
        sealed.getStyleClass().add("warning");
        sealed.managedProperty().bind(sealed.textProperty().isNotEmpty());
        ownKey();
        lost.setWrapText(true);
        lost.setMinHeight(Region.USE_PREF_SIZE);
        lost.setPadding(new Insets(0, 16, 10, 16));
        lost.getStyleClass().add("warning");
        lost.managedProperty().bind(lost.textProperty().isNotEmpty());
        root.setTop(new VBox(head, attached, lost));
        root.setCenter(text);
        root.setBottom(new VBox(sealed, bottom));
        if (isDark) {
            root.getStyleClass().add("dark");
        }
        root.setStyle(Window.typed());
        Scene scene = new Scene(root, 720, 600);
        scene.getStylesheets().add(Window.class.getResource("style.css").toExternalForm());
        Window.icon(stage);
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.ENTER, KeyCombination.SHORTCUT_DOWN), this::send);
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.W, KeyCombination.SHORTCUT_DOWN), this::close);
        scene.setOnDragOver(e -> {
            if (e.getDragboard().hasFiles() && !isSending) {
                e.acceptTransferModes(TransferMode.COPY);
                e.consume();
            }
        });
        scene.setOnDragDropped(e -> {
            attachFiles(e.getDragboard().getFiles());
            e.setDropCompleted(true);
            e.consume();
        });
        stage.setScene(scene);
        stage.setMinWidth(480);
        stage.setMinHeight(360);
        stage.titleProperty().bind(javafx.beans.binding.Bindings.createStringBinding(
                () -> subject.getText().isBlank() ? text("write.new") : subject.getText(), subject.textProperty()));
        stage.setOnCloseRequest(e -> { // also when the whole app is to end
            e.consume();
            askToClose();
        });
        Platform.runLater(() -> {
            if (begun.to().isEmpty()) {
                to.requestFocus();
            } else {
                text.requestFocus();
                text.positionCaret(0);
            }
        });
    }

    private static Label label(String key) {
        Label label = new Label(text(key));
        label.setMinWidth(Region.USE_PREF_SIZE);
        label.getStyleClass().add("quiet");
        return label;
    }

    // ---- Keeping

    private boolean isAsking;
    /** The cursor is in this field for addresses: what stands there may not be finished. Another one for the tests, which have no focus. */
    java.util.function.Predicate<TextField> isTyping = TextField::isFocused;

    /** The addresses in this field that are written to the end: none while the cursor is in it, and nothing that is no address. */
    private List<Address> written(People field, boolean isMeant) {
        return !isMeant && isTyping.test(field) ? List.of() : field.read().stream().filter(Draft::isGood).toList();
    }

    /** Says while writing whom there is no key for; asked again whenever the draft is kept. */
    private void checkKeys() {
        checkKeys(false);
    }

    /** @param isMeant the letter is being sent: the addresses are written, wherever the cursor still stands */
    private void checkKeys(boolean isMeant) {
        int mine = ++asked;
        if (!encrypt.isSelected()) {
            if (encrypt.isVisible()) {
                sealed.setText("");
            }
            return;
        }
        Draft draft = draft();
        // Whom it goes to as far as that is written: neither asked about nor missed before.
        Draft written = new Draft(draft.from(), written(to, isMeant), written(cc, isMeant), written(bcc, isMeant), "", "", "", List.of(), List.of());
        checked = checking.submit(() -> {
            String words;
            String fine = null;
            try {
                List<String> missing = office.withoutKey(written);
                if (!missing.isEmpty() && draft.canBeEncrypted()) {
                    List<Keys.Found> offered = office.findKeys(missing);
                    if (!offered.isEmpty()) {
                        fetched.addAll(offered);
                        missing = office.withoutKey(written);
                    }
                }
                // What was fetched is said for as long as the letter goes to that address: one may want to compare it.
                List<String> all = draft.recipients();
                String taken = fetched.stream().filter(one -> all.stream().anyMatch(to -> to.equalsIgnoreCase(one.address())))
                        .map(one -> text("write.key.found", one.address(), one.address().substring(one.address().lastIndexOf('@') + 1),
                                Dialogs.fingerprint(one.fingerprint()))).distinct().collect(java.util.stream.Collectors.joining("\n"));
                fine = taken;
                words = !draft.canBeEncrypted() ? text("write.bcc.encrypted")
                        : missing.isEmpty() ? taken : noKey(missing)
                                + (taken.isEmpty() ? "" : "\n" + taken);
            } catch (IOException | RuntimeException e) {
                words = text("write.nokey.own", draft.from().address());
            }
            String said = words;
            boolean isFine = !words.isEmpty() && words.equals(fine);
            Platform.runLater(() -> {
                if (mine == asked && encrypt.isSelected()) {
                    // What was fetched is something to know, not something that is wrong.
                    sealed.getStyleClass().setAll("label", isFine ? "quiet" : "warning");
                    sealed.setText(said);
                }
            });
        });
    }

    /** Waits until keys were looked for and what came of it is shown. For the tests. */
    void looked() throws Exception {
        checked.get();
        java.util.concurrent.CountDownLatch shown = new java.util.concurrent.CountDownLatch(1);
        Platform.runLater(shown::countDown);
        shown.await();
    }

    /** Keys fetched from the domains of those this letter goes to. */
    private final List<Keys.Found> fetched = new java.util.concurrent.CopyOnWriteArrayList<>();

    /** The status says that a key is missing: no longer true once the letter is changed. */
    private boolean saysNoKey;

    private void changed() {
        if (saysNoKey && !isSending) {
            saysNoKey = false;
            tell("", false);
        }
        isChanged = true;
        if (keepSoon.getStatus() != javafx.animation.Animation.Status.RUNNING) {
            keepSoon.playFromStart();
        }
    }

    /** That there is no key, and what the domain has to do with it: only what it said is said of it. */
    private String noKey(List<String> missing) {
        String who = String.join(", ", missing);
        return office.unanswered(missing).isEmpty() ? text("write.nokey", who)
                : text("write.nokey.unreached", who);
    }

    /** The address this is written from. */
    private Address from;

    Address from() {
        return from;
    }

    /** Signing and encrypting are offered where there is a key of one's own for the address this is written from. */
    private void ownKey() {
        Address whose = from;
        keeping.submit(() -> {
            boolean can = office.canSeal(whose.address());
            Platform.runLater(() -> {
                if (whose != from) {
                    return; // another address was chosen meanwhile
                }
                sign.setVisible(can);
                encrypt.setVisible(can);
                boolean isAsked = begun.isSigned() || begun.isEncrypted() || sign.isSelected() || encrypt.isSelected();
                sealed.setText(!can && isAsked ? text("write.nokey.own", whose.address()) : ""); // it stays as asked for, and is not sent
                checkKeys();
            });
        });
    }

    /** As it stands there now, finished or not. */
    private Draft draft() {
        return new Draft(from, to.read(), cc.read(), bcc.read(),
                subject.getText(), text.getText(), begun.answered(), begun.references(), List.copyOf(files),
                sign.isSelected(), encrypt.isSelected());
    }

    /** Gives what went wrong, or null if it is kept. */
    java.util.concurrent.Future<Exception> keep(boolean wasSending) {
        keepSoon.stop();
        Draft draft = draft();
        checkKeys();
        return keeping.submit(() -> {
            try {
                office.keep(draft, id, wasSending);
                return null;
            } catch (IOException | RuntimeException e) {
                Platform.runLater(() -> tell(text("write.notkept", Show.problem(e)), true));
                return e;
            }
        });
    }

    /** Waits for it: otherwise a letter that was sent would be offered again. */
    private void drop() {
        try {
            keeping.submit(() -> {
                try {
                    office.drop();
                } catch (IOException e) {
                    System.getLogger("Writing").log(System.Logger.Level.WARNING, "a draft stays", e);
                }
            }).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            System.getLogger("Writing").log(System.Logger.Level.WARNING, "a draft stays", e);
        }
    }

    private void end(boolean isKept) {
        isEnded = true;
        keepSoon.stop();
        keeping.shutdown();
        checking.shutdown();
        stage.close();
        office.ended(isKept);
    }

    /** Also when the whole app is to end; then it may be asked twice in a row. False if it stays. */
    boolean askToClose() {
        if (System.nanoTime() - stayed < 500_000_000 && stayed != 0) {
            return false;
        }
        close();
        return isEnded;
    }

    /** It is being sent or saved. */
    boolean isBusy() {
        return isSending;
    }

    void close() {
        if (isSending) {
            tell(text("write.wait"), false);
            return;
        }
        Dialogs.Leave what = !isChanged && files.isEmpty() && loading == 0 ? Dialogs.Leave.DISCARD : dialogs.leave();
        stayed = what == Dialogs.Leave.STAY ? System.nanoTime() : 0;
        if (what == Dialogs.Leave.DISCARD) {
            keepSoon.stop();
            drop();
            end(false);
        } else if (what == Dialogs.Leave.SAVE && loading > 0) {
            tell(text("write.stillloading"), true);
        } else if (what == Dialogs.Leave.SAVE) {
            save();
        }
    }

    private void save() {
        isSending = true;
        enable(false);
        tell(text("write.saving"), false);
        Draft draft = draft();
        var kept = keep(isUnsure);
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
            Platform.runLater(() -> {
                isSending = false;
                if (e != null && here != null) { // neither there nor here: only the window has it
                    enable(true);
                    office.stays();
                    tell(text("write.savednowhere", Show.problem(e), Show.problem(here)), true);
                    return;
                }
                if (e != null) {
                    dialogs.message(text("write.leave.title"), text("write.savedhere", Show.problem(e)));
                }
                end(e != null);
            });
        }, "save draft").start();
    }

    // ---- Files

    /** One that still has to be fetched, from the letter that is passed on. */
    void await(String name) {
        loading++;
        send.setDisable(true);
        tell(text("write.fetching", name), false);
    }

    /** @param content null if it cannot be had */
    void arrived(String name, String type, byte[] content) {
        arrived(name, type, content, text("save.unreadable"));
    }

    private void arrived(String name, String type, byte[] content, String problem) {
        loading--;
        if (content == null) {
            miss(text("write.notattached", name, problem));
        } else {
            add(new Draft.File(name, type, content));
        }
        tell("", false);
        send.setDisable(loading > 0);
    }

    private void miss(String words) {
        missing.add(words);
        lost.setText(String.join("\n", missing));
    }

    private void add(Draft.File file) {
        if (files.stream().mapToLong(one -> one.content().length).sum() + file.content().length > MOST_BYTES) {
            miss(text("write.notattached", file.name(), text("write.toomuch")));
            return;
        }
        files.add(file);
        changed();
        Button button = new Button("\uD83D\uDCCE " + file.name() + "  " + Show.size(file.content().length) + "  ✕");
        button.setMnemonicParsing(false);
        button.setMaxWidth(360);
        button.setTextOverrun(javafx.scene.control.OverrunStyle.CENTER_ELLIPSIS);
        button.setTooltip(new Tooltip(text("write.detach", file.name())));
        button.setOnAction(e -> {
            files.removeIf(one -> one == file);
            changed();
            attached.getChildren().remove(button);
        });
        attached.getChildren().add(button);
    }

    private static final java.util.concurrent.ExecutorService READING = java.util.concurrent.Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "attach");
        thread.setDaemon(true);
        return thread;
    });

    /** They are read now: what is attached is what is sent, whatever becomes of the file. */
    void attachFiles(List<File> chosen) {
        if (isSending || chosen == null) {
            return;
        }
        for (File file : chosen) {
            await(file.getName());
            // One after the other: all at once, a hundred pictures would be in the memory before any is counted.
            READING.execute(() -> {
                byte[] content = null;
                String type = null;
                String problem = null;
                try {
                    if (file.length() > MOST_BYTES) {
                        problem = text("write.toomuch");
                    } else if (!file.isFile()) {
                        // A folder, or a device that never ends.
                        problem = text(file.isDirectory() ? "write.folder" : "save.unreadable");
                    } else {
                        content = java.nio.file.Files.readAllBytes(file.toPath());
                        type = java.nio.file.Files.probeContentType(file.toPath());
                    }
                } catch (IOException e) {
                    problem = file.isDirectory() ? text("write.folder") : Show.problem(e);
                } catch (RuntimeException | OutOfMemoryError e) {
                    content = null;
                    problem = text("save.unreadable"); // said, so that sending is not held up for ever
                }
                byte[] its = content;
                String kind = type;
                String why = problem;
                Platform.runLater(() -> arrived(file.getName(), kind, its, why));
            });
        }
    }

    // ---- Sending

    void send() {
        if (isSending || loading > 0) {
            return;
        }
        List<Address> all = new ArrayList<>();
        for (TextField field : List.of(to, cc, bcc)) {
            String unclear = Draft.unclear(field.getText());
            if (!unclear.isEmpty()) {
                tell(text("write.unclear", unclear), true);
                field.requestFocus();
                return;
            }
            all.addAll(Draft.addresses(field.getText()));
        }
        if (all.isEmpty()) {
            tell(text("write.nobody"), true);
            to.requestFocus();
            return;
        }
        List<Address> bad = all.stream().filter(one -> !Draft.isGood(one)).toList();
        if (!bad.isEmpty()) {
            tell(text("write.badaddress", bad.get(0).toString()), true);
            return;
        }
        if (!missing.isEmpty() && !dialogs.withoutFiles(String.join("\n", missing))) {
            return;
        }
        if (subject.getText().isBlank() && !dialogs.withoutSubject()) {
            subject.requestFocus();
            return;
        }
        Draft draft = draft();
        if (draft.isEncrypted() && !draft.canBeEncrypted()) {
            tell(text("write.bcc.encrypted"), true);
            return;
        }
        isChanged = true; // what was to be sent is not thrown away without a word
        var kept = keep(true); // if the app ends now, nobody knows whether it was sent
        checkKeys(true);
        isSending = true;
        enable(false);
        tell(text("write.sending"), false);
        stop.setDisable(false);
        stop.setVisible(true);
        // Not a daemon: a letter on its way is not cut off.
        new Thread(() -> {
            Exception problem = null;
            try {
                Exception notKept = kept.get();
                if (notKept != null) {
                    // Without the mark nobody would know after a crash that it may have gone: not sent then.
                    throw notKept;
                }
                awaitKeys();
                office.send(draft, id);
                drop();
            } catch (Throwable e) {
                problem = known(e);
            }
            Exception e = problem;
            Platform.runLater(() -> sent(draft, e));
        }, "send").start();
    }

    /** A key that is being fetched right now is there for the letter that is about to go. */
    private void awaitKeys() throws InterruptedException {
        java.util.concurrent.Future<?> last = checked;
        try {
            if (last != null) {
                last.get();
            }
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
            // then it goes with the keys there are, or says which is missing
        }
    }

    /** What is thrown when the memory is full is no {@link Exception}. */
    private static Exception known(Throwable e) {
        return e instanceof Exception known ? known : new IOException(e);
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
            Platform.runLater(() -> sent(draft, e));
        }, "copy").start();
    }

    private void sent(Draft draft, Exception problem) {
        stop.setVisible(false); // what comes now, the copy, is after the sending
        if (problem instanceof Collector.NoCopy copy) {
            // The text is only here now: it goes when somebody says so.
            if (dialogs.copy(copy.hasNoFolder() ? text("write.nofolder") : text("write.nocopy", Show.problem((Exception) copy.getCause())))) {
                copy(draft);
                return;
            }
            drop();
        }
        isSending = false;
        if (problem == null || problem instanceof Collector.NoCopy) {
            tell(text("write.sent"), false);
            end(false);
            return;
        }
        enable(true);
        office.stays();
        isUnsure |= problem instanceof Smtp.Unsure;
        keep(isUnsure);
        if (problem instanceof Smtp.Unsure) {
            tell(text("write.unsure.short"), true);
            dialogs.message(text("write.unsure.title"), text("write.unsure"));
        } else if (problem instanceof Smtp.Stopped) {
            tell(text("write.stopped"), false);
        } else {
            saysNoKey = problem instanceof de.schliweb.carrier.core.Envelope.NoKey;
            tell(text("write.failed", problem instanceof Smtp.Refused refused && !refused.recipient().isEmpty()
                    ? text("write.refused", refused.recipient(), refused.getMessage())
                    : problem instanceof Smtp.TooLarge large ? text("write.toolarge", Show.size(large.most() * 7 / 10))
                    : problem instanceof de.schliweb.carrier.core.Envelope.NoKey none && !none.isOwn() ? noKey(none.addresses())
                    : Show.problem(problem)), true);
        }
    }

    private void enable(boolean is) {
        head.setDisable(!is);
        attached.setDisable(!is);
        text.setEditable(is);
        send.setDisable(!is);
        attach.setDisable(!is);
    }

    /** Something to know about how this letter was begun. */
    void say(String words) {
        tell(words, false);
    }

    private void tell(String words, boolean isBad) {
        status.setText(words);
        status.getStyleClass().remove("warning");
        if (isBad) {
            status.getStyleClass().add("warning");
        }
    }

    /** A field for addresses. */
    static final class People extends TextField {
        /** What is copied from a list has one in each line; without a comma between them, some would be left out. */
        @Override
        public void paste() {
            String copied = javafx.scene.input.Clipboard.getSystemClipboard().getString();
            if (copied != null) {
                paste(copied);
            }
        }

        void paste(String copied) {
            replaceSelection(copied.strip().replaceAll("\\s*[,;]?\\s*[\\r\\n]+\\s*", ", "));
        }

        /** What cannot be read for sure stays as it stands there. */
        List<Address> read() {
            return Draft.unclear(getText()).isEmpty() ? Draft.addresses(getText()) : List.of(new Address("", getText().strip()));
        }
    }
}
