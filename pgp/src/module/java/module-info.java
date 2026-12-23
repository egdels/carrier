/** OpenPGP for letters. The one part of the app that uses Bouncy Castle. */
module de.schliweb.carrier.pgp {
    requires org.bouncycastle.provider;
    requires org.bouncycastle.pg;

    exports de.schliweb.carrier.pgp;
}
