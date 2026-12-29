package de.schliweb.carrier.pgp;

import de.schliweb.carrier.core.Address;
import de.schliweb.carrier.core.Draft;
import de.schliweb.carrier.core.Envelope;
import de.schliweb.carrier.core.Keyring;
import de.schliweb.carrier.core.Wkd;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The OpenPGP keys of an app: one's own, each with its password, and those of others. What is done with them
 * is the same on the computer and on Android; where they and their passwords are kept is handed in.
 */
public final class Keys {
    /** Where the passwords of one's own keys are kept: with the system, not beside the keys. */
    public interface Passwords {
        /** Null if there is none under this name. */
        String get(String name) throws IOException;

        void put(String name, String value) throws IOException;

        void remove(String name) throws IOException;
    }

    private static final String PGP_PASSWORD = "pgp";

    private final Keyring keyring;
    private final Passwords passwords;

    public Keys(Keyring keyring, Passwords passwords) {
        this.keyring = keyring;
        this.passwords = passwords;
    }

    /** Signs and encrypts what is sent, with these keys. */
    public Envelope.Sealer sealer() {
        return sealer;
    }

    /**
     * For the process that reads letters. Null if there are none, or they cannot be had right now: then such a letter is shown as without them.
     *
     * @param toOpen whether the letter is encrypted. One that is only signed is checked with public keys: of
     *     one's own keys only that part is given then, and no password
     */
    public Seals forReading(boolean toOpen) {
        try {
            List<Seals.Own> own = new ArrayList<>();
            for (byte[] one : keyring.own()) {
                if (toOpen) {
                    String password = password(first(one));
                    own.add(new Seals.Own(one, (password == null ? "" : password).toCharArray()));
                } else {
                    own.add(new Seals.Own(Pgp.together(null, one), new char[0]));
                    java.util.Arrays.fill(one, (byte) 0);
                }
            }
            byte[] others = keyring.others();
            return own.isEmpty() && others.length == 0 ? null : new Seals(own, others);
        } catch (IOException | Pgp.Refused | RuntimeException e) {
            return null;
        }
    }

    /** The fingerprint a file of one's own is known by: that of the first key in it. */
    private static String first(byte[] own) throws IOException {
        try {
            return Pgp.keys(own).get(0).fingerprint();
        } catch (Pgp.Refused | RuntimeException e) {
            throw new IOException(e);
        }
    }

    /** Every key of one's own has its own password. At first there was one key, and its password had no name. */
    private String password(String fingerprint) throws IOException {
        String kept = passwords.get(PGP_PASSWORD + ":" + fingerprint);
        if (kept == null) {
            kept = passwords.get(PGP_PASSWORD);
            if (kept != null) {
                passwords.put(PGP_PASSWORD + ":" + fingerprint, kept);
                passwords.remove(PGP_PASSWORD);
            }
        }
        return kept;
    }

    // ---- Signing and encrypting what is sent

    private static List<String> named(Pgp.Key key) {
        return new Envelope.State(Envelope.Lock.NONE,
                Envelope.Proof.NONE, "", key.users()).addresses();
    }

