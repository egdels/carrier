/** JavaFX is the only foreign code; see build.gradle. */
module de.schliweb.carrier.desktop {
    requires de.schliweb.carrier.core;
    requires java.desktop; // decodes pictures, in the worker only
    requires javafx.controls;

    exports de.schliweb.carrier.desktop to
            javafx.graphics;
}
