package de.schliweb.carrier.desktop;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Drafts;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Smtp;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

/** The accounts, their letters and everything that works on them, without a window. */
final class Desk implements AutoCloseable {
    /** Another window of the app is open. */
    static final class AlreadyRunning extends IOException {
        private static final long serialVersionUID = 1L;
    }

    /** Called from any thread. */
    interface Listener {
        void changed(String account);

        void state(String account, Collector.State state);

        default void arrived(String account, List<Entry> fresh) {}
    }

    private static final String KEY = "key";

    private final Path folder;
    private final Secrets secrets;
    private final Listener listener;
    private final byte[] key;
    private final FileChannel lockFile;
    private final Map<String, Collector> collectors = new LinkedHashMap<>();
    /** One for the letters that arrive, one for the letter being read: so neither waits for the other. */
    private final Workshop arriving = new Workshop();
    private final Workshop reading = new Workshop();
    private final Drafts drafts;
    /** The OpenPGP keys; their password is with the system, like those of the accounts. */
    private final de.schliweb.carrier.core.Keyring keyring;
    private static final String PGP_PASSWORD = "pgp";
    private final Properties settings;
    /** How far everything here had come at the end of the last time, from the system's store. */
    private final Properties marks;
    private boolean isOpen;
    /** The system did not hand them out: then they are not replaced either. */
    private boolean hasNoMarks;
    /** Accounts whose settings are not those their password was kept for. */
    private final java.util.Set<String> changedElsewhere = java.util.concurrent.ConcurrentHashMap.newKeySet();

