package de.schliweb.carrier.desktop;

import javafx.application.Application;
import javafx.application.Platform;
import javafx.stage.Stage;

/**
 * Starts the app. Not itself what JavaFX starts: Java would then begin JavaFX before {@link #main}, and what the
 * app was started for has to be heard from the beginning, see {@link Called}.
 */
public final class Main {
    private Main() {}

    public static void main(String[] arguments) {
        Protection.start();
        Called.listen(App::called);
        Application.launch(App.class, arguments);
    }

    /** The app as JavaFX knows it. */
    public static final class App extends Application {
        private static final Object LOCK = new Object();
        private static Window shown;
        private static String waiting;
        private Window window;

        /** A link from another program; it may come before there is a window. */
        static void called(String link) {
            Window to;
            synchronized (LOCK) {
                to = shown;
                if (to == null) {
                    waiting = link;
                    return;
                }
            }
            Platform.runLater(() -> to.called(link));
        }

        @Override
        public void start(Stage stage) {
            window = new Window(stage, listener -> {
                var folder = Files.folder();
                return new Desk(folder, Secrets.forSystem(folder), listener);
            });
            window.notices = Notices.forSystem();
            stage.show();
            window.open();
            String link;
            synchronized (LOCK) {
                shown = window;
                link = waiting;
                waiting = null;
            }
            if (link != null) {
                window.called(link);
            }
        }

        @Override
        public void stop() {
            window.close();
        }
    }
}
