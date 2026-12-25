package de.schliweb.carrier.desktop;

import javafx.geometry.Orientation;
import javafx.scene.AccessibleRole;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.scene.text.Text;
import javafx.scene.text.TextFlow;

/** Words that wrap like those of a label, and can be marked and copied. What is higher than its room can be scrolled. */
final class Words extends ScrollPane {
    private final VBox box = new VBox();
    private final double highest;
    private String words = "";
    final Marking marking = new Marking(this, box);

    Words(String style, double highest) {
        this.highest = highest;
        getStyleClass().addAll("words", style);
        setContent(box);
        setFitToWidth(true);
        setHbarPolicy(ScrollBarPolicy.NEVER);
        setMinHeight(Region.USE_PREF_SIZE);
        setFocusTraversable(false); // no further stop for Tab; a click brings the keyboard here
        setAccessibleRole(AccessibleRole.TEXT);
    }

    String getText() {
        return words;
    }

    void setText(String is) {
        words = is;
        marking.clear();
        Text text = new Text(is);
        text.getStyleClass().add("word");
        TextFlow flow = new TextFlow(text);
        box.getChildren().setAll(flow);
        marking.add(flow, is, "", "");
        setVvalue(0);
        setAccessibleText(is);
        requestLayout();
    }

    @Override
    public Orientation getContentBias() {
        return Orientation.HORIZONTAL;
    }

    @Override
    protected double computeMinWidth(double height) {
        return 40;
    }

    @Override
    protected double computePrefWidth(double height) {
        return Math.ceil(box.prefWidth(-1)) + 1;
    }

    @Override
    protected double computePrefHeight(double width) {
        return words.isEmpty() ? 0 : Math.min(highest, Math.ceil(box.prefHeight(width)));
    }
}
