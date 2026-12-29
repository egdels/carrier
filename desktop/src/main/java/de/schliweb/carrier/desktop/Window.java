package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Keys;
import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Clean;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Collector.Doing;
import de.schliweb.carrier.core.Contacts;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Drafts;
import de.schliweb.carrier.core.Drafts.Spot;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Senders;
import de.schliweb.carrier.core.Shelf;
import de.schliweb.carrier.core.Tls;
import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javafx.animation.PauseTransition;
import javafx.application.ColorScheme;
import javafx.application.Platform;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.control.Menu;
import javafx.scene.control.MenuButton;
import javafx.scene.control.MenuItem;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.SplitPane;
import javafx.scene.control.TextField;
import javafx.scene.control.Tooltip;
import javafx.scene.control.TreeCell;
import javafx.scene.control.TreeItem;
import javafx.scene.control.TreeView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyCodeCombination;
import javafx.scene.input.KeyCombination;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.stage.Stage;
import javafx.util.Duration;

/** The window: folders, letters, and the one that is read. */
final class Window {
    interface Opener {
        /** May take a while, or ask the user: not called on JavaFX's thread. */
        Desk open(Desk.Listener listener) throws IOException;
    }

    /** A letter, and whose it is. */
    record Item(Collector collector, Entry entry) {
        boolean isSame(Item other) {
            return other != null && collector == other.collector && entry.uid() == other.entry.uid()
                    && entry.folder() == other.entry.folder();
        }
    }

    /** Names a letter, whatever else is known of it. */
    private record Key(Collector collector, int folder, long uid) {
        static Key of(Item item) {
            return new Key(item.collector(), item.entry().folder(), item.entry().uid());
        }
    }

    /** A line on the left: an account ({@code folder} is null) or one of its folders. */
    record Place(String account, String name, Shelf.Folder folder, int unread) {
        /** The inboxes of all accounts in one list; there where there is more than one account. */
        boolean isAll() {
            return account.isEmpty();
        }

        boolean isSame(Place other) {
            return other != null && account.equals(other.account) && (folder == null ? other.folder == null
                    : other.folder != null && folder.number() == other.folder.number());
        }
    }

    final Stage stage;
    final TreeView<Place> places = new TreeView<>(new TreeItem<>());
    final ListView<Item> list = new ListView<>();
    /** Back to the first letter; only there while the list stands well below it. */
    final Button toTop = new Button(text("list.top"));
    final TextField search = new TextField();
    final Button write = new Button(text("write.new"));
    final Label status = new Label();
    final Label count = new Label();
    final VBox bars = new VBox();
    final Paper paper;
    Dialogs dialogs;
    /** For the windows letters are written in; the tests answer in their place. */
    java.util.function.Function<Stage, Dialogs> dialogsFor = Dialogs::new;
    java.util.function.Consumer<Writing> showWriting = writing -> inFront(writing.stage, true);
    /** The tests look at it. */
    java.util.function.Consumer<String> browser = Window::browse;
    Desk desk;
    Notices notices = Notices.NONE;
    private final PauseTransition telling = new PauseTransition(Duration.seconds(2));
    private final List<Item> news = new ArrayList<>();
    /** Letters begun and neither sent nor thrown away, that are not open. */
    private List<Unsent> unsent = List.of();

    /** Only what is shown of a letter left behind; the letter itself, with all its files, is read when it is taken up. */
    private record Unsent(String key, String account, String subject, boolean wasSending, long time, boolean isOld) {}
    private record Open(java.util.function.Supplier<String> account, Spot replaced, Writing writing) {}

    /** By their names here. */
    private final Map<String, Open> open = new java.util.LinkedHashMap<>();
    boolean isLeaving;
    /** The number of the letter the {@link Workshop} has open; of the thread for letters only. */
    private int inWorkshop;
    private volatile Contacts contacts;
    /** Where {@link #reading} was when it was opened: folders may get other numbers. */
    private Spot readingSpot = Spot.NONE;
    private static final javafx.scene.input.DataFormat LETTERS = new javafx.scene.input.DataFormat("application/x-carrier-letters");

    private final Opener opener;
    private final BorderPane root = new BorderPane();
    final javafx.scene.control.MenuBar menus = new javafx.scene.control.MenuBar();
    private final Label nothing = new Label();
    final Button first = new Button(text("account.new"));
    final MenuButton accounts = new MenuButton(text("accounts"));
    private final Map<String, Collector.State> states = new HashMap<>();
    /** Lists and searches; a newer one makes the one before give up. */
    private final ExecutorService lists = worker("lists");
    /** The letter that is read, its pictures and what is saved of it, one after the other. */
    private final ExecutorService letters = worker("letters");
    private final AtomicInteger waiting = new AtomicInteger();
    private final PauseTransition typing = new PauseTransition(Duration.millis(150));
    private final PauseTransition settling = new PauseTransition(Duration.millis(250));
    private final javafx.animation.Timeline day;
    private volatile int listNumber;
    private volatile int letterNumber;
    private Item reading;
    /** What is changed on the server, one after the other. */
    private final ExecutorService changes = worker("changes");
    /** On their way elsewhere: out of the list at once, and back in it if that does not work. */
    private final Set<Key> hidden = new HashSet<>();
    /** A letter only passed by was not read. */
    private final PauseTransition seen = new PauseTransition(Duration.seconds(1));
    private final PauseTransition undoing = new PauseTransition(Duration.seconds(60));
    private Runnable undo;
    final HBox done = new HBox(10);
    final Button remove = new Button(text("remove"));
    final MenuButton move = new MenuButton(text("move"));
    private final Menu moveHere = new Menu(text("move"));
    private List<?> targets = List.of();
    private boolean isFilling;
    private boolean isClosed;
    private LocalDate today = LocalDate.now();