    private static String plain(String address) {
        return address.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isValid(Pgp.Key key) {
        return key.expires() == null || key.expires().isAfter(java.time.Instant.now());
    }

    /** The file of one's own that has a key naming this address; null if none has. */
    private byte[] ownFor(String address) throws IOException {
        for (byte[] one : keyring.own()) {
            if (shown(one.clone()).stream().anyMatch(key -> isValid(key) && named(key).contains(plain(address)))) {
                return one;
            }
        }
        return null;
    }

    /** Whether letters from this address can be signed, and encrypted so that one can read one's own copy. */
    public boolean hasOwnKey(String address) {
        try {
            return ownFor(address) != null;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** One's own keys and those of others together, and for each address the keys a letter to it is encrypted to. */
    private record Known(byte[] all, java.util.Map<String, List<String>> byAddress) {}

    private Known known() throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        for (byte[] one : keyring.own()) {
            all.writeBytes(one);
            all.write('\n');
        }
        all.writeBytes(keyring.others());
        java.util.Map<String, List<String>> byAddress = new java.util.HashMap<>();
        for (Pgp.Key key : shown(all.toByteArray())) {
            if (key.canDecrypt() && isValid(key)) {
                named(key).forEach(address -> byAddress.computeIfAbsent(address, a -> new ArrayList<>()).add(key.fingerprint()));
            }
        }
        return new Known(all.toByteArray(), byAddress);
    }

    // ---- Keys the domain of an address offers for it

    /** A key that was fetched for an address and is kept from now on. */
    public record Found(String address, String fingerprint) {}

    /** An address is not asked about again sooner: its domain has said what it has to say. */
    private static final long ASK_AGAIN = 10 * 60_000L;
    /** If there was no answer the domain has said nothing. Not at once either: that can take seconds every time. */
    private static final long TRY_AGAIN = 60_000L;
    private static final int MOST_ASKED = 20;

    /** When an address was asked about, and for how long it is left alone since. */
    private record Asked(long at, long pause) {
        boolean isEnough(long now) {
            return now >= at && now - at < pause; // a clock that was set back does not make it longer
        }
    }

    private final java.util.Map<String, Asked> asked = new java.util.concurrent.ConcurrentHashMap<>();
    /** For tests: nobody waits for minutes there. */
    java.util.function.LongSupplier clock = System::currentTimeMillis;
    /** {@code -Dcarrier.keys=kept}: only keys that were read in are used, and no domain is asked. */
    private volatile Wkd.Web web = System.getProperty("carrier.keys", "").equals("kept")
            ? where -> null : Wkd::get;

    /** For tests: the web is not asked then. */
    public void setWeb(Wkd.Web web) {
        this.web = web;
        asked.clear();
    }

    /**
     * Asks the domains of these addresses for their keys, and keeps what names the address, can be encrypted
     * to and has not expired. Only for addresses somebody writes to and has no key for: a key that is kept is
     * never exchanged this way. Not on the screen's thread: it waits for other people's servers.
     */
    public List<Found> findKeys(List<String> addresses) {
        List<Found> found = new ArrayList<>();
        java.util.Map<String, String> written = new java.util.LinkedHashMap<>();
        addresses.stream().limit(MOST_ASKED).forEach(one -> written.putIfAbsent(plain(one), one.strip()));
        for (String address : written.keySet()) {
            long now = clock.getAsLong();
            Asked before = asked.put(address, new Asked(now, ASK_AGAIN));
            if (before != null && before.isEnough(now)) {
                asked.put(address, before);
                continue;
            }
            byte[] offered;
            try {
                offered = Wkd.find(written.get(address), web); // asked as it was written
            } catch (IOException | RuntimeException e) {
                asked.put(address, new Asked(clock.getAsLong(), TRY_AGAIN)); // since it failed: until then it may have waited
                continue;
            }
            try {
                if (offered == null) {
                    continue;
                }
                List<Pgp.Key> keys = Pgp.keys(offered);
                if (keys.stream().anyMatch(Pgp.Key::isSecret)) {
                    continue; // nobody's private key is taken from the web
                }
                // A domain speaks for its own addresses only, and a key can name anybody: of what is offered only
                // the name that was asked about is kept. With the others it would count as their key as well.
                offered = Pgp.withUsers(offered, user -> address.equals(Envelope.State.address(user)));
                List<String> good = new ArrayList<>();
                for (Pgp.Key key : offered.length == 0 ? List.<Pgp.Key>of() : Pgp.keys(offered)) {
                    if (key.canDecrypt() && isValid(key) && named(key).contains(address)) {
                        good.add(key.fingerprint());
                    } else {
                        offered = Pgp.without(offered, key.fingerprint());
                    }
                }
                if (good.isEmpty()) {
                    continue;
                }
                synchronized (this) {
                    keyring.keep(keyring.own(), Pgp.together(keyring.others(), offered));
                }
                good.forEach(one -> found.add(new Found(address, one)));
            } catch (IOException | Pgp.Refused | RuntimeException e) {
                // then there is no key for it, which is said where it matters
            }
        }
        return found;
    }

    /** Those of these addresses whose domain has not said anything yet: it was not asked, or could not be reached. */
    public List<String> unanswered(List<String> addresses) {
        return addresses.stream().filter(one -> {
            Asked last = asked.get(plain(one));
            return last == null || last.pause() == TRY_AGAIN;
        }).toList();
    }

    /** Those a letter goes to that there is no key for, as they were written. */
    public List<String> withoutKey(Draft draft) throws IOException {
        Known known = known();
        List<String> missing = new ArrayList<>();
        for (var some : List.of(draft.to(), draft.cc(), draft.bcc())) {
            some.stream().map(one -> one.address().strip()).filter(one -> !one.isEmpty() && !known.byAddress().containsKey(plain(one)))
                    .filter(one -> !missing.contains(one)).forEach(missing::add);
        }
        return missing;
    }

    private char[] passwordOf(byte[] own) throws IOException {
        String kept = password(first(own));
        return kept == null || kept.isEmpty() ? null : kept.toCharArray();
    }

    /** Done here and not in the process that reads letters: what is signed and encrypted is one's own. */
    private final Envelope.Sealer sealer = new Envelope.Sealer() {
        @Override
        public Envelope.Signature sign(Address from, byte[] part) throws IOException {
            byte[] own = ownFor(from.address());
            if (own == null) {
                throw new Envelope.NoKey(List.of(from.address()), true);
            }
            try {
                Pgp.Signature made = Pgp.sign(part, own, passwordOf(own));
                return new Envelope.Signature(made.armored(), made.micalg());
            } catch (Pgp.Refused e) {
                throw new Envelope.NoKey(List.of(from.address()), true);
            } finally {
                java.util.Arrays.fill(own, (byte) 0);
            }
        }

        @Override
        public byte[] encrypt(Address from, List<String> to, boolean isSigned, byte[] part) throws IOException {
            byte[] own = ownFor(from.address());
            if (own == null) {
                throw new Envelope.NoKey(List.of(from.address()), true);
            }
            // No domain is asked here: a key fetched while sending would be used before anybody has seen whose it
            // is. Writing asks, and says what it found.
            Known known = known();
            try {
                // one's own first: without it the copy one keeps could not be read
                List<String> keys = new ArrayList<>(shown(own.clone()).stream().filter(key -> key.canDecrypt() && isValid(key))
                        .map(Pgp.Key::fingerprint).toList());
                if (keys.isEmpty()) {
                    throw new Envelope.NoKey(List.of(from.address()), true);
                }
                List<String> missing = to.stream().filter(one -> !known.byAddress().containsKey(plain(one))).toList();
                if (!missing.isEmpty()) {
                    throw new Envelope.NoKey(missing, false);
                }
                to.forEach(one -> keys.addAll(known.byAddress().get(plain(one))));
                try {
                    return Pgp.encrypt(part, known.all(), keys, isSigned ? own : null, isSigned ? passwordOf(own) : null);
                } catch (Pgp.Refused e) {
                    throw new Envelope.NoKey(List.of(from.address()), true);
                }
            } finally {
                java.util.Arrays.fill(own, (byte) 0);
                java.util.Arrays.fill(known.all(), (byte) 0);
            }
        }
    };

    /** One's own OpenPGP keys, as they can be shown; empty if there are none. */
    public synchronized List<Pgp.Key> ownKeys() throws IOException {
        List<Pgp.Key> all = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            all.addAll(shown(one));
        }
        return all;
    }

    /** The keys of others that signatures are checked with. */
    public synchronized List<Pgp.Key> otherKeys() throws IOException {
        return shown(keyring.others());
    }

    private static List<Pgp.Key> shown(byte[] keys) throws IOException {
        try {
            return keys.length == 0 ? List.of() : Pgp.keys(keys);
        } catch (Pgp.Refused e) {
            throw new IOException(e);
        } finally {
            java.util.Arrays.fill(keys, (byte) 0);
        }
    }

    /** Why a key file was not taken. */
    public enum Problem { NOT_A_KEY, NOT_PRIVATE, PRIVATE, WRONG_PASSWORD, CANNOT_DECRYPT }

    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        public final Problem problem;

        Refused(Problem problem) {
            super(problem.name());
            this.problem = problem;
        }
    }

