package de.schliweb.carrier.desktop;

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
    /** Hands the letter over; not called on JavaFX's thread. */
    interface Sender {
        void send(Draft draft, String id) throws IOException;
    }

    /** All files together; they are kept in memory, and servers rarely take more. */
    private static final long MOST_BYTES = 100L << 20;

    final Stage stage = new Stage();
    final TextField to = new TextField();
    final TextField cc = new TextField();
    final TextField bcc = new TextField();
    final TextField subject = new TextField();
    final TextArea text = new TextArea();
    final FlowPane attached = new FlowPane(8, 6);
    final Label status = new Label();
    final Button send = new Button(text("write.send"));
    final Button attach = new Button(text("write.attach"));
    private final BorderPane root = new BorderPane();
    private final GridPane head = new GridPane();
    private final Dialogs dialogs;
    private final Draft begun;
    private final Sender sender;
    private final List<Draft.File> files = new ArrayList<>();
    /** The same however often it is tried: many servers then notice a letter that comes twice. */
    private final String id;
    private boolean isSending;
    private int loading;
    /** What could not be attached: stays in sight until the letter is sent, or somebody would miss it. */
    private final List<String> missing = new ArrayList<>();
    private boolean isChanged;

    Writing(Draft begun, Sender sender, java.util.function.Function<Stage, Dialogs> dialogs, boolean isDark) {
        this.begun = begun;
        this.sender = sender;
        this.dialogs = dialogs.apply(stage);
        id = Draft.newId(begun.from());
        head.setHgap(10);
        head.setVgap(6);
        head.setPadding(new Insets(10, 12, 8, 12));
        Label from = new Label(begun.from().toString());
        from.setMinWidth(0);
        head.addRow(0, label("write.from"), from);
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
        text.getStyleClass().add("writing");
        begun.files().forEach(this::add);
        attached.setPadding(new Insets(0, 12, 8, 12));
        attached.managedProperty().bind(javafx.beans.binding.Bindings.isNotEmpty(attached.getChildren()));
        for (TextField field : fields) {
            field.textProperty().addListener((o, was, is) -> isChanged = true);
        }
        text.textProperty().addListener((o, was, is) -> isChanged = true);

        send.setOnAction(e -> send());
        send.setTooltip(new Tooltip(text("write.send.tip")));
        attach.setOnAction(e -> attachFiles(this.dialogs.files()));
        send.setMinWidth(Region.USE_PREF_SIZE);
        attach.setMinWidth(Region.USE_PREF_SIZE);
        status.setWrapText(true);
        status.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(status, Priority.ALWAYS);
        HBox bottom = new HBox(10, status, attach, send);
        bottom.setAlignment(Pos.CENTER_RIGHT);
        bottom.setPadding(new Insets(8, 12, 8, 12));
        root.setTop(new VBox(head, attached));
        root.setCenter(text);
        root.setBottom(bottom);
        if (isDark) {
            root.getStyleClass().add("dark");
        }
        Scene scene = new Scene(root, 720, 600);
        scene.getStylesheets().add(Window.class.getResource("style.css").toExternalForm());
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
            close();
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

    void close() {
        if (isSending) {
            tell(text("write.wait"), false);
        } else if (!isChanged && files.isEmpty() || dialogs.discard()) {
            stage.close();
        }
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
            missing.add(text("write.notattached", name, problem));
        } else {
            add(new Draft.File(name, type, content));
        }
        tell(String.join("\n", missing), !missing.isEmpty());
        send.setDisable(loading > 0);
    }

    private void add(Draft.File file) {
        if (files.stream().mapToLong(one -> one.content().length).sum() + file.content().length > MOST_BYTES) {
            missing.add(text("write.notattached", file.name(), text("write.toomuch")));
            return;
        }
        files.add(file);
        isChanged = true;
        Button button = new Button("\uD83D\uDCCE " + file.name() + "  " + Show.size(file.content().length) + "  ✕");
        button.setMnemonicParsing(false);
        button.setMaxWidth(360);
        button.setTextOverrun(javafx.scene.control.OverrunStyle.CENTER_ELLIPSIS);
        button.setTooltip(new Tooltip(text("write.detach", file.name())));
        button.setOnAction(e -> {
            files.remove(file);
            attached.getChildren().remove(button);
        });
        attached.getChildren().add(button);
    }

    /** They are read now: what is attached is what is sent, whatever becomes of the file. */
    void attachFiles(List<File> chosen) {
        if (isSending || chosen == null) {
            return;
        }
        for (File file : chosen) {
            await(file.getName());
            Thread thread = new Thread(() -> {
                byte[] content = null;
                String type = null;
                String problem = null;
                try {
                    if (file.length() > MOST_BYTES) {
                        problem = text("write.toomuch");
                    } else {
                        content = java.nio.file.Files.readAllBytes(file.toPath());
                        type = java.nio.file.Files.probeContentType(file.toPath());
                    }
                } catch (IOException e) {
                    problem = file.isDirectory() ? text("write.folder") : Show.problem(e);
                }
                byte[] its = content;
                String kind = type;
                String why = problem;
                Platform.runLater(() -> arrived(file.getName(), kind, its, why));
            }, "attach");
            thread.setDaemon(true);
            thread.start();
        }
    }

    // ---- Sending

    void send() {
        if (isSending || loading > 0) {
            return;
        }
        List<Address> all = new ArrayList<>();
        List<List<Address>> each = new ArrayList<>();
        for (TextField field : List.of(to, cc, bcc)) {
            each.add(Draft.addresses(field.getText()));
            all.addAll(each.get(each.size() - 1));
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
        if (subject.getText().isBlank() && !dialogs.withoutSubject()) {
            subject.requestFocus();
            return;
        }
        Draft draft = new Draft(begun.from(), each.get(0), each.get(1), each.get(2), subject.getText(), text.getText(),
                begun.answered(), begun.references(), List.copyOf(files));
        isSending = true;
        enable(false);
        tell(text("write.sending"), false);
        // Not a daemon: a letter on its way is not cut off.
        new Thread(() -> {
            Exception problem = null;
            try {
                sender.send(draft, id);
            } catch (IOException | RuntimeException e) {
                problem = e;
            }
            Exception e = problem;
            Platform.runLater(() -> sent(e));
        }, "send").start();
    }

    private void sent(Exception problem) {
        isSending = false;
        if (problem == null || problem instanceof Collector.NoCopy) {
            tell(text("write.sent"), false);
            if (problem instanceof Collector.NoCopy copy) { // before closing: with its last window the app ends
                dialogs.message(text("write.sent"), copy.hasNoFolder() ? text("write.nofolder")
                        : text("write.nocopy", Show.problem((Exception) copy.getCause())));
            }
            stage.close();
            return;
        }
        enable(true);
        if (problem instanceof Smtp.Unsure) {
            tell(text("write.unsure.short"), true);
            dialogs.message(text("write.unsure.title"), text("write.unsure"));
        } else {
            tell(text("write.failed", problem instanceof Smtp.Refused refused && !refused.recipient().isEmpty()
                    ? text("write.refused", refused.recipient(), refused.getMessage())
                    : problem instanceof Smtp.TooLarge large ? text("write.toolarge", Show.size(large.most() * 7 / 10))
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

    private void tell(String words, boolean isBad) {
        status.setText(words);
        status.getStyleClass().remove("warning");
        if (isBad) {
            status.getStyleClass().add("warning");
        }
    }
}
