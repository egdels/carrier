package de.schliweb.carrier.desktop;

import static de.schliweb.carrier.desktop.Texts.text;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Clean;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Collector.Doing;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Shelf;
import de.schliweb.carrier.core.Tls;
import java.io.File;
import java.io.IOException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    /** A line on the left: an account ({@code folder} is null) or one of its folders. */
    record Place(String account, String name, Shelf.Folder folder, int unread) {
        boolean isSame(Place other) {
            return other != null && account.equals(other.account) && (folder == null ? other.folder == null
                    : other.folder != null && folder.number() == other.folder.number());
        }
    }

    final Stage stage;
    final TreeView<Place> places = new TreeView<>(new TreeItem<>());
    final ListView<Item> list = new ListView<>();
    final TextField search = new TextField();
    final Button write = new Button(text("write.new"));
    final Label status = new Label();
    final Label count = new Label();
    final VBox bars = new VBox();
    final Paper paper;
    Dialogs dialogs;
    /** For the windows letters are written in; the tests answer in their place. */
    java.util.function.Function<Stage, Dialogs> dialogsFor = Dialogs::new;
    java.util.function.Consumer<Writing> showWriting = writing -> writing.stage.show();
    /** The tests look at it. */
    java.util.function.Consumer<String> browser = Window::browse;
    Desk desk;

    private final Opener opener;
    private final BorderPane root = new BorderPane();
    private final Label nothing = new Label();
    private final MenuButton accounts = new MenuButton(text("accounts"));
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
    private boolean isFilling;
    private boolean isClosed;
    private LocalDate today = LocalDate.now();

    Window(Stage stage, Opener opener) {
        this.stage = stage;
        this.opener = opener;
        dialogs = new Dialogs(stage);
        paper = new Paper(this::openLink, this::save, this::answer);
        search.setPromptText(text("search.hint"));
        search.setId("search");
        search.textProperty().addListener((o, was, is) -> typing.playFromStart());
        typing.setOnFinished(e -> fillList(true));
        search.setOnKeyPressed(e -> {
            if (e.getCode() == KeyCode.ESCAPE) {
                search.clear();
            } else if (e.getCode() == KeyCode.DOWN && !list.getItems().isEmpty()) {
                list.requestFocus();
                list.getSelectionModel().selectFirst();
            }
        });
        HBox.setHgrow(search, Priority.ALWAYS);
        Button refresh = new Button(text("refresh"));
        refresh.setTooltip(new Tooltip(text("refresh.tip")));
        refresh.setOnAction(e -> refresh());
        write.setOnAction(e -> writeTo(List.of(), ""));
        write.setTooltip(new Tooltip(text("write.new.tip")));
        write.setDisable(true);
        HBox top = new HBox(8, write, search, refresh, accounts);
        top.setPadding(new Insets(8));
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
        list.setFixedCellSize(68);
        nothing.getStyleClass().add("quiet");
        nothing.setWrapText(true);
        nothing.setPadding(new Insets(20));
        list.setPlaceholder(nothing);
        list.getSelectionModel().selectedItemProperty().addListener((o, was, is) -> {
            if (!isFilling && is != null && !is.isSame(reading)) {
                read(is);
            }
        });
        count.getStyleClass().add("quiet");
        count.setPadding(new Insets(4, 10, 4, 10));
        VBox middle = new VBox(count, list);
        VBox.setVgrow(list, Priority.ALWAYS);

        SplitPane split = new SplitPane(places, middle, paper);
        split.setDividerPositions(0.19, 0.5);
        SplitPane.setResizableWithParent(places, false);
        SplitPane.setResizableWithParent(middle, false);
        places.setMinWidth(130);
        middle.setMinWidth(220);
        status.setPadding(new Insets(4, 10, 4, 10));
        status.setTextOverrun(OverrunStyle.ELLIPSIS);
        status.getStyleClass().add("quiet");
        root.setTop(new VBox(top, bars));
        root.setCenter(split);
        root.setBottom(status);
        Scene scene = new Scene(root, 1180, 760);
        scene.getStylesheets().add(Window.class.getResource("style.css").toExternalForm());
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.F, KeyCombination.SHORTCUT_DOWN), () -> {
            search.requestFocus();
            search.selectAll();
        });
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.R, KeyCombination.SHORTCUT_DOWN), this::refresh);
        scene.getAccelerators().put(new KeyCodeCombination(KeyCode.N, KeyCombination.SHORTCUT_DOWN), write::fire);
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
        stage.setScene(scene);
        stage.setTitle("Carrier");
        stage.setMinWidth(700);
        stage.setMinHeight(400);
        fillAccounts();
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
        return waiting.get() > 0 || typing.getStatus() == javafx.animation.Animation.Status.RUNNING
                || settling.getStatus() == javafx.animation.Animation.Status.RUNNING;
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
        }), (made, problem) -> {
            if (problem != null) {
                status.setText("");
                bar(problem instanceof Desk.AlreadyRunning ? text("already") : text("cannotopen", Show.problem(problem)),
                        text("again"), this::open);
                return;
            }
            desk = made;
            fillAccounts();
            fillPlaces();
            showStates();
            fillList(true);
            if (desk.collectors().isEmpty()) {
                Platform.runLater(() -> newAccount(true));
            }
        });
    }

    void close() {
        isClosed = true;
        typing.stop();
        settling.stop();
        day.stop();
        lists.shutdown();
        letters.shutdown();
        if (desk != null) {
            try {
                desk.close();
            } catch (IOException e) {
                System.getLogger("Window").log(System.Logger.Level.WARNING, "closing", e);
            }
        }
    }

    /** Letters come in crowds at first: the lists follow a few times in a second at most. */
    private void settle() {
        if (settling.getStatus() != javafx.animation.Animation.Status.RUNNING) {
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
                case LOGIN_REFUSED, NO_PASSWORD -> bar(account.name() + ": " + Show.state(state), text("password.enter"),
                        () -> dialogs.password(account).ifPresent(password -> put(account, password)));
                case UNKNOWN_CERTIFICATE -> bar(account.name() + ": " + Show.state(state), text("certificate.look"), () -> {
                    if (state.reason() instanceof Tls.Unknown unknown && dialogs.certificate(account.host(), unknown)) {
                        put(account.withPin(unknown.fingerprint()), null);
                    }
                });
                default -> { }
            }
        }
        status.setText(String.join("   ·   ", words));
    }

    private void bar(String words, String action, Runnable run) {
        Label label = new Label(words);
        label.setWrapText(true);
        label.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(label, Priority.ALWAYS);
        HBox bar = new HBox(10, label);
        if (action != null) {
            Button button = new Button(action);
            button.setMnemonicParsing(false);
            button.setMinWidth(Region.USE_PREF_SIZE);
            button.setOnAction(e -> run.run());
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
        accounts.getItems().add(add);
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
                    MenuItem change = new MenuItem(text("account.change.menu"));
                    change.setOnAction(e -> changeAccount(collector.account()));
                    MenuItem remove = new MenuItem(text("account.remove.menu"));
                    remove.setOnAction(e -> removeAccount(collector.account()));
                    MenuItem sender = new MenuItem(text("sender.menu"));
                    sender.setOnAction(e -> askSender(collector.account(), null));
                    setContextMenu(new ContextMenu(change, sender, remove));
                }
            }
            unread.setText(place.unread() == 0 ? "" : String.valueOf(place.unread()));
            unread.setVisible(place.unread() > 0);
            setGraphic(box);
        }
    }

    // ---- The letters of a folder, or those found

    private record Listed(List<Item> items, int total) {}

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
            nothing.setText(!terms.isEmpty() ? text("search.nothing") : place == null || place.folder() == null
                    ? text("list.choose") : text("list.empty"));
            count.setText(!terms.isEmpty() ? text(listed.total() == 1 ? "search.one" : "search.count", listed.total())
                    : place != null && place.folder() != null ? place.name() + " – " + listed.total() : "");
            show(listed.items(), isOther);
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
        } else if (place != null && place.folder() != null) {
            Collector one = desk.collector(place.account());
            if (one != null) {
                for (Entry entry : one.shelf().list(place.folder().number())) {
                    items.add(new Item(one, entry));
                }
            }
        }
        return new Listed(items, items.size());
    }

    private void show(List<Item> items, boolean isOther) {
        ObservableList<Item> all = javafx.collections.FXCollections.observableList(items);
        int at = -1;
        for (int i = 0; reading != null && i < items.size() && at < 0; i++) {
            at = items.get(i).isSame(reading) ? i : -1;
        }
        Item top = isOther ? null : firstShown();
        isFilling = true;
        list.setItems(all);
        list.getSelectionModel().clearSelection();
        if (at >= 0) {
            list.getSelectionModel().select(at);
        }
        isFilling = false;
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
            String where = search.getText().isBlank() || folder == null ? "" : Show.folder(folder) + " · ";
            preview.setText(where + (entry.is(Entry.UNREADABLE) ? text("letter.unreadable") : entry.preview()));
            box.getStyleClass().remove("new");
            if (!entry.is(Entry.SEEN)) {
                box.getStyleClass().add("new");
            }
            setGraphic(box);
        }
    }

    /** "Erika <erika@example.org>" without the address, for the list only. */
    static String shortly(String address) {
        int at = address.indexOf(" <");
        return at <= 0 ? address : address.substring(0, at);
    }

    // ---- The letter

    private record Read(Letter letter, String text, Exception problem, boolean isShutIn) {}

    private void read(Item item) {
        reading = item;
        int number = ++letterNumber;
        Entry entry = item.entry();
        List<String> terms = Folded.terms(search.getText());
        paper.begin(entry.subject(), entry.from(), entry.to(), Show.full(entry.arrived()));
        work(letters, () -> {
            if (number != letterNumber) {
                return null; // passed by with the arrow keys
            }
            Exception problem = null;
            try {
                Workshop workshop = desk.reading();
                Letter letter = workshop.open(item.collector().letter(entry));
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
            if (problem != null) {
                paper.note(text("note.unreadable"), true);
                paper.kept("", terms);
            } else if (read.letter() != null) {
                paper.letter(read.letter(), terms, read.isShutIn());
                paper.wanted().forEach(picture -> fetchPicture(number, picture));
            } else {
                paper.note(read.problem() == null ? text("note.unreadable")
                        : read.problem() instanceof Workshop.NoWorker ? text("note.noworker")
                        : read.problem() instanceof Collector.NotToBeHad e ? text(e.isTooLarge() ? "note.toolarge" : "note.gone")
                        : text("note.offline", Show.problem(read.problem())), true);
                paper.kept(read.text(), terms);
            }
        });
    }

    private void fetchPicture(int number, int picture) {
        work(letters, () -> number == letterNumber ? desk.reading().picture(picture) : null, (shown, problem) -> {
            if (number == letterNumber) {
                paper.picture(picture, shown);
            }
        });
    }

    private void endReading() {
        letterNumber++;
        reading = null;
        paper.clear();
    }

    // ---- Writing

    /** Asks how to send if it is not known yet, and goes on afterwards. */
    private void askSender(Account account, java.util.function.Consumer<Account> then) {
        dialogs.sender(account, desk::checkSender).ifPresent(known -> work(lists, () -> {
            desk.put(known, null);
            return null;
        }, (nothing, problem) -> {
            accountsChanged(problem);
            if (problem == null && then != null) {
                then.accept(known);
            }
        }));
    }

    private void write(Account account, java.util.function.Function<Account, Draft> begin, java.util.function.Consumer<Writing> then) {
        if (account.sender() == null) {
            askSender(account, known -> write(known, begin, then));
            return;
        }
        // The account may be opened anew meanwhile, so it is looked up when the letter is sent.
        Writing writing = new Writing(begin.apply(account), (draft, id) -> {
            Collector collector = desk.collector(account.id());
            if (collector == null) {
                throw new IOException(text("write.noaccount"));
            }
            collector.send(draft, id);
        }, dialogsFor, root.getStyleClass().contains("dark"));
        showWriting.accept(writing);
        then.accept(writing);
    }

    /** From the account whose folder is shown. */
    private void writeTo(List<Address> to, String subject) {
        if (desk == null || desk.collectors().isEmpty()) {
            return;
        }
        Collector collector = place() == null ? null : desk.collector(place().account());
        write((collector == null ? desk.collectors().get(0) : collector).account(), account -> new Draft(account.sender().from(), to,
                List.of(), List.of(), subject, "", "", List.of(), List.of()), writing -> { });
    }

    private void answer(Letter letter, Paper.Answer kind) {
        if (reading == null) {
            return;
        }
        Collector now = desk.collector(reading.collector().account().id());
        long arrived = reading.entry().arrived();
        String from = Draft.written(letter.from());
        int number = letterNumber;
        write(now.account(), account -> kind != Paper.Answer.FORWARD
                ? Draft.answer(letter, account.sender().from(), kind == Paper.Answer.ALL, text("write.intro", Show.full(arrived), from))
                : Draft.forward(letter, account.sender().from(), text("write.forwarded", from, Show.full(arrived), letter.subject(),
                        Draft.written(letter.to()))), writing -> {
            if (kind != Paper.Answer.FORWARD) {
                return;
            }
            for (Letter.Attachment one : letter.attachments()) {
                writing.await(one.name());
                work(letters, () -> number == letterNumber ? desk.reading().content(one.number()) : null,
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
        writeTo(Draft.addresses(unescaped(parts[0])).stream().filter(Draft::isGood).toList(), Clean.line(subject));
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
        List<String> command = os.startsWith("Mac") ? List.of("/usr/bin/open", "-u", link)
                : os.startsWith("Windows") ? List.of("rundll32", "url.dll,FileProtocolHandler", link) : List.of("xdg-open", link);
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
