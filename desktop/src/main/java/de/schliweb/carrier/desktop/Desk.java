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
    private final Properties settings;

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
            settings = Files.read(folder.resolve("settings.properties"));
            Thread warm = new Thread(Collector::warmUp, "warm up");
            warm.setDaemon(true);
            warm.setPriority(Thread.MIN_PRIORITY);
            warm.start();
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

    private void open(Account account) throws IOException {
        String id = account.id();
        Collector collector = new Collector(account, secrets.get("password:" + id), folder(id), key, arriving,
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

    void setTellsMore(boolean is) throws IOException {
        settings.setProperty("notices.more", is ? "yes" : "no");
        Files.write(folder.resolve("settings.properties"), settings);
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
        if (password != null) {
            secrets.put("password:" + account.id(), password);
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
    }

    /** Whether letters can be sent with this; nothing is sent. */
    void checkSender(Account account) throws IOException {
        String password = secrets.get("password:" + account.id());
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
        lockFile.close();
    }
}
