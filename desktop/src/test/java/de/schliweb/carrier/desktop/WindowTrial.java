package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Seals;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Collector.Doing;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Office;
import de.schliweb.carrier.core.Post;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.Dialog;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.input.KeyCode;
import javafx.scene.text.Text;
import javafx.stage.Stage;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** The whole app against the test server, in a window that is never shown: nobody's work is disturbed. */
public class WindowTrial {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private static volatile Throwable unexpected;
    private final Secrets secrets = new Secrets.Memory() {
        @Override
        public boolean lasting() {
            return true;
        }
    };
    /** Fills in the next dialog, and says whether it is confirmed. Without one, a dialog is a mistake. */
    private final List<java.util.function.Predicate<Dialog<?>>> fillers = new ArrayList<>();
    private final List<String> browsed = new ArrayList<>();
    private final List<String> told = new ArrayList<>();
    private int badge;
    private File savedAs;
    private File picked;
    private Post post;
    private Window window;
    private Office office;
    private final List<Writing> writings = new ArrayList<>();
    private List<File> chosen = List.of();
    private Path data;

    @BeforeClass
    public static void startFx() throws Exception {
        Locale.setDefault(Locale.GERMANY);
        CountDownLatch ready = new CountDownLatch(1);
        try {
            Platform.startup(ready::countDown);
            Platform.setImplicitExit(false);
        } catch (IllegalStateException e) {
            ready.countDown();
        }
        assertTrue(ready.await(30, TimeUnit.SECONDS));
        run(() -> Thread.currentThread().setUncaughtExceptionHandler((thread, e) -> unexpected = e));
    }

    @Before
    public void open() throws Exception {
        post = new Post();
        office = new Office();
        data = temporary.newFolder("data").toPath();
        Dialogs.finder = address -> null; // a trial asks nobody on the net
    }

    @After
    public void close() throws Exception {
        if (window != null) {
            run(window::close);
        }
        post.close();
        office.close();
        Throwable e = unexpected;
        unexpected = null;
        if (e != null) {
            throw new AssertionError(e);
        }
        assertEquals("dialogs that did not come", 0, fillers.size());
    }

    private void start() {
        if (window != null) {
            run(window::close);
        }
        window = get(() -> {
            Window made = new Window(new Stage(), listener -> new Desk(data, secrets, listener));
            made.showWriting = writings::add;
            made.dialogs = new Dialogs(null) {
                @Override
                <T> Optional<T> show(Dialog<T> dialog) {
                    return fill(dialog);
                }

                @Override
                File save(String name) {
                    return savedAs == null ? null : new File(savedAs, name);
                }

                @Override
                File pick(String title, javafx.stage.Window over) {
                    return picked;
                }
            };
            made.dialogsFor = stage -> new Dialogs(null) {
                @Override
                <T> Optional<T> show(Dialog<T> dialog) {
                    return fill(dialog);
                }

                @Override
                List<File> files() {
                    return chosen;
                }
            };
            made.browser = browsed::add;
            made.notices = new Notices() {
                @Override
                public void show(String title, String body) {
                    told.add(title + "|" + body);
                }

                @Override
                public void badge(int count) {
                    badge = count;
                }
            };
            made.dark(false);
            made.open();
            return made;
        });
    }

    private <T> Optional<T> fill(Dialog<T> dialog) {
        if (fillers.isEmpty()) {
            throw new AssertionError("not expected: " + dialog.getTitle());
        }
        boolean isYes = fillers.remove(0).test(dialog);
        var pane = dialog.getDialogPane();
        var ok = pane.getButtonTypes().stream().filter(b -> b.getButtonData() == ButtonBar.ButtonData.OK_DONE).findFirst().orElseThrow();
        if (dialog.getResultConverter() == null) {
            return Optional.empty(); // it only says something
        }
        if (!isYes) {
            return Optional.ofNullable(dialog.getResultConverter().call(Dialogs.CANCEL));
        }
        return Optional.ofNullable(dialog.getResult() != null ? dialog.getResult() : dialog.getResultConverter().call(ok));
    }

    private void next(Consumer<Dialog<?>> filler) {
        fillers.add(dialog -> {
            filler.accept(dialog);
            return true;
        });
    }

    private void nextNo() {
        fillers.add(dialog -> false);
    }

