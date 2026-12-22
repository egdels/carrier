package de.schliweb.carrier.core;

/**
 * Where letters come from. The password is not part of it.
 *
 * @param id for its files and its password, never shown
 * @param pin fingerprint of the certificate the user has accepted, or empty
 */
public record Account(String id, String name, String host, int port, String user, String pin) {
    public static final int PORT = 993;

    public Account withPin(String fingerprint) {
        return new Account(id, name, host, port, user, fingerprint);
    }

    /** Whether the letters kept here can still be the same ones. */
    public boolean isSamePlace(Account other) {
        return host.equalsIgnoreCase(other.host) && port == other.port && user.equals(other.user);
    }
}