    Window(Stage stage, Opener opener) {
        this.stage = stage;
        this.opener = opener;
        dialogs = new Dialogs(stage);
        paper = new Paper(this::openLink, this::save, this::answer);
        search.setPromptText(text("search.hint"));
        search.setAccessibleText(text("search.hint"));
        search.setId("search");
        search.textProperty().addListener((o, was, is) -> typing.playFromStart());
        typing.setOnFinished(e -> fillList(true));
        search.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                search.clear();
            } else if (e.getCode() == KeyCode.DOWN && !list.getItems().isEmpty()) {
                list.requestFocus();
                list.getSelectionModel().clearAndSelect(0);
            }
        });
        HBox.setHgrow(search, Priority.ALWAYS);
        Button refresh = new Button(text("refresh"));
        refresh.setTooltip(new Tooltip(text("refresh.tip")));
        refresh.setOnAction(e -> refresh());
        write.setOnAction(e -> writeTo(List.of(), ""));
        write.setTooltip(new Tooltip(text("write.new.tip")));
        write.setDisable(true);
        write.getStyleClass().add("filled"); // what the window is for besides reading
        HBox top = new HBox(8, write, search, refresh, accounts);
        top.getStyleClass().add("top");
        top.setAlignment(Pos.CENTER);
        for (Region one : List.of(write, refresh, accounts)) {
            one.setMinWidth(Region.USE_PREF_SIZE);
        }

        places.setShowRoot(false);
        places.setCellFactory(view -> new PlaceCell());
        places.getSelectionModel().selectedItemProperty().addListener((o, was, is) -> {
            if (!isFilling && is != null) {
                if (search.getText().isEmpty()) {
                    fillList(true);
                } else {
                    search.clear(); // choosing a folder ends the search
                }
            }
        });
        list.setCellFactory(view -> new ItemCell());
        list.setFixedCellSize(ROW);
        nothing.getStyleClass().add("quiet");
        nothing.setWrapText(true);
        nothing.setPadding(new Insets(20));
        first.setMnemonicParsing(false);
        first.setOnAction(e -> newAccount(true));
        first.managedProperty().bind(first.visibleProperty());
        first.setVisible(false);
        javafx.scene.layout.VBox empty = new javafx.scene.layout.VBox(4, nothing, first);
        empty.setAlignment(Pos.CENTER);
        list.setPlaceholder(empty);
        list.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);
        list.getSelectionModel().getSelectedItems().addListener((javafx.collections.ListChangeListener<Item>) change -> {
            if (!isFilling) {
                chosen();
            }
        });
        list.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.DELETE || e.getCode() == KeyCode.BACK_SPACE) {
                remove();
                e.consume();
            }
        });
        KeyCodeCombination up = new KeyCodeCombination(KeyCode.UP, KeyCombination.SHORTCUT_DOWN);
        list.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED, e -> {
            if (up.match(e)) {
                list.scrollTo(0);
                e.consume();
            }
        });
        toTop.setTooltip(new Tooltip(up.getDisplayText()));
        toTop.getStyleClass().add("totop");
        toTop.setVisible(false);
        toTop.setOnAction(e -> {
            list.requestFocus(); // the button goes away
            list.scrollTo(0);
        });
        list.skinProperty().addListener((o, was, is) -> {
            if (list.lookup(".virtual-flow") instanceof javafx.scene.control.skin.VirtualFlow<?> flow) {
                toTop.visibleProperty().bind(javafx.beans.binding.Bindings.createBooleanBinding(() -> {
                    double room = list.getHeight();
                    double above = flow.getPosition() * (list.getItems().size() * list.getFixedCellSize() - room);
                    return above > room / 2;
                }, flow.positionProperty(), list.itemsProperty(), list.heightProperty(), list.fixedCellSizeProperty()));
            }
        });
        MenuItem asRead = new MenuItem(text("mark.read"));
        asRead.setOnAction(e -> mark(selected(), Entry.SEEN, true, true));
        MenuItem asUnread = new MenuItem(text("mark.unread"));
        asUnread.setOnAction(e -> mark(selected(), Entry.SEEN, false, true));
        MenuItem delete = new MenuItem(text("remove"));
        delete.setOnAction(e -> remove());
        MenuItem star = new MenuItem(text("mark.star"));
        star.setOnAction(e -> star());
        ContextMenu menu = new ContextMenu(asRead, asUnread, star, new javafx.scene.control.SeparatorMenuItem(), moveHere, delete);
        menu.setOnShowing(e -> star.setText(text(areStarred() ? "mark.nostar" : "mark.star")));
        list.setContextMenu(menu);
        telling.setOnFinished(e -> tellNews());
        remove.setOnAction(e -> remove());
        remove.setTooltip(new Tooltip(text("remove.tip")));
        seen.setOnFinished(e -> {
            if (reading != null) {
                mark(List.of(reading), Entry.SEEN, true, false);
            }
        });
        undoing.setOnFinished(e -> forgetUndo());
        count.getStyleClass().add("quiet");
        count.setMinWidth(0);
        count.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(count, Priority.ALWAYS);
        remove.setMinWidth(Region.USE_PREF_SIZE);
        move.setMinWidth(Region.USE_PREF_SIZE);
        order.setId("order");
        order.setMinWidth(Region.USE_PREF_SIZE);
        order.setAccessibleText(text("order"));
        order.setTooltip(new javafx.scene.control.Tooltip(text("order")));
        javafx.scene.control.ToggleGroup orders = new javafx.scene.control.ToggleGroup();
        for (de.schliweb.carrier.core.Order one : de.schliweb.carrier.core.Order.values()) {
            javafx.scene.control.RadioMenuItem item = new javafx.scene.control.RadioMenuItem(switch (one) {
                case NEWEST -> text("order.newest");
                case OLDEST -> text("order.oldest");
                case SENDER -> text("order.sender");
                case SUBJECT -> text("order.subject");
                case LARGEST -> text("order.largest");
            });
            item.setToggleGroup(orders);
            item.setUserData(one);
            item.setOnAction(e -> setOrder(one));
            order.getItems().add(item);
        }
        HBox above = new HBox(6, count, order, remove, move);
        above.setAlignment(Pos.CENTER_LEFT);
        above.getStyleClass().add("above");
        fillTargets();
        StackPane letters = new StackPane(list, toTop);
        StackPane.setAlignment(toTop, Pos.BOTTOM_CENTER);
        StackPane.setMargin(toTop, new Insets(0, 0, 14, 0));
        VBox middle = new VBox(above, letters);
        middle.getStyleClass().add("middle");
        VBox.setVgrow(letters, Priority.ALWAYS);

        SplitPane split = new SplitPane(places, middle, paper);
        split.setDividerPositions(0.19, 0.5);
        SplitPane.setResizableWithParent(places, false);
        SplitPane.setResizableWithParent(middle, false);
        places.setMinWidth(130);
        middle.setMinWidth(220);
        status.getStyleClass().add("status");
        status.setTextOverrun(OverrunStyle.ELLIPSIS);
        status.getStyleClass().add("quiet");
        root.setTop(new VBox(menus(asRead, asUnread), top, bars));
        root.setCenter(split);
        done.setAlignment(Pos.CENTER_LEFT);
        done.getStyleClass().add("bar");
        done.managedProperty().bind(done.visibleProperty());
        done.setVisible(false);
        root.setBottom(new VBox(done, status));
        root.setStyle(typed());
        Scene scene = new Scene(root, 1180, 760);
        scene.getStylesheets().add(Window.class.getResource("style.css").toExternalForm());
        // Cmd/Ctrl+F, R, N and the others stand in the menus, where they can be read.
        // in a text field it is the field that takes it
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.Z, KeyCombination.SHORTCUT_DOWN), this::undo);
        Platform.Preferences system = Platform.getPreferences();
        system.colorSchemeProperty().addListener((o, was, is) -> dark(is == ColorScheme.DARK));
        dark(system.getColorScheme() == ColorScheme.DARK);
        settling.setOnFinished(e -> {
            fillPlaces();
            fillList(false);
        });
        // the times in the list are of today
        day = new javafx.animation.Timeline(new javafx.animation.KeyFrame(Duration.minutes(1), e -> {
            if (!LocalDate.now().equals(today)) {
                today = LocalDate.now();
                list.refresh();
            }
        }));
        day.setCycleCount(javafx.animation.Animation.INDEFINITE);
        day.play();
        stage.setOnCloseRequest(e -> {
            if (!mayLeave()) {
                e.consume();
            }
        });
        stage.setScene(scene);
        stage.setTitle("Carrier");
        icon(stage);
        stage.setMinWidth(700);
        stage.setMinHeight(400);
        fillAccounts();
    }

    /** The size of the type in all windows, in pixels; 13 is the usual one. */
    static final double USUAL = 13;

    /** How high a row of the list is in the usual type: three lines and room around them. */
    private static final double ROW = 78;
    static volatile double type = USUAL;

    static String typed() {
        return "-fx-font-size: " + type + "px;";
    }

    /** Larger, smaller, or as usual (0); up to twice the usual size. Kept for the next time. */
    void type(int step) {
        double wanted = step == 0 ? USUAL : Math.round(type * (step > 0 ? 1.15 : 1 / 1.15));
        setType(wanted);
        if (desk != null) {
            Desk to = desk;
            work(lists, () -> {
                to.setType(type);
                return null;
            }, (nothing, problem) -> { });
        }
    }

    private void setType(double wanted) {
        type = Math.max(10, Math.min(2 * USUAL, wanted));
        root.setStyle(typed());
        list.setFixedCellSize(Math.ceil(ROW * type / USUAL));
        paper.large(type > 1.3 * USUAL);
        open.values().forEach(one -> one.writing().stage.getScene().getRoot().setStyle(typed()));
    }

    void dark(boolean is) {
        root.getStyleClass().remove("dark");
        if (is) {
            root.getStyleClass().add("dark");
        }
    }

    private static ExecutorService worker(String name) {
        return Executors.newSingleThreadExecutor(run -> {
            Thread thread = new Thread(run, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private interface Task<T> {
        T run() throws Exception;
    }

    private interface Done<T> {
        void done(T result, Exception problem);
    }

    private <T> void work(ExecutorService on, Task<T> task, Done<T> done) {
        if (isClosed) {
            return; // a timer that was still running
        }
        waiting.incrementAndGet();
        on.submit(() -> {
            T result = null;
            Exception problem = null;
            try {
                result = task.run();
            } catch (Exception e) {
                problem = e;
            } catch (Error e) { // out of memory, for example
                problem = new IOException(e);
            }
            T its = result;
            Exception e = problem;
            Platform.runLater(() -> {
                waiting.decrementAndGet();
                if (!isClosed) {
                    done.done(its, e);
                }
            });
        });
    }

    /** For the tests. */
    boolean isBusy() {
        return waiting.get() > 0 || seen.getStatus() == javafx.animation.Animation.Status.RUNNING
                || typing.getStatus() == javafx.animation.Animation.Status.RUNNING
                || settling.getStatus() == javafx.animation.Animation.Status.RUNNING;
    }

    /** What {@link #isBusy} goes by, for a test that waited in vain. */
    String busy() {
        return "waiting for " + waiting.get() + ", seen " + seen.getStatus() + ", typing " + typing.getStatus() + ", settling "
                + settling.getStatus();
    }

    // ---- Beginning and end

    void open() {
        bars.getChildren().clear();
        status.setText(text("opening"));
        work(lists, () -> opener.open(new Desk.Listener() {
            @Override
            public void changed(String account) {
                Platform.runLater(Window.this::settle);
            }

            @Override
            public void state(String account, Collector.State state) {
                Platform.runLater(() -> Window.this.state(account, state));
            }

            @Override
            public void arrived(String account, List<Entry> fresh) {
                Platform.runLater(() -> {
                    Collector collector = desk == null || isClosed ? null : desk.collector(account);
                    if (collector != null) {
                        fresh.forEach(entry -> news.add(new Item(collector, entry)));
                        telling.playFromStart(); // several come together
                    }
                });
            }
        }), (made, problem) -> {
            if (problem != null) {
                status.setText("");
                bar(problem instanceof Desk.AlreadyRunning ? text("already") : text("cannotopen", Show.problem(problem)),
                        text("again"), this::open);
                return;
            }
            desk = made;
            ordered = made.order();
            order.getItems().forEach(item -> ((javafx.scene.control.RadioMenuItem) item).setSelected(item.getUserData() == ordered));
            setType(made.type());
            double[] size = made.size();
            if (size != null && !stage.isMaximized() && !stage.isFullScreen()) {
                var screen = javafx.stage.Screen.getPrimary().getVisualBounds();
                stage.setWidth(Math.min(size[0], screen.getWidth()));
                stage.setHeight(Math.min(size[1], screen.getHeight()));
            }
            fillAccounts();
            fillPlaces();
            showStates();
            fillList(true);
            findUnsent();
            if (desk.collectors().isEmpty()) {
                Platform.runLater(() -> newAccount(true));
            }
            String link = calledFor;
            calledFor = null;
            if (link != null) {
                called(link);
            }
        });
    }

    /** What another program asked for before the letters were open; the last one counts. */
    private String calledFor;

    /**
     * Another program asks for a letter to an address: a mailto link in a browser. It gets what such a link
     * gets inside a letter, the address and the subject, and nothing is sent without the user.
     */
    void called(String link) {
        if (Called.link(link) == null || isClosed) {
            return;
        }
        if (desk == null) {
            calledFor = link;
            return;
        }
        if (stage.isIconified()) {
            stage.setIconified(false);
        }
        stage.toFront();
        writeTo(link);
    }

    /** Letters being written are asked about first; one that stays keeps the app open. */
    boolean mayLeave() {
        isLeaving = true;
        for (Open one : List.copyOf(open.values())) {
            one.writing().stage.toFront();
            if (!one.writing().askToClose() && !one.writing().isBusy()) {
                isLeaving = false;
                return false;
            }
        }
        return open.isEmpty(); // else it ends once the last one is saved
    }

    void close() {
        isClosed = true;
        typing.stop();
        settling.stop();
        seen.stop();
        undoing.stop();
        telling.stop();
        day.stop();
        lists.shutdown();
        letters.shutdown();
        changes.shutdown();
        try { // what was just deleted is to be gone, but nobody waits for a dead server
            changes.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (desk != null) {
            try {
                if (!stage.isMaximized() && !stage.isFullScreen() && !stage.isIconified()
                        && stage.getWidth() > 0 && stage.getHeight() > 0) {
                    desk.setSize(stage.getWidth(), stage.getHeight());
                }
                desk.close();
            } catch (IOException e) {
                System.getLogger("Window").log(System.Logger.Level.WARNING, "closing", e);
            }
        }
    }

    /** Letters come in crowds at first: the lists follow a few times in a second at most. */
    private void settle() {
        if (settling.getStatus() != javafx.animation.Animation.Status.RUNNING) {
            // What was searched for is searched for anew, in all there is: that less often.
            settling.setDuration(Duration.millis(search.getText().isBlank() ? 250 : 1500));
            settling.playFromStart();
        }
    }

    private void refresh() {
        if (desk != null) {
            desk.refresh();
        }
    }

    // ---- How the accounts are

    private void state(String account, Collector.State state) {
        Collector.State before = states.put(account, state);
        if (before == null || before.doing() != state.doing() || state.doing() == Doing.FETCHING
                || state.doing() == Doing.OFFLINE) {
            showStates();
        }
    }

    private void showStates() {
        if (desk == null || isClosed) {
            return;
        }
        List<Collector> all = desk.collectors();
        List<String> words = new ArrayList<>();
        bars.getChildren().clear();
        if (!desk.keepsPasswords()) {
            bar(text("account.memory"), null, null);
        }
        for (Collector one : all) {
            Collector.State state = one.state();
            Account account = one.account();
            words.add((all.size() > 1 ? account.name() + ": " : "") + Show.state(state));
            switch (state.doing()) {
                case LOGIN_REFUSED, NO_PASSWORD -> bar(desk.isChangedElsewhere(account.id())
                        ? text("account.changedelsewhere", account.name(), account.host(), account.sender() == null ? "–" : account.sender().host())
                        : account.name() + ": " + Show.state(state), text("password.enter"),
                        () -> dialogs.password(account).ifPresent(password -> put(account, password)));
                case UNKNOWN_CERTIFICATE -> bar(account.name() + ": " + Show.state(state), text("certificate.look"), () -> {
                    if (state.reason() instanceof Tls.Unknown unknown && dialogs.certificate(account.host(), unknown,
                            !one.shelf().folders().isEmpty())) { // it was there before, without having been asked about
                        put(account.withPin(unknown.fingerprint()), null);
                    }
                });
                default -> { }
            }
        }
        for (Unsent one : unsent) {
            Collector its = desk.collector(one.account());
            if (its != null) {
                String name = one.subject().isBlank() ? text("letter.nosubject") : one.subject();
                bar(text(one.isOld() ? "unsent.old" : one.wasSending() ? "unsent.maybe" : "unsent", name, Show.full(one.time())),
                        List.of(new Act(text("paper.resume"), () -> goOn(its, one)), new Act(text("write.discard.yes"), () -> discard(one))));
            }
        }
        status.setText(String.join("   ·   ", words));
    }

    private record Act(String name, Runnable run) {}

    private void bar(String words, String action, Runnable run) {
        bar(words, action == null ? List.of() : List.of(new Act(action, run)));
    }

    private void bar(String words, List<Act> acts) {
        Label label = new Label(words);
        label.setWrapText(true);
        label.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(label, Priority.ALWAYS);
        HBox bar = new HBox(10, label);
        for (Act act : acts) {
            Button button = new Button(act.name());
            button.setMnemonicParsing(false);
            button.setMinWidth(Region.USE_PREF_SIZE);
            button.setOnAction(e -> act.run().run());
            bar.getChildren().add(button);
        }
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("bar");
        bars.getChildren().add(bar);
    }

    private void fillAccounts() {
        accounts.getItems().clear();
        accounts.setDisable(desk == null);
        write.setDisable(desk == null || desk.collectors().isEmpty());
        MenuItem add = new MenuItem(text("account.new.menu"));
        add.setOnAction(e -> newAccount(false));
        for (Collector collector : desk == null ? List.<Collector>of() : desk.collectors()) {
            Menu menu = new Menu(collector.account().name());
            menu.setMnemonicParsing(false);
            menu.getItems().addAll(accountItems(collector));
            accounts.getItems().add(menu);
        }
        if (!accounts.getItems().isEmpty()) {
            accounts.getItems().add(new javafx.scene.control.SeparatorMenuItem());
        }
        accounts.getItems().add(add);
        if (desk != null) {
            MenuItem keys = new MenuItem(text("keys.menu"));
            keys.setOnAction(e -> showKeys());
            accounts.getItems().addAll(new javafx.scene.control.SeparatorMenuItem(), keys);
            var more = new javafx.scene.control.CheckMenuItem(text("notice.more"));
            more.setSelected(desk.tellsMore());
            more.setOnAction(e -> {
                try {
                    desk.setTellsMore(more.isSelected());
                } catch (IOException problem) {
                    dialogs.message(text("problem"), text("account.notkept", Show.problem(problem)));
                }
            });
            accounts.getItems().addAll(new javafx.scene.control.SeparatorMenuItem(), more);
        }
    }

    /**
     * Once the menu it was chosen from has closed: on Windows that puts the window the menu stands in to the front
     * again, before whatever was opened meanwhile.
     *
     * @param isNew it is not shown yet; one that is not new may have been closed until then, and stays so
     */
    static void inFront(Stage stage, boolean isNew) {
        Platform.runLater(() -> {
            if (isNew) {
                stage.show();
            } else if (!stage.isShowing()) {
                return;
            }
            stage.setIconified(false);
            stage.toFront();
            stage.requestFocus();
        });
    }

    /** Its picture for the title bar. A Mac shows none there, and would show it in the Dock in place of the window. */
    static void icon(Stage stage) {
        if (!System.getProperty("os.name").startsWith("Mac")) {
            stage.getIcons().setAll(icons());
        }
    }

    static List<javafx.scene.image.Image> icons() {
        String from = Window.class.getResource("icon.png").toExternalForm();
        return java.util.stream.Stream.of(16, 32, 48, 256).map(size -> new javafx.scene.image.Image(from, size, size, true, true)).toList();
    }

    private void showKeys() {
        dialogs.keys(desk);
        if (reading != null) {
            read(reading); // the letter that is open may read differently now
        }
    }

    /** What can be done with an account: above in the menu, and on its name on the left. */
    private List<MenuItem> accountItems(Collector collector) {
        MenuItem change = new MenuItem(text("account.change.menu"));
        change.setOnAction(e -> changeAccount(collector.account()));
        MenuItem sender = new MenuItem(text("sender.menu"));
        sender.setOnAction(e -> askSender(collector.account(), null));
        MenuItem gone = new MenuItem(text("account.remove.menu"));
        gone.setOnAction(e -> removeAccount(collector.account()));
        MenuItem folder = new MenuItem(text("folder.new.menu"));
        folder.setOnAction(e -> dialogs.folder(collector.account()).ifPresent(name -> work(changes, () -> collector.makeFolder(name),
                (made, problem) -> changed(List.of(), problem, "folder.new.failed"))));
        List<MenuItem> items = new ArrayList<>(List.of(change, sender, folder, gone));
        if (desk.collectors().size() > 1) {
            var usual = new javafx.scene.control.CheckMenuItem(text("account.usual"));
            usual.setSelected(collector.account().id().equals(desk.usual().account().id()));
            usual.setOnAction(e -> work(lists, () -> {
                desk.setUsual(collector.account().id());
                return null;
            }, (nothing, problem) -> accountsChanged(problem)));
            items.add(2, usual);
        }
        return items;
    }

    private void newAccount(boolean isFirst) {
        dialogs.account(null, isFirst, desk.keepsPasswords()).ifPresent(filled -> put(filled.account(), filled.password()));
    }

    private void changeAccount(Account account) {
        dialogs.account(account, false, desk.keepsPasswords()).ifPresent(filled -> put(filled.account(), filled.password()));
    }

    private void put(Account account, String password) {
        work(lists, () -> {
            desk.put(account, password);
            return null;
        }, (nothing, problem) -> accountsChanged(problem));
    }

    private void removeAccount(Account account) {
        if (open.values().stream().anyMatch(one -> one.account().get().equals(account.id()))) {
            dialogs.message(text("account.remove"), text("account.writing", account.name()));
            return;
        }
        if (!dialogs.remove(account)) {
            return;
        }
        work(lists, () -> {
            desk.remove(account.id());
            return null;
        }, (nothing, problem) -> {
            states.remove(account.id());
            accountsChanged(problem);
        });
    }

    private void accountsChanged(Exception problem) {
        if (reading != null && !desk.collectors().contains(reading.collector())) {
            endReading();
        }
        fillAccounts();
        fillPlaces();
        showStates();
        fillList(true);
        if (problem != null) {
            dialogs.message(text("problem"), text("account.notkept", Show.problem(problem)));
        }
    }

    // ---- Folders

    private void fillPlaces() {
        if (desk == null) {
            return;
        }
        Place selected = place();
        TreeItem<Place> top = new TreeItem<>();
        TreeItem<Place> again = null;
        TreeItem<Place> inbox = null;
        int unreadInAll = desk.collectors().stream().mapToInt(one -> one.folder("inbox") == null ? 0
                : one.shelf().unread(one.folder("inbox").number())).sum();
        if (desk.collectors().size() > 1) {
            // Who has several mailboxes wants to see what has come, not to look into each of them.
            TreeItem<Place> all = new TreeItem<>(new Place("", text("places.all"), null, unreadInAll));
            top.getChildren().add(all);
            inbox = all;
            if (all.getValue().isSame(selected)) {
                again = all;
            }
        }
        for (Collector collector : desk.collectors()) {
            Account account = collector.account();
            TreeItem<Place> item = new TreeItem<>(new Place(account.id(), account.name(), null, 0));
            item.setExpanded(places.getRoot().getChildren().stream().filter(i -> i.getValue().isSame(item.getValue()))
                    .allMatch(TreeItem::isExpanded));
            for (Shelf.Folder folder : Collector.order(collector.shelf().folders())) {
                TreeItem<Place> child = new TreeItem<>(new Place(account.id(), Show.folder(folder), folder,
                        collector.shelf().unread(folder.number())));
                item.getChildren().add(child);
                if (child.getValue().isSame(selected)) {
                    again = child;
                }
                if (inbox == null && folder.role().equals("inbox")) {
                    inbox = child;
                }
            }
            if (item.getValue().isSame(selected)) {
                again = item;
            }
            top.getChildren().add(item);
        }
        notices.badge(unreadInAll);
        boolean isNew = again == null;
        isFilling = true;
        places.setRoot(top);
        TreeItem<Place> wanted = isNew ? inbox : again;
        if (wanted != null) {
            places.getSelectionModel().select(wanted);
        }
        isFilling = false;
        if (isNew && wanted != null) {
            fillList(true);
        }
    }

    /**
     * Everything that can be done, in the menus of the window (on a Mac at the top of the screen): what is
     * otherwise only behind the right mouse button can be reached with the keyboard here, and the keys are named.
     */
    private javafx.scene.control.MenuBar menus(MenuItem asRead, MenuItem asUnread) {
        MenuItem fresh = item("write.new", KeyCode.N, false, write::fire);
        MenuItem look = item("refresh", KeyCode.R, false, this::refresh);
        MenuItem find = item("menu.search", KeyCode.F, false, () -> {
            search.requestFocus();
            search.selectAll();
        });
        MenuItem toLetter = item("menu.toletter", KeyCode.L, false, paper::focus);
        MenuItem read = item("mark.read", KeyCode.R, true, asRead::fire);
        MenuItem unread = item("mark.unread", KeyCode.U, true, asUnread::fire);
        MenuItem star = item("menu.star", KeyCode.M, true, this::star);
        MenuItem gone = item("remove", null, false, this::remove);
        MenuItem back = item("menu.undo", null, false, this::undo);
        Menu mail = new Menu(text("menu.mail"), null, fresh, look, find, toLetter, new javafx.scene.control.SeparatorMenuItem(),
                read, unread, star, gone, back);
        MenuItem rename = item("folder.rename.menu", null, false, () -> {
            if (place() != null && place().folder() != null && Collector.isOwn(place().folder())) {
                renameFolder(place());
            }
        });
        MenuItem delete = item("folder.delete.menu", null, false, () -> {
            if (place() != null && place().folder() != null && Collector.isOwn(place().folder())) {
                deleteFolder(place());
            }
        });
        MenuItem empty = item("trash.empty", null, false, () -> {
            if (place() != null && place().folder() != null && place().folder().role().equals("trash")) {
                emptyTrash(place());
            }
        });
        Menu folder = new Menu(text("menu.folder"), null, rename, delete, empty);
        folder.setOnShowing(e -> {
            Shelf.Folder in = place() == null ? null : place().folder();
            rename.setDisable(in == null || !Collector.isOwn(in));
            delete.setDisable(in == null || !Collector.isOwn(in));
            empty.setDisable(in == null || !in.role().equals("trash"));
        });
        Menu help = new Menu(text("menu.help"), null, item("menu.about", null, false, () -> dialogs.about()));
        Menu view = new Menu(text("menu.view"), null, item("menu.larger", KeyCode.PLUS, false, () -> type(1)),
                item("menu.smaller", KeyCode.MINUS, false, () -> type(-1)), item("menu.usual", KeyCode.DIGIT0, false, () -> type(0)));
        menus.getMenus().setAll(mail, folder, view, help);
        menus.setUseSystemMenuBar(true);
        return menus;
    }

    private static MenuItem item(String name, KeyCode key, boolean withShift, Runnable does) {
        MenuItem item = new MenuItem(text(name));
        item.setOnAction(e -> does.run());
        if (key != null) {
            item.setAccelerator(withShift ? new KeyCodeCombination(key, KeyCombination.SHORTCUT_DOWN, KeyCombination.SHIFT_DOWN)
                    : new KeyCodeCombination(key, KeyCombination.SHORTCUT_DOWN));
        }
        return item;
    }

    Place place() {
        TreeItem<Place> item = places.getSelectionModel().getSelectedItem();
        return item == null ? null : item.getValue();
    }

    private final class PlaceCell extends TreeCell<Place> {
        private final Label name = new Label();
        private final Label unread = new Label();
        private final HBox box;

        PlaceCell() {
            Region space = new Region();
            HBox.setHgrow(space, Priority.ALWAYS);
            name.setMinWidth(0);
            unread.setMinWidth(Region.USE_PREF_SIZE);
            unread.getStyleClass().add("unread");
            box = new HBox(6, name, space, unread);
            box.setAlignment(Pos.CENTER_LEFT);
            box.setMinWidth(0);
            box.setPrefWidth(1); // the name is cut, instead of a bar for scrolling sideways
            setOnDragOver(e -> {
                if (e.getDragboard().hasContent(LETTERS) && canDrop(getItem())) {
                    e.acceptTransferModes(javafx.scene.input.TransferMode.MOVE);
                    e.consume();
                }
            });
            setOnDragEntered(e -> {
                if (e.getDragboard().hasContent(LETTERS) && canDrop(getItem())) {
                    getStyleClass().add("target");
                }
            });
            setOnDragExited(e -> getStyleClass().removeAll("target"));
            setOnDragDropped(e -> {
                boolean is = e.getDragboard().hasContent(LETTERS) && canDrop(getItem());
                e.setDropCompleted(is);
                e.consume();
                if (is) {
                    Place place = getItem();
                    Platform.runLater(() -> drop(place)); // a question must not come while the mouse is held
                }
            });
        }

        @Override
        protected void updateItem(Place place, boolean isEmpty) {
            super.updateItem(place, isEmpty);
            setContextMenu(null);
            setMnemonicParsing(false);
            if (isEmpty || place == null) {
                setGraphic(null);
                return;
            }
            name.setText(place.name());
            name.getStyleClass().remove("strong");
            if (place.folder() == null) {
                name.getStyleClass().add("strong");
                Collector collector = desk.collector(place.account());
                if (collector != null) {
                    ContextMenu menu = new ContextMenu();
                    menu.getItems().addAll(accountItems(collector));
                    setContextMenu(menu);
                }
            } else if (place.folder().role().equals("trash")) {
                MenuItem empty = new MenuItem(text("trash.empty"));
                empty.setOnAction(e -> emptyTrash(place));
                setContextMenu(new ContextMenu(empty));
            } else if (Collector.isOwn(place.folder())) {
                MenuItem rename = new MenuItem(text("folder.rename.menu"));
                rename.setOnAction(e -> renameFolder(place));
                MenuItem gone = new MenuItem(text("folder.delete.menu"));
                gone.setOnAction(e -> deleteFolder(place));
                setContextMenu(new ContextMenu(rename, gone));
            }
            setAccessibleText(place.unread() == 0 ? name.getText() : text("said.folder", name.getText(), place.unread()));
            unread.setText(place.unread() == 0 ? "" : String.valueOf(place.unread()));
            unread.setVisible(place.unread() > 0);
            setGraphic(box);
        }
    }

    // ---- News

    private void tellNews() {
        List<Item> all = List.copyOf(news);
        news.clear();
        if (all.isEmpty() || stage.isFocused()) {
            return; // it is seen anyway
        }
        String many = text("notice.many", all.size());
        if (!desk.tellsMore()) {
            notices.show(all.size() == 1 ? text("notice.one") : many,
                    String.join(", ", all.stream().map(item -> item.collector().account().name()).distinct().toList()));
        } else if (all.size() == 1) {
            Entry one = all.get(0).entry();
            notices.show(one.from().isBlank() ? text("letter.nosender") : shortly(one.from()),
                    one.subject().isBlank() ? text("letter.nosubject") : one.subject());
        } else {
            notices.show(many, String.join(", ", all.stream().map(item -> shortly(item.entry().from())).distinct().limit(5).toList()));
        }
    }

    // ---- The letters of a folder, or those found

    private record Listed(List<Item> items) {}

    private List<Item> withoutHidden(List<Item> items) {
        return new ArrayList<>(items.stream().filter(item -> !hidden.contains(Key.of(item))).toList());
    }

    /** @param isOther another folder or search, not the same with something new in it */
    private void fillList(boolean isOther) {
        if (desk == null) {
            return;
        }
        List<String> terms = Folded.terms(search.getText());
        Place place = place();
        List<Collector> all = desk.collectors();
        int number = ++listNumber;
        work(lists, () -> number == listNumber ? listed(terms, place, all, () -> number != listNumber) : null,
                (listed, problem) -> {
            if (number != listNumber) {
                return;
            }
            if (problem != null) {
                nothing.setText(text("search.failed", Show.problem(problem)));
                show(List.of(), true);
                count.setText("");
                return;
            }
            boolean isNew = desk != null && desk.collectors().isEmpty();
            first.setVisible(isNew);
            boolean isAll = place != null && place.isAll();
            isAllShown = isAll && terms.isEmpty();
            nothing.setText(isNew ? text("start.none") : !terms.isEmpty() ? text("search.nothing")
                    : place == null || place.folder() == null && !isAll ? text("list.choose") : text("list.empty"));
            List<Item> items = hidden.isEmpty() ? listed.items() : withoutHidden(listed.items());
            count.setText(!terms.isEmpty() ? text(items.size() == 1 ? "search.one" : "search.count", items.size())
                    : place != null && (place.folder() != null || isAll) ? place.name() + " – " + items.size() : "");
            // While letters are fetched something changes a few times in a second, mostly elsewhere: a list
            // that is the same as the one shown is left as it is, with what is chosen in it and where it stands.
            if (isOther || !isShown(items)) {
                show(items, isOther);
            }
        });
    }

    private Listed listed(List<String> terms, Place place, List<Collector> all, BooleanSupplier isOutdated)
            throws IOException {
        List<Item> items = new ArrayList<>();
        if (!terms.isEmpty()) {
            for (Collector one : all) {
                for (Entry entry : one.shelf().find(terms, isOutdated)) {
                    items.add(new Item(one, entry));
                }
            }
            if (all.size() > 1) {
                items.sort(Comparator.comparingLong((Item item) -> item.entry().arrived()).reversed());
            }
        } else if (place != null && place.isAll()) {
            for (Collector one : all) {
                Shelf.Folder inbox = one.folder("inbox");
                if (inbox != null) {
                    for (Entry entry : one.shelf().list(inbox.number())) {
                        items.add(new Item(one, entry));
                    }
                }
            }
            items.sort(Comparator.comparingLong((Item item) -> item.entry().arrived()).reversed());
        } else if (place != null && place.folder() != null) {
            Collector one = desk.collector(place.account());
            if (one != null) {
                for (Entry entry : one.shelf().list(place.folder().number())) {
                    items.add(new Item(one, entry));
                }
            }
        }
        // each folder is kept newest first; another order is made here, for what is shown
        return new Listed(ordered == de.schliweb.carrier.core.Order.NEWEST ? items : ordered.sorted(items, Item::entry, java.util.Locale.getDefault()));
    }

    /** The order of the lists; chosen above the list and kept. */
    final javafx.scene.control.MenuButton order = new javafx.scene.control.MenuButton("\u2191\u2193"); // narrow: the name of the folder needs the room
    private volatile de.schliweb.carrier.core.Order ordered = de.schliweb.carrier.core.Order.NEWEST; // read where lists are made

    void setOrder(de.schliweb.carrier.core.Order wanted) {
        ordered = wanted;
        order.getItems().forEach(item -> ((javafx.scene.control.RadioMenuItem) item).setSelected(item.getUserData() == wanted));
        Desk now = desk;
        if (now != null) {
            work(lists, () -> {
                now.setOrder(wanted);
                return null;
            }, (nothing, problem) -> { });
        }
        fillList(true);
    }

    /** How often the list was filled. For the tests. */
    int fills;

    /** The list shows the inboxes of all accounts: each row says whose it is. */
    private boolean isAllShown;

    private boolean isShown(List<Item> items) {
        List<Item> shown = list.getItems();
        if (shown == null || shown.size() != items.size()) {
            return false;
        }
        for (int i = 0; i < items.size(); i++) {
            // the very same: an entry of which anything has changed is another one
            if (shown.get(i).entry() != items.get(i).entry() || shown.get(i).collector() != items.get(i).collector()) {
                return false;
            }
        }
        return true;
    }

    private void show(List<Item> items, boolean isOther) {
        fills++;
        ObservableList<Item> all = javafx.collections.FXCollections.observableList(items);
        List<Item> before = selected();
        int at = -1;
        for (int i = 0; reading != null && i < items.size() && at < 0; i++) {
            at = items.get(i).isSame(reading) ? i : -1;
        }
        Item top = isOther ? null : firstShown();
        isFilling = true;
        list.setItems(all);
        list.getSelectionModel().clearSelection();
        if (before.size() > 1 && !isOther) {
            Set<Key> keys = new HashSet<>(before.stream().map(Key::of).toList());
            int[] again = java.util.stream.IntStream.range(0, items.size()).filter(i -> keys.contains(Key.of(items.get(i)))).toArray();
            if (again.length > 0) {
                list.getSelectionModel().selectIndices(again[0], again);
            }
        } else if (at >= 0) {
            list.getSelectionModel().select(at);
        }
        isFilling = false;
        if (before.size() > 1 && selected().size() != before.size()) {
            chosen();
        }
        fillTargets();
        if (isOther) {
            if (!items.isEmpty()) {
                list.scrollTo(Math.max(0, at - 2));
            }
        } else if (top != null && !items.isEmpty() && !items.get(0).isSame(top)) {
            for (int i = 0; i < items.size(); i++) { // what is looked at stays where it is
                if (items.get(i).isSame(top)) {
                    list.scrollTo(i);
                    break;
                }
            }
        }
    }

    /** The topmost visible letter, or null if the list stands at its beginning: then new ones are to be seen. */
    private Item firstShown() {
        if (list.lookup(".virtual-flow") instanceof javafx.scene.control.skin.VirtualFlow<?> flow
                && flow.getFirstVisibleCell() instanceof ListCell<?> cell && cell.getIndex() > 0
                && cell.getItem() instanceof Item item) {
            return item;
        }
        return null;
    }

    private final class ItemCell extends ListCell<Item> {
        private final Label from = new Label();
        private final Label date = new Label();
        private final Label subject = new Label();
        private final Label marks = new Label();
        private final Label preview = new Label();
        private final VBox box;

        ItemCell() {
            from.setMaxWidth(Double.MAX_VALUE);
            subject.setMaxWidth(Double.MAX_VALUE);
            HBox.setHgrow(from, Priority.ALWAYS);
            HBox.setHgrow(subject, Priority.ALWAYS);
            for (Label one : List.of(from, subject, preview)) {
                one.setMinWidth(0);
            }
            for (Label one : List.of(date, marks)) {
                one.setMinWidth(Region.USE_PREF_SIZE);
                one.getStyleClass().add("quiet");
            }
            preview.getStyleClass().add("quiet");
            box = new VBox(1, new HBox(8, from, date), new HBox(8, subject, marks), preview);
            box.setPrefWidth(1);
            getStyleClass().add("item");
            setOnDragDetected(e -> {
                if (getItem() != null && !selected().isEmpty()) {
                    var content = new javafx.scene.input.ClipboardContent();
                    content.put(LETTERS, "letters"); // which ones is known here, and nobody else's business
                    var board = startDragAndDrop(javafx.scene.input.TransferMode.MOVE);
                    board.setContent(content);
                    board.setDragView(new Label(selected().size() == 1 ? "✉" : "✉ " + selected().size()) .snapshot(null, null));
                    e.consume();
                }
            });
        }

        @Override
        protected void updateItem(Item item, boolean isEmpty) {
            super.updateItem(item, isEmpty);
            if (isEmpty || item == null) {
                setGraphic(null);
                return;
            }
            Entry entry = item.entry();
            Shelf.Folder folder = item.collector().shelf().folders().stream()
                    .filter(f -> f.number() == entry.folder()).findFirst().orElse(null);
            boolean isOwn = folder != null && (folder.role().equals("sent") || folder.role().equals("drafts"));
            String who = isOwn && !entry.to().isEmpty() ? text("list.to", shortly(entry.to())) : shortly(entry.from());
            from.setText(who.isEmpty() ? text("letter.nosender") : who);
            date.setText(Show.shortly(entry.arrived(), today));
            subject.setText(entry.subject().isBlank() ? text("letter.nosubject") : entry.subject());
            marks.setText((entry.is(Entry.FLAGGED) ? "★ " : "") + (entry.is(Entry.ANSWERED) ? "↩ " : "")
                    + (entry.is(Entry.HAS_ATTACHMENTS) ? "\uD83D\uDCCE" : ""));
            String where = isAllShown ? item.collector().account().name() + " · "
                    : search.getText().isBlank() || folder == null ? "" : Show.folder(folder) + " · ";
            preview.setText(where + (entry.is(Entry.UNREADABLE) ? text("letter.unreadable") : entry.preview()));
            box.getStyleClass().remove("new");
            if (!entry.is(Entry.SEEN)) {
                box.getStyleClass().add("new");
            }
            // In words for who listens instead of looking: bold type and signs say nothing there.
            List<String> said = new ArrayList<>();
            if (!entry.is(Entry.SEEN)) {
                said.add(text("said.unread"));
            }
            said.add(from.getText());
            said.add(subject.getText());
            said.add(date.getText());
            if (entry.is(Entry.FLAGGED)) {
                said.add(text("said.star"));
            }
            if (entry.is(Entry.ANSWERED)) {
                said.add(text("said.answered"));
            }
            if (entry.is(Entry.HAS_ATTACHMENTS)) {
                said.add(text("said.attachment"));
            }
            setAccessibleText(String.join(", ", said));
            setGraphic(box);
        }
    }

    /** "Erika <erika@example.org>" without the address, for the list only. */
    static String shortly(String address) {
        int at = address.indexOf(" <");
        String name = at <= 0 ? address : address.substring(0, at);
        // "service@bank.example <x@evil.example>": then the real one, there is no room for both
        return at > 0 && name.contains("@") && address.endsWith(">") ? address.substring(address.lastIndexOf('<') + 1, address.length() - 1) : name;
    }

    // ---- What is changed

    private List<Item> selected() {
        return list.getSelectionModel().getSelectedItems().stream().filter(Objects::nonNull).toList();
    }

    private void chosen() {
        List<Item> all = selected();
        if (all.size() == 1 && !all.get(0).isSame(reading)) {
            read(all.get(0));
        } else if (all.size() > 1) {
            endReading();
            paper.say(text("list.chosen", all.size()));
        } else if (all.isEmpty() && reading == null) {
            paper.clear();
        }
        fillTargets();
    }

    /** The folders to move to: those of the same account. */
    private void fillTargets() {
        List<Item> all = selected();
        remove.setDisable(all.isEmpty());
        Collector collector = all.isEmpty() ? null : all.get(0).collector();
        boolean isOne = collector != null && all.stream().allMatch(item -> item.collector() == collector);
        int from = isOne && all.stream().allMatch(item -> item.entry().folder() == all.get(0).entry().folder())
                ? all.get(0).entry().folder() : -1;
        move.setDisable(!isOne);
        moveHere.setDisable(!isOne);
        List<?> wanted = isOne ? List.of(collector, from, collector.shelf().folders()) : List.of();
        if (wanted.equals(targets) || move.isShowing() || moveHere.isShowing()) {
            return; // it is called with every key pressed, and nothing may change under the mouse
        }
        targets = wanted;
        for (var menu : List.of(move.getItems(), moveHere.getItems())) {
            menu.clear();
            for (Shelf.Folder folder : isOne ? Collector.order(collector.shelf().folders()) : List.<Shelf.Folder>of()) {
                if (folder.number() != from) {
                    MenuItem item = new MenuItem(Show.folder(folder));
                    item.setMnemonicParsing(false);
                    item.setOnAction(e -> moveTo(folder));
                    menu.add(item);
                }
            }
        }
    }

    private void moveTo(Shelf.Folder folder) {
        move(selected().stream().filter(one -> one.entry().folder() != folder.number()).toList(), its -> folder, Show.folder(folder));
    }

    boolean canDrop(Place place) {
        List<Item> all = selected();
        return place != null && place.folder() != null && all.stream().allMatch(item -> item.collector().account().id().equals(place.account()))
                && all.stream().anyMatch(item -> item.entry().folder() != place.folder().number());
    }

    void drop(Place place) {
        if (canDrop(place)) {
            moveTo(place.folder());
        }
    }

    private boolean areStarred() {
        return selected().stream().allMatch(item -> item.entry().is(Entry.FLAGGED));
    }

    private void star() {
        mark(selected(), Entry.FLAGGED, !areStarred(), true);
    }

    private static boolean isInTrash(Item item) {
        Shelf.Folder folder = item.collector().shelf().folder(item.entry().folder());
        return folder != null && folder.role().equals("trash");
    }

    /** Into the trash; what is there already, for good. If it is some of both, only the former. */
    void remove() {
        List<Item> all = selected();
        List<Item> rest = all.stream().filter(item -> !isInTrash(item)).toList();
        if (all.isEmpty()) {
            return;
        }
        if (rest.isEmpty()) {
            if (dialogs.delete(all.size())) {
                delete(all);
            }
            return;
        }
        for (Collector one : rest.stream().map(Item::collector).distinct().toList()) {
            if (one.folder("trash") == null && !dialogs.makeTrash(one.account())) {
                return;
            }
        }
        move(rest, collector -> collector.make("trash"), text("folder.trash"));
    }

    void renameFolder(Place place) {
        Collector collector = desk.collector(place.account());
        String before = place.name().substring(place.name().lastIndexOf(" / ") < 0 ? 0 : place.name().lastIndexOf(" / ") + 3);
        if (collector != null) {
            dialogs.renamed(before).ifPresent(name -> work(changes, () -> {
                collector.renameFolder(place.folder().number(), name);
                return null;
            }, (nothing, problem) -> changed(List.of(), problem, "folder.rename.failed")));
        }
    }

    void deleteFolder(Place place) {
        Collector collector = desk.collector(place.account());
        int number = place.folder().number();
        if (collector == null || !dialogs.deleteFolder(place.name(), collector.shelf().count(number))) {
            return;
        }
        forgetUndo();
        status.setText(text("folder.deleting", place.name())); // with many letters it takes a while
        work(changes, () -> {
            collector.deleteFolder(number);
            return null;
        }, (nothing, problem) -> {
            if (reading != null && reading.collector() == collector && reading.entry().folder() == number) {
                endReading();
            }
            showStates();
            changed(List.of(), problem, "folder.delete.failed");
        });
    }

    private void emptyTrash(Place place) {
        Collector collector = desk.collector(place.account());
        List<Item> all = collector == null ? List.of() : collector.shelf().list(place.folder().number()).stream()
                .map(entry -> new Item(collector, entry)).toList();
        if (!all.isEmpty() && dialogs.delete(all.size())) {
            delete(all);
        }
    }

    private static Map<Key, List<Long>> byFolder(List<Item> items) {
        Map<Key, List<Long>> all = new LinkedHashMap<>();
        for (Item item : items) {
            all.computeIfAbsent(new Key(item.collector(), item.entry().folder(), 0), k -> new ArrayList<>()).add(item.entry().uid());
        }
        return all;
    }

    /** Takes them out of the list, and goes on with the next letter. */
    private void hide(List<Item> items) {
        Set<Key> keys = new HashSet<>(items.stream().map(Key::of).toList());
        hidden.addAll(keys);
        boolean isShown = selected().stream().anyMatch(item -> keys.contains(Key.of(item)));
        int next = 0;
        while (next < list.getItems().size() && !keys.contains(Key.of(list.getItems().get(next)))) {
            next++;
        }
        if (isShown) {
            endReading();
            isFilling = true;
            list.getSelectionModel().clearSelection();
            isFilling = false;
        }
        show(withoutHidden(list.getItems()), false);
        if (isShown && !list.getItems().isEmpty()) {
            list.getSelectionModel().clearAndSelect(Math.min(next, list.getItems().size() - 1));
        }
    }

    private interface Target {
        Shelf.Folder of(Collector collector) throws IOException;
    }

    private record Back(Collector collector, Collector.Moved moved) {}

    private record Outcome(List<Back> all, Exception problem) {}

    private void move(List<Item> items, Target target, String name) {
        if (items.isEmpty()) {
            return;
        }
        forgetUndo();
        hide(items);
        work(changes, () -> {
            List<Back> all = new ArrayList<>();
            Exception problem = null;
            for (Map.Entry<Key, List<Long>> some : byFolder(items).entrySet()) {
                Collector collector = some.getKey().collector();
                try {
                    Collector.Moved moved = collector.move(some.getKey().folder(), some.getValue(), target.of(collector).number());
                    all.add(new Back(collector, moved));
                    problem = moved.problem() == null ? problem : moved.problem();
                } catch (IOException e) {
                    problem = e;
                }
            }
            return new Outcome(all, problem);
        }, (outcome, problem) -> {
            changed(items, problem != null ? problem : outcome.problem(), "move.failed");
            if (problem == null && !outcome.all().isEmpty()) {
                int count = outcome.all().stream().mapToInt(one -> one.moved().uids().size()).sum();
                List<Back> back = outcome.all().stream().filter(one -> !one.moved().uids().isEmpty()).toList();
                offerUndo(count == 1 || count == 0 && items.size() == 1 ? text("move.one", name)
                        : text("move.many", count == 0 ? items.size() : count, name), back.isEmpty() ? null : () -> moveBack(back));
            }
        });
    }

    private void moveBack(List<Back> all) {
        work(changes, () -> {
            for (Back one : all) {
                Collector.Moved moved = one.moved();
                Collector.Moved back = one.collector().move(moved.to(), moved.uids(), moved.from());
                if (back.problem() != null) {
                    throw back.problem();
                }
            }
            return null;
        }, (nothing, problem) -> changed(List.of(), problem, "undo.failed"));
    }

    private void delete(List<Item> items) {
        forgetUndo();
        hide(items);
        work(changes, () -> {
            for (Map.Entry<Key, List<Long>> some : byFolder(items).entrySet()) {
                some.getKey().collector().delete(some.getKey().folder(), some.getValue());
            }
            return null;
        }, (nothing, problem) -> changed(items, problem, "delete.failed"));
    }

    /** @param isAsked by somebody, who wants to know then if it did not work */
    private void mark(List<Item> items, int flag, boolean isSet, boolean isAsked) {
        if (isAsked && flag == Entry.SEEN) {
            seen.stop();
        }
        work(changes, () -> {
            for (Map.Entry<Key, List<Long>> some : byFolder(items).entrySet()) {
                some.getKey().collector().flag(some.getKey().folder(), some.getValue(), flag, isSet);
            }
            return null;
        }, (nothing, problem) -> {
            if (isAsked || problem == null) {
                changed(List.of(), problem, "mark.failed");
            }
        });
    }

    private void changed(List<Item> items, Exception problem, String words) {
        items.forEach(item -> hidden.remove(Key.of(item)));
        fillPlaces();
        fillList(false);
        if (problem != null) {
            dialogs.message(text("problem"), text(words, Show.problem(problem)));
        }
    }

    private void offerUndo(String words, Runnable how) {
        Label label = new Label(words);
        label.setMinWidth(0);
        done.getChildren().setAll(label);
        undo = how;
        if (how != null) {
            Button button = new Button(text("undo"));
            button.setTooltip(new Tooltip(text("undo.tip")));
            button.setMinWidth(Region.USE_PREF_SIZE);
            button.setOnAction(e -> undo());
            done.getChildren().add(button);
        }
        Region space = new Region();
        HBox.setHgrow(space, Priority.ALWAYS);
        Button close = new Button("✕");
        close.setId("close");
        close.setTooltip(new Tooltip(text("undo.close")));
        close.setAccessibleText(text("undo.close"));
        close.setMinWidth(Region.USE_PREF_SIZE);
        close.setOnAction(e -> done.setVisible(false)); // the keys still undo it, as long as they would have
        done.getChildren().addAll(space, close);
        done.setVisible(true);
        undoing.playFromStart();
    }

    private void forgetUndo() {
        undo = null;
        undoing.stop();
        done.setVisible(false);
    }

    void undo() {
        Runnable how = undo;
        if (how != null) {
            forgetUndo();
            how.run();
        }
    }

    // ---- The letter

    private record Read(Letter letter, String text, Exception problem, boolean isShutIn) {}

    /** After how many milliseconds what is kept of a letter is shown, if the letter is not there yet. For the tests. */
    static volatile int earlyAfter = 400;
    /** The number of the last letter that has come, or of which it is known that it does not. */
    private int letterThere;

    private void read(Item item) {
        seen.stop();
        reading = item;
        readingSpot = item.collector().spot(item.entry());
        int number = ++letterNumber;
        Entry entry = item.entry();
        List<String> terms = Folded.terms(search.getText());
        paper.begin(entry.subject(), entry.from(), entry.to(), Show.full(entry.arrived()));
        // Most letters are there before anybody could read a word. One that takes longer shows what is kept of
        // it here meanwhile: its text, without pictures, links and files.
        javafx.animation.PauseTransition early = new javafx.animation.PauseTransition(javafx.util.Duration.millis(earlyAfter));
        early.setOnFinished(e -> {
            if (number != letterNumber || number == letterThere) {
                return;
            }
            work(lists, () -> item.collector().shelf().text(entry), (kept, problem) -> {
                if (number == letterNumber && number != letterThere && kept != null && !kept.isBlank()) {
                    paper.early(kept, terms);
                }
            });
        });
        early.play();
        work(letters, () -> {
            if (number != letterNumber) {
                return null; // passed by with the arrow keys
            }
            Exception problem = null;
            try {
                Workshop workshop = desk.reading();
                byte[] raw = item.collector().letter(entry);
                inWorkshop = 0;
                Letter letter = workshop.open(raw);
                inWorkshop = letter == null ? 0 : number;
                if (letter != null) {
                    return new Read(letter, null, null, workshop.isShutIn());
                }
            } catch (IOException e) {
                problem = e;
            }
            return new Read(null, item.collector().shelf().text(entry), problem, false);
        }, (read, problem) -> {
            if (number != letterNumber || read == null && problem == null) {
                return;
            }
            letterThere = number;
            if (problem != null) {
                paper.note(text("note.unreadable"), true);
                paper.kept("", terms);
            } else if (read.letter() != null) {
                paper.letter(read.letter(), terms, read.isShutIn());
                sealed(read.letter()).forEach(note -> paper.note(note.words(), note.isBad()));
                paper.wanted().forEach(picture -> fetchPicture(number, picture));
                Shelf.Folder folder = item.collector().shelf().folder(entry.folder());
                paper.resume.setVisible(folder != null && folder.role().equals("drafts"));
                if (!entry.is(Entry.SEEN)) {
                    seen.playFromStart();
                }
            } else {
                paper.note(read.problem() == null ? text("note.unreadable")
                        : read.problem() instanceof Workshop.NoWorker ? text("note.noworker")
                        : read.problem() instanceof Collector.NotToBeHad e ? text(e.isTooLarge() ? "note.toolarge" : "note.gone")
                        : text("note.offline", Show.problem(read.problem())), true);
                paper.kept(read.text(), terms);
            }
        });
    }

    record Note(String words, boolean isBad) {}

    /** What is to be said about a letter that was encrypted or signed. Nothing is claimed that was not checked. */
    static List<Note> sealed(Letter letter) {
        List<Note> notes = new ArrayList<>();
        de.schliweb.carrier.core.Envelope.State seal = letter.seal();
        switch (seal.lock()) {
            case NONE -> { }
            case OPENED -> notes.add(new Note(text("seal.opened"), false));
            case NO_KEY -> notes.add(new Note(text("seal.nokey"), false));
            case NOT_FOR_US -> notes.add(new Note(text("seal.notforus"), false));
            case PASSWORD -> notes.add(new Note(text("seal.password"), true));
            case UNSAFE -> notes.add(new Note(text("seal.unsafe"), true));
            case DAMAGED -> notes.add(new Note(text("seal.damaged"), true));
        }
        String who = seal.users().isEmpty() ? text("seal.nouser") : String.join(", ", seal.users());
        String print = Dialogs.fingerprint(seal.fingerprint());
        switch (seal.proof()) {
            case NONE -> { }
            case GOOD -> {
                // The key says who signed. Whether that is who the letter claims to be from is another question.
                boolean isSender = letter.from().stream().anyMatch(a -> seal.addresses().contains(a.address().toLowerCase(java.util.Locale.ROOT)));
                notes.add(isSender ? new Note(text("seal.good", who, print), false)
                        : new Note(text("seal.good.other", who, print, Draft.written(letter.from())), true));
            }
            case BAD -> notes.add(new Note(text("seal.bad", who), true));
            case UNKNOWN -> notes.add(new Note(print.isEmpty() ? text("seal.unknown") : text("seal.unknown.key", print), false));
            case UNCHECKED -> notes.add(new Note(text("seal.unchecked"), false));
        }
        return notes;
    }

    private void fetchPicture(int number, int picture) {
        work(letters, () -> number == letterNumber && paper.hasRoom() ? desk.reading().picture(picture) : null, (shown, problem) -> {
            if (number == letterNumber) {
                paper.picture(picture, shown);
            }
        });
    }

    private void endReading() {
        seen.stop();
        letterNumber++;
        reading = null;
        paper.clear();
    }

    // ---- Writing

    /** Asks how to send if it is not known yet, and goes on afterwards. */
    private void askSender(Account account, java.util.function.Consumer<Account> then) {
        dialogs.sender(account, desk::checkSender).ifPresent(sending -> work(lists, () -> {
            desk.put(sending.account(), null, sending.password());
            return null;
        }, (nothing, problem) -> {
            accountsChanged(problem);
            if (problem == null && then != null) {
                then.accept(sending.account());
            }
        }));
    }

    /**
     * @param answered the letter that is marked so once the answer is sent
     * @param replaced the draft on the server this goes on with
     * @param kept the one on this computer this goes on with, or null
     */
    private void write(Account account, Spot answered, Spot replaced, Drafts.Kept kept,
            java.util.function.Function<Account, Draft> begin, java.util.function.Consumer<Writing> then) {
        if (account.sender() == null) {
            askSender(account, known -> write(known, answered, replaced, kept, begin, then));
            return;
        }
        String key = kept == null ? Desk.newId() : kept.key();
        List<String> own = desk.collectors().stream().map(one -> one.account().sender()).filter(Objects::nonNull)
                .flatMap(one -> one.addresses().stream()).toList();
        List<Shelf> shelves = desk.collectors().stream().map(Collector::shelf).toList();
        work(lists, () -> new Contacts(shelves, own), (made, problem) -> contacts = made);
        // An answer comes from the account the letter is in, and a draft on a server stays with that server.
        boolean isFree = answered.equals(Spot.NONE) && replaced.equals(Spot.NONE);
        java.util.function.Supplier<List<Account>> all = () -> isFree && desk != null ? desk.collectors().stream().map(Collector::account).toList() : List.of();
        java.util.function.Function<Address, Account> whose = from -> Senders.account(from, account, all.get());
        Writing writing = new Writing(begin.apply(account), kept == null ? null : kept.id(), kept != null && kept.wasSending(),
                new Writing.Office() {
            /** The account may have been opened anew meanwhile. */
            private Collector collector(Draft draft) throws IOException {
                Collector collector = desk.collector(whose.apply(draft.from()).id());
                if (collector == null) {
                    throw new IOException(text("write.noaccount"));
                }
                return collector;
            }

            @Override
            public void send(Draft draft, String id) throws IOException {
                Collector collector = collector(draft);
                try {
                    collector.send(draft, id);
                } catch (Collector.NoCopy e) {
                    sent(collector);
                    throw e;
                }
                sent(collector);
            }

            @Override
            public void stop(String id) {
                if (desk != null) {
                    desk.collectors().forEach(one -> one.stopSending(id)); // only one of them knows it
                }
            }

            private volatile boolean isDone;

            @Override
            public void copy(Draft draft, String id) throws IOException {
                collector(draft).copy(draft, id);
            }

            private void sent(Collector collector) {
                isDone = true;
                // The letter is sent, and that counts: nothing that fails from here on may look like "not sent".
                try {
                    collector.markAnswered(answered);
                } catch (IOException | RuntimeException | OutOfMemoryError e) {
                    System.getLogger("Window").log(System.Logger.Level.WARNING, "not marked as answered: " + e.getClass().getName());
                }
                try {
                    collector.dropDraft(replaced);
                } catch (RuntimeException | OutOfMemoryError e) {
                    System.getLogger("Window").log(System.Logger.Level.WARNING, "the draft stays: " + e.getClass().getName());
                }
            }

            @Override
            public void keep(Draft draft, String id, boolean wasSending) throws IOException {
                desk.drafts().save(new Drafts.Kept(key, whose.apply(draft.from()).id(), id, draft, answered, replaced, wasSending, System.currentTimeMillis()));
            }

            @Override
            public void drop() throws IOException {
                desk.drafts().remove(key);
            }

            @Override
            public void toServer(Draft draft, String id) throws IOException {
                collector(draft).saveDraft(draft, id, replaced);
                isDone = true;
            }

            @Override
            public List<Address> like(String typed) {
                return contacts == null ? List.of() : contacts.like(typed, 8);
            }

            @Override
            public boolean canSeal(String address) {
                return desk.hasOwnKey(address);
            }

            @Override
            public List<Address> senders() {
                return Senders.of(account, all.get());
            }

            @Override
            public String signature(Address from) {
                return whose.apply(from).sender().signature();
            }

            @Override
            public List<String> withoutKey(Draft draft) throws IOException {
                return desk.withoutKey(draft);
            }

            @Override
            public List<String> unanswered(List<String> addresses) {
                return desk.unanswered(addresses);
            }

            @Override
            public List<Keys.Found> findKeys(List<String> addresses) {
                return desk.findKeys(addresses);
            }

            @Override
            public void stays() {
                isLeaving = false;
            }

            @Override
            public void ended(boolean isKept) {
                open.remove(key);
                if (isClosed) {
                    return;
                }
                if (isDone && reading != null && !replaced.equals(Spot.NONE) && replaced.equals(readingSpot)) {
                    endReading(); // what is shown there is not the letter any more
                }
                findUnsent(); // also if it is not kept: it may have been found just before
                if (isLeaving && open.isEmpty()) {
                    stage.close();
                }
            }
        }, dialogsFor, root.getStyleClass().contains("dark"));
        open.put(key, new Open(() -> whose.apply(writing.from()).id(), replaced, writing));
        showWriting.accept(writing);
        then.accept(writing);
    }

    /** What a crash or a missing connection has left behind. */
    private void findUnsent() {
        work(lists, () -> desk.drafts().all().stream().map(one -> new Unsent(one.key(), one.account(),
                one.draft().subject(), one.wasSending(), one.time(), desk.isOld(one))).toList(), (all, problem) -> {
            unsent = all == null ? List.of() : all.stream().filter(one -> !open.containsKey(one.key())).toList();
            showStates();
        });
    }

    private void forget(Unsent one) {
        unsent = unsent.stream().filter(other -> other != one).toList();
        showStates();
    }

    private void goOn(Collector collector, Unsent which) {
        if (open.containsKey(which.key())) {
            inFront(open.get(which.key()).writing().stage, false);
            forget(which);
            return;
        }
        forget(which); // at once: a second click must not open it twice
        work(lists, () -> {
            for (Drafts.Kept one : desk.drafts().all()) {
                if (one.key().equals(which.key())) {
                    return one;
                }
            }
            return null;
        }, (one, problem) -> {
            if (one == null || open.containsKey(which.key())) {
                findUnsent(); // it is gone, or cannot be read: what is there now is shown
                return;
            }
            write(collector.account(), one.answered(), one.replaced(), one, account -> one.draft(), writing -> { });
        });
    }

    private void discard(Unsent one) {
        if (dialogs.discard()) {
            work(lists, () -> {
                desk.drafts().remove(one.key());
                return null;
            }, (nothing, problem) -> forget(one));
        }
    }

    /** From the account whose folder is shown; where the inboxes of all are shown, from the usual one. */
    private void writeTo(List<Address> to, String subject) {
        if (desk == null || desk.collectors().isEmpty()) {
            return;
        }
        Collector collector = place() == null ? null : desk.collector(place().account());
        write((collector == null ? desk.usual() : collector).account(), Spot.NONE, Spot.NONE, null, account -> new Draft(account.sender().from(), to,
                List.of(), List.of(), subject, "", "", List.of(), List.of()).signed(account.sender().signature()), writing -> { });
    }

    private void answer(Letter letter, Paper.Answer kind) {
        if (reading == null) {
            return;
        }
        Collector now = desk.collector(reading.collector().account().id());
        long arrived = reading.entry().arrived();
        String from = Draft.written(letter.from());
        int number = letterNumber;
        Spot spot = readingSpot;
        boolean isResumed = kind == Paper.Answer.RESUME;
        boolean isAnswer = kind == Paper.Answer.SENDER || kind == Paper.Answer.ALL;
        Writing other = open.values().stream().filter(one -> isResumed && one.replaced().equals(spot)).map(Open::writing).findFirst().orElse(null);
        if (other != null) {
            inFront(other.stage, false); // two would replace each other
            return;
        }
        // What was protected on its way here must not go out readable. With a key of one's own for the address
        // that answers, the answer is encrypted too; without one nothing of the letter is quoted.
        boolean cameEncrypted = !isResumed && letter.seal().lock() == de.schliweb.carrier.core.Envelope.Lock.OPENED;
        boolean isSealed = cameEncrypted && now != null && now.account().sender() != null
                && desk.hasOwnKey(now.account().sender().answering(letter).address());
        boolean wasEncrypted = cameEncrypted && !isSealed;
        if (wasEncrypted) {
            Account its = reading.collector().account(); // without a sender yet, the name for its login says which it is
            Dialogs.Unprotected chosen = dialogs.unprotected(its.sender() == null ? its.user() : its.sender().answering(letter).address());
            if (chosen == Dialogs.Unprotected.KEYS) {
                showKeys();
            }
            if (chosen != Dialogs.Unprotected.BARE) {
                return;
            }
        }
        // Nor to somebody who only sent it on, see Draft.mayBeQuoted.
        boolean isHeldBack = isAnswer && !wasEncrypted && !Draft.mayBeQuoted(letter);
        Letter quoted = !wasEncrypted && !isHeldBack ? letter : new Letter(letter.subject(), letter.from(), letter.to(), letter.cc(), letter.bcc(),
                letter.replyTo(), letter.messageId(), letter.references(), letter.date(), List.of(), List.of(), 0, false, "");
        Item its = reading;
        if (now == null || isResumed && now.shelf().list(its.entry().folder()).stream().noneMatch(one -> one.uid() == its.entry().uid())) {
            endReading(); // gone on with, sent or deleted elsewhere
            return;
        }
        write(now.account(), isAnswer ? spot : Spot.NONE, isResumed ? spot : Spot.NONE, null, account -> isResumed
                ? Draft.resumed(letter, account.sender().answering(letter)) : (isAnswer
                ? Draft.answer(quoted, account.sender().answering(letter), kind == Paper.Answer.ALL, text("write.intro", Show.full(arrived), from),
                        account.sender().addresses())
                : Draft.forward(quoted, account.sender().from(), text("write.forwarded", from, Show.full(arrived), letter.subject(),
                        Draft.written(letter.to())))).signed(account.sender().signature()).sealed(isSealed, isSealed), writing -> {
            if (isHeldBack) {
                writing.say(text("write.notquoted"));
            }
            if (isAnswer || wasEncrypted) {
                return;
            }
            for (Letter.Attachment one : letter.attachments()) {
                writing.await(one.name());
                work(letters, () -> number == inWorkshop ? desk.reading().content(one.number()) : null,
                        (content, problem) -> writing.arrived(one.name(), one.type(), content));
            }
        });
    }

    /** Only the address and the subject: what else such a link could bring, nobody might notice. */
    private void writeTo(String link) {
        String[] parts = link.substring("mailto:".length()).split("\\?", 2);
        String subject = "";
        for (String one : parts.length < 2 ? new String[0] : parts[1].split("&")) {
            if (one.toLowerCase(java.util.Locale.ROOT).startsWith("subject=")) {
                subject = unescaped(one.substring(8));
            }
        }
        // One: a second address in such a link would get the letter without anybody having typed it.
        writeTo(Draft.addresses(unescaped(parts[0])).stream().filter(Draft::isGood).limit(1).toList(), Clean.line(subject));
    }

    private static String unescaped(String text) {
        try {
            return java.net.URLDecoder.decode(text.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    private void openLink(String shown, String link) {
        if (link.toLowerCase(java.util.Locale.ROOT).startsWith("mailto:")) {
            writeTo(link);
            return;
        }
        if (dialogs.open(shown, link)) {
            browser.accept(link);
        }
    }

    /** Only http and https get here, see {@link de.schliweb.carrier.core.Links}. */
    private static void browse(String link) {
        String os = System.getProperty("os.name", "");
        // By its whole path, see Programs.
        String program = os.startsWith("Mac") ? "/usr/bin/open" : os.startsWith("Windows") ? Programs.ofWindows("rundll32.exe") : Programs.find("xdg-open");
        if (program == null) {
            System.getLogger("Window").log(System.Logger.Level.WARNING, "nothing here opens a link");
            return;
        }
        List<String> command = os.startsWith("Mac") ? List.of(program, "-u", link)
                : os.startsWith("Windows") ? List.of(program, "url.dll,FileProtocolHandler", link) : List.of(program, link);
        try {
            new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException e) {
            System.getLogger("Window").log(System.Logger.Level.WARNING, "cannot open a link", e);
        }
    }

    private void save(Letter.Attachment attachment) {
        int number = letterNumber;
        File to = dialogs.save(attachment.name());
        if (to == null || number != letterNumber) {
            return;
        }
        work(letters, () -> {
            byte[] content = desk.reading().content(attachment.number());
            if (content == null) {
                throw new IOException(text("save.unreadable"));
            }
            Files.saveFromLetter(to.toPath(), content);
            return null;
        }, (nothing, problem) -> {
            if (problem != null) {
                dialogs.message(text("problem"), text("save.failed", attachment.name(), Show.problem(problem)));
            } else {
                status.setText(text("saved", to.getName()));
            }
        });
    }
}