    /**
     * Takes a key of one's own, with its private part, beside those kept so far: every address may have its
     * own. One that is here already is replaced. The password is tried first; it is kept by the system, so that
     * letters open without asking.
     */
    public synchronized void keepOwnKey(byte[] file, String password) throws IOException, Refused {
        try {
            List<Pgp.Key> found = Pgp.keys(file);
            if (found.stream().anyMatch(one -> !one.isSecret())) {
                throw new Refused(Problem.NOT_PRIVATE);
            }
            if (found.stream().noneMatch(Pgp.Key::canDecrypt)) {
                throw new Refused(Problem.CANNOT_DECRYPT);
            }
            if (!Pgp.opens(file, password.isEmpty() ? null : password.toCharArray())) {
                throw new Refused(Problem.WRONG_PASSWORD);
            }
        } catch (Pgp.Refused e) {
            throw new Refused(Problem.NOT_A_KEY);
        }
        List<String> fresh;
        try {
            fresh = Pgp.keys(file).stream().map(Pgp.Key::fingerprint).toList();
        } catch (Pgp.Refused e) {
            throw new Refused(Problem.NOT_A_KEY);
        }
        List<byte[]> own = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            if (shown(one.clone()).stream().noneMatch(key -> fresh.contains(key.fingerprint()))) {
                own.add(one);
            } else {
                password(first(one)); // so that the password without a name is not taken for the new key's
                passwords.remove(PGP_PASSWORD + ":" + first(one));
            }
        }
        own.add(file);
        passwords.put(PGP_PASSWORD + ":" + fresh.get(0), password);
        keyring.keep(own, keyring.others());
    }

    /**
     * The public keys in a file somebody chose, to be shown before they are kept: a key names whom it likes,
     * and from then on it is the key of all of them.
     */
    public static List<Pgp.Key> offered(byte[] file) throws Refused {
        List<Pgp.Key> all;
        try {
            all = Pgp.keys(file);
        } catch (Pgp.Refused e) {
            throw new Refused(Problem.NOT_A_KEY);
        }
        if (all.stream().anyMatch(Pgp.Key::isSecret)) {
            throw new Refused(Problem.PRIVATE);
        }
        return all;
    }

    /** The addresses these keys would be the keys of. */
    public static List<String> addresses(List<Pgp.Key> keys) {
        return keys.stream().flatMap(key -> named(key).stream()).distinct().toList();
    }

    /** Adds the public keys of others; one that is known already is replaced. */
    public synchronized void keepOtherKeys(byte[] file) throws IOException, Refused {
        try {
            if (Pgp.keys(file).stream().anyMatch(Pgp.Key::isSecret)) {
                throw new Refused(Problem.PRIVATE); // somebody's private key is nothing to keep as theirs
            }
            keyring.keep(keyring.own(), Pgp.together(keyring.others(), file));
        } catch (Pgp.Refused e) {
            throw new Refused(Problem.NOT_A_KEY);
        }
    }

    /** The key of one's own with this fingerprint and its password are forgotten here; the file it came from is not touched. */
    public synchronized void forgetOwnKey(String fingerprint) throws IOException {
        List<byte[]> own = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            if (shown(one.clone()).stream().noneMatch(key -> key.fingerprint().equals(fingerprint))) {
                own.add(one);
            } else {
                password(first(one));
                passwords.remove(PGP_PASSWORD + ":" + first(one));
            }
        }
        keyring.keep(own, keyring.others());
    }

    public synchronized void forgetOtherKey(String fingerprint) throws IOException {
        try {
            keyring.keep(keyring.own(), Pgp.without(keyring.others(), fingerprint));
        } catch (Pgp.Refused e) {
            throw new IOException(e);
        }
    }
}
