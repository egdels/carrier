package de.schliweb.carrier.desktop;

import static de.schliweb.carrier.desktop.Texts.text;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javafx.animation.Animation;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.geometry.Bounds;
import javafx.geometry.Point2D;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.ScrollPane;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.Region;
import javafx.scene.shape.Path;
import javafx.scene.text.TextFlow;
import javafx.util.Duration;

/** Marking text with the mouse across all the pieces a formatted letter is drawn with, and copying it. JavaFX has none for these. */
final class Marking {
    /** @param before what stands between this piece and the one before it, when both are copied */
    private record Piece(TextFlow flow, String words, String before, String bullet) {}

    private record Place(int piece, int at) implements Comparable<Place> {
        @Override
        public int compareTo(Place other) {
            return piece != other.piece ? Integer.compare(piece, other.piece) : Integer.compare(at, other.at);
        }
    }

    private final ScrollPane scroll;
    private final Region body;
    private final Consumer<String> copied;
    private final List<Piece> pieces = new ArrayList<>();
    /** What is drawn behind the words that are marked. */
    private final Map<Integer, Path> drawn = new HashMap<>();
    private final ContextMenu menu;
    /** Goes on while the mouse is held above or below what is seen of the letter. */
    private final Timeline further = new Timeline(new KeyFrame(Duration.millis(40), e -> further()));
    /** Called when marking begins here. */
    Runnable begun = () -> { };
    private Place anchor;
    private Place end;
    private Point2D mouse;

    Marking(ScrollPane scroll, Region body) {
        this(scroll, body, words -> {
            ClipboardContent content = new ClipboardContent();
            content.putString(words);
            Clipboard.getSystemClipboard().setContent(content);
        });
    }

    Marking(ScrollPane scroll, Region body, Consumer<String> copied) {
        this.scroll = scroll;
        this.body = body;
        this.copied = copied;
        further.setCycleCount(Animation.INDEFINITE);
        MenuItem copy = new MenuItem(text("paper.copy"));
        copy.setOnAction(e -> copy());
        MenuItem all = new MenuItem(text("paper.markall"));
        all.setOnAction(e -> all());
        menu = new ContextMenu(copy, all);
        scroll.setOnContextMenuRequested(e -> {
            copy.setDisable(marked().isEmpty());
            all.setDisable(pieces.isEmpty());
            menu.show(scroll, e.getScreenX(), e.getScreenY());
            e.consume();
        });
        body.addEventHandler(MouseEvent.MOUSE_PRESSED, this::pressed);
        body.addEventHandler(MouseEvent.MOUSE_DRAGGED, this::dragged);
        body.addEventHandler(MouseEvent.MOUSE_RELEASED, e -> further.stop());
        // A link is opened by a click only, not by marking its words or asking for the menu.
        body.addEventFilter(MouseEvent.MOUSE_CLICKED, e -> {
            if (e.getButton() != MouseButton.PRIMARY || !e.isStillSincePress()) {
                e.consume();
            }
        });
        KeyCombination copyKey = new KeyCodeCombination(KeyCode.C, KeyCombination.SHORTCUT_DOWN);
        KeyCombination allKey = new KeyCodeCombination(KeyCode.A, KeyCombination.SHORTCUT_DOWN);
        scroll.addEventHandler(KeyEvent.KEY_PRESSED, e -> {
            if (copyKey.match(e) || e.getCode() == KeyCode.COPY) {
                copy();
                e.consume();
            } else if (allKey.match(e)) {
                all();
                e.consume();
            }
        });
    }

    /** The next piece in the order of reading. */
    void add(TextFlow flow, String words, String before, String bullet) {
        if (words.isEmpty()) {
            return;
        }
        int number = pieces.size();
        pieces.add(new Piece(flow, words, before, bullet));
        // Other lines in another width or size of type: drawn anew once they are laid out.
        flow.layoutBoundsProperty().addListener((it, old, is) -> {
            if (drawn.containsKey(number)) {
                Platform.runLater(() -> {
                    if (number < pieces.size() && pieces.get(number).flow() == flow) {
                        draw(number);
                    }
                });
            }
        });
    }

    void clear() {
        further.stop();
        menu.hide();
        pieces.clear();
        drawn.clear();
        anchor = null;
        end = null;
    }

    void unmark() {
        further.stop();
        drawn.forEach((number, path) -> pieces.get(number).flow().getChildren().remove(path));
        drawn.clear();
        anchor = null;
        end = null;
    }

    void all() {
        if (!pieces.isEmpty()) {
            begun.run();
            int last = pieces.size() - 1;
            mark(new Place(0, 0), new Place(last, pieces.get(last).words().length()));
        }
    }

    void copy() {
        String words = marked();
        if (!words.isEmpty()) { // else what was copied before stays
            copied.accept(words);
        }
    }