    Desk(Path folder, Secrets secrets, Listener listener) throws IOException {
        this.folder = folder;
        this.secrets = secrets;
        this.listener = listener;
        lockFile = FileChannel.open(folder.resolve("lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            FileLock lock;
            try {
                lock = lockFile.tryLock();
            } catch (OverlappingFileLockException e) {
                lock = null;
            }
            if (lock == null) {
                throw new AlreadyRunning();
            }
            key = key();
            drafts = new Drafts(folder.resolve("drafts"), key);
            keyring = new de.schliweb.carrier.core.Keyring(folder.resolve("keys.bin"), key);
            reading.setKeys(this::keysForReading);
            settings = Files.read(folder.resolve("settings.properties"));
            marks = marks();
            Thread warm = new Thread(Collector::warmUp, "warm up");
            warm.setDaemon(true);
            warm.setPriority(Thread.MIN_PRIORITY);
            warm.start();
            for (Account account : accounts()) {
                open(account);
            }
            isOpen = true;
            keepMarks();
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    /** If it is lost, the letters kept here are lost with it, and come from the server again. */
    private byte[] key() throws IOException {
        String kept = secrets.get(KEY); // fails if the system does not hand it out: then nothing is thrown away
        if (kept != null) {
            byte[] bytes = Base64.getDecoder().decode(kept);
            if (bytes.length == 32) {
                return bytes;
            }
        }
        byte[] fresh = new byte[32];
        new SecureRandom().nextBytes(fresh);
        secrets.put(KEY, Base64.getEncoder().encodeToString(fresh));
        return fresh;
    }

    private Path file() {
        return folder.resolve("accounts.properties");
    }

    private List<Account> accounts() throws IOException {
        Properties all = Files.read(file());
        List<Account> accounts = new ArrayList<>();
        for (int i = 0; all.containsKey(i + ".id"); i++) {
            String id = all.getProperty(i + ".id");
            if (!id.matches("[0-9a-f-]{36}")) { // it becomes the name of a folder
                throw new IOException("bad id");
            }
            accounts.add(new Account(id, all.getProperty(i + ".name", ""), all.getProperty(i + ".host", ""),
                    Integer.parseInt(all.getProperty(i + ".port", "993")), all.getProperty(i + ".user", ""),
                    all.getProperty(i + ".pin", ""), !all.containsKey(i + ".sender.address") ? null
                            : new Account.Sender(all.getProperty(i + ".sender.name", ""), all.getProperty(i + ".sender.address"),
                                    all.getProperty(i + ".sender.host", ""),
                                    Integer.parseInt(all.getProperty(i + ".sender.port", "465")),
                                    all.getProperty(i + ".sender.pin", ""), all.getProperty(i + ".sender.signature", ""))));
        }
        return accounts;
    }

    private void save(List<Account> accounts) throws IOException {
        Properties all = new Properties();
        for (int i = 0; i < accounts.size(); i++) {
            Account one = accounts.get(i);
            all.setProperty(i + ".id", one.id());
            all.setProperty(i + ".name", one.name());
            all.setProperty(i + ".host", one.host());
            all.setProperty(i + ".port", String.valueOf(one.port()));
            all.setProperty(i + ".user", one.user());
            all.setProperty(i + ".pin", one.pin());
            if (one.sender() != null) {
                all.setProperty(i + ".sender.name", one.sender().name());
                all.setProperty(i + ".sender.address", one.sender().address());
                all.setProperty(i + ".sender.host", one.sender().host());
                all.setProperty(i + ".sender.port", String.valueOf(one.sender().port()));
                all.setProperty(i + ".sender.pin", one.sender().pin());
                all.setProperty(i + ".sender.signature", one.sender().signature());
            }
        }
        Files.write(file(), all);
    }

    private Path folder(String id) {
        return folder.resolve("accounts").resolve(id);
    }

    // ---- What nobody shall change behind the app's back

    private static final String BOUND = "\u0001carrier-2\n";

    /** What decides who gets the password, and where answers go. */
    private static String binding(Account a) {
        Account.Sender s = a.sender();
        String all = String.join("\0", a.id(), a.host(), String.valueOf(a.port()), a.user(), a.pin(), s == null ? ""
                : String.join("\0", s.address(), s.host(), String.valueOf(s.port()), s.pin()));
        try {
            return Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(all.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void keepPassword(Account account, String password) throws IOException {
        secrets.put("password:" + account.id(), BOUND + binding(account) + "\n" + password);
    }

    /** Only for the settings it was kept for; else null, as if there were none. */
    private String password(Account account) throws IOException {
        String kept = secrets.get("password:" + account.id());
        if (kept == null || !kept.startsWith(BOUND)) {
            return kept; // of 1.3.0 or before
        }
        String[] parts = kept.substring(BOUND.length()).split("\n", 2);
        return parts.length == 2 && parts[0].equals(binding(account)) ? parts[1] : null;
    }

    /** Somebody has changed where it leads; its certificates are asked about again then as well. */
    boolean isChangedElsewhere(String id) {
        return changedElsewhere.contains(id);
    }

    private Properties marks() {
        Properties all = new Properties();
        try {
            String kept = secrets.get("marks");
            all.load(new java.io.StringReader(kept == null ? "" : kept));
        } catch (IOException | IllegalArgumentException e) {
            hasNoMarks = true;
            System.getLogger("Desk").log(System.Logger.Level.WARNING, "no marks", e);
        }
        return all;
    }

    private void keepMarks() {
        if (hasNoMarks) {
            return;
        }
        try {
            StringBuilder all = new StringBuilder("time=" + System.currentTimeMillis() + "\n");
            collectors().forEach(one -> all.append("shelf.").append(one.account().id()).append('=').append(one.mark()).append('\n'));
            drafts.times().forEach((key, time) -> all.append("draft.").append(key).append('=')
                    .append(!isOld(key, time) ? time : Long.parseLong(marks.getProperty("draft." + key, String.valueOf(time + 1)))).append('\n'));
            secrets.put("marks", all.toString());
        } catch (IOException | RuntimeException e) {
            System.getLogger("Desk").log(System.Logger.Level.WARNING, "marks not kept", e);
        }
    }

    /** It is older than the one that was here last time, or had been sent or thrown away by then. */
    boolean isOld(Drafts.Kept draft) {
        return isOld(draft.key(), draft.time());
    }

    private boolean isOld(String key, long time) {
        String its = marks.getProperty("draft." + key);
        String last = marks.getProperty("time");
        return its != null ? time < Long.parseLong(its) : last != null && time <= Long.parseLong(last);
    }

    private void open(Account wanted) throws IOException {
        String id = wanted.id();
        String password = password(wanted);
        boolean isOdd = password == null && secrets.get("password:" + id) != null;
        Account account = !isOdd ? wanted : wanted.withPin("").withSender(wanted.sender() == null ? null : wanted.sender().withPin(""));
        if (isOdd) {
            changedElsewhere.add(id);
        } else {
            changedElsewhere.remove(id);
            if (password != null && !secrets.get("password:" + id).startsWith(BOUND)) {
                try {
                    keepPassword(account, password);
                } catch (IOException e) {
                    System.getLogger("Desk").log(System.Logger.Level.WARNING, "a password stays as it was", e);
                }
            }
        }
        Collector collector = new Collector(account, password, folder(id), key, isOpen ? null : marks.getProperty("shelf." + id), arriving,
                new Collector.Listener() {
                    @Override
                    public void state(Collector.State state) {
                        listener.state(id, state);
                    }

                    @Override
                    public void changed() {
                        listener.changed(id);
                    }

                    @Override
                    public void arrived(List<Entry> fresh) {
                        listener.arrived(id, fresh);
                    }
                });
        synchronized (this) {
            collector.setSealer(sealer);
            collectors.put(id, collector);
        }
        collector.start();
    }

    synchronized List<Collector> collectors() {
        return List.copyOf(collectors.values());
    }

    synchronized Collector collector(String id) {
        return collectors.get(id);
    }

    Drafts drafts() {
        return drafts;
    }

    /** Whether notices of the system may say who wrote and about what: they are kept there unencrypted. */
    boolean tellsMore() {
        return settings.getProperty("notices.more", "").equals("yes");
    }

    synchronized void setTellsMore(boolean is) throws IOException {
        settings.setProperty("notices.more", is ? "yes" : "no");
        Files.write(folder.resolve("settings.properties"), settings);
    }

    /** The size of the type, in pixels. */
    double type() {
        try {
            return Double.parseDouble(settings.getProperty("type", String.valueOf(Window.USUAL)));
        } catch (NumberFormatException e) {
            return Window.USUAL;
        }
    }

    synchronized void setType(double size) throws IOException {
        settings.setProperty("type", String.valueOf(size));
        Files.write(folder.resolve("settings.properties"), settings);
    }

    /** How large the window was when it was closed last, or null. */
    double[] size() {
        try {
            double width = Double.parseDouble(settings.getProperty("window.width", ""));
            double height = Double.parseDouble(settings.getProperty("window.height", ""));
            return width >= 700 && height >= 400 && width <= 20_000 && height <= 20_000 ? new double[] {width, height} : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    synchronized void setSize(double width, double height) throws IOException {
        settings.setProperty("window.width", String.valueOf(Math.round(width)));
        settings.setProperty("window.height", String.valueOf(Math.round(height)));
        Files.write(folder.resolve("settings.properties"), settings);
    }

    /** Null if there are none, or they cannot be had right now: then such a letter is shown as without them. */
    private Workshop.Keys keysForReading() {
        try {
            List<Seals.Own> own = new ArrayList<>();
            for (byte[] one : keyring.own()) {
                String password = password(first(one));
                own.add(new Seals.Own(one, (password == null ? "" : password).toCharArray()));
            }
            byte[] others = keyring.others();
            return own.isEmpty() && others.length == 0 ? null : new Workshop.Keys(own, others);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** The fingerprint a file of one's own is known by: that of the first key in it. */
    private static String first(byte[] own) throws IOException {
        try {
            return de.schliweb.carrier.pgp.Pgp.keys(own).get(0).fingerprint();
        } catch (de.schliweb.carrier.pgp.Pgp.Refused | RuntimeException e) {
            throw new IOException(e);
        }
    }

    /** Every key of one's own has its own password. At first there was one key, and its password had no name. */
    private String password(String fingerprint) throws IOException {
        String kept = secrets.get(PGP_PASSWORD + ":" + fingerprint);
        if (kept == null) {
            kept = secrets.get(PGP_PASSWORD);
            if (kept != null) {
                secrets.put(PGP_PASSWORD + ":" + fingerprint, kept);
                secrets.remove(PGP_PASSWORD);
            }
        }
        return kept;
    }

    // ---- Signing and encrypting what is sent

    private static List<String> named(de.schliweb.carrier.pgp.Pgp.Key key) {
        return new de.schliweb.carrier.core.Envelope.State(de.schliweb.carrier.core.Envelope.Lock.NONE,
                de.schliweb.carrier.core.Envelope.Proof.NONE, "", key.users()).addresses();
    }

    private static String plain(String address) {
        return address.strip().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean isValid(de.schliweb.carrier.pgp.Pgp.Key key) {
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
    boolean hasOwnKey(String address) {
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
        for (de.schliweb.carrier.pgp.Pgp.Key key : shown(all.toByteArray())) {
            if (key.canDecrypt() && isValid(key)) {
                named(key).forEach(address -> byAddress.computeIfAbsent(address, a -> new ArrayList<>()).add(key.fingerprint()));
            }
        }
        return new Known(all.toByteArray(), byAddress);
    }

    // ---- Keys the domain of an address offers for it

    /** A key that was fetched for an address and is kept from now on. */
    record Found(String address, String fingerprint) {}

    /** An address is not asked about again sooner: its domain has said what it has to say. */
    private static final long ASK_AGAIN = 10 * 60_000L;
    private static final int MOST_ASKED = 20;
    private final java.util.Map<String, Long> askedAt = new java.util.concurrent.ConcurrentHashMap<>();
    /** {@code -Dcarrier.keys=kept}: only keys that were read in are used, and no domain is asked. */
    private volatile de.schliweb.carrier.core.Wkd.Web web = System.getProperty("carrier.keys", "").equals("kept")
            ? where -> null : de.schliweb.carrier.core.Wkd::get;

    /** For tests: the web is not asked then. */
    void setWeb(de.schliweb.carrier.core.Wkd.Web web) {
        this.web = web;
        askedAt.clear();
    }

    /**
     * Asks the domains of these addresses for their keys, and keeps what names the address, can be encrypted
     * to and has not expired. Only for addresses somebody writes to and has no key for: a key that is kept is
     * never exchanged this way. Not on the screen's thread: it waits for other people's servers.
     */
    List<Found> findKeys(List<String> addresses) {
        List<Found> found = new ArrayList<>();
        long now = System.currentTimeMillis();
        java.util.Map<String, String> written = new java.util.LinkedHashMap<>();
        addresses.stream().limit(MOST_ASKED).forEach(one -> written.putIfAbsent(plain(one), one.strip()));
        for (String address : written.keySet()) {
            Long before = askedAt.put(address, now);
            if (before != null && now - before < ASK_AGAIN && now >= before) {
                askedAt.put(address, before);
                continue;
            }
            try {
                byte[] offered = de.schliweb.carrier.core.Wkd.find(written.get(address), web); // asked as it was written
                if (offered == null) {
                    continue;
                }
                List<de.schliweb.carrier.pgp.Pgp.Key> keys = de.schliweb.carrier.pgp.Pgp.keys(offered);
                if (keys.stream().anyMatch(de.schliweb.carrier.pgp.Pgp.Key::isSecret)) {
                    continue; // nobody's private key is taken from the web
                }
                List<String> good = new ArrayList<>();
                for (de.schliweb.carrier.pgp.Pgp.Key key : keys) {
                    if (key.canDecrypt() && isValid(key) && named(key).contains(address)) {
                        good.add(key.fingerprint());
                    } else {
                        offered = de.schliweb.carrier.pgp.Pgp.without(offered, key.fingerprint()); // a domain speaks for its own addresses only
                    }
                }
                if (good.isEmpty()) {
                    continue;
                }
                synchronized (this) {
                    keyring.keep(keyring.own(), de.schliweb.carrier.pgp.Pgp.together(keyring.others(), offered));
                }
                good.forEach(one -> found.add(new Found(address, one)));
            } catch (IOException | de.schliweb.carrier.pgp.Pgp.Refused | RuntimeException e) {
                // then there is no key for it, which is said where it matters
            }
        }
        return found;
    }

    /** Those a letter goes to that there is no key for, as they were written. */
    List<String> withoutKey(de.schliweb.carrier.core.Draft draft) throws IOException {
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
    private final de.schliweb.carrier.core.Envelope.Sealer sealer = new de.schliweb.carrier.core.Envelope.Sealer() {
        @Override
        public de.schliweb.carrier.core.Envelope.Signature sign(de.schliweb.carrier.core.Address from, byte[] part) throws IOException {
            byte[] own = ownFor(from.address());
            if (own == null) {
                throw new de.schliweb.carrier.core.Envelope.NoKey(List.of(from.address()), true);
            }
            try {
                de.schliweb.carrier.pgp.Pgp.Signature made = de.schliweb.carrier.pgp.Pgp.sign(part, own, passwordOf(own));
                return new de.schliweb.carrier.core.Envelope.Signature(made.armored(), made.micalg());
            } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
                throw new de.schliweb.carrier.core.Envelope.NoKey(List.of(from.address()), true);
            } finally {
                java.util.Arrays.fill(own, (byte) 0);
            }
        }

        @Override
        public byte[] encrypt(de.schliweb.carrier.core.Address from, List<String> to, boolean isSigned, byte[] part) throws IOException {
            byte[] own = ownFor(from.address());
            if (own == null) {
                throw new de.schliweb.carrier.core.Envelope.NoKey(List.of(from.address()), true);
            }
            Known known = known();
            List<String> unknown = to.stream().filter(one -> !known.byAddress().containsKey(plain(one))).toList();
            if (!unknown.isEmpty() && !findKeys(unknown).isEmpty()) {
                java.util.Arrays.fill(known.all(), (byte) 0);
                return encrypt(from, to, isSigned, part); // with what their domains have offered
            }
            try {
                // one's own first: without it the copy one keeps could not be read
                List<String> keys = new ArrayList<>(shown(own.clone()).stream().filter(key -> key.canDecrypt() && isValid(key))
                        .map(de.schliweb.carrier.pgp.Pgp.Key::fingerprint).toList());
                if (keys.isEmpty()) {
                    throw new de.schliweb.carrier.core.Envelope.NoKey(List.of(from.address()), true);
                }
                List<String> missing = to.stream().filter(one -> !known.byAddress().containsKey(plain(one))).toList();
                if (!missing.isEmpty()) {
                    throw new de.schliweb.carrier.core.Envelope.NoKey(missing, false);
                }
                to.forEach(one -> keys.addAll(known.byAddress().get(plain(one))));
                try {
                    return de.schliweb.carrier.pgp.Pgp.encrypt(part, known.all(), keys, isSigned ? own : null, isSigned ? passwordOf(own) : null);
                } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
                    throw new de.schliweb.carrier.core.Envelope.NoKey(List.of(from.address()), true);
                }
            } finally {
                java.util.Arrays.fill(own, (byte) 0);
                java.util.Arrays.fill(known.all(), (byte) 0);
            }
        }
    };

    /** One's own OpenPGP keys, as they can be shown; empty if there are none. */
    synchronized List<de.schliweb.carrier.pgp.Pgp.Key> ownKeys() throws IOException {
        List<de.schliweb.carrier.pgp.Pgp.Key> all = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            all.addAll(shown(one));
        }
        return all;
    }

    /** The keys of others that signatures are checked with. */
    synchronized List<de.schliweb.carrier.pgp.Pgp.Key> otherKeys() throws IOException {
        return shown(keyring.others());
    }

    private static List<de.schliweb.carrier.pgp.Pgp.Key> shown(byte[] keys) throws IOException {
        try {
            return keys.length == 0 ? List.of() : de.schliweb.carrier.pgp.Pgp.keys(keys);
        } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
            throw new IOException(e);
        } finally {
            java.util.Arrays.fill(keys, (byte) 0);
        }
    }

    /** Why a key file was not taken. */
    enum KeyProblem { NOT_A_KEY, NOT_PRIVATE, PRIVATE, WRONG_PASSWORD, CANNOT_DECRYPT }

    static final class KeyRefused extends Exception {
        private static final long serialVersionUID = 1L;
        final KeyProblem problem;

        KeyRefused(KeyProblem problem) {
            super(problem.name());
            this.problem = problem;
        }
    }

    /**
     * Takes a key of one's own, with its private part, beside those kept so far: every address may have its
     * own. One that is here already is replaced. The password is tried first; it is kept by the system, so that
     * letters open without asking.
     */
    synchronized void keepOwnKey(byte[] file, String password) throws IOException, KeyRefused {
        try {
            List<de.schliweb.carrier.pgp.Pgp.Key> found = de.schliweb.carrier.pgp.Pgp.keys(file);
            if (found.stream().anyMatch(one -> !one.isSecret())) {
                throw new KeyRefused(KeyProblem.NOT_PRIVATE);
            }
            if (found.stream().noneMatch(de.schliweb.carrier.pgp.Pgp.Key::canDecrypt)) {
                throw new KeyRefused(KeyProblem.CANNOT_DECRYPT);
            }
            if (!de.schliweb.carrier.pgp.Pgp.opens(file, password.isEmpty() ? null : password.toCharArray())) {
                throw new KeyRefused(KeyProblem.WRONG_PASSWORD);
            }
        } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
            throw new KeyRefused(KeyProblem.NOT_A_KEY);
        }
        List<String> fresh;
        try {
            fresh = de.schliweb.carrier.pgp.Pgp.keys(file).stream().map(de.schliweb.carrier.pgp.Pgp.Key::fingerprint).toList();
        } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
            throw new KeyRefused(KeyProblem.NOT_A_KEY);
        }
        List<byte[]> own = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            if (shown(one.clone()).stream().noneMatch(key -> fresh.contains(key.fingerprint()))) {
                own.add(one);
            } else {
                password(first(one)); // so that the password without a name is not taken for the new key's
                secrets.remove(PGP_PASSWORD + ":" + first(one));
            }
        }
        own.add(file);
        secrets.put(PGP_PASSWORD + ":" + fresh.get(0), password);
        keyring.keep(own, keyring.others());
    }

    /** Adds the public keys of others; one that is known already is replaced. */
    synchronized void keepOtherKeys(byte[] file) throws IOException, KeyRefused {
        try {
            if (de.schliweb.carrier.pgp.Pgp.keys(file).stream().anyMatch(de.schliweb.carrier.pgp.Pgp.Key::isSecret)) {
                throw new KeyRefused(KeyProblem.PRIVATE); // somebody's private key is nothing to keep as theirs
            }
            keyring.keep(keyring.own(), de.schliweb.carrier.pgp.Pgp.together(keyring.others(), file));
        } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
            throw new KeyRefused(KeyProblem.NOT_A_KEY);
        }
    }

    /** The key of one's own with this fingerprint and its password are forgotten here; the file it came from is not touched. */
    synchronized void forgetOwnKey(String fingerprint) throws IOException {
        List<byte[]> own = new ArrayList<>();
        for (byte[] one : keyring.own()) {
            if (shown(one.clone()).stream().noneMatch(key -> key.fingerprint().equals(fingerprint))) {
                own.add(one);
            } else {
                password(first(one));
                secrets.remove(PGP_PASSWORD + ":" + first(one));
            }
        }
        keyring.keep(own, keyring.others());
    }

    synchronized void forgetOtherKey(String fingerprint) throws IOException {
        try {
            keyring.keep(keyring.own(), de.schliweb.carrier.pgp.Pgp.without(keyring.others(), fingerprint));
        } catch (de.schliweb.carrier.pgp.Pgp.Refused e) {
            throw new IOException(e);
        }
    }

    Workshop reading() {
        return reading;
    }

    boolean keepsPasswords() {
        return secrets.lasting();
    }

    static String newId() {
        return UUID.randomUUID().toString();
    }

    /** Adds the account, or changes the one with its id. */
    void put(Account account, String password) throws IOException {
        Collector before = collector(account.id());
        List<Account> all = new ArrayList<>(collectors().stream().map(Collector::account).toList());
        int at = -1;
        for (int i = 0; i < all.size(); i++) {
            at = all.get(i).id().equals(account.id()) ? i : at;
        }
        if (at < 0) {
            all.add(account);
        } else {
            all.set(at, account);
        }
        String its = password != null ? password : before == null ? null : password(before.account());
        if (its != null) {
            keepPassword(account, its);
        }
        save(all);
        if (before != null && password == null && before.account().withSender(account.sender()).equals(account)) {
            before.setSender(account.sender()); // what is being read stays open
            return;
        }
        if (before != null) {
            before.close();
            if (!before.account().isSamePlace(account)) {
                Files.deleteAll(folder(account.id())); // the letters of another server
            }
        }
        open(account);
        keepMarks(); // those before may belong to files that are gone
    }

    /** Whether letters can be sent with this; nothing is sent. */
    void checkSender(Account account) throws IOException {
        Collector known = collector(account.id()); // what is to be checked is not kept yet
        String password = known == null ? null : password(known.account());
        if (password == null) {
            throw new IOException(Texts.text("state.nopassword"));
        }
        Smtp.check(account, password);
    }

    /** With its password and the letters kept here; the server keeps all of them. */
    void remove(String id) throws IOException {
        Collector gone;
        synchronized (this) {
            gone = collectors.remove(id);
        }
        save(collectors().stream().map(Collector::account).toList());
        if (gone != null) {
            gone.close();
        }
        secrets.remove("password:" + id);
        for (Drafts.Kept one : drafts.all()) {
            if (one.account().equals(id)) {
                drafts.remove(one.key());
            }
        }
        Files.deleteAll(folder(id));
        keepMarks();
    }

    void refresh() {
        collectors().forEach(Collector::refresh);
    }

    @Override
    public void close() throws IOException {
        arriving.close();
        reading.close();
        for (Collector collector : collectors()) {
            collector.close();
        }
        if (isOpen) {
            isOpen = false;
            keepMarks();
        }
        lockFile.close();
    }
}
