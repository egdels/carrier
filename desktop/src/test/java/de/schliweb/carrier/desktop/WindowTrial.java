package de.schliweb.carrier.desktop;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import de.schliweb.carrier.core.Account;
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
        throw new AssertionError("did not happen: " + what + "; " + get(window.status::getText));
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

    @Test
    public void lettersAreListedReadAndFound() throws Exception {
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

    @Test
    public void linksAskAndAttachmentsAreMarked() throws Exception {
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
        assertEquals(Post.PASSWORD, secrets.get("password:" + id));

        run(() -> window.close());
        window = null;
        Path file = data.resolve("accounts.properties");
        String kept = java.nio.file.Files.readString(file);
        java.nio.file.Files.writeString(file, kept.replaceAll("0.pin=..", "0.pin=" + (post.fingerprint().startsWith("AA") ? "BB" : "AA")));
        start();
        until("bar", () -> window.bars.getChildren().size() == 1);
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
        Account known = (Account) dialog.get().getResult();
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

    /** Such links are clicked in letters of strangers. */
    @Test
    public void aLinkToAnAddressOnlyBringsAddressAndSubject() throws Exception {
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

    @Test
    public void whatIsMissingIsSaid() throws Exception {
        withSender();
        post.boxes.remove("Sent");
        run(window.write::fire);
        Writing writing = writing();
        File good = temporary.newFile("gut.txt");
        run(() -> {
            writing.attachFiles(List.of(temporary.getRoot()));
            writing.attachFiles(List.of(good));
        });
        until("both looked at", () -> !writing.send.isDisabled());
        assertEquals(1, (int) get(() -> writing.attached.getChildren().size()));
        assertTrue("not hidden by the one that worked", get(writing.status::getText).contains("wurde nicht angehängt: Das ist ein Ordner"));
        run(() -> {
            writing.to.setText("karl@example.org");
            writing.subject.setText("x");
        });
        next(dialog -> assertTrue(all(dialog.getDialogPane().getContent()).stream().anyMatch(n -> n instanceof Label l && l.getText().contains("Die Mail ist gesendet"))));
        run(writing.send::fire);
        until("said", () -> fillers.isEmpty());
        assertEquals(1, office.taken.size());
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
        assertEquals("only adding and the notices are left", 3, (int) get(() -> window.accounts.getItems().size()));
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
        run(() -> writing.suggests.get(0).take());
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
}
