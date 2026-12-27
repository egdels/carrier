package de.schliweb.carrier.desktop;

import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Block;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Separator;
import javafx.scene.control.TextArea;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/** Shows a letter: only its own drawing of texts and decoded pictures, nothing that could run something. */
final class Paper extends BorderPane {
    /** With more than that it becomes slow; then the letter is shown as one text. */
    private static final int MOST_NODES = 4000;
    private static final int LONGEST_TEXT = 1_000_000;
    private static final double WIDEST = 820;

    enum Answer { SENDER, ALL, FORWARD, RESUME }

    final Words subject = new Words("subject", 110);
    final Words from = new Words("from", Double.MAX_VALUE); // the address stands at its end, and has to be seen
    final Label date = new Label();
    private final HBox second = new HBox(10);
    private final VBox sender = new VBox(2);
    final Words people = new Words("quiet", 76);
    final VBox notes = new VBox(4);
    final FlowPane attachments = new FlowPane(8, 6);
    final VBox body = new VBox(8);
    final ScrollPane scroll = new ScrollPane(body);
    final Marking marking = new Marking(scroll, body);
    final TextArea plain = new TextArea();
    final ToggleButton asText = new ToggleButton(text("paper.astext"));
    final javafx.scene.control.MenuButton links = new javafx.scene.control.MenuButton(text("paper.links"));
    final Button answer = new Button(text("paper.answer"));
    final Button answerAll = new Button(text("paper.answerall"));
    final Button forward = new Button(text("paper.forward"));
    /** Only for one that was not sent yet. */
    final Button resume = new Button(text("paper.resume"));
    private final Label nothing = new Label(text("paper.nothing"));
    private final Label waiting = new Label(text("paper.loading"));
    private final VBox head;
    private final BiConsumer<String, String> openLink;
    private final Consumer<Letter.Attachment> save;
    private final Map<Integer, List<ImageView>> pictures = new HashMap<>();
    private static final long MOST_PIXELS = 40_000_000;
    private volatile long pixels;
    private List<String> terms = List.of();
    private Node firstHit;
    private Letter letter;
    private int nodes;

