package de.schliweb.carrier.core;

/**
 * Where letters come from, and how they are sent. The password is not part of it.
 *
 * @param id for its files and its password, never shown
 * @param pin fingerprint of the certificate the user has accepted, or empty
 * @param sender null as long as nothing can be sent
 */
public record Account(String id, String name, String host, int port, String user, String pin, Sender sender) {
    public static final int PORT = 993;

    /**
     * The server for sending. It takes the same user name and password as the one for reading, unless it has
     * a user name of its own: then it has a password of its own as well.
     *
     * @param name of the person, as others see it; may be empty
     * @param signature put under every new letter; may be empty
     * @param user the name to log in with there; empty if it is the one for reading
     */
    public record Sender(String name, String address, String host, int port, String pin, String signature, String user) {
        /** Encrypted from the first byte on, as with {@link Account#PORT}. */
        public static final int PORT = 465;

        public Sender(String name, String address, String host, int port, String pin) {
            this(name, address, host, port, pin, "", "");
        }

        public Sender(String name, String address, String host, int port, String pin, String signature) {
            this(name, address, host, port, pin, signature, "");
        }

        /** Whether this server has a login of its own. */
        public boolean hasOwnLogin() {
            return !user.isEmpty();
        }

        public Address from() {
            return new Address(name, address);
        }

        public Sender withPin(String fingerprint) {
            return new Sender(name, address, host, port, fingerprint, signature, user);
        }
    }

    public Account(String id, String name, String host, int port, String user, String pin) {
        this(id, name, host, port, user, pin, null);
    }

    public Account withPin(String fingerprint) {
        return new Account(id, name, host, port, user, fingerprint, sender);
    }

    public Account withSender(Sender other) {
        return new Account(id, name, host, port, user, pin, other);
    }

    /** Whether the letters kept here can still be the same ones. */
    public boolean isSamePlace(Account other) {
        return host.equalsIgnoreCase(other.host) && port == other.port && user.equals(other.user);
    }
}
