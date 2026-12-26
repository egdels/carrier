package de.schliweb.carrier.core;

import java.util.List;

/**
 * A letter that was encrypted or signed (OpenPGP, as RFC 3156 puts it into a letter). The core only knows
 * where such a letter keeps what; opening and checking is done by an {@link Opener} from outside.
 */
public final class Envelope {
    private Envelope() {}

    /** Whether the letter was encrypted, and if it could not be opened, why. */
    public enum Lock {
        /** Not encrypted. */
        NONE,
        OPENED,
        /** Encrypted, and nobody was there to open it: no key has been set up. */
        NO_KEY,
        /** Encrypted to other keys than one's own. */
        NOT_FOR_US,
        /** The key's password is missing or wrong. */
        PASSWORD,
        /** Encrypted in a way that does not notice changes; such a letter is not opened. */
        UNSAFE,
        /** Cut off, changed on the way, or not what it claims to be. */
        DAMAGED
    }

    /** What a signature is worth. */
    public enum Proof {
        /** Not signed. */
        NONE,
        /** Signed by a key that is known here, and unchanged since. */
        GOOD,
        /** Signed with a key that is known here, but it does not fit. */
        BAD,
        /** Signed by a key that is not known here: nothing can be said. */
        UNKNOWN,
        /** Signed, and nobody was there to check it. */
        UNCHECKED
    }

    /**
     * What is said about a letter.
     *
     * @param fingerprint of the key that signed, in capital hex digits, as far as known; else empty
     * @param users whom that key names, e.g. "Karl <karl@example.org>": who signed, which need not be who the letter says it is from
     */
    public record State(Lock lock, Proof proof, String fingerprint, List<String> users) {
        public static final State NONE = new State(Lock.NONE, Proof.NONE, "", List.of());

        /** The addresses the signing key names, in small letters. */
        public List<String> addresses() {
            return users.stream().map(State::address).filter(one -> !one.isEmpty()).toList();
        }

        /**
         * The address one name of a key stands for, in small letters; empty if it is not exactly one. A name
         * that reads as several addresses is nobody's: whoever checked it has checked one of them at most.
         */
        public static String address(String user) {
            List<Address> named = Address.list(user);
            return named.size() == 1 ? named.get(0).address().toLowerCase(java.util.Locale.ROOT) : "";
        }
    }

    /**
     * @param content what was inside, a letter's part with its own head; null if it was not opened
     * @param state {@link Lock#OPENED} only together with a content
     */
    public record Result(byte[] content, State state) {}

    /** Knows OpenPGP and the keys. Never throws: what goes wrong is a {@link Lock} or a {@link Proof}. */
    public interface Opener {
        Result open(byte[] message);

        /** @param signed exactly the bytes the signature was made of */
        State check(byte[] signed, byte[] signature);
    }

    /**
     * @param armored the signature in the form with letters
     * @param micalg what the letter says about it, e.g. "pgp-sha512"
     */
    public record Signature(byte[] armored, String micalg) {}

    /** Somebody has no key that could be used: nothing is sent then, rather than sent less protected. */
    public static final class NoKey extends java.io.IOException {
        private static final long serialVersionUID = 1L;
        private final java.util.ArrayList<String> addresses;
        private final boolean isOwn;

        public NoKey(List<String> addresses, boolean isOwn) {
            super("no key for " + addresses.size() + " of them");
            this.addresses = new java.util.ArrayList<>(addresses);
            this.isOwn = isOwn;
        }

        /** Whom there is no key for. */
        public List<String> addresses() {
            return List.copyOf(addresses);
        }

        /** It is the sender's own key that is missing, or cannot be used: its password may be wrong. */
        public boolean isOwn() {
            return isOwn;
        }
    }

    /** Signs and encrypts what is sent. What it is given is one part of a letter, head and content, ready to go. */
    public interface Sealer {
        /** With the key of the sender, beside the part. */
        Signature sign(Address from, byte[] part) throws java.io.IOException;

        /**
         * To the keys of all of them and to the sender's own, so that the copy one keeps can be read.
         *
         * @param to their addresses; none for a draft, which is for oneself
         * @param isSigned with the sender's key, inside
         * @return the message in the form with letters
         */
        byte[] encrypt(Address from, List<String> to, boolean isSigned, byte[] part) throws java.io.IOException;
    }
}