    /** The words that are marked. */
    String marked() {
        if (anchor == null || anchor.equals(end)) {
            return "";
        }
        Place from = first();
        Place to = last();
        StringBuilder out = new StringBuilder();
        for (int i = from.piece(); i <= to.piece(); i++) {
            Piece piece = pieces.get(i);
            int start = i == from.piece() ? from.at() : 0;
            int stop = i == to.piece() ? to.at() : piece.words().length();
            if (i > from.piece()) {
                out.append(piece.before());
            }
            if (start == 0 && stop > 0 && from.piece() != to.piece() && !piece.bullet().isEmpty()) {
                out.append(piece.bullet()).append(' ');
            }
            out.append(piece.words(), start, stop);
        }
        return out.toString();
    }

    private Place first() {
        return anchor.compareTo(end) <= 0 ? anchor : end;
    }

    private Place last() {
        return anchor.compareTo(end) <= 0 ? end : anchor;
    }

    private void pressed(MouseEvent e) {
        menu.hide();
        if (e.getButton() != MouseButton.PRIMARY) {
            return;
        }
        scroll.requestFocus();
        begun.run();
        Place place = at(new Point2D(e.getSceneX(), e.getSceneY()));
        if (place == null) {
            return;
        }
        String words = pieces.get(place.piece()).words();
        if (e.getClickCount() == 2) {
            BreakIterator breaks = BreakIterator.getWordInstance();
            breaks.setText(words);
            int stop = breaks.following(Math.min(place.at(), words.length() - 1));
            mark(new Place(place.piece(), breaks.previous()), new Place(place.piece(), stop));
        } else if (e.getClickCount() > 2) {
            mark(new Place(place.piece(), 0), new Place(place.piece(), words.length()));
        } else {
            mark(e.isShiftDown() && anchor != null ? anchor : place, place);
        }
    }

    private void dragged(MouseEvent e) {
        if (!e.isPrimaryButtonDown() || anchor == null || e.isStillSincePress()) {
            return;
        }
        mouse = new Point2D(e.getSceneX(), e.getSceneY());
        mark(anchor, at(mouse));
        if (outside() == 0) {
            further.stop();
        } else {
            further.play();
        }
    }

    /** How far the mouse is above (less than 0) or below what is seen. */
    private double outside() {
        double y = scroll.sceneToLocal(mouse).getY();
        return y < 0 ? y : Math.max(0, y - scroll.getHeight());
    }

    private void further() {
        double room = body.getHeight() - scroll.getViewportBounds().getHeight();
        if (anchor == null || room <= 0) {
            further.stop();
            return;
        }
        double step = Math.clamp(outside(), -60, 60) / room;
        scroll.setVvalue(Math.clamp(scroll.getVvalue() + step, 0, 1));
        scroll.layout();
        mark(anchor, at(mouse));
    }

    /** The place in the text next to a point of the window. */
    private Place at(Point2D point) {
        int nearest = -1;
        double least = Double.MAX_VALUE;
        double leastAside = Double.MAX_VALUE;
        for (int i = 0; i < pieces.size(); i++) {
            TextFlow flow = pieces.get(i).flow();
            Bounds its = flow.localToScene(flow.getLayoutBounds());
            double off = off(point.getY(), its.getMinY(), its.getMaxY());
            double aside = off(point.getX(), its.getMinX(), its.getMaxX());
            if (off < least || off == least && aside < leastAside) { // the line first, then the cell in it
                nearest = i;
                least = off;
                leastAside = aside;
            }
        }
        if (nearest < 0) {
            return null;
        }
        Piece piece = pieces.get(nearest);
        int at = piece.flow().getHitInfo(piece.flow().sceneToLocal(point)).getInsertionIndex();
        return new Place(nearest, Math.clamp(at, 0, piece.words().length()));
    }

    private static double off(double at, double from, double to) {
        return at < from ? from - at : Math.max(0, at - to);
    }

    private void mark(Place from, Place to) {
        anchor = from;
        end = to;
        int first = first().piece();
        int last = last().piece();
        for (int i : List.copyOf(drawn.keySet())) {
            if (i < first || i > last) {
                pieces.get(i).flow().getChildren().remove(drawn.remove(i));
            }
        }
        for (int i = first; i <= last; i++) {
            draw(i);
        }
    }

    private void draw(int number) {
        if (anchor == null || number < first().piece() || number > last().piece()) {
            return;
        }
        Piece piece = pieces.get(number);
        int start = number == first().piece() ? first().at() : 0;
        int stop = number == last().piece() ? last().at() : piece.words().length();
        Path path = drawn.get(number);
        if (path == null) {
            if (start == stop) {
                return;
            }
            path = new Path();
            path.setManaged(false); // it takes no room between the words
            path.setMouseTransparent(true);
            path.getStyleClass().add("marked");
            drawn.put(number, path);
            piece.flow().getChildren().add(0, path);
        }
        path.getElements().setAll(piece.flow().getRangeShape(start, stop, false));
    }
}
