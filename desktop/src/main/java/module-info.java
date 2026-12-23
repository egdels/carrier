/** JavaFX is the only foreign code here; OpenPGP brings Bouncy Castle. See build.gradle. */
module de.schliweb.carrier.desktop {
    requires de.schliweb.carrier.core;
    requires de.schliweb.carrier.pgp;
    requires java.desktop; // decodes pictures, in the worker only
    requires javafx.controls;

    exports de.schliweb.carrier.desktop to
            javafx.graphics;
}
