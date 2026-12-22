package de.schliweb.carrier.desktop;

import java.util.ResourceBundle;

/** The app's texts in the language of the system: German, otherwise English. */
final class Texts {
    private static final ResourceBundle ALL = ResourceBundle.getBundle("de.schliweb.carrier.desktop.texts");

    private Texts() {}

    static String text(String key, Object... values) {
        String text = ALL.getString(key);
        return values.length == 0 ? text : text.formatted(values);
    }
}