    Paper(BiConsumer<String, String> openLink, Consumer<Letter.Attachment> save, BiConsumer<Letter, Answer> write) {
        this.openLink = openLink;
        this.save = save;
        getStyleClass().add("paper");
        // Only in one place something is marked: what is copied is what one sees.
        List<Marking> markings = List.of(subject.marking, from.marking, people.marking, marking);
        markings.forEach(one -> one.begun = () -> markings.stream().filter(other -> other != one).forEach(Marking::unmark));
        date.getStyleClass().add("quiet");
        date.setMinWidth(Region.USE_PREF_SIZE);
        asText.setMinWidth(Region.USE_PREF_SIZE);
        asText.setTooltip(new Tooltip(text("paper.astext.tip")));
        asText.selectedProperty().addListener((o, was, is) -> {
            asText.setText(text(is ? "paper.formatted" : "paper.astext")); // where it leads: many letters look much the same
            show(is ? plain : scroll);
        });
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        HBox first = new HBox(10, subject, space, asText);
        List<Button> buttons = List.of(answer, answerAll, forward, resume);
        for (int i = 0; i < buttons.size(); i++) {
            Answer kind = Answer.values()[i];
            buttons.get(i).setOnAction(e -> {
                if (letter != null) {
                    write.accept(letter, kind);
                }
            });
        }
        links.setVisible(false);
        links.managedProperty().bind(links.visibleProperty());
        links.setMinWidth(Region.USE_PREF_SIZE);
        FlowPane answers = new FlowPane(8, 6, resume, answer, answerAll, forward, links); // in large type they need two rows
        resume.managedProperty().bind(resume.visibleProperty());
        HBox.setHgrow(from, Priority.ALWAYS);
        from.setMaxWidth(Double.MAX_VALUE);
        second.getChildren().setAll(from, date);
        sender.getChildren().setAll(second);
        head = new VBox(6, first, sender, people, answers, notes, attachments);
        head.setPadding(new Insets(20, 24, 14, 24));
        head.getStyleClass().add("head");
        body.setPadding(new Insets(18, 24, 28, 24));
        body.setMaxWidth(WIDEST);
        scroll.setFitToWidth(true);
        // Its bar always has its room: a picture as wide as the letter made the letter too long for the room with
        // the bar away and short enough with the bar there, and the letter went to and fro between the two.
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.ALWAYS);
        scroll.skinProperty().addListener((it, old, skin) -> scroll.getChildrenUnmodifiable().forEach(node -> {
            if (node instanceof javafx.scene.control.ScrollBar bar && bar.getOrientation() == javafx.geometry.Orientation.VERTICAL) {
                // seen only while there is something to scroll
                bar.opacityProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                        () -> bar.getVisibleAmount() < bar.getMax() - bar.getMin() ? 1.0 : 0.0,
                        bar.visibleAmountProperty(), bar.maxProperty(), bar.minProperty()));
            }
        }));
        scroll.setId("letter");
        // Reached with Tab and moved with the arrows, also without a mouse.
        scroll.setFocusTraversable(true);
        scroll.setAccessibleText(text("said.letter"));
        plain.setAccessibleText(text("said.letter"));
        plain.setEditable(false);
        plain.setWrapText(true);
        plain.setId("plain");
        plain.getStyleClass().add("mono");
        nothing.getStyleClass().add("quiet");
        waiting.getStyleClass().add("quiet");
        clear();
    }

    private void show(Node content) {
        setCenter(content);
    }

    void clear() {
        say(text("paper.nothing"));
    }

    /** Instead of a letter. */
    void say(String words) {
        setTop(null);
        nothing.setText(words);
        show(new StackPane(nothing));
        empty();
    }

    private void empty() {
        resume.setVisible(false);
        canAnswer(null);
        marking.clear();
        body.getChildren().clear();
        plain.clear();
        notes.getChildren().clear();
        attachments.getChildren().clear();
        pictures.clear();
        links.getItems().clear();
        links.setVisible(false);
        pixels = 0;
        firstHit = null;
        nodes = 0;
        asText.setSelected(false);
        asText.setDisable(true);
        scroll.setVvalue(0);
    }

    /** What the list knows already, while the letter is on its way. */
    void begin(String itsSubject, String itsFrom, String itsTo, String itsDate) {
        empty();
        setTop(head);
        subject.setText(itsSubject.isBlank() ? text("letter.nosubject") : itsSubject);
        from.setText(itsFrom.length() > 300 ? itsFrom.substring(0, 100) + " … " + itsFrom.substring(itsFrom.length() - 150) : itsFrom);
        people.setText(itsTo.isBlank() ? "" : text("paper.to", itsTo));
        date.setText(itsDate);
        show(new StackPane(waiting));
        waiting.setVisible(false); // most are there before anybody could read it
        javafx.animation.PauseTransition later = new javafx.animation.PauseTransition(javafx.util.Duration.millis(400));
        later.setOnFinished(e -> waiting.setVisible(true));
        later.play();
    }

    private void canAnswer(Letter its) {
        letter = its;
        answer.setDisable(its == null);
        answerAll.setDisable(its == null || its.to().size() + its.cc().size() < 2);
        forward.setDisable(its == null);
    }

    void note(String words, boolean isBad) {
        Label note = Dialogs.words(words, "note");
        note.setMaxWidth(Double.MAX_VALUE);
        if (isBad) {
            note.getStyleClass().add("bad");
        }
        notes.getChildren().add(note);
    }

    /** Only the text kept for searching. */
    void kept(String words, List<String> hits) {
        terms = hits;
        plain.setText(shortened(words));
        asText.setDisable(true);
        show(plain);
        selectHit();
    }

    /** What is kept of a letter, while the letter itself is on its way: that it is still coming stays to be seen. */
    void early(String words, List<String> hits) {
        kept(words, hits);
        javafx.scene.layout.VBox both = new javafx.scene.layout.VBox(waiting, plain);
        javafx.scene.layout.VBox.setVgrow(plain, javafx.scene.layout.Priority.ALWAYS);
        javafx.scene.layout.VBox.setMargin(waiting, new javafx.geometry.Insets(10, 18, 0, 18));
        waiting.setVisible(true);
        show(both);
    }

    private static String shortened(String words) {
        return words.length() > LONGEST_TEXT ? words.substring(0, LONGEST_TEXT) + "\n…" : words;
    }

    void letter(Letter letter, List<String> hits, boolean isShutIn) {
        terms = hits;
        canAnswer(letter);
        subject.setText(letter.subject().isBlank() ? text("letter.nosubject") : letter.subject());
        from.setText(senders(letter.from()));
        String to = letter.to().isEmpty() ? "" : text("paper.to", names(letter.to()));
        String cc = letter.cc().isEmpty() ? "" : text("paper.cc", names(letter.cc()));
        String bcc = letter.bcc().isEmpty() ? "" : text("paper.bcc", names(letter.bcc()));
        people.setText(String.join("   ", java.util.stream.Stream.of(to, cc, bcc).filter(one -> !one.isEmpty()).toList()));
        if (letter.from().size() > 1) {
            note(text("note.manysenders"), true);
        }
        if (!letter.replyTo().isEmpty() && !letter.from().isEmpty() && letter.replyTo().stream()
                .anyMatch(a -> letter.from().stream().noneMatch(b -> a.address().equalsIgnoreCase(b.address())))) {
            note(text("note.replyto", senders(letter.replyTo())), false);
        }
        if (letter.remoteImages() > 0) {
            note(letter.remoteImages() == 1 ? text("note.remote.one") : text("note.remote", letter.remoteImages()), false);
        }
        if (!isShutIn) {
            note(text("note.plain"), false);
        }
        if (letter.isCut()) {
            note(text("note.cut"), false);
        }
        for (Letter.Attachment one : letter.attachments()) {
            if (one.isShown() && isShutIn) {
                continue;
            }
            Button button = new Button("\uD83D\uDCCE " + one.name() + "  " + Show.size(one.size()));
            button.setTooltip(new Tooltip(text("paper.save", one.name(), one.type())));
            button.setMnemonicParsing(false); // "_" belongs to the name
            button.setMaxWidth(360);
            button.setTextOverrun(javafx.scene.control.OverrunStyle.CENTER_ELLIPSIS); // the ending stays
            button.setOnAction(e -> save.accept(one));
            attachments.getChildren().add(button);
        }
        plain.setText(shortened(Block.text(letter.blocks())));
        // Every link once more as something that can be reached with Tab and pressed: in the text they are for the mouse.
        links.getItems().clear();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (Block block : letter.blocks()) {
            List<Block.Run> runs = new java.util.ArrayList<>(block.runs());
            block.rows().forEach(row -> row.forEach(runs::addAll)); // those in the cells of a table as well
            for (Block.Run run : runs) {
                if (!run.link().isEmpty() && seen.add(run.link()) && seen.size() <= 50) {
                    String shown = run.link().length() > 80 ? run.link().substring(0, 80) + "…" : run.link();
                    javafx.scene.control.MenuItem one = new javafx.scene.control.MenuItem(shown);
                    one.setMnemonicParsing(false);
                    one.setOnAction(e -> openLink.accept(run.text(), run.link()));
                    links.getItems().add(one);
                }
            }
        }
        links.setVisible(!links.getItems().isEmpty());
        asText.setDisable(false);
        long count = 0;
        for (Block block : letter.blocks()) {
            count += 1 + block.runs().size() + block.rows().stream()
                    .mapToLong(row -> row.stream().mapToLong(cell -> 1 + cell.size()).sum()).sum();
        }
        if (count > MOST_NODES || plain.getLength() > LONGEST_TEXT / 2) {
            note(text("note.long"), false);
            asText.setSelected(true);
            asText.setDisable(true);
            selectHit();
            return;
        }
        for (Block block : letter.blocks()) {
            body.getChildren().add(framed(block, node(block)));
        }
        if (nodes > 3 * MOST_NODES) {
            // Words searched for have cut it into more pieces than are shown: as text then, where nothing is left out.
            marking.clear();
            body.getChildren().clear();
            note(text("note.long"), false);
            asText.setSelected(true);
            asText.setDisable(true);
            show(plain);
            selectHit();
            return;
        }
        if (body.getChildren().isEmpty()) {
            body.getChildren().add(Dialogs.words(text("paper.empty"), "quiet"));
        }
        show(asText.isSelected() ? plain : scroll);
        selectHit();
        if (firstHit != null) {
            Node hit = firstHit;
            Platform.runLater(() -> scrollTo(hit));
        }
    }

    /** For the keyboard: into the letter, where the arrows move it. */
    void focus() {
        (asText.isSelected() ? plain : scroll).requestFocus();
    }

    private void selectHit() {
        List<int[]> places = Folded.places(plain.getText(), terms);
        if (!places.isEmpty()) {
            plain.selectRange(places.get(0)[0], places.get(0)[1]);
        }
    }

    private void scrollTo(Node hit) {
        if (hit.getScene() == null) {
            return;
        }
        scroll.applyCss(); // (the letter itself can be reached with the keyboard, see the constructor)
        scroll.layout();
        double y = body.sceneToLocal(hit.localToScene(hit.getBoundsInLocal())).getMinY();
        double room = body.getHeight() - scroll.getViewportBounds().getHeight();
        double third = scroll.getViewportBounds().getHeight() / 3;
        if (room > 0 && y > 2 * third) {
            scroll.setVvalue(Math.min(1, (y - third) / room));
        }
    }

    /** Whom a letter is from: whatever the names are, the addresses are to be seen. */
    static String senders(List<Address> all) {
        String some = String.join(", ", all.stream().limit(5).map(one -> {
            String address = cut(one.address(), 200);
            // A name that looks like an address only serves to deceive.
            boolean isOdd = !address.isEmpty() && (one.name().contains("@") || one.name().contains("<"));
            return new Address(isOdd ? "" : cut(one.name(), 80), address).toString();
        }).toList());
        return all.size() > 5 ? some + " … (" + all.size() + ")" : some;
    }

    /** The end of an address says whose it is. */
    private static String cut(String text, int most) {
        return text.length() <= most ? text : text.substring(0, most / 2) + "…" + text.substring(text.length() - most / 2);
    }

    private static String names(List<Address> all) {
        String names = String.join(", ", all.stream().limit(30).map(Address::toString).toList());
        return all.size() > 30 ? names + " … (" + all.size() + ")" : names;
    }

    private Node framed(Block block, Node node) {
        Node inner = node;
        if (block.indent() > 0 || !block.bullet().isEmpty()) {
            Label bullet = new Label(block.bullet());
            bullet.setMinWidth(22);
            HBox line = new HBox(4, bullet, node);
            HBox.setHgrow(node, Priority.ALWAYS);
            line.setPadding(new Insets(0, 0, 0, 18.0 * Math.max(0, block.indent() - 1)));
            inner = line;
        }
        for (int i = 0; i < Math.min(block.quote(), 6); i++) {
            VBox quoted = new VBox(inner);
            quoted.getStyleClass().add("quote");
            inner = quoted;
        }
        return inner;
    }

    private Node node(Block block) {
        return switch (block.kind()) {
            case RULE -> new Separator();
            case IMAGE -> {
                ImageView view = new ImageView();
                view.setPreserveRatio(true);
                view.setSmooth(true);
                pictures.computeIfAbsent(block.image(), k -> new ArrayList<>()).add(view);
                yield new VBox(view);
            }
            case TABLE -> {
                GridPane grid = new GridPane();
                grid.getStyleClass().add("table");
                grid.setMaxWidth(Region.USE_PREF_SIZE);
                for (int y = 0; y < block.rows().size(); y++) {
                    for (int x = 0; x < block.rows().get(y).size(); x++) {
                        TextFlow cell = flow(block.rows().get(y).get(x), "text", x > 0 ? "\t" : "\n", "");
                        cell.getStyleClass().add("cell");
                        cell.setMaxWidth(420);
                        grid.add(cell, x, y);
                    }
                }
                yield new VBox(grid);
            }
            case HEADING -> flow(block.runs(), "heading", "\n", block.bullet());
            case PRE -> flow(block.runs(), "pre", "\n", block.bullet());
            case TEXT -> flow(block.runs(), "text", "\n", block.bullet());
        };
    }

    /** {@code before} and {@code bullet}: what goes with it when it is copied. */
    private TextFlow flow(List<Block.Run> runs, String style, String before, String bullet) {
        TextFlow flow = new TextFlow();
        flow.getStyleClass().add(style);
        // Words can be spread over runs: "Rech<b>nung</b>"
        StringBuilder all = new StringBuilder();
        runs.forEach(run -> all.append(run.text()));
        List<int[]> hits = terms.isEmpty() ? List.of() : Folded.places(all.toString(), terms);
        int at = 0;
        for (Block.Run run : runs) {
            int end = at + run.text().length();
            int from = at;
            for (int[] hit : hits) {
                if (hit[1] <= from || hit[0] >= end) {
                    continue;
                }
                piece(flow, run, all.substring(from, Math.max(from, hit[0])), false);
                piece(flow, run, all.substring(Math.max(from, hit[0]), Math.min(end, hit[1])), true);
                from = Math.min(end, hit[1]);
            }
            piece(flow, run, all.substring(from, end), false);
            at = end;
        }
        marking.add(flow, all.toString(), before, bullet);
        return flow;
    }

    private void piece(TextFlow flow, Block.Run run, String words, boolean isHit) {
        if (words.isEmpty() || nodes++ > 3 * MOST_NODES) {
            return;
        }
        Text text = new Text(words);
        text.getStyleClass().add("run");
        if (run.bold()) {
            text.getStyleClass().add("bold");
        }
        if (run.italic()) {
            text.getStyleClass().add("italic");
        }
        if (run.mono()) {
            text.getStyleClass().add("mono");
        }
        text.setStrikethrough(run.struck());
        if (!run.link().isEmpty()) {
            text.getStyleClass().add("link");
            text.setUnderline(true);
            text.setOnMouseClicked(e -> openLink.accept(run.text(), run.link()));
            Tooltip.install(text, new Tooltip(run.link().length() > 200 ? run.link().substring(0, 200) + "…" : run.link()));
        }
        if (isHit) {
            text.getStyleClass().add("hit");
            if (firstHit == null) {
                firstHit = text;
            }
        }
        flow.getChildren().add(text);
    }

    /** The numbers of the pictures there is room for. */
    List<Integer> wanted() {
        return pictures.keySet().stream().sorted().toList();
    }

    /** Many small files can be very large pictures, and all of them are in the memory. */
    boolean hasRoom() {
        return pixels < MOST_PIXELS;
    }

    /** {@code picture} is null if there is none. */
    void picture(int number, Workshop.Picture picture) {
        List<ImageView> views = pictures.getOrDefault(number, List.of());
        if (picture == null) {
            for (ImageView view : views) {
                ((VBox) view.getParent()).getChildren().setAll(Dialogs.words(text("paper.nopicture"), "quiet"));
            }
            return;
        }
        pixels += (long) picture.width() * picture.height();
        WritableImage image = new WritableImage(picture.width(), picture.height());
        image.getPixelWriter().setPixels(0, 0, picture.width(), picture.height(), PixelFormat.getIntArgbInstance(),
                picture.pixels(), 0, picture.width());
        for (ImageView view : views) {
            view.setImage(image);
            view.fitWidthProperty().bind(javafx.beans.binding.Bindings.createDoubleBinding(
                    () -> Math.min(picture.width(), Math.max(50, Math.min(WIDEST, body.getWidth()) - 60)), body.widthProperty()));
        }
    }

    /** In large type the date stands below who wrote, so that the address keeps its room. */
    void large(boolean is) {
        if (is) {
            second.getChildren().setAll(from);
            sender.getChildren().setAll(second, date);
        } else {
            second.getChildren().setAll(from, date);
            sender.getChildren().setAll(second);
        }
    }
}
