package de.schliweb.carrier.desktop;

import de.schliweb.carrier.pgp.Keys;
import de.schliweb.carrier.pgp.Seals;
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
    private final Keys keys;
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
            keys = new Keys(new de.schliweb.carrier.core.Keyring(folder.resolve("keys.bin"), key), new Keys.Passwords() {
                @Override
                public String get(String name) throws IOException {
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
            keepMarks(true);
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
                                    all.getProperty(i + ".sender.pin", ""), all.getProperty(i + ".sender.signature", ""),
                                    all.getProperty(i + ".sender.user", ""),
                                    java.util.Arrays.stream(all.getProperty(i + ".sender.others", "").split(",")).map(String::strip)
                                            .filter(one -> !one.isEmpty()).toList())));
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
                : String.join("\0", s.address(), s.host(), String.valueOf(s.port()), s.pin()) + (s.hasOwnLogin() ? "\0" + s.user() : "")
                        + (s.others().isEmpty() ? "" : "\0\0" + String.join("\0", s.others())));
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

    /** The password for sending, where that server has a login of its own: kept for these settings as the other one is. */
    private String sendPassword(Account account) throws IOException {
        String kept = account.sender() == null || !account.sender().hasOwnLogin() ? null : secrets.get("sendpassword:" + account.id());
        if (kept == null || !kept.startsWith(BOUND)) {
            return null;
        }
        String[] parts = kept.substring(BOUND.length()).split("\n", 2);
        return parts.length == 2 && parts[0].equals(binding(account)) ? parts[1] : null;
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
        keepMarks(false);
    }

    /**
     * At the start nothing is written that says what is kept already: macOS asks the user about every time its
     * keychain is touched by an app it does not know yet, and one question is enough for a start.
     */
    private void keepMarks(boolean isStart) {
        if (hasNoMarks) {
            return;
        }
        try {
            StringBuilder all = new StringBuilder("time=" + System.currentTimeMillis() + "\n");
            collectors().forEach(one -> all.append("shelf.").append(one.account().id()).append('=').append(one.mark()).append('\n'));
            drafts.times().forEach((key, time) -> all.append("draft.").append(key).append('=')
                    .append(!isOld(key, time) ? time : Long.parseLong(marks.getProperty("draft." + key, String.valueOf(time + 1)))).append('\n'));
            String kept = isStart ? secrets.get("marks") : null;
            if (kept != null && kept.startsWith("time=") && kept.substring(kept.indexOf('\n') + 1).equals(all.substring(all.indexOf("\n") + 1))) {
                return; // only the time would be new, and the one of the last closing says the same about drafts
            }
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
        collector.setSendPassword(isOdd ? null : sendPassword(account));
        synchronized (this) {
            collector.setSealer(keys.sealer());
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

    /** The account new letters come from where none is shown: the one chosen for that, else the first. There has to be one. */
    Collector usual() {
        Collector chosen = collector(settings.getProperty("usual", ""));
        return chosen == null ? collectors().get(0) : chosen;
    }

    synchronized void setUsual(String id) throws IOException {
        settings.setProperty("usual", id);
        Files.write(folder.resolve("settings.properties"), settings);
    }

    /** In which order the lists are shown. */
    de.schliweb.carrier.core.Order order() {
        return de.schliweb.carrier.core.Order.of(settings.getProperty("order"));
    }

    synchronized void setOrder(de.schliweb.carrier.core.Order order) throws IOException {
        settings.setProperty("order", order.name().toLowerCase(java.util.Locale.ROOT));
        Files.write(folder.resolve("settings.properties"), settings);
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

    private Workshop.Keys keysForReading(boolean toOpen) {
        Seals seals = keys.forReading(toOpen);
        return seals == null ? null : new Workshop.Keys(seals.own(), seals.others());
    }

    // ---- OpenPGP keys: what is done with them is the same on Android, see Keys

    boolean hasOwnKey(String address) {
        return keys.hasOwnKey(address);
    }

    void setWeb(de.schliweb.carrier.core.Wkd.Web web) {
        keys.setWeb(web);
    }

    List<String> unanswered(List<String> addresses) {
        return keys.unanswered(addresses);
    }

    List<Keys.Found> findKeys(List<String> addresses) {
        return keys.findKeys(addresses);
    }

    List<String> withoutKey(de.schliweb.carrier.core.Draft draft) throws IOException {
        return keys.withoutKey(draft);
    }

    List<de.schliweb.carrier.pgp.Pgp.Key> ownKeys() throws IOException {
        return keys.ownKeys();
    }

    List<de.schliweb.carrier.pgp.Pgp.Key> otherKeys() throws IOException {
        return keys.otherKeys();
    }

    void keepOwnKey(byte[] file, String password) throws IOException, Keys.Refused {
        keys.keepOwnKey(file, password);
    }

    void keepOtherKeys(byte[] file) throws IOException, Keys.Refused {
        keys.keepOtherKeys(file);
    }

    void forgetOwnKey(String fingerprint) throws IOException {
        keys.forgetOwnKey(fingerprint);
    }

    void forgetOtherKey(String fingerprint) throws IOException {
        keys.forgetOtherKey(fingerprint);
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
        if (before != null && password == null && before.account().withSender(account.sender()).equals(account)) {
            before.setSender(account.sender()); // what is being read stays open
            before.setSendPassword(forSending);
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
        checkSender(account, null);
    }

    /** @param sendPassword for a server for sending with a login of its own; null: the one kept for it */
    void checkSender(Account account, String sendPassword) throws IOException {
        Collector known = collector(account.id()); // what is to be checked is not kept yet
        String password = known == null ? null : !account.sender().hasOwnLogin() ? password(known.account())
                : sendPassword != null ? sendPassword : sendPassword(known.account());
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
        secrets.remove("sendpassword:" + id);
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
