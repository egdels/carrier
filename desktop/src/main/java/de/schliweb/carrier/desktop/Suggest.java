package de.schliweb.carrier.desktop;

import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Draft;
import java.util.List;
import java.util.function.Function;
import javafx.geometry.Bounds;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.TextField;
import javafx.scene.input.KeyEvent;
import javafx.stage.Popup;

/** Offers addresses under a field while one is being typed, always in full. */
final class Suggest {
    private static final int MOST = 8;
    private static final double ROW = 26;
    /** The line around the list and the room within it, as in style.css. */
    private static final double EDGE = 3;

    private static double row() {
        return Math.ceil(ROW * Window.type / Window.USUAL);
    }

    final ListView<Address> list = new ListView<>();
    private final TextField field;
    private final Function<String, List<Address>> like;
    private final Popup popup = new Popup();
    /** Whether the list is open. Something else for the tests, which open no windows. */
    java.util.function.BooleanSupplier isOpen = popup::isShowing;

    Suggest(TextField field, Function<String, List<Address>> like) {
        this.field = field;
        this.like = like;
        list.setFocusTraversable(false);
        list.setFixedCellSize(row());
        list.setCellFactory(view -> new ListCell<>() {
            @Override
            protected void updateItem(Address one, boolean isEmpty) {
                super.updateItem(one, isEmpty);
                setMnemonicParsing(false);
                setText(isEmpty || one == null ? null : one.toString());
            }
        });
        list.setOnMouseClicked(e -> take());
        list.getStyleClass().add("suggest");
        popup.setAutoHide(true);
        popup.getContent().add(list);
        // After the caret has moved as well, which it does only after the text has changed.
        field.textProperty().addListener((o, was, is) -> javafx.application.Platform.runLater(() -> {
            if (field.isFocused()) {
                look();
            }
        }));
        field.focusedProperty().addListener((o, was, is) -> {
            if (!is) {
                popup.hide();
            }
        });
        field.addEventFilter(KeyEvent.KEY_PRESSED, this::key);
    }

    private void key(KeyEvent e) {
        if (!isOpen.getAsBoolean() || e.isShortcutDown()) {
            return;
        }
        switch (e.getCode()) {
            case DOWN -> down();
            case UP -> list.getSelectionModel().selectPrevious();
            case ENTER, TAB -> {
                // Only what was chosen with the arrows. What was typed is not replaced by something that begins like it.
                if (list.getSelectionModel().getSelectedItem() == null) {
                    popup.hide();
                    return;
                }
                take();
            }
            case ESCAPE -> popup.hide();
            default -> {
                return;
            }
        }
        e.consume();
    }

    /** Where the address begins that the caret is in; commas within quotes are part of a name. */
    private int start() {
        int start = 0;
        boolean isQuoted = false;
        String text = field.getText();
        for (int i = 0; i < Math.min(field.getCaretPosition(), text.length()); i++) {
            isQuoted ^= text.charAt(i) == '"';
            start = text.charAt(i) == ',' && !isQuoted ? i + 1 : start;
        }
        return start;
    }

    /** Where it ends: what stands behind the caret belongs to it, and would be an address of its own if it stayed. */
    private int end(int from) {
        int end = from;
        while (end < field.getLength() && field.getText().charAt(end) != ',') {
            end++;
        }
        return end;
    }

    void look() {
        String typed = field.getText().substring(start(), Math.min(field.getCaretPosition(), field.getLength())).strip();
        // A whole address needs no offer, and the only ones left would be longer ones that begin like it.
        List<Address> whole = Draft.addresses(typed);
        boolean isWhole = whole.size() == 1 && Draft.isGood(whole.get(0));
        List<Address> found = typed.length() < 2 || typed.contains(">") || isWhole ? List.of() : like.apply(typed).stream()
                .filter(one -> !one.address().equalsIgnoreCase(typed)).limit(MOST).toList();
        list.getItems().setAll(found);
        if (found.isEmpty()) {
            popup.hide();
            return;
        }
        list.getSelectionModel().clearSelection();
        list.setPrefSize(Math.max(320, field.getWidth()), found.size() * row() + 2 * EDGE);
        // It has a scene of its own: it takes over the style sheet from the window, but not that it is dark.
        list.getStyleClass().remove("dark");
        if (field.getScene().getRoot().getStyleClass().contains("dark")) {
            list.getStyleClass().add("dark");
        }
        if (field.getScene().getWindow() != null && field.getScene().getWindow().isShowing()) {
            Bounds at = field.localToScreen(field.getBoundsInLocal());
            popup.show(field, at.getMinX(), at.getMaxY() + 1);
        }
    }

    /** The arrow down: the next of what is offered. Nothing is chosen before it. */
    void down() {
        list.getSelectionModel().selectNext();
    }

    void take() {
        Address one = list.getSelectionModel().getSelectedItem();
        popup.hide();
        if (one == null) {
            return;
        }
        int start = start();
        int end = end(Math.max(start, Math.min(field.getCaretPosition(), field.getLength())));
        String its = (start == 0 ? "" : " ") + Draft.written(List.of(one)) + (end == field.getLength() ? ", " : "");
        field.replaceText(start, end, its);
        field.positionCaret(start + its.length());
        list.getItems().clear();
    }
}
