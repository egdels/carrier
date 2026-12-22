package de.schliweb.carrier.desktop;

import javafx.application.Application;
import javafx.stage.Stage;

public final class Main extends Application {
    private Window window;

    public static void main(String[] arguments) {
        Protection.start();
        launch(arguments);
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
    }

    @Override
    public void stop() {
        window.close();
    }
}
