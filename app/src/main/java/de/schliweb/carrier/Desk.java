package de.schliweb.carrier;

import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Digest;
import de.schliweb.carrier.core.Drafts;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Slip;
import de.schliweb.carrier.core.Smtp;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The accounts, their letters and everything that works on them, without a screen. There is one in the
 * process, see {@link Carrier}: a screen comes and goes, and two of these would open the same files.
 *
 * <p>What is written and not sent yet is kept here as well, encrypted like the letters.
 */
final class Desk implements AutoCloseable {
    /** Another one has the files open. */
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
    private static final String BOUND = "\u0001carrier-2\n";

    private final Path folder;
    private final Secrets secrets;
    private final Digest.Maker arriving;
    private final Listener listener;
    private final byte[] key;
    private final FileChannel lockFile;
    private final Drafts drafts;
    /** The OpenPGP keys, kept like the letters; their passwords are in the store the system's key protects. */
    private final de.schliweb.carrier.pgp.Keys keys;
    private final Map<String, Collector> collectors = new LinkedHashMap<>();
    /** Accounts whose settings are not those their password was kept for. */
    private final Set<String> changedElsewhere = ConcurrentHashMap.newKeySet();

    /**
     * @param arriving reads the letters that come in, in a process of its own
     */
    Desk(Path folder, Secrets secrets, Digest.Maker arriving, Listener listener) throws IOException {
        this.folder = folder;
        this.secrets = secrets;
        this.arriving = arriving;
        this.listener = listener;
        Files.createDirectories(folder);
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
            keys = new de.schliweb.carrier.pgp.Keys(new de.schliweb.carrier.core.Keyring(folder.resolve("keys.bin"), key),
                    new de.schliweb.carrier.pgp.Keys.Passwords() {
                        @Override
                        public String get(String name) {
                            return secrets.get(name);
                        }

                        @Override
                        public void put(String name, String value) throws IOException {
                            secrets.put(name, value);
                        }

                        @Override
                        public void remove(String name) throws IOException {
                            secrets.remove(name);
                        }
                    });
            for (Account account : accounts()) {
                open(account);
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    /** If it is lost, the letters kept here are lost with it, and come from the server again. */
    private byte[] key() throws IOException {
        String kept = secrets.get(KEY);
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
        return folder.resolve("accounts.bin");
    }

    /**
     * The accounts with their servers, names, addresses and signatures. Encrypted like the letters: that tells
     * who writes with whom from where, and nobody else needs to read it. What a version before has kept openly is
     * taken over once and then deleted.
     */
    private Properties kept() throws IOException {
        Properties all = new Properties();
        Path open = folder.resolve("accounts.properties");
        if (Files.isRegularFile(file())) {
            all.load(new java.io.StringReader(new String(Slip.read(file(), key), StandardCharsets.UTF_8)));
        } else if (Files.isRegularFile(open)) {
            all = Stored.read(open);
            keep(all);
        }
        Files.deleteIfExists(open);
        return all;
    }

    private void keep(Properties all) throws IOException {
        java.io.StringWriter out = new java.io.StringWriter();
        all.store(out, null);
        Slip.write(file(), key, out.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** With the names the desktop app uses, also for what is not used here yet. */
    private List<Account> accounts() throws IOException {
        Properties all = kept();
        List<Account> accounts = new ArrayList<>();
        try {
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
                                        all.getProperty(i + ".sender.pin", ""), all.getProperty(i + ".sender.signature", ""),
                                        all.getProperty(i + ".sender.user", ""),
                                    java.util.Arrays.stream(all.getProperty(i + ".sender.others", "").split(",")).map(String::strip)
                                            .filter(one -> !one.isEmpty()).toList())));
            }
        } catch (NumberFormatException e) {
            throw new IOException(e);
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
                if (one.sender().hasOwnLogin()) {
                    all.setProperty(i + ".sender.user", one.sender().user());
                }
                if (!one.sender().others().isEmpty()) {
                    all.setProperty(i + ".sender.others", String.join(",", one.sender().others()));
                }
            }
        }
        keep(all);
    }

    private Path folder(String id) {
        return folder.resolve("accounts").resolve(id);
    }

    // ---- What nobody shall change behind the app's back

    /** What decides who gets the password, and where answers go. */
    private static String binding(Account a) {
        Account.Sender s = a.sender();
        String all = String.join("\0", a.id(), a.host(), String.valueOf(a.port()), a.user(), a.pin(), s == null ? ""
                : String.join("\0", s.address(), s.host(), String.valueOf(s.port()), s.pin()) + (s.hasOwnLogin() ? "\0" + s.user() : "")
                        + (s.others().isEmpty() ? "" : "\0\0" + String.join("\0", s.others())));
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(all.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void keepPassword(Account account, String password) throws IOException {
        secrets.put("password:" + account.id(), BOUND + binding(account) + "\n" + password);
    }

    /** The password for sending, where that server has a login of its own: kept for these settings as the other one is. */
    private String sendPassword(Account account) {
        String kept = account.sender() == null || !account.sender().hasOwnLogin() ? null : secrets.get("sendpassword:" + account.id());
        if (kept == null || !kept.startsWith(BOUND)) {
            return null;
        }
        String[] parts = kept.substring(BOUND.length()).split("\n", 2);
        return parts.length == 2 && parts[0].equals(binding(account)) ? parts[1] : null;
    }

    /** Only for the settings it was kept for; else null, as if there were none. */
    private String password(Account account) {
        String kept = secrets.get("password:" + account.id());
        if (kept == null || !kept.startsWith(BOUND)) {
            return null;
        }
        String[] parts = kept.substring(BOUND.length()).split("\n", 2);
        return parts.length == 2 && parts[0].equals(binding(account)) ? parts[1] : null;
    }

    /** Somebody has changed where it leads; its certificate is asked about again then as well. */
    boolean isChangedElsewhere(String id) {
        return changedElsewhere.contains(id);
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
        }
        // No mark: other apps do not get at these files to put older ones back.
        Collector collector = new Collector(account, password, folder(id), key, arriving, new Collector.Listener() {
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
        collector.setSendPassword(isOdd ? null : sendPassword(account));
        collector.setSealer(keys.sealer());
        synchronized (this) {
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

    static String newId() {
        return UUID.randomUUID().toString();
    }

    /**
     * Adds the account, or changes the one with its id.
     *
     * @param password null: the one kept for it
     */
    void put(Account account, String password) throws IOException {
        put(account, password, null);
    }

    /** @param sendPassword for a server for sending with a login of its own; null: the one kept for it */
    void put(Account account, String password, String sendPassword) throws IOException {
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
        String forSending = account.sender() == null || !account.sender().hasOwnLogin() ? null
                : sendPassword != null ? sendPassword : before == null ? null : sendPassword(before.account());
        if (its != null) {
            keepPassword(account, its);
        }
        if (forSending != null) {
            secrets.put("sendpassword:" + account.id(), BOUND + binding(account) + "\n" + forSending);
        } else {
            secrets.remove("sendpassword:" + account.id());
        }
        save(all);
        if (before != null) {
            before.close();
            if (!before.account().isSamePlace(account)) {
                Stored.deleteAll(folder(account.id())); // the letters of another server
            }
        }
        open(account);
    }

    /** The OpenPGP keys and what is done with them. */
    de.schliweb.carrier.pgp.Keys keys() {
        return keys;
    }

    /** What was written and is neither sent nor on the server. */
    Drafts drafts() {
        return drafts;
    }

    /** Whether letters can be sent with this; nothing is sent. */
    void checkSender(Account account) throws IOException {
        checkSender(account, null);
    }

    /** @param sendPassword for a server for sending with a login of its own; null: the one kept for it */
    void checkSender(Account account, String sendPassword) throws IOException {
        Collector known = collector(account.id()); // what is to be checked is not kept yet
        String password = known == null ? null : !account.sender().hasOwnLogin() ? password(known.account())
                : sendPassword != null ? sendPassword : sendPassword(known.account());
        if (password == null) {
            throw new IOException("no password");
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
        secrets.remove("sendpassword:" + id);
        for (Drafts.Kept one : drafts.all()) {
            if (one.account().equals(id)) {
                drafts.remove(one.key());
            }
        }
        Stored.deleteAll(folder(id));
    }

    void glance() {
        collectors().forEach(Collector::glance);
    }

    void refresh() {
        collectors().forEach(Collector::refresh);
    }

    @Override
    public void close() throws IOException {
        for (Collector collector : collectors()) {
            collector.close();
        }
        synchronized (this) {
            collectors.clear();
        }
        lockFile.close();
    }
}