    private static <T> T get(Supplier<T> what) {
        if (Platform.isFxApplicationThread()) {
            return what.get();
        }
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> problem = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        Platform.runLater(() -> {
            try {
                result.set(what.get());
            } catch (Throwable e) {
                problem.set(e);
            }
            done.countDown();
        });
        try {
            assertTrue("JavaFX hangs", done.await(60, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
        if (problem.get() != null) {
            throw new AssertionError(problem.get());
        }
        return result.get();
    }

    private static void run(Runnable what) {
        get(() -> {
            what.run();
            return null;
        });
    }

    private void until(String what, BooleanSupplier reached) {
        for (int i = 0; i < 1000; i++) {
            if (unexpected != null) {
                throw new AssertionError(unexpected);
            }
            if (get(reached::getAsBoolean)) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        }
        picture("stuck");
        throw new AssertionError("did not happen: " + what + "; " + get(window.status::getText) + "; " + get(() -> window.busy()
                + (window.desk == null ? "" : ", " + window.desk.collectors().stream().map(c -> String.valueOf(c.state().doing())).toList())));
    }

    private void idle() {
        run(() -> { });
        until("idle", () -> window.desk != null && !window.isBusy());
        run(() -> { });
    }

    private void upToDate() {
        until("up to date", () -> window.desk != null && !window.desk.collectors().isEmpty()
                && window.desk.collectors().stream().allMatch(c -> c.state().doing() == Doing.WAITING) && !window.isBusy());
        idle();
    }

    private void withAccount() throws Exception {
        try (Desk desk = new Desk(data, secrets, new Desk.Listener() {
            @Override
            public void changed(String account) {}

            @Override
            public void state(String account, de.schliweb.carrier.core.Collector.State state) {}
        })) {
            Account a = post.account();
            desk.put(new Account(Desk.newId(), "Erika", a.host(), a.port(), a.user(), a.pin()), Post.PASSWORD);
        }
        start();
        upToDate();
    }

    private static final Instant NOW = Instant.now();

    private void letters() throws Exception {
        String html = """
                <h2>Ihre Rechnung</h2><p>Guten Tag <b>Erika</b>,</p><p>für Dezember berechnen wir:</p>
                <table><tr><th>Posten</th><th>Menge</th><th>Preis</th></tr><tr><td>Ökostrom</td><td>212 kWh</td><td>63,60 €</td></tr>
                <tr><td>Grundpreis</td><td>1</td><td>12,00 €</td></tr></table>
                <p><img src="cid:p"></p><ul><li>zahlbar bis 5. Januar</li><li>Kundennummer 4711</li></ul>
                <p>Ansehen: <a href="https://evil.example/login">www.stadtwerke.example</a> oder <a href="https://www.stadtwerke.example/r?n=1">hier</a></p>
                <blockquote><p>Am 1. Dezember schrieb Erika:<br>Wann kommt die Rechnung?</p></blockquote><img src="https://spy.example/x.gif">""";
        String raw = "From: Stadtwerke <rechnung@stadtwerke.example>\nReply-To: kasse@stadtwerke.example\nTo: Erika Musterfrau <erika@example.org>\n"
                + "Subject: Ihre Stromrechnung\nContent-Type: multipart/mixed; boundary=m\n\n--m\nContent-Type: multipart/related; boundary=r\n\n--r\n"
                + "Content-Type: text/html; charset=utf-8\n\n" + html + "\n--r\nContent-Type: image/png\nContent-ID: <p>\nContent-Transfer-Encoding: base64\n\n"
                + Base64.getMimeEncoder().encodeToString(WorkshopTest.picture(320, 90, "png")) + "\n--r--\n--m\nContent-Type: application/pdf\n"
                + "Content-Disposition: attachment; filename=\"Rechnung 12/2026.pdf\"\nContent-Transfer-Encoding: base64\n\n"
                + Base64.getMimeEncoder().encodeToString("%PDF nicht wirklich".getBytes(StandardCharsets.UTF_8)) + "\n--m--\n";
        for (int i = 1; i <= 40; i++) {
            post.put("INBOX", "From: Verein " + i + " <v" + i + "@example.org>\nTo: erika@example.org\nSubject: Rundbrief Nummer " + i
                    + "\n\nLiebe Mitglieder,\n\nhier kommt der Rundbrief " + i + " mit allen Terminen.\n", i % 3 == 0 ? "" : "\\Seen",
                    NOW.minus(50 - i, ChronoUnit.DAYS));
        }
        post.put("INBOX", raw, "\\Flagged", NOW.minus(1, ChronoUnit.HOURS));
        post.box("Sent", "\\Sent");
        post.put("Sent", "From: erika@example.org\nTo: Karl <karl@example.org>\nSubject: Grüße\nContent-Type: text/plain; charset=utf-8\n\nBis morgen in Köln!\n",
                "\\Seen", NOW.minus(2, ChronoUnit.DAYS));
        post.box("Trash", "\\Trash");
        post.box("Projekte/Garten");
    }

    private void select(int index) {
        run(() -> window.list.getSelectionModel().clearAndSelect(index));
        idle();
    }

    /** The parts of the window are put into it when it is laid out first, which no test without a screen does on its own. */
    private void laidOut() {
        for (int i = 0; i < 2; i++) {
            run(() -> {
                window.stage.getScene().getRoot().applyCss();
                window.stage.getScene().getRoot().layout();
            });
        }
        assertNotNull("the letter is in the window", get(window.paper.scroll::getScene));
    }

    private javafx.scene.control.ScrollBar letterBar() {
        return window.paper.scroll.getChildrenUnmodifiable().stream().filter(javafx.scene.control.ScrollBar.class::isInstance)
                .map(javafx.scene.control.ScrollBar.class::cast).filter(bar -> bar.getOrientation() == javafx.geometry.Orientation.VERTICAL).findFirst().orElseThrow();
    }

    private String shown() {
        return get(window.paper.plain::getText);
    }

    private static List<Node> all(Node node) {
        List<Node> all = new ArrayList<>(List.of(node));
        if (node instanceof javafx.scene.Parent parent) {
            parent.getChildrenUnmodifiable().forEach(child -> all.addAll(all(child)));
        }
        return all;
    }

    private static List<Text> runs(Window window) {
        return all(window.paper.body).stream().filter(n -> n instanceof Text).map(n -> (Text) n).toList();
    }

    /**
     * For what is only there when the process that reads letters is shut in: so far on macOS. Elsewhere a letter is
     * shown as plain text, with a note that says so and without links to click.
     */
    private static void shutIn() {
        org.junit.Assume.assumeTrue("the reading process cannot be shut in here", Workshop.canBeShutIn());
    }

    private void click(String words) {
        run(() -> runs(window).stream().filter(t -> t.getText().equals(words)).findFirst().orElseThrow().getOnMouseClicked().handle(null));
    }

    // ---- Pictures

    private void picture(String name) {
        if (System.getProperty("trial") != null) {
            picture(name, get(() -> {
                window.stage.getScene().getRoot().applyCss();
                window.stage.getScene().getRoot().layout();
                return window.stage.getScene().snapshot(null);
            }));
        }
    }

    private static void picture(String name, Dialog<?> dialog) {
        if (System.getProperty("trial") == null) {
            return;
        }
        var pane = dialog.getDialogPane();
        pane.getStylesheets().setAll(Window.class.getResource("style.css").toExternalForm());
        if (pane.getScene() == null) {
            new Scene(pane);
        }
        pane.applyCss();
        pane.layout();
        pane.resize(560, pane.prefHeight(560));
        pane.layout();
        picture(name, pane.snapshot(null, null));
    }

    private static void picture(String name, WritableImage image) {
        int w = (int) image.getWidth();
        int h = (int) image.getHeight();
        int[] pixels = new int[w * h];
        image.getPixelReader().getPixels(0, 0, w, h, PixelFormat.getIntArgbInstance(), pixels, 0, w);
        var out = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        out.setRGB(0, 0, w, h, pixels, 0, w);
        try {
            Path to = Path.of(System.getProperty("trial"));
            java.nio.file.Files.createDirectories(to);
            javax.imageio.ImageIO.write(out, "png", to.resolve(name + ".png").toFile());
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    // ---- Trials

    private void mouse(javafx.event.EventType<javafx.scene.input.MouseEvent> type, Text on, boolean atEnd, int clicks, boolean isStill) {
        run(() -> {
            var its = on.localToScene(on.getBoundsInLocal());
            double x = atEnd ? its.getMaxX() - 0.5 : its.getMinX() + 0.5;
            double y = its.getCenterY();
            boolean isDown = type != javafx.scene.input.MouseEvent.MOUSE_RELEASED && type != javafx.scene.input.MouseEvent.MOUSE_CLICKED;
            javafx.event.Event.fireEvent(on, new javafx.scene.input.MouseEvent(type, x, y, x, y, javafx.scene.input.MouseButton.PRIMARY, clicks,
                    false, false, false, false, isDown, false, false, false, false, isStill, null));
        });
    }

    private Text piece(String words) {
        return get(() -> runs(window).stream().filter(t -> t.getText().equals(words)).findFirst().orElseThrow());
    }

    /** What changes elsewhere leaves the list as it is: it is not filled anew with the same letters. */
    @Test
    public void theListIsFilledAnewOnlyWhenItIsAnother() throws Exception {
        letters();
        withAccount();
        select(3);
        int before = get(() -> window.fills);
        post.put("Sent", "From: erika@example.org\nTo: karl@example.org\nSubject: Noch etwas\n\nBis bald.\n", "\\Seen", NOW);
        run(() -> window.desk.refresh());
        until("fetched elsewhere", () -> window.desk.collectors().get(0).shelf().count(window.desk.collectors().get(0).folder("sent").number()) == 2);
        upToDate();
        assertEquals("not filled anew", before, (int) get(() -> window.fills));
        assertEquals(3, (int) get(() -> window.list.getSelectionModel().getSelectedIndex()));
        post.put("INBOX", "From: neu@example.org\nTo: erika@example.org\nSubject: Ganz neu\n\nHallo.\n", "", NOW);
        run(() -> window.desk.refresh());
        until("shown", () -> window.list.getItems().size() == 42);
        assertTrue(get(() -> window.fills) > before);
        assertEquals("what was chosen stays chosen", 4, (int) get(() -> window.list.getSelectionModel().getSelectedIndex()));
    }

    /** A letter that is long in coming shows what is kept of it here meanwhile, and then itself. */
    @Test
    public void whatIsKeptIsShownWhileTheLetterComes() throws Exception {
        letters();
        withAccount();
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        post.slowAt = "(UID BODY.PEEK[])";
        post.slow = slow;
        Window.earlyAfter = 20;
        try {
            run(() -> window.list.getSelectionModel().clearAndSelect(0));
            until("what is kept", () -> window.paper.plain.getText().contains("Guten Tag") && window.paper.getCenter() == window.paper.plain.getParent());
            assertTrue(shown(), shown().contains("zahlbar bis 5. Januar"));
            picture("early");
            slow.countDown();
            idle();
            assertFalse("the letter itself has taken its place", get(() -> window.paper.getCenter() == window.paper.plain.getParent()));
            assertTrue(get(() -> all(window.paper.body).stream().anyMatch(n -> n instanceof Text text && text.getText().contains("Guten Tag"))));
            // and one that is there at once shows nothing before
            select(1);
            assertFalse(get(() -> window.paper.getCenter() == window.paper.plain.getParent()));
        } finally {
            slow.countDown();
            post.slow = null;
            Window.earlyAfter = 400;
        }
    }

    @Test
    public void fromFarBelowOneClickLeadsToTheFirstLetter() throws Exception {
        letters();
        withAccount();
        select(0);
        laidOut();
        assertFalse(get(window.toTop::isVisible));
        run(() -> window.list.scrollTo(30));
        laidOut();
        assertTrue(get(window.toTop::isVisible));
        picture("totop");
        run(window.toTop::fire);
        laidOut();
        assertFalse(get(window.toTop::isVisible));
        assertEquals("what is open stays open", 0, (int) get(() -> window.list.getSelectionModel().getSelectedIndex()));
        // and with the keyboard
        run(() -> window.list.scrollTo(30));
        laidOut();
        assertTrue(get(window.toTop::isVisible));
        boolean isMac = System.getProperty("os.name").startsWith("Mac");
        run(() -> javafx.event.Event.fireEvent(window.list, new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "",
                javafx.scene.input.KeyCode.UP, false, !isMac, false, isMac)));
        laidOut();
        assertFalse(get(window.toTop::isVisible));
    }

    @Test
    public void wordsOfAFormattedLetterAreMarkedAndCopied() throws Exception {
        shutIn();
        letters();
        withAccount();
        select(0);
        laidOut();
        var press = javafx.scene.input.MouseEvent.MOUSE_PRESSED;
        var drag = javafx.scene.input.MouseEvent.MOUSE_DRAGGED;
        var release = javafx.scene.input.MouseEvent.MOUSE_RELEASED;
        var click = javafx.scene.input.MouseEvent.MOUSE_CLICKED;
        // over paragraphs and the cells of a table
        mouse(press, piece("Erika"), false, 1, true);
        assertEquals("", get(window.paper.marking::marked));
        mouse(drag, piece("212 kWh"), true, 1, false);
        mouse(release, piece("212 kWh"), true, 1, false);
        assertEquals("Erika,\nfür Dezember berechnen wir:\nPosten\tMenge\tPreis\nÖkostrom\t212 kWh", get(window.paper.marking::marked));
        picture("marked");
        // and backwards
        mouse(press, piece("212 kWh"), true, 1, true);
        mouse(drag, piece("Ökostrom"), false, 1, false);
        mouse(release, piece("Ökostrom"), false, 1, false);
        assertEquals("Ökostrom\t212 kWh", get(window.paper.marking::marked));
        // a word, a paragraph, everything
        mouse(press, piece("Erika"), false, 2, true);
        assertEquals("Erika", get(window.paper.marking::marked));
        mouse(press, piece("Erika"), false, 3, true);
        assertEquals("Guten Tag Erika,", get(window.paper.marking::marked));
        run(window.paper.marking::all);
        String all = get(window.paper.marking::marked);
        assertTrue(all, all.startsWith("Ihre Rechnung\nGuten Tag Erika,") && all.contains("• zahlbar bis 5. Januar\n") && all.contains("Wann kommt die Rechnung?"));
        // marking the words of a link does not open it, a click asks
        mouse(click, piece("hier"), true, 1, false);
        nextNo();
        mouse(click, piece("hier"), true, 1, true);
        assertEquals(List.of(), browsed);
        // who it is from, to whom and about what as well, and only in one place at a time
        Text from = get(() -> (Text) all(window.paper.from).stream().filter(n -> n instanceof Text).findFirst().orElseThrow());
        mouse(press, from, false, 1, true);
        assertEquals("", get(window.paper.marking::marked));
        mouse(drag, from, true, 1, false);
        mouse(release, from, true, 1, false);
        assertEquals("Stadtwerke <rechnung@stadtwerke.example>", get(window.paper.from.marking::marked));
        run(window.paper.subject.marking::all);
        assertEquals("Ihre Stromrechnung", get(window.paper.subject.marking::marked));
        assertEquals("", get(window.paper.from.marking::marked));
        run(window.paper.people.marking::all);
        assertEquals("An: Erika Musterfrau <erika@example.org>", get(window.paper.people.marking::marked));
        // the next letter begins with nothing marked
        select(1);
        assertEquals("", get(window.paper.marking::marked));
    }

    @Test
    public void lettersAreListedReadAndFound() throws Exception {
        shutIn();
        letters();
        withAccount();
        assertEquals("Posteingang – 41", get(window.count::getText));
        assertEquals("Aktuell", get(window.status::getText));
        assertEquals(List.of("Erika", "Posteingang", "Gesendet", "Projekte / Garten", "Papierkorb"),
                get(() -> all(window)));
        assertEquals(14, (int) get(() -> window.place().unread()));
        select(0);
        assertEquals("Ihre Stromrechnung", get(window.paper.subject::getText));
        assertEquals("Stadtwerke <rechnung@stadtwerke.example>", get(window.paper.from::getText));
        assertTrue(shown(), shown().contains("Ökostrom\t212 kWh\t63,60 €"));
        assertEquals("replies elsewhere, picture not fetched", 2, (int) get(() -> window.paper.notes.getChildren().size()));
        assertEquals(1, (int) get(() -> window.paper.attachments.getChildren().size()));
        assertTrue("the picture", get(() -> all(window.paper.body).stream()
                .anyMatch(n -> n instanceof javafx.scene.image.ImageView v && v.getImage() != null && v.getImage().getWidth() == 320)));
        // the bar of a letter longer than its room is seen, and its room is the same for every letter
        laidOut();
        assertEquals(1.0, get(() -> letterBar().getOpacity()), 0);
        double room = get(() -> window.paper.scroll.getViewportBounds().getWidth());
        assertTrue(room < get(window.paper.scroll::getWidth) - 5);
        select(0);
        assertEquals("Ihre Stromrechnung", get(window.paper.subject::getText));
        picture("letter");
        run(() -> window.dark(true));
        picture("letter-dark");
        run(() -> window.dark(false));

        // a new one arrives while this one is read
        post.put("INBOX", "From: Neu <n@example.org>\nSubject: Eben gekommen\n\nHallo\n", "", Instant.now());
        until("new", () -> window.list.getItems().size() == 42);
        idle();
        assertEquals("Eben gekommen", get(() -> window.list.getItems().get(0).entry().subject()));
        assertEquals("still the same", "Ihre Stromrechnung", get(() -> window.list.getSelectionModel().getSelectedItem().entry().subject()));
        assertEquals("Ihre Stromrechnung", get(window.paper.subject::getText));

        run(() -> window.search.setText("koln"));
        idle();
        assertEquals("1 Treffer", get(window.count::getText));
        select(0);
        assertTrue(get(() -> runs(window).stream().anyMatch(t -> t.getText().equals("Köln") && t.getStyleClass().contains("hit"))));
        run(() -> window.search.setText("rechnung"));
        idle();
        picture("search");
        run(() -> window.search.setText("gibtesnicht"));
        idle();
        assertEquals("0 Treffer", get(window.count::getText));
        run(() -> window.search.clear());
        idle();
        assertEquals("Posteingang – 42", get(window.count::getText));
        assertEquals("read here is read there", "\\Flagged \\Seen", post.box("INBOX").letters.get(41L).flags);
    }

    private static List<String> all(Window window) {
        List<String> names = new ArrayList<>();
        window.places.getRoot().getChildren().forEach(account -> {
            names.add(account.getValue().name());
            account.getChildren().forEach(folder -> names.add(folder.getValue().name()));
        });
        return names;
    }

    /** As on Windows and Linux: text only, but its links can be pressed; the menus stand in the window; a long list can be dragged. */
    @Test
    public void whereNothingIsShutInAndTheMenusAreInTheWindow() throws Exception {
        letters();
        for (int i = 0; i < 600; i++) {
            post.put("INBOX", "From: Karl <karl@example.org>\nTo: erika@example.org\nSubject: Nummer " + i + "\n\nText\n", "\\Seen", NOW.minusSeconds(90_000L + i));
        }
        withAccount();
        run(() -> window.menus.setUseSystemMenuBar(false));
        select(0);
        Letter letter = Workshop.plain(Letter.open(("From: Post <post@example.org>\r\nSubject: Ihr Paket\r\nContent-Type: text/html\r\n\r\n"
                + "<p>Guten Tag,</p><p><a href='https://www.post.example/a'>Hier klicken</a> f&uuml;r mehr.</p>").getBytes(StandardCharsets.US_ASCII)).letter());
        run(() -> {
            window.paper.begin("", "", "", "");
            window.paper.letter(letter, List.of(), false);
        });
        picture("windows");
        assertEquals("a picture for the title bar", List.of(16.0, 32.0, 48.0, 256.0),
                get(() -> Window.icons().stream().map(one -> one.isError() ? 0.0 : one.getWidth()).toList()));
        assertTrue(get(() -> window.paper.links.isVisible()));
        next(dialog -> says(dialog, "www.post.example"));
        click("Hier klicken");
        assertEquals(List.of("https://www.post.example/a"), browsed);
        laidOut();
        var thumb = get(() -> window.stage.getScene().getRoot().lookupAll(".list-view .scroll-bar:vertical > .thumb").stream()
                .map(javafx.scene.layout.Region.class::cast).filter(one -> one.getParent().isVisible() && one.getHeight() > 0).findFirst().orElseThrow());
        assertTrue("can be taken hold of: " + get(thumb::getHeight), get(thumb::getHeight) >= 24);
        assertTrue("as narrow as before: " + get(thumb::getWidth), get(thumb::getWidth) <= 14);
        run(() -> window.dark(true));
        picture("windows-dark");
        run(() -> window.dark(false));
    }

    /** Opened from a menu, a window comes after the menu has closed: else Windows puts the main window before it. */
    @Test
    public void aWindowOpenedFromAMenuWaitsForTheMenu() {
        Stage opened = get(() -> {
            Stage made = new Stage();
            made.setScene(new Scene(new javafx.scene.layout.Pane(), 200, 100));
            Window.inFront(made, true);
            assertFalse("the menu is still there", made.isShowing());
            return made;
        });
        assertTrue(get(opened::isShowing));
        run(() -> {
            Window.inFront(opened, false);
            opened.close();
        });
        run(() -> { });
        assertFalse("what was closed stays closed", get(opened::isShowing));
    }

    /** With the keys as they come: through the window, past the list that is open below the field. */
    @Test
    public void aSuggestionIsChosenWithTheArrows() throws Exception {
        TextField field = get(() -> new TextField());
        Stage stage = get(() -> {
            Stage made = new Stage();
            Scene scene = new Scene(new javafx.scene.layout.VBox(field, new TextField()), 400, 300);
            scene.getStylesheets().add(Window.class.getResource("style.css").toExternalForm());
            made.setScene(scene);
            made.show();
            made.requestFocus();
            field.requestFocus();
            return made;
        });
        try {
            Suggest suggest = get(() -> new Suggest(field, typed -> List.of(new de.schliweb.carrier.core.Address("Anna", "anna@example.org"),
                    new de.schliweb.carrier.core.Address("Karl", "karl@example.org"))));
            run(() -> {
                field.setText("ex");
                field.positionCaret(2);
                suggest.look();
            });
            idleFx();
            press(field, KeyCode.DOWN);
            assertEquals("the first", 0, (int) get(() -> suggest.list.getSelectionModel().getSelectedIndex()));
            press(field, KeyCode.DOWN);
            assertEquals("the second", 1, (int) get(() -> suggest.list.getSelectionModel().getSelectedIndex()));
            if (System.getProperty("trial") != null) {
                picture("suggest", get(() -> suggest.list.getScene().snapshot(null)));
            }
            // and it is to be seen which one, with nothing cut off
            run(() -> {
                suggest.list.applyCss();
                suggest.list.layout();
            });
            assertEquals(List.of("Karl <karl@example.org>"), get(() -> suggest.list.lookupAll(".list-cell").stream()
                    .map(javafx.scene.control.ListCell.class::cast).filter(one -> one.isSelected() && one.getBackground() != null
                            && one.getBackground().getFills().stream().anyMatch(fill -> javafx.scene.paint.Color.web("#2f6fab").equals(fill.getFill())))
                    .map(one -> one.getText()).toList()));
            assertTrue(get(() -> suggest.list.lookupAll(".scroll-bar").stream().noneMatch(Node::isVisible)));
            press(field, KeyCode.UP);
            assertEquals("the first again", 0, (int) get(() -> suggest.list.getSelectionModel().getSelectedIndex()));
            press(field, KeyCode.ENTER);
            assertEquals("Anna <anna@example.org>, ", get(field::getText));
            if (System.getProperty("trial") != null) {
                run(() -> {
                    stage.getScene().getRoot().getStyleClass().add("dark");
                    field.setText("ex");
                    field.positionCaret(2);
                    suggest.look();
                });
                press(field, KeyCode.DOWN);
                picture("suggest-dark", get(() -> suggest.list.getScene().snapshot(null)));
            }
        } finally {
            run(stage::close);
        }
    }

    private static void idleFx() {
        for (int i = 0; i < 3; i++) {
            run(() -> { });
        }
    }

    private static void press(javafx.scene.Node on, KeyCode key) {
        run(() -> javafx.event.Event.fireEvent(on, new javafx.scene.input.KeyEvent(javafx.scene.input.KeyEvent.KEY_PRESSED, "", "", key, false, false, false, false)));
        idleFx();
    }

    @Test
    public void linksAskAndAttachmentsAreMarked() throws Exception {
        shutIn();
        letters();
        withAccount();
        select(0);
        fillers.add(dialog -> {
            picture("link-misleading", dialog);
            assertTrue(all(dialog.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l
                    && l.getText().contains("Vorsicht") && l.getText().contains("evil.example")));
            assertTrue("Return says no", ((Button) dialog.getDialogPane().lookupButton(Dialogs.CANCEL)).isDefaultButton());
            return false;
        });
        click("www.stadtwerke.example");
        assertEquals(List.of(), browsed);
        next(dialog -> assertFalse(all(dialog.getDialogPane().getContent()).stream()
                .anyMatch(n -> n instanceof Label l && l.getText().contains("Vorsicht"))));
        click("hier");
        assertEquals(List.of("https://www.stadtwerke.example/r?n=1"), browsed);

        savedAs = temporary.newFolder("saved");
        run(() -> ((Button) window.paper.attachments.getChildren().get(0)).fire());
        idle();
        Path saved = savedAs.toPath().resolve("Rechnung 12_2026.pdf");
        assertArrayEquals("%PDF nicht wirklich".getBytes(StandardCharsets.UTF_8), java.nio.file.Files.readAllBytes(saved));
        if (System.getProperty("os.name").startsWith("Mac")) {
            Process xattr = new ProcessBuilder("/usr/bin/xattr", "-p", "com.apple.quarantine", saved.toString()).start();
            assertTrue(new String(xattr.getInputStream().readAllBytes(), StandardCharsets.UTF_8).contains("Carrier"));
        }
    }

    @Test
    public void theFirstAccountIsAskedFor() throws Exception {
        letters();
        AtomicReference<Dialog<?>> account = new AtomicReference<>();
        nextAccount(account, "falsch");
        start();
        // the certificate is asked about first, then the server says no to the password
        AtomicReference<String> said = new AtomicReference<>("");
        fillers.add(dialog -> {
            picture("certificate", dialog);
            said.set(((Label) all(dialog.getDialogPane().getContent()).stream().filter(n -> n instanceof Label).findFirst().orElseThrow()).getText());
            return true;
        });
        until("dialog", () -> account.get() != null);
        until("an empty window says why and offers the way on", () -> get(() -> window.first.isVisible()));
        until("refused", () -> label(account.get(), "said").getText().contains("lehnt"));
        assertTrue(said.get(), said.get().contains("bürgt niemand"));
        picture2("account", account.get());
        // the dialog is still there: another password, and another look at the certificate
        next(dialog -> { });
        run(() -> {
            field(account.get(), "password").setText(Post.PASSWORD);
            connect(account.get());
        });
        until("let in", () -> account.get().getResult() != null);
        Dialogs.Filled filled = (Dialogs.Filled) account.get().getResult();
        assertEquals(post.fingerprint(), filled.account().pin());
        assertEquals("Mein Konto", filled.account().name());
        assertNull("nothing is kept before", get(() -> window.place()));
        run(() -> {
            try {
                window.desk.put(filled.account(), filled.password());
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        upToDate();
        for (String file : List.of("accounts.properties")) {
            String kept = java.nio.file.Files.readString(data.resolve(file));
            assertFalse(kept, kept.contains("gehe"));
        }
        start();
        upToDate();
        assertEquals("Posteingang – 41", get(window.count::getText));
    }

    private static void picture2(String name, Dialog<?> dialog) {
        run(() -> picture(name, dialog));
    }

    /** Whoever gives the address need not know the names of the servers. */
    @Test
    public void theServersOfAnAddressAreFound() throws Exception {
        letters();
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        Dialogs.finder = address -> {
            asked.add(address);
            return address.endsWith("@example.org")
                    ? new de.schliweb.carrier.core.Setup.Found("localhost", post.port(), Post.USER, "localhost", office.port(), true) : null;
        };
        AtomicReference<Dialog<?>> account = new AtomicReference<>();
        fillers.add(dialog -> {
            field(dialog, "address").setText("erika@nirgends.example");
            field(dialog, "address").getOnAction().handle(new javafx.event.ActionEvent());
            account.set(dialog);
            return false;
        });
        start();
        until("dialog", () -> account.get() != null);
        until("nothing found is said", () -> get(() -> label(account.get(), "said").getText()).contains("nennt keinen Server"));
        assertEquals("", get(() -> field(account.get(), "host").getText()));
        run(() -> {
            field(account.get(), "address").setText(" erika@example.org ");
            field(account.get(), "address").getOnAction().handle(new javafx.event.ActionEvent());
        });
        until("found", () -> get(() -> field(account.get(), "host").getText()).equals("localhost"));
        assertEquals(String.valueOf(post.port()), get(() -> field(account.get(), "port").getText()));
        assertEquals(Post.USER, get(() -> field(account.get(), "user").getText()));
        assertTrue(get(() -> label(account.get(), "said").getText()).contains("example.org nennt diesen Server"));
        picture2("account-found", account.get());
        // asking again changes nothing, and what the user has written stays
        run(() -> {
            field(account.get(), "host").setText("anders.example.org");
            field(account.get(), "address").getOnAction().handle(new javafx.event.ActionEvent());
        });
        assertEquals(List.of("erika@nirgends.example", "erika@example.org"), asked);
        next(dialog -> { }); // the certificate
        run(() -> {
            field(account.get(), "host").setText("localhost");
            field(account.get(), "password").setText(Post.PASSWORD);
            connect(account.get());
        });
        until("let in", () -> account.get().getResult() != null);
        Dialogs.Filled filled = (Dialogs.Filled) account.get().getResult();
        assertEquals(Post.USER, filled.account().name());
        assertEquals("localhost", filled.account().host());
    }

    /** Who reads from a server chosen by hand sends over that one, whatever the domain of the address names. */
    @Test
    public void aServerChosenByHandIsNotReplacedForSending() throws Exception {
        List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
        Dialogs.finder = address -> {
            asked.add(address);
            return new de.schliweb.carrier.core.Setup.Found(address.endsWith("@example.org") ? "imap.example.org" : "localhost", 993, address,
                    "smtp.example.org", 465, true);
        };
        letters();
        withAccount();
        AtomicReference<Dialog<?>> sender = new AtomicReference<>();
        fillers.add(dialog -> {
            field(dialog, "address").setText("erika@example.org"); // its domain names imap.example.org, the account is at localhost
            field(dialog, "address").getOnAction().handle(new javafx.event.ActionEvent());
            sender.set(dialog);
            return false;
        });
        run(window.write::fire);
        until("asked", () -> sender.get() != null && asked.contains("erika@example.org"));
        until("answered", () -> get(() -> label(sender.get(), "said").getText()).isEmpty());
        idle();
        assertEquals("localhost", get(() -> field(sender.get(), "host").getText()));
        assertEquals("nothing is said of a server that is not taken", "", get(() -> label(sender.get(), "said").getText()));
        // the domain's own server: then what it says about sending holds
        run(() -> {
            field(sender.get(), "address").setText("erika@example.com");
            field(sender.get(), "address").getOnAction().handle(new javafx.event.ActionEvent());
        });
        until("taken", () -> get(() -> field(sender.get(), "host").getText()).equals("smtp.example.org"));
        assertTrue(get(() -> label(sender.get(), "said").getText()).contains("example.com nennt diesen Server"));
    }

    private void nextAccount(AtomicReference<Dialog<?>> to, String password) {
        fillers.add(dialog -> {
            field(dialog, "name").setText("Mein Konto");
            field(dialog, "host").setText("localhost");
            field(dialog, "port").setText(String.valueOf(post.port()));
            field(dialog, "user").setText(Post.USER);
            connect(dialog);
            assertTrue(label(dialog, "said").getText().contains("gebraucht"));
            field(dialog, "password").setText(password);
            connect(dialog);
            to.set(dialog);
            return false;
        });
    }

    private static TextField field(Dialog<?> dialog, String id) {
        return (TextField) find(dialog, id);
    }

    private static Label label(Dialog<?> dialog, String id) {
        return (Label) find(dialog, id);
    }

    private static Node find(Dialog<?> dialog, String id) {
        return all(dialog.getDialogPane().getContent()).stream().filter(n -> id.equals(n.getId())).findFirst().orElseThrow();
    }

    private static void connect(Dialog<?> dialog) {
        dialog.getDialogPane().getButtonTypes().stream().filter(b -> b.getButtonData() == ButtonBar.ButtonData.OK_DONE)
                .forEach(b -> ((Button) dialog.getDialogPane().lookupButton(b)).fire());
    }

    @Test
    public void withoutTheServerWhatIsHereCanBeRead() throws Exception {
        letters();
        withAccount();
        select(0);
        int port = post.port();
        post.close();
        until("offline", () -> window.status.getText().contains("Keine Verbindung"));
        select(1);
        assertTrue(shown(), shown().contains("hier kommt der Rundbrief 40"));
        assertTrue(get(() -> ((Label) window.paper.notes.getChildren().get(0)).getText().contains("Suchspeicher")));
        picture("offline");
        select(0);
        assertTrue("opened before", shown().contains("Ökostrom"));
        start();
        idle();
        until("listed", () -> window.list.getItems().size() == 41);
        assertNotNull(port);
    }

    @Test
    public void aChangedPasswordOrCertificateIsAskedFor() throws Exception {
        letters();
        withAccount();
        String id = window.desk.collectors().get(0).account().id();
        run(() -> window.close());
        window = null;
        secrets.put("password:" + id, "alt");
        start();
        until("bar", () -> window.bars.getChildren().size() == 1);
        nextNo();
        run(() -> bar().fire());
        next(dialog -> field(dialog, "password").setText(Post.PASSWORD));
        run(() -> bar().fire());
        until("in again", () -> window.bars.getChildren().isEmpty());
        upToDate();
        assertTrue(secrets.get("password:" + id).endsWith("\n" + Post.PASSWORD));

        run(() -> window.close());
        window = null;
        Path file = data.resolve("accounts.properties");
        String kept = java.nio.file.Files.readString(file);
        java.nio.file.Files.writeString(file, kept.replaceAll("0.pin=..", "0.pin=" + (post.fingerprint().startsWith("AA") ? "BB" : "AA")));
        post.commands.clear();
        start();
        until("bar", () -> bars().stream().anyMatch(bar -> bar.contains("außerhalb von Carrier geändert")));
        picture("changed-elsewhere");
        idle();
        assertTrue(post.commands.toString(), post.commands.stream().noneMatch(c -> c.contains("LOGIN") || c.contains("AUTHENTICATE")));
        next(dialog -> field(dialog, "password").setText(Post.PASSWORD));
        run(() -> bar().fire());
        until("asked about again", () -> window.desk.collectors().get(0).state().doing() == Doing.UNKNOWN_CERTIFICATE && !window.bars.getChildren().isEmpty());
        picture("certificate-bar");
        next(dialog -> picture("certificate-changed", dialog));
        run(() -> bar().fire());
        until("in again", () -> window.bars.getChildren().isEmpty());
        upToDate();
    }

    private Button bar() {
        return (Button) all(window.bars).stream().filter(n -> n instanceof Button).findFirst().orElseThrow();
    }

    @Test
    public void anAccountGoesWithEverythingOfIt() throws Exception {
        letters();
        withAccount();
        select(0);
        String id = window.desk.collectors().get(0).account().id();
        assertTrue(java.nio.file.Files.exists(data.resolve("accounts").resolve(id)));
        run(() -> {
            try {
                window.desk.remove(id);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        assertFalse(java.nio.file.Files.exists(data.resolve("accounts").resolve(id)));
        assertNull(secrets.get("password:" + id));
        assertEquals("the server keeps all", 41, post.box("INBOX").letters.size());
    }

    // ---- Writing

    private void setUp(Dialog<?> dialog, String address) {
        assertEquals("localhost", field(dialog, "host").getText());
        assertEquals("465", field(dialog, "port").getText());
        field(dialog, "name").setText("Erika Müller");
        field(dialog, "address").setText(address);
        field(dialog, "port").setText(String.valueOf(office.port()));
    }

    /** The dialog checks with the server, which takes a while; here in one go. */
    private void withSender() throws Exception {
        letters();
        withAccount();
        run(() -> {
            Account a = window.desk.collectors().get(0).account();
            try {
                window.desk.put(a.withSender(new Account.Sender("Erika Müller", "erika@example.org", "localhost", office.port(), a.pin())), null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
    }

    private Writing writing() {
        until("a window for writing", () -> !writings.isEmpty());
        return writings.get(writings.size() - 1);
    }

    private void picture(String name, Writing writing) {
        if (System.getProperty("trial") != null) {
            picture(name, get(() -> writing.stage.getScene().snapshot(null)));
        }
    }

    private void sent(int count) {
        until("sent", () -> office.taken.size() == count || writing().status.getStyleClass().contains("warning"));
        assertEquals(get(writing().status::getText), count, office.taken.size());
    }

    @Test
    public void sendingIsSetUpAndChecked() throws Exception {
        letters();
        withAccount();
        AtomicReference<Dialog<?>> dialog = new AtomicReference<>();
        fillers.add(asked -> {
            setUp(asked, "erika@example");
            field(asked, "address").setText("keine Adresse");
            connect(asked);
            assertTrue(label(asked, "said").getText().contains("vollständige"));
            field(asked, "address").setText("erika@example.org");
            connect(asked);
            dialog.set(asked);
            return false;
        });
        next(asked -> assertTrue(all(asked.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("bürgt niemand"))));
        run(window.write::fire);
        until("let in", () -> dialog.get().getResult() != null);
        picture2("sender", dialog.get());
        Account known = ((Dialogs.Sending) dialog.get().getResult()).account();
        assertNull("the login for reading", ((Dialogs.Sending) dialog.get().getResult()).password());
        assertEquals(post.fingerprint(), known.sender().pin());
        assertEquals("nothing is sent for that", 0, office.taken.size());
        assertEquals(0, writings.size());
        run(() -> {
            try {
                window.desk.put(known, null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        start();
        upToDate();
        assertEquals("kept", known.sender(), window.desk.collectors().get(0).account().sender());
    }

    /** A server for sending may know its users by another name and password. */
    @Test
    public void sendingMayHaveALoginOfItsOwn() throws Exception {
        office.letsIn = "versand";
        office.withPassword = "geheim für den Versand";
        letters();
        withAccount();
        AtomicReference<Dialog<?>> dialog = new AtomicReference<>();
        fillers.add(asked -> {
            setUp(asked, "erika@example.org");
            assertTrue("as long as there is no name, there is no password to give", find(asked, "senderpassword").isDisabled());
            field(asked, "senderuser").setText("versand");
            connect(asked);
            assertTrue(label(asked, "said").getText(), label(asked, "said").getText().contains("Kennwort gebraucht"));
            field(asked, "senderpassword").setText(office.withPassword);
            connect(asked);
            dialog.set(asked);
            return false;
        });
        next(asked -> { }); // the certificate
        run(window.write::fire);
        until("let in", () -> dialog.get().getResult() != null);
        picture2("sender-login", dialog.get());
        Dialogs.Sending sending = (Dialogs.Sending) dialog.get().getResult();
        assertEquals("versand", sending.account().sender().user());
        run(() -> {
            try {
                window.desk.put(sending.account(), null, sending.password());
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        String kept = java.nio.file.Files.readString(data.resolve("accounts.properties"));
        assertTrue(kept, kept.contains("sender.user=versand"));
        assertFalse(kept, kept.contains("geheim"));
        start(); // it is kept, with the password
        upToDate();
        Account known = window.desk.collectors().get(0).account();
        assertEquals(sending.account().sender(), known.sender());
        window.desk.checkSender(known);
        run(window.write::fire);
        Writing writing = writing();
        run(() -> {
            writing.to.setText("b@example.org");
            writing.subject.setText("Mit eigenem Zugang");
            writing.send.fire();
        });
        sent(1);
        until("kept", () -> post.box("Sent").letters.size() == 2); // the copy is on its way until then
        // without the name it is the login for reading again, which this server does not know
        Account plain = known.withSender(new Account.Sender("Erika Müller", "erika@example.org", "localhost", office.port(), known.sender().pin()));
        run(() -> {
            try {
                window.desk.put(plain, null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        org.junit.Assert.assertThrows(java.io.IOException.class, () -> window.desk.checkSender(plain));
        // and the name alone does not bring the password back
        org.junit.Assert.assertThrows(java.io.IOException.class, () -> window.desk.checkSender(known));
    }

    /** Who has several addresses chooses the one to write from, and answers from the one that was written to. */
    @Test
    public void aLetterIsWrittenFromOneOfSeveralAddresses() throws Exception {
        letters();
        withAccount();
        AtomicReference<Dialog<?>> dialog = new AtomicReference<>();
        fillers.add(asked -> {
            setUp(asked, "erika@example.org");
            field(asked, "senderothers").setText("verein@example.org, keine Adresse");
            connect(asked);
            assertTrue(label(asked, "said").getText(), label(asked, "said").getText().contains("weiteren Adressen"));
            field(asked, "senderothers").setText("verein@example.org; ERIKA@example.org  e.mueller@example.net");
            connect(asked);
            dialog.set(asked);
            return false;
        });
        next(asked -> { }); // the certificate
        run(window.write::fire);
        until("let in", () -> dialog.get().getResult() != null);
        Dialogs.Sending sending = (Dialogs.Sending) dialog.get().getResult();
        assertEquals(List.of("verein@example.org", "e.mueller@example.net"), sending.account().sender().others());
        run(() -> {
            try {
                window.desk.put(sending.account(), null, null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        start(); // kept
        upToDate();
        assertEquals(sending.account().sender(), window.desk.collectors().get(0).account().sender());
        post.put("INBOX", "From: Karl <karl@example.org>\nTo: b@example.org, Verein@example.org\nCc: erika@example.org\nSubject: An den Verein\n\nHallo", "", Instant.now());
        run(() -> window.desk.refresh());
        until("there", () -> get(() -> window.list.getItems().stream().anyMatch(one -> one.entry().subject().equals("An den Verein"))));
        idle();
        select(0);
        run(() -> window.paper.answerAll.fire());
        Writing answer = writing();
        @SuppressWarnings("unchecked")
        javafx.scene.control.ChoiceBox<de.schliweb.carrier.core.Address> from = (javafx.scene.control.ChoiceBox<de.schliweb.carrier.core.Address>) get(() -> answer.stage.getScene().lookup("#from"));
        assertEquals("the address that was written to", "verein@example.org", get(() -> from.getValue().address()));
        assertEquals(3, (int) get(() -> from.getItems().size()));
        assertEquals("b@example.org", get(answer.cc::getText));
        picture("from", answer);
        run(() -> {
            from.setValue(from.getItems().get(2));
            answer.send.fire();
        });
        sent(1);
        until("kept", () -> post.box("Sent").letters.size() == 2); // the copy is on its way until then
        assertEquals("e.mueller@example.net", office.taken.get(0).from());
        assertTrue(new String(office.taken.get(0).raw(), StandardCharsets.UTF_8).contains("<e.mueller@example.net>"));
    }

    /** Who has several mailboxes sees what has come in one list, and each letter stays what it is in its own. */
    @Test
    public void theInboxesOfAllAccountsAreOneList() throws Exception {
        try (Post other = new Post()) {
            Instant now = Instant.now();
            post.put("INBOX", "From: a@example.org\nSubject: Erste bei Erika\n\nx", "", now.minusSeconds(300));
            post.put("INBOX", "From: a@example.org\nSubject: Dritte bei Erika\n\nx", "", now.minusSeconds(100));
            post.put("Archiv", "From: a@example.org\nSubject: Abgelegt\n\nx", "", now.minusSeconds(50));
            other.put("INBOX", "From: b@example.org\nSubject: Zweite im Verein\n\nx", "", now.minusSeconds(200));
            other.put("INBOX", "From: b@example.org\nSubject: Vierte im Verein\n\nx", "\\Seen", now.minusSeconds(10));
            try (Desk desk = new Desk(data, secrets, new Desk.Listener() {
                @Override
                public void changed(String account) {}

                @Override
                public void state(String account, de.schliweb.carrier.core.Collector.State state) {}
            })) {
                Account a = post.account();
                desk.put(new Account(Desk.newId(), "Erika", a.host(), a.port(), a.user(), a.pin()), Post.PASSWORD);
                Account b = other.account();
                desk.put(new Account(Desk.newId(), "Verein", b.host(), b.port(), b.user(), b.pin()), Post.PASSWORD);
            }
            start();
            upToDate();
            Window.Place all = get(() -> window.places.getRoot().getChildren().get(0).getValue());
            assertTrue(all.isAll());
            assertEquals("Alle Posteingänge", all.name());
            assertEquals("what is unread in both", 3, all.unread());
            assertEquals("it is what is shown first", all, get(() -> window.place()));
            until("listed", () -> get(() -> window.list.getItems().size()) == 4);
            assertEquals(List.of("Vierte im Verein", "Dritte bei Erika", "Zweite im Verein", "Erste bei Erika"),
                    get(() -> window.list.getItems().stream().map(one -> one.entry().subject()).toList()));
            assertEquals(List.of("Verein", "Erika", "Verein", "Erika"),
                    get(() -> window.list.getItems().stream().map(one -> one.collector().account().name()).toList()));
            assertEquals("Alle Posteingänge – 4", get(() -> window.count.getText()));
            assertFalse("it is no folder to move letters to", get(() -> window.canDrop(all)));
            picture("all-inboxes");
            // reading marks the letter in its own mailbox
            select(2);
            until("read there", () -> other.box("INBOX").letters.values().stream().allMatch(one -> one.flags.contains("\\Seen")));
            until("counted", () -> get(() -> window.places.getRoot().getChildren().get(0).getValue().unread()) == 2);
            // a new letter in either of them comes into the list
            other.put("INBOX", "From: c@example.org\nSubject: Neu im Verein\n\nx", "", Instant.now());
            run(() -> window.desk.refresh());
            until("there", () -> get(() -> window.list.getItems().size()) == 5);
            assertEquals("Neu im Verein", get(() -> window.list.getItems().get(0).entry().subject()));
            assertEquals("what was read is still chosen", "Zweite im Verein", get(() -> window.list.getSelectionModel().getSelectedItem().entry().subject()));
        }
    }

    /** Sent with the cursor still where the address stands: the key is fetched all the same. Of a domain only what it said is said. */
    @Test
    public void theKeyIsLookedForWhenSending() throws Exception {
        withSender();
        post.box("Sent", "\\Sent");
        window.desk.keepOwnKey(resource("erika-secret.asc").getBytes(StandardCharsets.US_ASCII), "geheim-12345");
        byte[] theirs = resource("fremd-public.asc").getBytes(StandardCharsets.US_ASCII);
        List<String> askedOf = new java.util.concurrent.CopyOnWriteArrayList<>();
        window.desk.setWeb(where -> {
            askedOf.add(where.getHost());
            if (where.getHost().endsWith("weg.example")) {
                throw new java.net.ConnectException("away");
            }
            return theirs;
        });
        run(window.write::fire);
        Writing letter = writing();
        until("can be encrypted", () -> letter.encrypt.isVisible());
        run(() -> {
            letter.isTyping = field -> field == letter.to;
            letter.subject.setText("Geheim");
            letter.to.setText("fre");
            letter.encrypt.setSelected(true);
            letter.cc.setText("hal");
        });
        run(() -> letter.keep(false));
        letter.looked();
        assertEquals("nothing is missed before it is written", "", get(letter.sealed::getText));
        run(() -> letter.cc.setText(""));
        run(() -> letter.to.setText("fremd@weg.example"));
        run(() -> letter.keep(false));
        letter.looked();
        assertEquals("", get(letter.sealed::getText));
        assertEquals("not for every letter of it", List.of(), askedOf);
        run(letter.send::fire);
        until("not sent", () -> get(letter.status::getText).contains("war nicht zu erreichen"));
        assertEquals(List.of("openpgpkey.weg.example"), askedOf);
        // on to the next field for addresses: the one before is written
        run(() -> {
            letter.isTyping = field -> field == letter.cc;
            letter.to.setText("anders@weg.example");
            letter.keep(false);
        });
        until("asked", () -> get(letter.sealed::getText).contains("anders@weg.example"));
        run(() -> {
            letter.isTyping = field -> field == letter.to;
            letter.to.setText("fremd@example.org");
        });
        run(letter.send::fire);
        sent(1);
        assertTrue(new String(office.taken.get(0).raw(), StandardCharsets.US_ASCII).contains("Content-Type: multipart/encrypted"));
        until("kept", () -> post.box("Sent").letters.size() == 2); // else the server goes first, and the next test is asked about it
        until("done", () -> !letter.stage.isShowing());
    }

    /** A new letter may come from any account; the address chosen decides whose server, copy, draft and signature it is. */
    @Test
    public void aLetterIsWrittenFromTheAccountChosen() throws Exception {
        try (Post other = new Post()) {
            post.put("INBOX", "From: a@example.org\nTo: erika@example.org\nSubject: Bei Erika\n\nx", "\\Seen", Instant.now().minusSeconds(100));
            other.put("INBOX", "From: b@example.org\nTo: verein@example.net\nSubject: Im Verein\n\nx", "\\Seen", Instant.now());
            post.box("Sent", "\\Sent");
            other.box("Sent", "\\Sent");
            String club = Desk.newId();
            try (Desk desk = new Desk(data, secrets, new Desk.Listener() {
                @Override
                public void changed(String account) {}

                @Override
                public void state(String account, de.schliweb.carrier.core.Collector.State state) {}
            })) {
                Account a = post.account();
                desk.put(new Account(Desk.newId(), "Erika", a.host(), a.port(), a.user(), a.pin()).withSender(
                        new Account.Sender("Erika Müller", "erika@example.org", "localhost", office.port(), a.pin(), "Erika")), Post.PASSWORD);
                Account b = other.account();
                desk.put(new Account(club, "Verein", b.host(), b.port(), b.user(), b.pin()).withSender(
                        new Account.Sender("Der Verein", "verein@example.net", "localhost", office.port(), a.pin(), "Der Vorstand")), Post.PASSWORD);
            }
            start();
            upToDate();
            until("listed", () -> get(() -> window.list.getItems().size()) == 2);
            run(window.write::fire);
            Writing letter = writing();
            javafx.scene.control.ChoiceBox<de.schliweb.carrier.core.Address> from = from(letter);
            assertEquals("the first is the usual one", "erika@example.org", get(() -> from.getValue().address()));
            assertEquals(2, (int) get(() -> from.getItems().size()));
            run(() -> {
                letter.text.insertText(0, "Hallo");
                letter.to.setText("karl@example.org");
                letter.subject.setText("Vom Verein");
                from.setValue(from.getItems().get(1));
            });
            assertEquals("Hallo\n\n-- \nDer Vorstand\n", get(letter.text::getText));
            assertNull(get(() -> letter.keep(false)).get());
            assertEquals("the draft is the other account's", club, window.desk.drafts().all().get(0).account());
            assertTrue(window.desk.drafts().all().get(0).id().endsWith("@example.net>"));
            picture("from-accounts", letter);
            run(letter.send::fire);
            sent(1);
            until("kept", () -> other.box("Sent").letters.size() == 1);
            assertEquals(0, post.box("Sent").letters.size());
            assertEquals("verein@example.net", office.taken.get(0).from());
            String raw = new String(office.taken.get(0).raw(), StandardCharsets.UTF_8);
            assertFalse("nothing of the other account", raw.contains("example.org>\r\nTo") || raw.toLowerCase(java.util.Locale.ROOT).contains("erika"));
            assertTrue(raw, java.util.regex.Pattern.compile("(?i)message-id: <[^>]*@example\\.net>").matcher(raw).find());

            // the usual account is another one, and that is kept
            run(() -> item("Verein", "Standardkonto für neue Mails").fire());
            until("chosen", () -> get(() -> ((javafx.scene.control.CheckMenuItem) item("Verein", "Standardkonto für neue Mails")).isSelected()));
            assertFalse(get(() -> ((javafx.scene.control.CheckMenuItem) item("Erika", "Standardkonto für neue Mails")).isSelected()));
            start();
            upToDate();
            until("listed", () -> get(() -> window.list.getItems().size()) == 2);
            writings.clear();
            run(window.write::fire);
            assertEquals("verein@example.net", get(() -> from(writing()).getValue().address()));
            // in the folder of an account it is that one
            writings.clear();
            run(() -> window.places.getSelectionModel().select(window.places.getRoot().getChildren().stream()
                    .filter(one -> one.getValue().name().equals("Erika")).findFirst().orElseThrow().getChildren().get(0)));
            idle();
            run(window.write::fire);
            assertEquals("erika@example.org", get(() -> from(writing()).getValue().address()));
            // and an answer comes from the account the letter is in, without a choice
            writings.clear();
            until("one mailbox", () -> get(() -> window.list.getItems().size()) == 1);
            select(0);
            run(() -> window.paper.answer.fire());
            assertNull(from(writing()));
            assertTrue(get(() -> writing().text.getText()).contains("Erika"));
        }
    }

    @SuppressWarnings("unchecked")
    private static javafx.scene.control.ChoiceBox<de.schliweb.carrier.core.Address> from(Writing letter) {
        return (javafx.scene.control.ChoiceBox<de.schliweb.carrier.core.Address>) get(() -> letter.stage.getScene().lookup("#from"));
    }

    private javafx.scene.control.MenuItem item(String account, String name) {
        return window.accounts.getItems().stream().filter(one -> account.equals(one.getText())).map(one -> (javafx.scene.control.Menu) one)
                .flatMap(one -> one.getItems().stream()).filter(one -> name.equals(one.getText())).findFirst().orElseThrow();
    }

    /** The list is shown in the order chosen above it, and that is kept. */
    @Test
    public void theListIsShownInTheOrderChosen() throws Exception {
        Instant now = Instant.now();
        post.put("INBOX", "From: Zoe <zoe@example.org>\nSubject: Re: Angebot\n\n" + "x".repeat(500), "", now.minusSeconds(400));
        post.put("INBOX", "From: \"Ärger, Anton\" <anton@example.org>\nSubject: zebra\n\nx", "", now.minusSeconds(300));
        post.put("INBOX", "From: bernd@example.org\nSubject: Angebot\n\n" + "x".repeat(9000), "", now.minusSeconds(200));
        post.put("INBOX", "From: anna <anna@example.org>\nSubject: Österreich\n\nx", "", now.minusSeconds(100));
        withAccount();
        java.util.function.Supplier<List<String>> subjects = () -> get(() -> window.list.getItems().stream().map(one -> one.entry().subject()).toList());
        until("listed", () -> subjects.get().size() == 4);
        assertEquals(List.of("Österreich", "Angebot", "zebra", "Re: Angebot"), subjects.get());
        assertEquals(5, (int) get(() -> window.order.getItems().size()));
        run(() -> window.order.getItems().get(2).fire());
        until("by sender", () -> subjects.get().equals(List.of("Österreich", "zebra", "Angebot", "Re: Angebot")));
        picture("order");
        run(() -> window.order.getItems().get(3).fire());
        until("by subject", () -> subjects.get().equals(List.of("Angebot", "Re: Angebot", "Österreich", "zebra")));
        run(() -> window.order.getItems().get(4).fire());
        until("the largest first", () -> subjects.get().equals(List.of("Angebot", "Re: Angebot", "zebra", "Österreich"))); // not the order before: that would be found at once
        run(() -> window.order.getItems().get(1).fire());
        until("the oldest first", () -> subjects.get().equals(List.of("Re: Angebot", "zebra", "Angebot", "Österreich")));
        // a new letter comes where it belongs in this order, and the search keeps to it
        post.put("INBOX", "From: c@example.org\nSubject: Neu\n\nx", "", Instant.now());
        run(() -> window.desk.refresh());
        until("at the end", () -> subjects.get().size() == 5 && subjects.get().get(4).equals("Neu"));
        run(() -> window.search.setText("angebot"));
        until("found", () -> subjects.get().equals(List.of("Re: Angebot", "Angebot")));
        run(() -> window.search.setText(""));
        idle();
        start(); // kept
        upToDate();
        until("as before", () -> subjects.get().size() == 5 && subjects.get().get(4).equals("Neu"));
        assertTrue(get(() -> ((javafx.scene.control.RadioMenuItem) window.order.getItems().get(1)).isSelected()));
        String kept = java.nio.file.Files.readString(data.resolve("settings.properties"));
        assertTrue(kept, kept.contains("order=oldest"));
    }

    private static String resource(String name) throws Exception {
        try (var in = WindowTrial.class.getResourceAsStream("/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private File keyFile(String name) throws Exception {
        Path file = temporary.newFile(name).toPath();
        java.nio.file.Files.writeString(file, resource(name));
        return file.toFile();
    }

    private List<String> notes() {
        return get(() -> window.paper.notes.getChildren().stream().map(n -> ((Label) n).getText()).toList());
    }

    private static String encrypted(String from, String message) throws Exception {
        return "From: " + from + "\r\nTo: Erika Musterfrau <erika@example.org>\r\nSubject: ...\r\n"
                + "Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\"; boundary=\"b\"\r\n\r\n"
                + "--b\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n"
                + "--b\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n\r\n" + resource(message) + "\r\n--b--\r\n";
    }

    private static String signed(String from, String subject) throws Exception {
        return "From: " + from + "\r\nTo: Erika Musterfrau <erika@example.org>\r\nSubject: " + subject + "\r\n"
                + "Content-Type: multipart/signed; micalg=pgp-sha512; protocol=\"application/pgp-signature\"; boundary=\"s\"\r\n\r\n"
                + "--s\r\n" + resource("signed-body.txt") + "\r\n--s\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n\r\n"
                + resource("signed-body.asc") + "\r\n--s--\r\n";
    }

    /** With keys and messages GnuPG made: from the menu to what the letter says about itself, and to the answer. */
    @Test
    public void encryptedAndSignedLettersSayWhatTheyAre() throws Exception {
        shutIn();
        // what Karl wrote, sent on by somebody else as a letter of their own
        post.put("INBOX", encrypted("Mallory <mallory@evil.example>", "to-erika-signed.asc"), "\\Seen", NOW.minus(5, ChronoUnit.MINUTES));
        post.put("INBOX", encrypted("Karl Beispiel <karl@example.org>", "to-erika-old.asc"), "\\Seen", NOW.minus(4, ChronoUnit.MINUTES));
        post.put("INBOX", signed("Chef <chef@example.org>", "Bitte sofort \u00fcberweisen"), "\\Seen", NOW.minus(3, ChronoUnit.MINUTES));
        post.put("INBOX", signed("Karl Beispiel <karl@example.org>", "Signiert"), "\\Seen", NOW.minus(2, ChronoUnit.MINUTES));
        post.put("INBOX", encrypted("Karl Beispiel <karl@example.org>", "to-erika-signed.asc"), "\\Seen", NOW.minus(1, ChronoUnit.MINUTES));
        withSender();
        select(0);
        assertEquals(1, notes().size());
        assertTrue(notes().toString(), notes().get(0).contains("kein Schl\u00fcssel eingerichtet"));
        assertFalse("nothing of it is readable", shownText().contains("Geheim"));
        picture("pgp-closed");
        select(1);
        assertTrue(notes().toString(), notes().get(0).contains("Gepr\u00fcft wurde das nicht"));
        assertTrue(shownText(), shownText().contains("Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));

        // The keys come in through the dialog; the password is asked because the first try without one fails.
        File own = keyFile("erika-secret.asc");
        File other = keyFile("karl-public.asc");
        File none = keyFile("signed-body.txt");
        File second = keyFile("anna-secret.asc");
        AtomicReference<String> said = new AtomicReference<>();
        next(dialog -> {
            assertTrue(all(dialog.getDialogPane()).stream().anyMatch(n -> n instanceof Label l && l.getText().startsWith("Keiner.")));
            picked = none;
            ((Button) find(dialog, "keys-own")).fire();
            assertTrue(label(dialog, "keys-said").getText(), label(dialog, "keys-said").getText().contains("kein OpenPGP-Schl\u00fcssel"));
            picked = own;
            nextNo();
            ((Button) find(dialog, "keys-own")).fire();
            assertTrue(label(dialog, "keys-said").getText(), label(dialog, "keys-said").getText().contains("Ohne sein Kennwort"));
            next(password -> {
                picture("pgp-password", password);
                ((TextField) find(password, "key-password")).setText("falsch");
            });
            next(password -> ((TextField) find(password, "key-password")).setText("geheim-12345"));
            ((Button) find(dialog, "keys-own")).fire();
            said.set(label(dialog, "keys-said").getText());
            picked = second; // another address has its own key; this one has no password
            assertEquals("Weiteren eigenen Schl\u00fcssel aus Datei einlesen \u2026", ((Button) find(dialog, "keys-own")).getText());
            ((Button) find(dialog, "keys-own")).fire();
            assertTrue(all(dialog.getDialogPane()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("anna@example.org")));
            picked = own;
            ((Button) find(dialog, "keys-others")).fire();
            assertTrue(label(dialog, "keys-said").getText(), label(dialog, "keys-said").getText().contains("privaten Schl\u00fcssel"));
            // whom the key names is asked about first: from then on it is their key
            picked = other;
            nextNo();
            ((Button) find(dialog, "keys-others")).fire();
            assertTrue("not taken without a yes", all(dialog.getDialogPane()).stream().noneMatch(n -> n instanceof Label l && l.getText().contains("karl@example.org")));
            next(asked -> {
                assertTrue(label(asked, "keys-take-for").getText(), label(asked, "keys-take-for").getText().contains("der Schl\u00fcssel von: karl@example.org."));
                assertTrue(all(asked.getDialogPane()).stream().anyMatch(n -> n instanceof Label l && l.getText().equals("4111 243B 1552 EAAD 016B 4BE9 346C 8811 CB0B 47C0")));
                picture("pgp-take", asked);
            });
            ((Button) find(dialog, "keys-others")).fire();
            List<String> lines = all(dialog.getDialogPane()).stream().filter(n -> n instanceof Label).map(n -> ((Label) n).getText()).toList();
            assertTrue(lines.toString(), lines.contains("Erika Musterfrau <erika@example.org>"));
            assertTrue(lines.toString(), lines.contains("C156 4E50 F77C AF33 6FEE 1350 7E98 D22D CD64 23E3"));
            assertTrue(lines.toString(), lines.stream().anyMatch(line -> line.contains("karl@example.org")));
            picture("pgp-keys", dialog);
        });
        run(() -> window.accounts.getItems().stream().filter(item -> "OpenPGP-Schl\u00fcssel \u2026".equals(item.getText())).findFirst().orElseThrow().fire());
        idle();
        assertTrue(said.get(), said.get().contains("Ihr Schl\u00fcssel liegt jetzt hier"));

        // the letter that was open is read again
        until("checked", () -> notes().toString().contains("Signiert von Karl"));
        assertTrue(notes().toString(), notes().get(0).contains("4111 243B 1552 EAAD 016B 4BE9 346C 8811 CB0B 47C0"));
        select(2);
        assertEquals("a good signature of somebody else than the sender is a warning", 1, notes().size());
        assertTrue(notes().toString(), notes().get(0).contains("Das ist nicht der Absender, den die Mail nennt: Chef <chef@example.org>"));
        assertTrue(get(() -> window.paper.notes.getChildren().get(0).getStyleClass().contains("bad")));
        picture("pgp-other-signer");
        select(3);
        assertTrue(notes().toString(), notes().get(0).contains("veraltete Art"));
        assertFalse(shownText().contains("Geheim"));
        select(0);
        assertEquals(notes().toString(), 2, notes().size());
        assertTrue(notes().get(0), notes().get(0).contains("kam verschl\u00fcsselt"));
        assertTrue(notes().get(1), notes().get(1).startsWith("Signiert von Karl Beispiel <karl@example.org>"));
        assertTrue(shownText(), shownText().contains("Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        // nothing to scroll: no bar to see, but its room is kept, so that a letter is as wide with it as without
        laidOut();
        assertEquals(0.0, get(() -> letterBar().getOpacity()), 0);
        assertTrue(get(() -> window.paper.scroll.getViewportBounds().getWidth()) < get(window.paper.scroll::getWidth) - 5);
        picture("pgp-opened");
        run(() -> window.dark(true));
        picture("pgp-opened-dark");
        run(() -> window.dark(false));

        // An answer to whoever only sent it on quotes nothing: they would get to read it. Where it goes
        // stands there from the start, so the domain is asked for a key at once, with nothing written yet.
        List<String> early = new java.util.concurrent.CopyOnWriteArrayList<>();
        window.desk.setWeb(where -> {
            early.add(where.getHost());
            return null;
        });
        select(4);
        until("opened", () -> shownText().contains("Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        run(window.paper.answer::fire);
        Writing sentOn = writing();
        until("said", () -> get(sentOn.sealed::getText).startsWith("Kein OpenPGP-Schl\u00fcssel f\u00fcr: mallory@evil.example. Auch die Domain der Adresse bietet keinen an"));
        assertTrue(early.toString(), early.contains("openpgpkey.evil.example"));
        assertEquals("Mallory <mallory@evil.example>", get(sentOn.to::getText));
        assertTrue(get(sentOn.encrypt::isSelected));
        assertFalse(get(sentOn.text::getText), get(sentOn.text::getText).contains("Geheim"));
        assertTrue(get(sentOn.status::getText), get(sentOn.status::getText).contains("Ihr Text wird deshalb nicht zitiert"));
        picture("pgp-not-quoted", sentOn);
        run(() -> sentOn.text.insertText(0, "x"));
        // A domain that takes its time holds nobody up: the window closes while it is still being asked.
        java.util.concurrent.CountDownLatch slow = new java.util.concurrent.CountDownLatch(1);
        window.desk.setWeb(where -> {
            early.add(where.getHost());
            try {
                slow.await(30, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        int asked = early.size();
        run(() -> sentOn.cc.setText("langsam@halt.example"));
        until("being asked", () -> early.size() > asked);
        nextLeave(Dialogs.Leave.DISCARD);
        long closing = System.nanoTime();
        run(sentOn::close);
        assertFalse(get(sentOn.stage::isShowing));
        assertTrue("without waiting for the domain", System.nanoTime() - closing < 5_000_000_000L);
        slow.countDown();
        writings.remove(sentOn); // the windows that follow are counted
        window.desk.setWeb(where -> null);
        select(0);
        until("opened", () -> notes().size() == 2);

        // With a key of one's own for the address that answers, the answer is encrypted and signed, and quotes.
        run(window.paper.answer::fire);
        Writing writing = writing();
        until("keys looked for", () -> writing.encrypt.isVisible());
        assertTrue(get(writing.encrypt::isSelected));
        assertTrue(get(writing.sign::isSelected));
        assertEquals("Karl Beispiel <karl@example.org>", get(writing.to::getText));
        assertTrue(get(writing.text::getText), get(writing.text::getText).contains("> Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        // switching it off is asked about: what is quoted would go out readable
        fillers.add(dialog -> {
            says(dialog, "verschl\u00fcsselt begonnen");
            picture("pgp-unprotect", dialog);
            return false;
        });
        run(() -> writing.encrypt.setSelected(false));
        assertTrue("stays on after a no", get(writing.encrypt::isSelected));
        // somebody there is no key for: said while writing, and nothing is sent
        run(() -> writing.cc.setText("fremd@example.org"));
        until("said", () -> get(writing.sealed::getText).contains("Kein OpenPGP-Schl\u00fcssel f\u00fcr: fremd@example.org"));
        picture("pgp-writing", writing);
        run(writing.send::fire);
        until("not sent", () -> get(writing.status::getText).contains("Kein OpenPGP-Schl\u00fcssel f\u00fcr: fremd@example.org"));
        assertEquals("nothing went out", 0, office.taken.size());
        // somebody whose domain offers the key: it is fetched, kept, and said with its fingerprint
        List<String> askedOf = new java.util.concurrent.CopyOnWriteArrayList<>();
        byte[] theirs = resource("fremd-public.asc").getBytes(StandardCharsets.US_ASCII);
        // The address goes first: asked about once more in between, it would count as one there is no key for, and
        // is then left alone for a while.
        run(() -> writing.cc.setText(""));
        run(() -> writing.keep(false));
        until("gone", () -> get(writing.sealed::getText).isEmpty());
        window.desk.setWeb(where -> {
            askedOf.add(where.getHost());
            return where.toString().contains("?l=Fremd") ? theirs : null;
        });
        run(() -> writing.cc.setText("Fremd@example.org"));
        until("fetched", () -> get(writing.sealed::getText).startsWith("Schl\u00fcssel f\u00fcr fremd@example.org bei example.org abgeholt"));
        assertEquals(List.of("openpgpkey.example.org"), askedOf);
        assertTrue(get(writing.sealed::getText), get(writing.sealed::getText).matches("(?s).*Fingerabdruck: ([0-9A-F]{4} ?){10}"));
        picture("pgp-writing-fetched", writing);
        window.desk.setWeb(where -> null);
        run(() -> writing.cc.setText(""));
        until("fine again", () -> get(writing.sealed::getText).isEmpty());
        assertEquals("what is no longer true is not said any more", "", get(writing.status::getText));
        run(() -> writing.text.insertText(0, "Danke, Karl!"));
        picture("pgp-writing-fine", writing);
        run(writing.send::fire);
        sent(1);
        byte[] raw = office.taken.get(0).raw();
        String outer = new String(raw, StandardCharsets.US_ASCII);
        assertTrue(outer, outer.contains("Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\""));
        assertFalse("nothing of it outside", outer.contains("Geheim") || outer.contains("Danke") || outer.contains("=C3"));
        assertTrue("the subject stays readable", outer.contains("Subject: Re: ..."));
        // Karl reads it with his key, and sees that it is Erika's
        Letter atKarl = Letter.open(raw, new Seals(List.of(new Seals.Own(resource("karl-secret.asc").getBytes(StandardCharsets.US_ASCII), new char[0])),
                resource("erika-public.asc").getBytes(StandardCharsets.US_ASCII))).letter();
        assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, atKarl.seal().lock());
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, atKarl.seal().proof());
        assertEquals("C1564E50F77CAF336FEE13507E98D22DCD6423E3", atKarl.seal().fingerprint());
        String read = de.schliweb.carrier.core.Block.text(atKarl.blocks());
        assertTrue(read, read.startsWith("Danke, Karl!") && read.contains("> Geheim: Gr\u00fc\u00dfe aus K\u00f6ln."));
        // the copy one keeps is encrypted too, and one's own key opens it
        until("kept", () -> post.box("Sent").letters.size() == 2);
        byte[] copy = post.box("Sent").letters.lastEntry().getValue().raw;
        assertFalse(new String(copy, StandardCharsets.US_ASCII).contains("Danke"));
        Letter mine = window.desk.reading().open(copy);
        assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, mine.seal().lock());
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, mine.seal().proof());

        // A new letter: neither at first; signed only, it stays readable and says whose it is.
        run(window.write::fire);
        until("another window", () -> writings.size() == 2);
        Writing fresh = writing();
        until("keys looked for", () -> fresh.sign.isVisible());
        assertFalse(get(fresh.sign::isSelected) || get(fresh.encrypt::isSelected));
        run(() -> {
            fresh.to.setText("karl@example.org");
            fresh.subject.setText("Nur signiert");
            fresh.text.setText("Hallo Karl,\n\nbis morgen.  \nFrom hier.\n");
            fresh.sign.setSelected(true);
        });
        run(fresh.send::fire);
        sent(2);
        byte[] plain = office.taken.get(1).raw();
        until("kept as well", () -> post.box("Sent").letters.size() == 3);
        assertTrue(new String(plain, StandardCharsets.US_ASCII).contains("Content-Type: multipart/signed; micalg=pgp-sha512;"));
        if (System.getProperty("trial") != null) { // to be tried with GnuPG by hand
            java.nio.file.Files.write(Path.of(System.getProperty("trial"), "sent-encrypted.eml"), raw);
            java.nio.file.Files.write(Path.of(System.getProperty("trial"), "sent-signed.eml"), plain);
        }
        Letter signed = Letter.open(plain, new Seals(List.of(), resource("erika-public.asc").getBytes(StandardCharsets.US_ASCII))).letter();
        assertEquals(de.schliweb.carrier.core.Envelope.Proof.GOOD, signed.seal().proof());
        assertTrue(de.schliweb.carrier.core.Block.text(signed.blocks()).startsWith("Hallo Karl,"));
        assertEquals("without the key it is still a letter", de.schliweb.carrier.core.Envelope.Proof.UNCHECKED, Letter.open(plain).letter().seal().proof());

        // A draft that is to be encrypted is not kept readable on the server either.
        run(window.write::fire);
        until("a third window", () -> writings.size() == 3);
        Writing begun = writing();
        until("keys looked for", () -> begun.encrypt.isVisible());
        run(() -> {
            begun.to.setText("karl@example.org");
            begun.subject.setText("Entwurf");
            begun.text.setText("Noch nicht fertig, aber geheim.");
            begun.encrypt.setSelected(true);
        });
        nextLeave(Dialogs.Leave.SAVE);
        run(begun::close);
        until("saved", () -> post.boxes.containsKey("Drafts") && count("Drafts") == 1);
        byte[] draft = post.box("Drafts").letters.lastEntry().getValue().raw;
        String kept = new String(draft, StandardCharsets.US_ASCII);
        assertTrue(kept.contains("multipart/encrypted") && !kept.contains("Noch nicht") && !kept.contains("geheim"));
        Letter resumed = window.desk.reading().open(draft);
        assertEquals(de.schliweb.carrier.core.Envelope.Lock.OPENED, resumed.seal().lock());
        assertTrue(de.schliweb.carrier.core.Draft.resumed(resumed, new de.schliweb.carrier.core.Address("", "erika@example.org")).isEncrypted());
        assertEquals("for oneself only", de.schliweb.carrier.core.Envelope.Lock.NOT_FOR_US, Letter.open(draft, new Seals(
                List.of(new Seals.Own(resource("karl-secret.asc").getBytes(StandardCharsets.US_ASCII), new char[0])), new byte[0])).letter().seal().lock());

        // Without a key of one's own nothing can be sent encrypted: asked first, and then nothing is quoted.
        window.desk.forgetOwnKey("C1564E50F77CAF336FEE13507E98D22DCD6423E3");
        select(0);
        nextNo();
        run(window.paper.answer::fire);
        idle();
        assertEquals("no without a window", 3, writings.size());
        next(dialog -> {
            says(dialog, "F\u00fcr erika@example.org, die Adresse, mit der Sie antworten, ist kein eigener OpenPGP-Schl\u00fcssel");
            picture("pgp-answer", dialog);
        });
        run(window.paper.answer::fire);
        until("a fourth window", () -> writings.size() == 4);
        Writing bare = writing();
        assertFalse(get(bare.text::getText), get(bare.text::getText).contains("Geheim"));
        idle();
        assertFalse(get(bare.encrypt::isVisible) || get(bare.encrypt::isSelected));
    }

    private String shownText() {
        return get(() -> runs(window).stream().map(Text::getText).collect(java.util.stream.Collectors.joining()));
    }

    @Test
    public void anAnswerIsSentAndKept() throws Exception {
        withSender();
        select(0);
        assertFalse(get(window.paper.answer::isDisabled));
        assertTrue("there is nobody else", get(window.paper.answerAll::isDisabled));
        run(window.paper.answer::fire);
        Writing writing = writing();
        assertEquals("where the letter wants it", "kasse@stadtwerke.example", get(writing.to::getText));
        assertEquals("Re: Ihre Stromrechnung", get(writing.subject::getText));
        assertTrue(get(writing.text::getText), get(writing.text::getText).contains("schrieb Stadtwerke <rechnung@stadtwerke.example>:\n> Ihre Rechnung"));
        Path file = temporary.newFile("Zählerstand.txt").toPath();
        java.nio.file.Files.writeString(file, "4711");
        chosen = List.of(file.toFile());
        run(writing.attach::fire);
        until("attached", () -> writing.attached.getChildren().size() == 1);
        java.nio.file.Files.writeString(file, "danach geändert");
        run(() -> writing.text.insertText(0, "Danke, ist überwiesen.\n\nGrüße\nErika"));
        picture("writing", writing);
        run(writing.send::fire);
        sent(1);
        Letter.Opened got = Letter.open(office.taken.get(0).raw());
        assertEquals("Erika Müller <erika@example.org>", got.letter().from().get(0).toString());
        assertTrue(de.schliweb.carrier.core.Block.text(got.letter().blocks()).startsWith("Danke, ist überwiesen.\n\nGrüße\nErika"));
        assertEquals("Zählerstand.txt", got.letter().attachments().get(0).name());
        assertEquals("4711", new String(got.content(0), StandardCharsets.UTF_8));
        until("kept", () -> post.box("Sent").letters.size() == 2);
        until("marked", () -> post.box("INBOX").letters.get(41L).flags.equals("\\Flagged \\Seen \\Answered"));
    }

    /** Over a line that died in the middle of a large letter the window said "sending" without an end. */
    @Test
    public void sendingCanBeStoppedAndTheLetterStays() throws Exception {
        withSender();
        office.abilities = "AUTH PLAIN";
        office.takesNothing = true;
        try {
            run(window.write::fire);
            Writing writing = writing();
            assertFalse("only while it is sent", get(writing.stop::isVisible));
            java.io.File large = temporary.newFile("large.bin");
            java.nio.file.Files.write(large.toPath(), new byte[40_000_000]);
            chosen = List.of(large);
            run(writing.attach::fire);
            until("attached", () -> writing.attached.getChildren().size() == 1);
            run(() -> {
                writing.to.setText("karl@example.org");
                writing.subject.setText("Groß");
                writing.text.setText("Text");
                writing.send.fire();
            });
            until("on its way", () -> office.commands.contains("DATA") && get(writing.stop::isVisible));
            Thread.sleep(300);
            assertTrue(get(writing.status::getText), get(writing.status::getText).contains("Wird gesendet"));
            picture("stop", writing);
            run(writing.stop::fire);
            until("stopped", () -> get(writing.status::getText).contains("Abgebrochen"));
            assertFalse(get(writing.stop::isVisible));
            assertEquals(0, office.taken.size());
            assertEquals("Text", get(writing.text::getText));
            assertFalse("can be sent again", get(writing.send::isDisabled));
            assertFalse("and is no letter that may have been sent", get(writing.status::getText).contains("Unklar"));
        } finally {
            office.takesNothing = false;
        }
    }

    @Test
    public void whatFailsIsNotLost() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(writing.send::fire);
        assertTrue(get(writing.status::getText).contains("an wen"));
        run(() -> {
            writing.to.setText("Karl <karl@example.org>, erika");
            writing.send.fire();
        });
        assertTrue(get(writing.status::getText).contains("keine vollständige Adresse: erika"));
        run(() -> writing.to.setText("karl@example.org, weg@example.org"));
        nextNo(); // no subject: not like that
        run(writing.send::fire);
        assertEquals(0, office.taken.size());
        run(() -> {
            writing.subject.setText("Hallo");
            writing.text.setText("Text");
        });
        office.unknown.add("weg@example.org");
        run(writing.send::fire);
        until("refused", () -> writing.status.getText().contains("weg@example.org"));
        picture("writing-refused", writing);
        assertEquals(0, office.taken.size());
        assertEquals("Text", get(writing.text::getText));
        office.unknown.clear();
        office.hangsUpAtTheEnd = true;
        next(dialog -> assertTrue(all(dialog.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("zweimal"))));
        run(writing.send::fire);
        until("unsure", () -> writing.status.getText().contains("Unklar"));
        assertEquals("not by itself once more", 1, office.taken.size());
        office.hangsUpAtTheEnd = false;
        run(writing.send::fire);
        sent(2);
        String id = "(?s).*(Message-ID: <[^>]+>).*";
        assertEquals("known as the same", new String(office.taken.get(0).raw(), StandardCharsets.UTF_8).replaceAll(id, "$1"),
                new String(office.taken.get(1).raw(), StandardCharsets.UTF_8).replaceAll(id, "$1"));
        until("kept", () -> post.box("Sent").letters.size() == 2);

        run(window.write::fire);
        until("another", () -> writings.size() == 2);
        run(() -> writing().text.setText("angefangen"));
        nextNo();
        run(() -> writing().close());
        assertEquals("asked once", 0, fillers.size());
    }

    @Test
    public void aLetterIsPassedOnWithItsFiles() throws Exception {
        withSender();
        select(0);
        run(window.paper.forward::fire);
        Writing writing = writing();
        until("both files", () -> writing.attached.getChildren().size() == 2 && !writing.send.isDisabled());
        assertEquals("", get(writing.to::getText));
        assertTrue(get(writing.text::getText).contains("Weitergeleitete Mail"));
        run(() -> {
            writing.to.setText("karl@example.org");
            writing.send.fire();
        });
        sent(1);
        Letter.Opened got = Letter.open(office.taken.get(0).raw());
        assertEquals("Fwd: Ihre Stromrechnung", got.letter().subject());
        assertEquals(List.of("image/png", "application/pdf"), got.letter().attachments().stream().map(Letter.Attachment::type).toList());
        assertEquals("%PDF nicht wirklich", new String(got.content(1), StandardCharsets.UTF_8));
        until("kept", () -> post.box("Sent").letters.size() == 2);
    }

    /** Without a mouse: everything is in the menus with its keys, links can be pressed, and the list says what it shows. */
    @Test
    public void everythingCanBeDoneWithTheKeyboard() throws Exception {
        shutIn();
        letters();
        withAccount();
        select(0);
        javafx.scene.control.MenuBar menus = window.menus;
        List<javafx.scene.control.MenuItem> items = menus.getMenus().stream().flatMap(menu -> menu.getItems().stream()).toList();
        for (String name : List.of("mark.read", "mark.unread", "menu.star", "write.new", "refresh", "menu.search")) {
            assertTrue(name, items.stream().anyMatch(one -> Texts.text(name).equals(one.getText()) && one.getAccelerator() != null));
        }
        for (String name : List.of("folder.rename.menu", "folder.delete.menu", "trash.empty", "menu.about")) {
            assertTrue(name, items.stream().anyMatch(one -> Texts.text(name).equals(one.getText())));
        }
        // The links of the letter once more, as something that Tab reaches.
        assertTrue(get(() -> window.paper.links.isVisible()));
        assertTrue(get(() -> window.paper.scroll.isFocusTraversable()));
        fillers.add(dialog -> false);
        run(() -> window.paper.links.getItems().get(0).fire());
        assertEquals("asked, as with the mouse", List.of(), browsed);
        // The type can be made larger, up to twice, and it is kept.
        try {
            Runnable larger = () -> items.stream().filter(one -> Texts.text("menu.larger").equals(one.getText())).findFirst().orElseThrow().fire();
            run(larger);
            run(larger);
            assertEquals(17.0, Window.type, 0);
            assertTrue(get(() -> window.stage.getScene().getRoot().getStyle()).contains("17.0px"));
            assertTrue(get(() -> window.list.getFixedCellSize()) > 68);
            picture("larger");
            for (int i = 0; i < 10; i++) {
                run(larger);
            }
            assertEquals("twice the usual", 26.0, Window.type, 0);
            picture("largest");
            until("kept", () -> window.desk.type() == 26.0);
            run(() -> items.stream().filter(one -> Texts.text("menu.usual").equals(one.getText())).findFirst().orElseThrow().fire());
            assertEquals(Window.USUAL, Window.type, 0);
            until("kept", () -> window.desk.type() == Window.USUAL);
        } finally {
            Window.type = Window.USUAL;
        }
        // What the list says to who listens.
        String said = get(() -> {
            var cell = window.list.getCellFactory().call(window.list);
            cell.updateListView(window.list);
            cell.updateIndex(0);
            return String.valueOf(cell.getAccessibleText());
        });
        assertTrue(said, said.contains(", ") && said.length() > 10);
        next(dialog -> assertTrue(all(dialog.getDialogPane().getContent()).stream()
                .anyMatch(n -> n instanceof javafx.scene.control.TextArea area && area.getText().contains("GNU GENERAL PUBLIC LICENSE"))));
        run(() -> items.stream().filter(one -> Texts.text("menu.about").equals(one.getText())).findFirst().orElseThrow().fire());
    }

    /** Such links are clicked in letters of strangers. */
    @Test
    public void aLinkToAnAddressOnlyBringsAddressAndSubject() throws Exception {
        shutIn();
        withSender();
        post.put("INBOX", "Subject: Link\nContent-Type: text/html\n\n<a href='mailto:a%40example.org?subject=Hallo%20du&amp;bcc=evil@example.net&amp;body=x&amp;attach=/etc/passwd'>schreib</a>",
                "", Instant.now());
        until("there", () -> window.list.getItems().size() == 42);
        idle();
        select(0);
        click("schreib");
        Writing writing = writing();
        assertEquals("a@example.org", get(writing.to::getText));
        assertEquals("Hallo du", get(writing.subject::getText));
        assertEquals("", get(writing.bcc::getText) + get(writing.cc::getText) + get(writing.text::getText));
        assertEquals(0, (int) get(() -> writing.attached.getChildren().size()));
        assertEquals(List.of(), browsed);
    }

    /** A click on an address in a browser: the same as in a letter, and only links to addresses. */
    @Test
    public void anotherProgramAsksForALetter() throws Exception {
        withSender();
        for (String none : new String[] {"https://example.org/", "file:///etc/passwd", "mailto:a@example.org\nBcc: evil@example.net",
                "mailto:" + "a".repeat(2000) + "@example.org", ""}) {
            run(() -> window.called(none));
        }
        idle();
        assertEquals(List.of(), writings);
        run(() -> window.called("MAILTO:b%40example.org,evil@example.net?Subject=Von%20au%C3%9Fen&bcc=evil@example.net&body=x&attach=/etc/passwd"));
        Writing writing = writing();
        assertEquals("b@example.org", get(writing.to::getText));
        assertEquals("Von außen", get(writing.subject::getText));
        assertEquals("", get(writing.bcc::getText) + get(writing.cc::getText) + get(writing.text::getText));
        assertEquals(0, (int) get(() -> writing.attached.getChildren().size()));
        assertEquals("nothing went out", 0, office.taken.size());
    }

    @Test
    public void whatIsMissingIsSaid() throws Exception {
        withSender();
        post.boxes.remove("Sent");
        run(() -> window.desk.refresh());
        until("noticed", () -> window.desk.collectors().get(0).folder("sent") == null);
        run(window.write::fire);
        Writing writing = writing();
        File good = temporary.newFile("gut.txt");
        run(() -> {
            writing.attachFiles(List.of(temporary.getRoot()));
            writing.attachFiles(List.of(good));
        });
        until("both looked at", () -> !writing.send.isDisabled());
        assertEquals(1, (int) get(() -> writing.attached.getChildren().size()));
        assertTrue("not hidden by the one that worked", get(writing.lost::getText).contains("wurde nicht angehängt: Das ist ein Ordner"));
        run(() -> {
            writing.to.setText("karl@example.org");
            writing.subject.setText("x");
        });
        nextNo(); // not without the file
        run(writing.send::fire);
        assertEquals(0, office.taken.size());
        assertTrue("still said", get(writing.lost::getText).contains("wurde nicht angehängt"));
        next(dialog -> says(dialog, "wurde nicht angehängt"));
        next(dialog -> {
            says(dialog, "Die Mail ist gesendet");
            picture("no-copy", dialog);
            assertEquals("kept until there is a copy", 1, left());
        });
        run(writing.send::fire);
        until("a folder is made for it", () -> fillers.isEmpty() && post.boxes.containsKey("Sent") && count("Sent") == 1);
        assertEquals(1, office.taken.size());
        until("nothing left", () -> left() == 0);
    }

    // ---- Changing

    private int count(String box) {
        return post.box(box).letters.size();
    }

    private String subject(int index) {
        return get(() -> window.list.getItems().get(index).entry().subject());
    }

    private void choose(String folder) {
        run(() -> window.places.getRoot().getChildren().get(0).getChildren().stream().filter(i -> i.getValue().name().equals(folder))
                .forEach(i -> window.places.getSelectionModel().select(i)));
        idle();
    }

    @Test
    public void lettersAreDeletedAndBroughtBack() throws Exception {
        letters();
        withAccount();
        assertTrue(get(window.remove::isDisabled));
        select(1);
        assertEquals("Rundbrief Nummer 40", get(window.paper.subject::getText));
        run(window.remove::fire);
        assertEquals("at once", 40, (int) get(() -> window.list.getItems().size()));
        idle();
        assertEquals("the next one", "Rundbrief Nummer 39", get(window.paper.subject::getText));
        assertEquals(40, count("INBOX"));
        assertEquals(1, count("Trash"));
        assertTrue(get(window.done::isVisible));
        assertEquals("Posteingang – 40", get(window.count::getText));
        picture("deleted");
        run(() -> ((Button) window.done.lookup("#close")).fire());
        assertFalse(get(window.done::isVisible));
        run(window::undo);
        idle();
        assertEquals(41, count("INBOX"));
        assertEquals(0, count("Trash"));
        assertEquals("Rundbrief Nummer 40", subject(1));
        assertEquals("Rundbrief Nummer 39", get(window.paper.subject::getText));
        assertFalse(get(window.done::isVisible));
        run(window::undo); // once is enough
        idle();
        assertEquals(41, count("INBOX"));
    }

    @Test
    public void manyAtOnce() throws Exception {
        letters();
        withAccount();
        run(() -> {
            window.list.getSelectionModel().clearAndSelect(2);
            window.list.getSelectionModel().selectRange(2, 7);
        });
        idle();
        assertTrue("none of them was read", post.box("INBOX").letters.get(39L).flags.isEmpty());
        picture("many");
        post.put("INBOX", "From: Neu <n@example.org>\nSubject: Eben gekommen\n\nHallo\n", "", Instant.now());
        until("new", () -> window.list.getItems().size() == 42);
        idle();
        assertEquals("still those", List.of("Rundbrief Nummer 39", "Rundbrief Nummer 35"), get(() -> {
            var chosen = window.list.getSelectionModel().getSelectedItems();
            return List.of(chosen.get(0).entry().subject(), chosen.get(chosen.size() - 1).entry().subject());
        }));
        assertEquals(5, (int) get(() -> window.list.getSelectionModel().getSelectedItems().size()));
        assertEquals(List.of("Gesendet", "Projekte / Garten", "Papierkorb"), get(() -> window.move.getItems().stream().map(i -> i.getText()).toList()));
        run(() -> window.move.getItems().get(1).fire());
        idle();
        assertEquals(5, count("Projekte/Garten"));
        assertEquals(37, count("INBOX"));
        choose("Projekte / Garten");
        assertEquals("Projekte / Garten – 5", get(window.count::getText));
        assertEquals("Rundbrief Nummer 39", subject(0));

        // from the trash only after a question, and then for good
        run(() -> window.list.getSelectionModel().selectAll());
        run(window.remove::fire);
        idle();
        assertEquals(5, count("Trash"));
        choose("Papierkorb");
        select(0);
        nextNo();
        run(window.remove::fire);
        idle();
        assertEquals(5, count("Trash"));
        next(dialog -> picture("delete", dialog));
        run(window.remove::fire);
        idle();
        assertEquals(4, count("Trash"));
        assertFalse("there is no way back", get(window.done::isVisible));
        assertEquals(37, count("INBOX"));
    }

    @Test
    public void whatCannotBeDeletedComesBack() throws Exception {
        post.abilities = "IMAP4rev1 AUTH=PLAIN IDLE";
        letters();
        withAccount();
        select(1);
        next(dialog -> assertTrue(all(dialog.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("keinen sicheren Weg"))));
        run(window.remove::fire);
        until("said", () -> fillers.isEmpty());
        idle();
        assertEquals(41, count("INBOX"));
        assertEquals("Rundbrief Nummer 40", subject(1));
    }

    @Test
    public void aTrashIsMadeWhenItIsNeeded() throws Exception {
        letters();
        post.boxes.remove("Trash");
        withAccount();
        select(1);
        nextNo();
        run(window.remove::fire);
        idle();
        assertEquals(41, count("INBOX"));
        next(dialog -> { });
        run(window.remove::fire);
        idle();
        assertEquals(40, count("INBOX"));
        assertEquals(1, count("Trash"));
        until("shown", () -> all(window).contains("Papierkorb"));
    }

    @Test
    public void whatIsReadIsMarked() throws Exception {
        letters();
        withAccount();
        select(2); // 39 is unread
        until("read", () -> window.place().unread() == 13);
        assertEquals("\\Seen", post.box("INBOX").letters.get(39L).flags);
        run(() -> window.list.getContextMenu().getItems().get(1).fire());
        idle();
        assertEquals("", post.box("INBOX").letters.get(39L).flags);
        until("unread", () -> window.place().unread() == 14);
        assertEquals("stays so while it is open", "", post.box("INBOX").letters.get(39L).flags);
        // passed by
        run(() -> window.list.getSelectionModel().clearAndSelect(5)); // 36
        run(() -> window.list.getSelectionModel().clearAndSelect(4));
        idle();
        assertEquals("", post.box("INBOX").letters.get(36L).flags);
    }

    @Test
    public void foundLettersOfSeveralFolders() throws Exception {
        letters();
        withAccount();
        post.put("Trash", "From: a@example.org\nSubject: Rundbrief alt\n\nTerminen\n", "\\Seen", NOW.minus(1, ChronoUnit.DAYS));
        run(() -> window.desk.refresh());
        until("there", () -> window.desk.collectors().get(0).folder("trash") != null
                && window.desk.collectors().get(0).shelf().count(window.desk.collectors().get(0).folder("trash").number()) == 1);
        run(() -> window.search.setText("rundbrief"));
        idle();
        assertEquals("41 Treffer", get(window.count::getText));
        run(() -> window.list.getSelectionModel().selectAll());
        idle();
        run(window.remove::fire); // no question: nothing is deleted for good
        idle();
        assertEquals("the one there stays there", 41, count("Trash"));
        assertEquals(1, count("INBOX"));
        run(window::undo);
        idle();
        assertEquals(41, count("INBOX"));
        assertEquals(1, count("Trash"));
    }

    @Test
    public void asTextAndBack() throws Exception {
        letters();
        withAccount();
        for (int letter : new int[] {0, 2}) {
            select(letter);
            picture("astext-" + letter + "-before");
            run(window.paper.asText::fire);
            idle();
            picture("astext-" + letter + "-on");
            assertTrue("the text", get(() -> window.paper.getCenter() == window.paper.plain));
            assertFalse(shown().isBlank());
            assertEquals("Formatiert", get(window.paper.asText::getText));
            run(window.paper.asText::fire);
            idle();
            picture("astext-" + letter + "-off");
            assertTrue("and back", get(() -> window.paper.getCenter() != window.paper.plain));
            assertEquals("Als Text", get(window.paper.asText::getText));
        }
    }

    private void press(int index, javafx.scene.input.MouseButton button, boolean isControl) {
        run(() -> {
            window.stage.getScene().getRoot().applyCss();
            window.stage.getScene().getRoot().layout();
            Node cell = window.list.lookupAll(".list-cell").stream()
                    .filter(n -> n instanceof javafx.scene.control.ListCell<?> c && c.getIndex() == index).findFirst().orElseThrow();
            for (var type : List.of(javafx.scene.input.MouseEvent.MOUSE_PRESSED, javafx.scene.input.MouseEvent.MOUSE_RELEASED)) {
                cell.fireEvent(new javafx.scene.input.MouseEvent(type, 20, 20, 20, 20, button, 1, false, isControl, false, false,
                        button == javafx.scene.input.MouseButton.PRIMARY, false, button == javafx.scene.input.MouseButton.SECONDARY, false,
                        true, true, null));
            }
        });
    }

    @Test
    public void manyAreMarkedAsRead() throws Exception {
        letters();
        withAccount();
        for (boolean isControl : new boolean[] {false, true}) {
            run(() -> {
                window.list.getSelectionModel().clearAndSelect(2);
                window.list.getSelectionModel().selectRange(2, 6);
            });
            press(3, isControl ? javafx.scene.input.MouseButton.PRIMARY : javafx.scene.input.MouseButton.SECONDARY, isControl);
            assertEquals("still chosen, control " + isControl, 4, (int) get(() -> window.list.getSelectionModel().getSelectedItems().size()));
        }
        run(() -> window.list.getContextMenu().getItems().get(0).fire());
        idle();
        for (long uid = 36; uid <= 39; uid++) {
            assertEquals("\\Seen", post.box("INBOX").letters.get(uid).flags);
        }
        until("counted", () -> window.place().unread() == 12);
    }

    @Test
    public void anAccountIsChangedAndRemovedFromTheMenu() throws Exception {
        letters();
        withAccount();
        var menu = (javafx.scene.control.Menu) get(() -> window.accounts.getItems().get(0));
        assertEquals("Erika", menu.getText());
        fillers.add(dialog -> {
            assertEquals("localhost", field(dialog, "host").getText());
            return false;
        });
        run(() -> menu.getItems().get(0).fire());
        nextNo();
        run(() -> menu.getItems().get(3).fire());
        idle();
        assertEquals("only after a yes", 1, window.desk.collectors().size());
        next(dialog -> { });
        run(() -> menu.getItems().get(3).fire());
        idle();
        assertEquals(0, window.desk.collectors().size());
        assertEquals("only adding, the keys and the notices are left", 5, (int) get(() -> window.accounts.getItems().size()));
        assertEquals("the server keeps all", 41, count("INBOX"));
    }

    // ---- Drafts and the rest

    private List<String> bars() {
        return get(() -> all(window.bars).stream().filter(n -> n instanceof Label).map(n -> ((Label) n).getText()).toList());
    }

    private void bar(String button) {
        run(() -> all(window.bars).stream().filter(n -> n instanceof Button b && b.getText().equals(button)).map(n -> (Button) n)
                .findFirst().orElseThrow().fire());
        idle();
    }

    private void kept(Writing writing) throws Exception {
        get(() -> writing.keep(false)).get();
    }

    private void nextLeave(Dialogs.Leave what) {
        fillers.add(dialog -> {
            picture("leave", dialog);
            @SuppressWarnings("unchecked")
            Dialog<Object> its = (Dialog<Object>) dialog;
            its.setResult(what);
            return true;
        });
    }

    @Test
    public void afterACrashTheTextIsStillThere() throws Exception {
        withSender();
        select(0);
        run(window.paper.answer::fire);
        Writing writing = writing();
        chosen = List.of(java.nio.file.Files.writeString(temporary.newFile("a.txt").toPath(), "4711").toFile());
        run(writing.attach::fire);
        until("attached", () -> writing.attached.getChildren().size() == 1);
        run(() -> writing.text.insertText(0, "Viel geschrieben"));
        kept(writing);
        start(); // the window for writing was never closed
        upToDate();
        assertTrue(bars().toString(), bars().stream().anyMatch(bar -> bar.contains("„Re: Ihre Stromrechnung“ wurde nicht gesendet")));
        picture("unsent");
        bar("Weiterschreiben");
        assertEquals("only once", 0, (int) get(() -> window.bars.getChildren().stream().filter(n -> n.toString().contains("Weiter")).toList().size()));
        Writing again = writing();
        assertTrue(again != writing);
        assertTrue(get(again.text::getText).startsWith("Viel geschrieben"));
        assertEquals(1, (int) get(() -> again.attached.getChildren().size()));
        run(again.send::fire);
        sent(1);
        until("marked", () -> post.box("INBOX").letters.get(41L).flags.contains("Answered"));
        assertEquals("4711", new String(Letter.open(office.taken.get(0).raw()).content(0), StandardCharsets.UTF_8));
        until("nothing left", () -> window.desk.drafts() != null && left() == 0);
        start();
        upToDate();
        assertEquals(List.of(), bars());
    }

    private int left() {
        try {
            return window.desk.drafts().all().size();
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
    }

    /** It may have arrived: nobody shall send it twice without knowing. */
    @Test
    public void aCrashWhileSending() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(() -> {
            writing.to.setText("karl@example.org");
            writing.subject.setText("Hallo");
        });
        office.hangsUpAtTheEnd = true;
        next(dialog -> { });
        run(writing.send::fire);
        until("unsure", () -> writing.status.getText().contains("Unklar"));
        get(() -> writing.keep(true)).get();
        office.hangsUpAtTheEnd = false;
        start();
        upToDate();
        assertTrue(bars().toString(), bars().stream().anyMatch(bar -> bar.contains("vielleicht schon angekommen")));
        nextNo();
        bar("Verwerfen");
        assertEquals(1, left());
        next(dialog -> { });
        bar("Verwerfen");
        assertEquals(0, left());
        assertEquals(List.of(), bars());
    }

    @Test
    public void aDraftIsSavedAndGoneOnWith() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(() -> {
            writing.to.setText("karl@example.org, eri");
            writing.subject.setText("Angefangen");
            writing.text.setText("Hallo Karl,\n\nzwei Zeilen");
        });
        nextLeave(Dialogs.Leave.STAY);
        run(writing::close);
        nextLeave(Dialogs.Leave.SAVE);
        run(writing::close);
        until("saved", () -> post.boxes.containsKey("Drafts") && count("Drafts") == 1 && all(window).contains("Entwürfe"));
        until("not needed here", () -> left() == 0);
        idle();
        choose("Entwürfe");
        until("listed", () -> window.list.getItems().size() == 1);
        select(0);
        assertTrue(get(window.paper.resume::isVisible));
        picture("draft");
        run(window.paper.resume::fire);
        until("another", () -> writings.size() == 2);
        run(window.paper.resume::fire);
        idle();
        assertEquals("not two of the same", 2, writings.size());
        assertEquals("karl@example.org, eri", get(writing().to::getText));
        assertEquals("Hallo Karl,\n\nzwei Zeilen", get(writing().text::getText));
        run(() -> {
            writing().to.setText("karl@example.org");
            writing().send.fire();
        });
        sent(1);
        until("done with", () -> count("Drafts") == 0);
        assertEquals(1, count("Trash"));
        select(0);
    }

    @Test
    public void withoutTheServerADraftStaysHere() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(() -> writing.text.setText("unterwegs"));
        post.close();
        nextLeave(Dialogs.Leave.SAVE);
        next(dialog -> assertTrue(all(dialog.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("auf diesem Computer"))));
        run(writing::close);
        until("said", () -> fillers.isEmpty());
        until("offered", () -> bars().stream().anyMatch(bar -> bar.contains("(ohne Betreff)")));
        bar("Weiterschreiben");
        assertEquals("unterwegs", get(writing().text::getText));
        nextLeave(Dialogs.Leave.DISCARD);
        run(() -> writing().close());
        idle();
        assertEquals(0, left());
    }

    @Test
    public void addressesAreOffered() throws Exception {
        withSender();
        run(window.write::fire);
        idle();
        Writing writing = writing();
        run(() -> {
            writing.to.setText("\"X, Y\" <x@example.org>, kar");
            writing.to.positionCaret(writing.to.getLength());
            writing.suggests.get(0).look();
        });
        assertEquals("[Karl <karl@example.org>]", get(() -> writing.suggests.get(0).list.getItems().toString()));
        run(() -> {
            // Without the arrow nothing is taken: what was typed is not replaced by something that begins like it.
            String typed = writing.to.getText();
            writing.suggests.get(0).take();
            assertEquals(typed, writing.to.getText());
            writing.suggests.get(0).look();
            writing.suggests.get(0).down();
            writing.suggests.get(0).take();
        });
        assertEquals("\"X, Y\" <x@example.org>, Karl <karl@example.org>, ", get(writing.to::getText));
        assertEquals(get(writing.to::getLength), get(writing.to::getCaretPosition));
        run(() -> {
            writing.subject.setText("x");
            writing.send.fire();
        });
        sent(1);
        assertEquals(List.of("x@example.org", "karl@example.org"), office.taken.get(0).to());
        until("done with", () -> left() == 0);
    }

    @Test
    public void theSignatureStandsUnderIt() throws Exception {
        withSender();
        run(() -> {
            Account a = window.desk.collectors().get(0).account();
            try {
                window.desk.put(a.withSender(new Account.Sender("Erika", "erika@example.org", "localhost", office.port(), a.pin(), "Erika Müller\nKöln")), null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        run(window.write::fire);
        Writing one = writing();
        assertEquals("\n\n-- \nErika Müller\nKöln\n", get(one.text::getText));
        run(one::close); // nothing was written: no question
        assertEquals(0, left());
        start();
        upToDate();
        select(0);
        run(window.paper.answer::fire);
        until("answer", () -> writings.size() == 2);
        assertTrue(get(writing().text::getText).matches("(?s)\\n\\n-- \\nErika Müller\\nKöln\\n\\n\\nAm .* schrieb .*"));
    }

    @Test
    public void starsAndFoldersAndDropping() throws Exception {
        letters();
        withAccount();
        select(1);
        run(() -> window.list.getContextMenu().getItems().get(2).fire());
        idle();
        assertTrue(post.box("INBOX").letters.get(40L).flags.contains("Flagged"));
        run(() -> window.list.getContextMenu().getItems().get(2).fire());
        idle();
        assertFalse(post.box("INBOX").letters.get(40L).flags.contains("Flagged"));

        var menu = (javafx.scene.control.Menu) get(() -> window.accounts.getItems().get(0));
        next(dialog -> field(dialog, "folder").setText("Büro"));
        run(() -> menu.getItems().get(2).fire());
        idle();
        assertTrue(all(window).toString(), all(window).contains("Büro"));

        List<Window.Place> places = get(() -> window.places.getRoot().getChildren().get(0).getChildren().stream().map(i -> i.getValue()).toList());
        Window.Place inbox = places.stream().filter(p -> p.name().equals("Posteingang")).findFirst().orElseThrow();
        Window.Place made = places.stream().filter(p -> p.name().equals("Büro")).findFirst().orElseThrow();
        assertFalse("there already", get(() -> window.canDrop(inbox)));
        assertFalse("an account is no folder", get(() -> window.canDrop(window.places.getRoot().getChildren().get(0).getValue())));
        assertTrue(get(() -> window.canDrop(made)));
        run(() -> window.drop(made));
        idle();
        assertEquals(1, count("B&APw-ro"));
        assertEquals(40, count("INBOX"));
    }

    @Test
    public void newLettersAreTold() throws Exception {
        letters();
        withAccount();
        assertEquals(14, badge);
        assertEquals("not at the beginning", List.of(), told);
        post.put("INBOX", "From: Neu <n@example.org>\nSubject: Geheim\n\nHallo\n", "", Instant.now());
        until("told", () -> !told.isEmpty());
        assertEquals(List.of("Neue Mail|Erika"), told);
        until("counted", () -> badge == 15);
        run(() -> {
            var more = (javafx.scene.control.CheckMenuItem) window.accounts.getItems().get(window.accounts.getItems().size() - 1);
            more.setSelected(true);
            more.fire();
        });
        post.put("INBOX", "From: Neu <n@example.org>\nSubject: Termin\n\nHallo\n", "", Instant.now());
        until("told more", () -> told.size() == 2);
        assertEquals("Neu|Termin", told.get(1));
        start();
        upToDate();
        assertTrue(window.desk.tellsMore());
    }

    private Window.Place placed(String name) {
        return get(() -> window.places.getRoot().getChildren().get(0).getChildren().stream().map(i -> i.getValue())
                .filter(p -> p.name().equals(name)).findFirst().orElseThrow());
    }

    @Test
    public void foldersAreRenamedAndDeleted() throws Exception {
        letters();
        post.put("Projekte/Garten", "From: a@example.org\nSubject: Rosen\n\nx\n", "", NOW.minus(3, ChronoUnit.DAYS));
        withAccount();
        choose("Projekte / Garten");
        select(0);
        next(dialog -> {
            assertEquals("Garten", field(dialog, "folder").getText());
            field(dialog, "folder").setText("Büro");
        });
        run(() -> window.renameFolder(placed("Projekte / Garten")));
        idle();
        assertEquals("still chosen", "Projekte / Büro", get(() -> window.place().name()));
        assertEquals("Rosen", subject(0));
        Window.Place place = placed("Projekte / Büro");
        nextNo();
        run(() -> window.deleteFolder(place));
        idle();
        assertTrue(all(window).contains("Projekte / Büro"));
        next(dialog -> picture("delete-folder", dialog));
        run(() -> window.deleteFolder(place));
        idle();
        assertFalse(all(window).contains("Projekte / Büro"));
        assertEquals("Posteingang", get(() -> window.place().name()));
        assertEquals("Keine Mail ausgewählt", get(() -> all(window.paper).stream().filter(n -> n instanceof Label).map(n -> ((Label) n).getText()).findFirst().orElse("")));
        assertEquals(1, count("Trash"));
        assertEquals(0, post.lost);
        select(0);
    }

    // ---- Found by the review of December 2026

    private static void says(Dialog<?> dialog, String words) {
        String all = String.join("\n", all(dialog.getDialogPane().getContent()).stream().filter(n -> n instanceof Label).map(n -> ((Label) n).getText()).toList());
        assertTrue(all, all.contains(words));
    }

    @Test
    public void aMissingCommaIsNoticed() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(() -> {
            writing.subject.setText("x");
            writing.to.setText("Anna <a@example.org>Bert <b@example.org>");
            writing.send.fire();
        });
        assertTrue(get(writing.status::getText).contains("fehlt wohl ein Komma"));
        picture("comma", writing);
        kept(writing);
        assertEquals("nothing is lost of it", "Anna <a@example.org>Bert <b@example.org>",
                Draft.written(window.desk.drafts().all().get(0).draft().to()));
        run(() -> {
            writing.to.clear();
            writing.to.paste("Anna <a@example.org>\r\n Bert <b@example.org>,\n\nc@example.org\n");
        });
        assertEquals("Anna <a@example.org>, Bert <b@example.org>, c@example.org", get(writing.to::getText));
        run(writing.send::fire);
        sent(1);
        assertEquals(List.of("a@example.org", "b@example.org", "c@example.org"), office.taken.get(0).to());
        until("the copy is there as well", () -> left() == 0);
    }

    @Test
    public void anOpenLetterIsNotOfferedAgain() throws Exception {
        withSender();
        run(window.write::fire);
        Writing one = writing();
        run(() -> one.text.setText("die erste"));
        kept(one);
        run(window.write::fire);
        until("two", () -> writings.size() == 2);
        run(() -> {
            writing().text.setText("die zweite");
            writing().subject.setText("Zwei");
        });
        post.close();
        nextLeave(Dialogs.Leave.SAVE);
        next(dialog -> says(dialog, "auf diesem Computer"));
        run(() -> writing().close());
        until("offered", () -> bars().stream().anyMatch(bar -> bar.contains("„Zwei“")));
        idle();
        assertEquals(bars().toString(), 1, bars().stream().filter(bar -> bar.contains("nicht gesendet")).count());
        assertEquals(2, left());
        // Nor may the account go while something is written from it.
        next(dialog -> { });
        run(() -> ((javafx.scene.control.Menu) window.accounts.getItems().get(0)).getItems().get(3).fire());
        idle();
        assertEquals(1, window.desk.collectors().size());
    }

    /** What the window still shows of a draft that was gone on with is not to be gone on with again. */
    @Test
    public void anOldDraftIsNotGoneOnWithAgain() throws Exception {
        withSender();
        post.put("Drafts", "From: erika@example.org\nTo: karl@example.org\nSubject: Alt\n\nalter Text\n", "\\Draft \\Seen", Instant.now());
        run(() -> window.desk.refresh());
        until("there", () -> all(window).contains("Entwürfe"));
        upToDate();
        choose("Entwürfe");
        select(0);
        run(window.paper.resume::fire);
        run(() -> writing().text.setText("neuer Text"));
        nextLeave(Dialogs.Leave.SAVE);
        run(() -> writing().close());
        until("not shown any more", () -> says("Keine Mail ausgewählt"));
        until("listed", () -> window.list.getItems().size() == 1 && window.list.getItems().get(0).entry().preview().equals("neuer Text"));
        idle();
        select(0);
        run(window.paper.resume::fire);
        until("another", () -> writings.size() == 2);
        assertEquals("neuer Text", get(writing().text::getText).strip());
        run(writing().send::fire);
        sent(1);
        until("not shown any more", () -> says("Keine Mail ausgewählt"));
        assertEquals(0, count("Drafts"));
    }

    private boolean says(String words) {
        return all(window.paper).stream().anyMatch(n -> n instanceof Label l && l.getText().equals(words));
    }

    @Test
    public void whatIsKeptNowhereStaysOpen() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        File drafts = data.resolve("drafts").toFile();
        org.junit.Assume.assumeTrue("Windows does not take writing from a folder this way", drafts.setWritable(false));
        try {
            run(() -> writing.text.setText("wichtig"));
            post.close();
            nextLeave(Dialogs.Leave.SAVE);
            assertFalse(get(window::mayLeave));
            until("said", () -> writing.status.getText().contains("NICHT gesichert"));
            assertFalse("the app does not end by itself later", get(() -> window.isLeaving));
            assertTrue(get(writing.text::isEditable));
            assertEquals("wichtig", get(writing.text::getText));
        } finally {
            assertTrue(drafts.setWritable(true));
        }
        nextLeave(Dialogs.Leave.SAVE);
        next(dialog -> says(dialog, "auf diesem Computer"));
        run(writing::close);
        until("offered", () -> bars().stream().anyMatch(bar -> bar.contains("nicht gesendet")));
    }

    @Test
    public void filesComeAlongThoughAnotherLetterIsLookedAt() throws Exception {
        withSender();
        select(0);
        run(() -> {
            window.paper.forward.fire();
            window.list.getSelectionModel().clearAndSelect(1);
        });
        Writing writing = writing();
        until("both files", () -> !writing.send.isDisabled());
        assertEquals("", get(writing.lost::getText));
        assertEquals(2, (int) get(() -> writing.attached.getChildren().size()));
        idle();
        assertTrue(shown().contains("Rundbrief 40"));
    }

    @Test
    public void aSuggestionTakesThePlaceOfTheWholeAddress() throws Exception {
        withSender();
        run(window.write::fire);
        idle();
        Writing writing = writing();
        run(() -> {
            writing.to.setText("karl@example.net, x@example.org");
            writing.to.positionCaret(3);
            writing.suggests.get(0).look();
            writing.suggests.get(0).down();
            writing.suggests.get(0).take();
        });
        assertEquals("Karl <karl@example.org>, x@example.org", get(writing.to::getText));
    }

    @Test
    public void leavingAsksAboutWhatIsWritten() throws Exception {
        withSender();
        assertTrue(get(window::mayLeave));
        run(window.write::fire);
        Writing writing = writing();
        run(() -> writing.text.setText("x"));
        nextLeave(Dialogs.Leave.STAY);
        assertFalse(get(window::mayLeave));
        assertFalse("not asked twice when the system asks every window", get(writing::askToClose));
        Thread.sleep(600);
        nextLeave(Dialogs.Leave.DISCARD);
        assertTrue(get(window::mayLeave));
        assertEquals(0, left());
    }

    /** An authority had vouched for it until now: this is no first meeting. */
    @Test
    public void aCertificateInThePlaceOfAGoodOneIsAWarning() throws Exception {
        letters();
        withAccount();
        run(() -> {
            try {
                window.desk.put(window.desk.collectors().get(0).account().withPin(""), null);
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
        });
        until("noticed", () -> window.desk.collectors().get(0).state().doing() == Doing.UNKNOWN_CERTIFICATE && window.bars.getChildren().size() > 0);
        fillers.add(dialog -> {
            says(dialog, "liest vielleicht jemand mit");
            return false;
        });
        run(() -> all(window.bars).stream().filter(n -> n instanceof Button).map(n -> (Button) n).reduce((a, c) -> c).orElseThrow().fire());
        idle();
    }

    @Test
    public void theRealSenderIsSeen() {
        var bank = new de.schliweb.carrier.core.Address("Bank Service <service@bank.example>", "x@evil.example");
        assertEquals("x@evil.example", Paper.senders(List.of(bank)));
        assertEquals("x@evil.example", Window.shortly("service@bank.example <x@evil.example>"));
        assertEquals("Erika", Window.shortly("Erika <erika@example.org>"));
        String odd = Paper.senders(List.of(new de.schliweb.carrier.core.Address("B ".repeat(700), "bank.example" + "a".repeat(5000) + "@evil.example")));
        assertTrue(odd, odd.length() < 320 && odd.endsWith("a@evil.example>"));
    }

    @Test
    public void anAnswerToAStrangerAsWellIsSaid() throws Exception {
        letters();
        post.put("INBOX", "From: chef@example.org\nReply-To: chef@example.org, x@evil.example\nSubject: Eilt\n\nx\n", "", Instant.now());
        withAccount();
        select(0);
        assertTrue(all(window.paper).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("x@evil.example")));
        picture("reply-to");
    }

    @Test
    public void picturesHaveAnEnd() throws Exception {
        withAccount();
        run(() -> {
            Paper paper = window.paper;
            int[] pixels = new int[8_000_000];
            for (int i = 0; i < 5; i++) {
                assertTrue(paper.hasRoom());
                paper.picture(i, new Workshop.Picture(4000, 2000, pixels));
            }
            assertFalse(paper.hasRoom());
            paper.clear();
            assertTrue(paper.hasRoom());
        });
    }

    @Test
    public void anotherServerInTheSettingsGetsNoPassword() throws Exception {
        withSender();
        run(() -> window.close());
        window = null;
        Path file = data.resolve("accounts.properties");
        String kept = java.nio.file.Files.readString(file);
        java.nio.file.Files.writeString(file, kept.replace("0.sender.port=" + office.port(), "0.sender.port=1"));
        post.commands.clear();
        start();
        until("said", () -> bars().stream().anyMatch(bar -> bar.contains("außerhalb von Carrier geändert")));
        assertEquals(Doing.NO_PASSWORD, window.desk.collectors().get(0).state().doing());
        assertEquals("", window.desk.collectors().get(0).account().sender().pin());
        org.junit.Assert.assertThrows(java.io.IOException.class, () -> window.desk.checkSender(window.desk.collectors().get(0).account()));
        // as it was: the password is good again
        run(() -> window.close());
        window = null;
        java.nio.file.Files.writeString(file, kept);
        start();
        upToDate();
        assertTrue(bars().toString(), bars().isEmpty());
    }

    @Test
    public void anOldDraftPutBackIsSaid() throws Exception {
        withSender();
        run(window.write::fire);
        Writing writing = writing();
        run(() -> {
            writing.subject.setText("Alt");
            writing.text.setText("überholt");
        });
        kept(writing);
        Path drafts = data.resolve("drafts");
        Path one;
        try (var all = java.nio.file.Files.list(drafts)) {
            one = all.findFirst().orElseThrow();
        }
        byte[] old = java.nio.file.Files.readAllBytes(one);
        nextLeave(Dialogs.Leave.DISCARD);
        run(writing::close);
        until("gone", () -> left() == 0);
        run(() -> window.close());
        window = null;
        java.nio.file.Files.write(one, old);
        for (int i = 0; i < 2; i++) { // not only once
            start();
            until("said", () -> bars().stream().anyMatch(bar -> bar.contains("älterer Entwurf")));
            picture("old-draft");
            run(() -> window.close());
            window = null;
        }
    }

    @Test
    public void olderLettersPutBackAreFetchedAnew() throws Exception {
        letters();
        withAccount();
        run(() -> window.close());
        window = null;
        Path files = data.resolve("accounts");
        java.util.Map<Path, byte[]> old = new java.util.HashMap<>();
        try (var all = java.nio.file.Files.walk(files)) {
            for (Path one : all.filter(java.nio.file.Files::isRegularFile).toList()) {
                old.put(one, java.nio.file.Files.readAllBytes(one));
            }
        }
        post.put("INBOX", "From: x@example.org\nSubject: Neu\n\nx\n", "", Instant.now());
        start();
        upToDate();
        run(() -> window.close());
        window = null;
        post.commands.clear();
        start();
        upToDate();
        assertTrue(post.commands.stream().noneMatch(c -> c.contains("BODY")));
        run(() -> window.close());
        window = null;
        for (var one : old.entrySet()) {
            java.nio.file.Files.write(one.getKey(), one.getValue());
        }
        start();
        upToDate();
        assertTrue(post.commands.stream().filter(c -> c.contains("BODY")).count() > 0);
        assertEquals(42, (int) get(() -> window.list.getItems().size()));
    }
}
