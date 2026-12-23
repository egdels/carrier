package de.schliweb.carrier.desktop;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the passwords are kept: by the system, never by the app in plain text. macOS: the
 * keychain. Windows: encrypted for the logged-in user (DPAPI) in a file of the app. Linux: the
 * Secret Service (GNOME Keyring, KWallet) through libsecret. Where none of these can be had, the
 * passwords are kept for as long as the app runs, and {@link #lasting()} says so. From SambaLite.
 */
@SuppressWarnings("restricted")
public interface Secrets {

    /** The password stored under an id, or {@code null}. */
    String get(String id) throws IOException;

    void put(String id, String password) throws IOException;

    void remove(String id) throws IOException;

    /** Whether the passwords outlast the app. */
    boolean lasting();

    /** The store of this system; {@code -Dcarrier.passwords=memory} keeps them in memory only. */
    static Secrets forSystem(Path folder) throws IOException {
        if (System.getProperty("carrier.passwords", "").equals("memory")) {
            return new Memory();
        }
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        return lastingOr(folder.resolve("keyring"), () -> {
            if (os.contains("mac")) {
                return new Together(new Keychain("Carrier"), "all");
            }
            if (os.contains("win")) {
                return new Dpapi(folder.resolve("secrets.properties"));
            }
            SecretService service = new SecretService("de.schliweb.carrier.Password");
            try {
                service.get("probe"); // libsecret may be there and nobody behind it
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return service;
        });
    }

    interface Making {
        Secrets make() throws IOException;
    }

    /**
     * The store of the system, and a mark that it was had once. Without it: memory, but only where
     * the store never worked, on every system.
     */
    static Secrets lastingOr(Path mark, Making making) throws IOException {
        Secrets made;
        try {
            made = making.make();
        } catch (RuntimeException | LinkageError e) {
            return instead(mark, e);
        }
        if (!java.nio.file.Files.exists(mark)) {
            java.nio.file.Files.createFile(mark);
        }
        return made;
    }

    final class Unreachable extends IOException {
        private static final long serialVersionUID = 1L;

        Unreachable(Throwable cause) {
            super("the keyring cannot be reached", cause);
        }
    }

    /** Not if the key is in a store that is only locked just now: without it, all that is kept here would be thrown away. */
    static Secrets instead(Path mark, Throwable problem) throws Unreachable {
        if (java.nio.file.Files.exists(mark)) {
            throw new Unreachable(problem);
        }
        return new Memory();
    }

    /**
     * Everything in one entry of the system's store. macOS asks the user about every entry of the keychain on
     * its own, and again after every new version of an app that Apple has not signed: with one entry it asks
     * once. Nothing leaves the system's store for it.
     *
     * <p>What earlier versions kept in entries of their own is taken over when it is asked for, and the old
     * entry is removed only after the new one was read back.
     */
    final class Together implements Secrets {
        private final Secrets system;
        private final String entry;
        /** Null until it was read; a store that refuses is asked again the next time, and nothing is assumed. */
        private Map<String, String> all;

        Together(Secrets system, String entry) {
            this.system = system;
            this.entry = entry;
        }

        private static Map<String, String> parsed(String kept) throws IOException {
            Map<String, String> map = new java.util.TreeMap<>();
            for (String line : kept.split("\n")) {
                int at = line.indexOf(':'); // no letter of Base64
                if (line.isEmpty()) {
                    continue;
                }
                try {
                    if (at < 1) {
                        throw new IllegalArgumentException(line);
                    }
                    Base64.Decoder decoder = Base64.getDecoder();
                    map.put(new String(decoder.decode(line.substring(0, at)), StandardCharsets.UTF_8),
                            new String(decoder.decode(line.substring(at + 1)), StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    // Not taken for empty: the key of all letters is in here.
                    throw new IOException("the entry of the passwords cannot be read", e);
                }
            }
            return map;
        }

        private static String written(Map<String, String> map) {
            StringBuilder text = new StringBuilder();
            Base64.Encoder encoder = Base64.getEncoder();
            map.forEach((id, value) -> text.append(encoder.encodeToString(id.getBytes(StandardCharsets.UTF_8))).append(':')
                    .append(encoder.encodeToString(value.getBytes(StandardCharsets.UTF_8))).append('\n'));
            return text.toString();
        }

        private Map<String, String> all() throws IOException {
            if (all == null) {
                String kept = system.get(entry);
                all = kept == null ? new java.util.TreeMap<>() : parsed(kept);
            }
            return all;
        }

        /** The entry first, and only then what is remembered here: after a failure both say the same. */
        private void keep(Map<String, String> changed) throws IOException {
            String text = written(changed);
            system.put(entry, text);
            if (!text.equals(system.get(entry))) {
                throw new IOException("the entry of the passwords was not kept");
            }
            all = changed;
        }

        @Override
        public synchronized String get(String id) throws IOException {
            String found = all().get(id);
            if (found != null || id.equals(entry)) {
                return found;
            }
            String old = system.get(id); // of a version before this
            if (old == null) {
                return null;
            }
            Map<String, String> changed = new java.util.TreeMap<>(all());
            changed.put(id, old);
            keep(changed);
            try {
                system.remove(id);
            } catch (IOException e) {
                System.getLogger("Secrets").log(System.Logger.Level.WARNING, "an old entry stays", e);
            }
            return old;
        }

        @Override
        public synchronized void put(String id, String password) throws IOException {
            if (password.equals(all().get(id))) {
                return;
            }
            Map<String, String> changed = new java.util.TreeMap<>(all());
            changed.put(id, password);
            keep(changed);
        }

        @Override
        public synchronized void remove(String id) throws IOException {
            if (all().containsKey(id)) {
                Map<String, String> changed = new java.util.TreeMap<>(all());
                changed.remove(id);
                keep(changed);
            }
            if (!id.equals(entry)) {
                system.remove(id); // an old entry that was never asked for
            }
        }

        @Override
        public boolean lasting() {
            return system.lasting();
        }
    }

    /** For as long as the app runs. */
    class Memory implements Secrets {
        private final Map<String, String> map = new ConcurrentHashMap<>();

        @Override
        public String get(String id) {
            return map.get(id);
        }

        @Override
        public void put(String id, String password) {
            map.put(id, password);
        }

        @Override
        public void remove(String id) {
            map.remove(id);
        }

        @Override
        public boolean lasting() {
            return false;
        }
    }

    // ---- macOS

    /** The login keychain, as generic passwords of the service "Carrier", one per id. */
    final class Keychain implements Secrets {
        private static final int NOT_FOUND = -25300;
        private final byte[] service;
        private final MethodHandle add;
        private final MethodHandle find;
        private final MethodHandle modify;
        private final MethodHandle delete;
        private final MethodHandle free;
        private final MethodHandle release;

        Keychain(String service) {
            this.service = service.getBytes(StandardCharsets.UTF_8);
            Linker linker = Linker.nativeLinker();
            SymbolLookup security = SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/Security.framework/Security", Arena.global());
            SymbolLookup core = SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", Arena.global());
            var i = ValueLayout.JAVA_INT;
            var p = ValueLayout.ADDRESS;
            add = linker.downcallHandle(security.findOrThrow("SecKeychainAddGenericPassword"),
                    FunctionDescriptor.of(i, p, i, p, i, p, i, p, p));
            find = linker.downcallHandle(security.findOrThrow("SecKeychainFindGenericPassword"),
                    FunctionDescriptor.of(i, p, i, p, i, p, p, p, p));
            modify = linker.downcallHandle(security.findOrThrow("SecKeychainItemModifyAttributesAndData"),
                    FunctionDescriptor.of(i, p, p, i, p));
            delete = linker.downcallHandle(security.findOrThrow("SecKeychainItemDelete"),
                    FunctionDescriptor.of(i, p));
            free = linker.downcallHandle(security.findOrThrow("SecKeychainItemFreeContent"),
                    FunctionDescriptor.of(i, p, p));
            release = linker.downcallHandle(core.findOrThrow("CFRelease"), FunctionDescriptor.ofVoid(p));
        }

        private static IOException failed(String what, int status) {
            return new IOException("Keychain: " + what + " failed with " + status);
        }

        @Override
        public synchronized String get(String id) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                byte[] account = id.getBytes(StandardCharsets.UTF_8);
                MemorySegment length = arena.allocate(ValueLayout.JAVA_INT);
                MemorySegment data = arena.allocate(ValueLayout.ADDRESS);
                int status = (int) find.invokeExact(MemorySegment.NULL, service.length,
                        arena.allocateFrom(ValueLayout.JAVA_BYTE, service), account.length,
                        arena.allocateFrom(ValueLayout.JAVA_BYTE, account), length, data, MemorySegment.NULL);
                if (status == NOT_FOUND) {
                    return null;
                }
                if (status != 0) {
                    throw failed("reading", status);
                }
                MemorySegment bytes = data.get(ValueLayout.ADDRESS, 0)
                        .reinterpret(length.get(ValueLayout.JAVA_INT, 0));
                String password = new String(bytes.toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8);
                int ignored = (int) free.invokeExact(MemorySegment.NULL, data.get(ValueLayout.ADDRESS, 0));
                return password;
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public synchronized void put(String id, String password) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                byte[] account = id.getBytes(StandardCharsets.UTF_8);
                byte[] secret = password.getBytes(StandardCharsets.UTF_8);
                MemorySegment item = arena.allocate(ValueLayout.ADDRESS);
                MemorySegment s = arena.allocateFrom(ValueLayout.JAVA_BYTE, service);
                MemorySegment a = arena.allocateFrom(ValueLayout.JAVA_BYTE, account);
                MemorySegment d = secret.length == 0 ? arena.allocate(1)
                        : arena.allocateFrom(ValueLayout.JAVA_BYTE, secret);
                int status = (int) find.invokeExact(MemorySegment.NULL, service.length, s, account.length, a,
                        MemorySegment.NULL, MemorySegment.NULL, item);
                if (status == 0) {
                    MemorySegment ref = item.get(ValueLayout.ADDRESS, 0);
                    try {
                        status = (int) modify.invokeExact(ref, MemorySegment.NULL, secret.length, d);
                    } finally {
                        release.invokeExact(ref);
                    }
                    if (status != 0) {
                        throw failed("changing", status);
                    }
                    return;
                }
                if (status != NOT_FOUND) {
                    throw failed("looking", status);
                }
                status = (int) add.invokeExact(MemorySegment.NULL, service.length, s, account.length, a,
                        secret.length, d, MemorySegment.NULL);
                if (status != 0) {
                    throw failed("adding", status);
                }
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public synchronized void remove(String id) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                byte[] account = id.getBytes(StandardCharsets.UTF_8);
                MemorySegment item = arena.allocate(ValueLayout.ADDRESS);
                int status = (int) find.invokeExact(MemorySegment.NULL, service.length,
                        arena.allocateFrom(ValueLayout.JAVA_BYTE, service), account.length,
                        arena.allocateFrom(ValueLayout.JAVA_BYTE, account), MemorySegment.NULL,
                        MemorySegment.NULL, item);
                if (status == NOT_FOUND) {
                    return;
                }
                if (status != 0) {
                    throw failed("looking", status);
                }
                MemorySegment ref = item.get(ValueLayout.ADDRESS, 0);
                try {
                    status = (int) delete.invokeExact(ref);
                } finally {
                    release.invokeExact(ref);
                }
                if (status != 0) {
                    throw failed("deleting", status);
                }
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public boolean lasting() {
            return true;
        }
    }

    // ---- Windows

    /** Encrypted with DPAPI for the logged-in user, kept in a file of the app. */
    final class Dpapi implements Secrets {
        private static final int UI_FORBIDDEN = 1;
        private final Path file;
        private final MethodHandle protect;
        private final MethodHandle unprotect;
        private final MethodHandle localFree;
        private static final java.lang.foreign.StructLayout BLOB = java.lang.foreign.MemoryLayout.structLayout(
                ValueLayout.JAVA_INT.withName("size"), java.lang.foreign.MemoryLayout.paddingLayout(4),
                ValueLayout.ADDRESS.withName("data"));

        Dpapi(Path file) {
            this.file = file;
            Linker linker = Linker.nativeLinker();
            SymbolLookup crypt = SymbolLookup.libraryLookup("crypt32", Arena.global());
            SymbolLookup kernel = SymbolLookup.libraryLookup("kernel32", Arena.global());
            var p = ValueLayout.ADDRESS;
            var i = ValueLayout.JAVA_INT;
            protect = linker.downcallHandle(crypt.findOrThrow("CryptProtectData"),
                    FunctionDescriptor.of(i, p, p, p, p, p, i, p));
            unprotect = linker.downcallHandle(crypt.findOrThrow("CryptUnprotectData"),
                    FunctionDescriptor.of(i, p, p, p, p, p, i, p));
            localFree = linker.downcallHandle(kernel.findOrThrow("LocalFree"), FunctionDescriptor.of(p, p));
        }

        private byte[] run(MethodHandle how, byte[] input) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment in = arena.allocate(BLOB);
                MemorySegment bytes = arena.allocate(Math.max(1, input.length));
                bytes.copyFrom(MemorySegment.ofArray(input));
                in.set(ValueLayout.JAVA_INT, 0, input.length);
                in.set(ValueLayout.ADDRESS, 8, bytes);
                MemorySegment out = arena.allocate(BLOB);
                int ok = (int) how.invokeExact(in, MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL,
                        MemorySegment.NULL, UI_FORBIDDEN, out);
                if (ok == 0) {
                    throw new IOException("DPAPI failed");
                }
                int size = out.get(ValueLayout.JAVA_INT, 0);
                MemorySegment data = out.get(ValueLayout.ADDRESS, 8);
                byte[] result = data.reinterpret(size).toArray(ValueLayout.JAVA_BYTE);
                MemorySegment ignored = (MemorySegment) localFree.invokeExact(data);
                return result;
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        private Properties read() throws IOException {
            return Files.read(file);
        }

        @Override
        public synchronized String get(String id) throws IOException {
            String sealed = read().getProperty(id);
            if (sealed == null) {
                return null;
            }
            return new String(run(unprotect, Base64.getDecoder().decode(sealed)), StandardCharsets.UTF_8);
        }

        @Override
        public synchronized void put(String id, String password) throws IOException {
            Properties m = read();
            m.setProperty(id, Base64.getEncoder().encodeToString(run(protect, password.getBytes(StandardCharsets.UTF_8))));
            Files.write(file, m);
        }

        @Override
        public synchronized void remove(String id) throws IOException {
            Properties m = read();
            if (m.remove(id) != null) {
                Files.write(file, m);
            }
        }

        @Override
        public boolean lasting() {
            return true;
        }
    }

    // ---- Linux

    /** The Secret Service through libsecret: GNOME Keyring, KWallet and others. */
    final class SecretService implements Secrets {
        private final MemorySegment schema;
        private final MethodHandle store;
        private final MethodHandle lookup;
        private final MethodHandle clear;
        private final MethodHandle free;
        private final MethodHandle errorFree;
        private final MemorySegment key;

        SecretService(String name) {
            Linker linker = Linker.nativeLinker();
            SymbolLookup secret = SymbolLookup.libraryLookup("libsecret-1.so.0", Arena.global());
            SymbolLookup glib = SymbolLookup.libraryLookup("libglib-2.0.so.0", Arena.global());
            var p = ValueLayout.ADDRESS;
            var i = ValueLayout.JAVA_INT;
            // SecretSchema: name, flags, 32 attributes of {name, type}, reserved
            schema = Arena.global().allocate(592, 8);
            schema.set(p, 0, Arena.global().allocateFrom(name));
            key = Arena.global().allocateFrom("id");
            schema.set(p, 16, key); // attributes[0] = {"id", SECRET_SCHEMA_ATTRIBUTE_STRING}
            store = linker.downcallHandle(secret.findOrThrow("secret_password_store_sync"),
                    FunctionDescriptor.of(i, p, p, p, p, p, p, p, p, p), Linker.Option.firstVariadicArg(6));
            lookup = linker.downcallHandle(secret.findOrThrow("secret_password_lookup_sync"),
                    FunctionDescriptor.of(p, p, p, p, p, p, p), Linker.Option.firstVariadicArg(3));
            clear = linker.downcallHandle(secret.findOrThrow("secret_password_clear_sync"),
                    FunctionDescriptor.of(i, p, p, p, p, p, p), Linker.Option.firstVariadicArg(3));
            free = linker.downcallHandle(secret.findOrThrow("secret_password_free"), FunctionDescriptor.ofVoid(p));
            errorFree = linker.downcallHandle(glib.findOrThrow("g_error_free"), FunctionDescriptor.ofVoid(p));
        }

        private void check(MemorySegment error) throws Throwable {
            MemorySegment e = error.get(ValueLayout.ADDRESS, 0);
            if (!e.equals(MemorySegment.NULL)) {
                // GError: domain, code, message
                String message = e.reinterpret(24).get(ValueLayout.ADDRESS, 8).reinterpret(4096).getString(0);
                errorFree.invokeExact(e);
                throw new IOException("Secret Service: " + message);
            }
        }

        @Override
        public synchronized String get(String id) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment error = arena.allocate(ValueLayout.ADDRESS);
                MemorySegment found = (MemorySegment) lookup.invokeExact(schema, MemorySegment.NULL, error, key,
                        arena.allocateFrom(id), MemorySegment.NULL);
                check(error);
                if (found.equals(MemorySegment.NULL)) {
                    return null;
                }
                String password = found.reinterpret(Integer.MAX_VALUE).getString(0);
                free.invokeExact(found);
                return password;
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public synchronized void put(String id, String password) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment error = arena.allocate(ValueLayout.ADDRESS);
                int ok = (int) store.invokeExact(schema, MemorySegment.NULL, arena.allocateFrom("Carrier"),
                        arena.allocateFrom(password), MemorySegment.NULL, error, key, arena.allocateFrom(id),
                        MemorySegment.NULL);
                check(error);
                if (ok == 0) {
                    throw new IOException("Secret Service: not stored");
                }
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public synchronized void remove(String id) throws IOException {
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment error = arena.allocate(ValueLayout.ADDRESS);
                int ignored = (int) clear.invokeExact(schema, MemorySegment.NULL, error, key,
                        arena.allocateFrom(id), MemorySegment.NULL);
                check(error);
            } catch (IOException e) {
                throw e;
            } catch (Throwable e) {
                throw new IOException(e);
            }
        }

        @Override
        public boolean lasting() {
            return true;
        }
    }
}
