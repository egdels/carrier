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
     * @param others further addresses letters may be written from, as the server allows them for this login
     */
    public record Sender(String name, String address, String host, int port, String pin, String signature, String user,
            java.util.List<String> others) {
        public Sender {
            others = java.util.List.copyOf(others);
        }

        public Sender(String name, String address, String host, int port, String pin, String signature, String user) {
            this(name, address, host, port, pin, signature, user, java.util.List.of());
        }

        /** All addresses letters may be written from, the usual one first. */
        public java.util.List<String> addresses() {
            java.util.List<String> all = new java.util.ArrayList<>();
            all.add(address);
            for (String other : others) {
                if (all.stream().noneMatch(other::equalsIgnoreCase)) {
                    all.add(other);
                }
            }
            return all;
        }

        /** Whether this is one of them. */
        public boolean isOwn(String other) {
            return addresses().stream().anyMatch(one -> one.equalsIgnoreCase(other.strip()));
        }

        /** The sender with this address, as it is written here; with the usual one if this is none of them. */
        public Address from(String other) {
            return new Address(name, addresses().stream().filter(one -> one.equalsIgnoreCase(other.strip())).findFirst().orElse(address));
        }

        /**
         * Whom an answer to this letter comes from: the address the letter went to, if it is one of them. For a
         * letter of one's own, the address it was written from.
         */
        public Address answering(Letter letter) {
            for (java.util.List<Address> some : java.util.List.of(letter.from(), letter.to(), letter.cc())) {
                for (Address one : some) {
                    if (isOwn(one.address())) {
                        return from(one.address());
                    }
                }
            }
            return from();
        }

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
            return new Sender(name, address, host, port, fingerprint, signature, user, others);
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
