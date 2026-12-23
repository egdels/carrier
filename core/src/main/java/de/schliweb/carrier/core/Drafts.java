package de.schliweb.carrier.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Letters being written, encrypted on this computer, so that a crash loses nothing. Each has a file of its own,
 * and one for everything attached, which is written only once.
 */
public final class Drafts {
    /**
     * Told what went wrong without anybody waiting for it. An app may put it where its other notices
     * go; Android has no System.getLogger.
     */
    public static volatile BiConsumer<String, Exception> complaints =
            (what, why) -> System.err.println("Drafts: " + what + ": " + why);

    /** A letter on the server, named so that it cannot be taken for another one later. */
    public record Spot(String folder, long uidValidity, long uid) {
        public static final Spot NONE = new Spot("", 0, 0);
    }

    /**
     * @param key names it here
     * @param id its {@code Message-ID}
     * @param answered the letter it answers
     * @param replaced the draft on the server it was made from
     * @param wasSending it was being sent, and may have been
     */
    public record Kept(String key, String account, String id, Draft draft, Spot answered, Spot replaced, boolean wasSending,
            long time) {}

    /** Since 2 with what is attached named by its SHA-256, so that no older one can be put in its place. */
    private static final int VERSION = 3;

    private final Path directory;
    private final byte[] secret;
    /** By the letter: which content is in which file already. */
    private final Map<String, Map<byte[], Integer>> written = new HashMap<>();

    public Drafts(Path directory, byte[] secret) throws IOException {
        this.directory = Files.createDirectories(directory);
        this.secret = secret.clone();
    }

    private Path file(String key, int number) {
        if (!key.matches("[0-9a-f-]{36}")) { // it becomes the name of a file
            throw new IllegalArgumentException();
        }
        return directory.resolve(key + (number < 0 ? "" : "_" + number) + ".bin");
    }

    private void write(Path file, byte[] content) throws IOException {
        Path fresh = Files.createTempFile(directory, "new", ".tmp");
        try {
            try (Sealed sealed = new Sealed(fresh, secret, "drafts/" + file.getFileName(), false)) {
                sealed.add(content);
                sealed.sync();
            }
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(fresh);
        }
    }

    private byte[] read(Path file) throws IOException {
        try (Sealed sealed = new Sealed(file, secret, "drafts/" + file.getFileName(), true)) {
            return sealed.get(0);
        } catch (RuntimeException e) {
            throw new IOException(e);
        }
    }

    public synchronized void save(Kept kept) throws IOException {
        Map<byte[], Integer> known = written.computeIfAbsent(kept.key(), k -> new IdentityHashMap<>());
        Draft draft = kept.draft();
        for (Draft.File one : draft.files()) {
            if (!known.containsKey(one.content())) {
                int next = known.values().stream().mapToInt(i -> i + 1).max().orElse(0);
                write(file(kept.key(), next), one.content());
                known.put(one.content(), next);
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeByte(VERSION);
        for (String one : List.of(kept.account(), kept.id(), draft.from().name(), draft.from().address(), draft.subject(),
                draft.text(), draft.answered())) {
            string(out, one);
        }
        for (List<Address> some : List.of(draft.to(), draft.cc(), draft.bcc())) {
            out.writeInt(some.size());
            for (Address one : some) {
                string(out, one.name());
                string(out, one.address());
            }
        }
        out.writeInt(draft.references().size());
        for (String one : draft.references()) {
            string(out, one);
        }
        for (Spot one : List.of(kept.answered(), kept.replaced())) {
            string(out, one.folder());
            out.writeLong(one.uidValidity());
            out.writeLong(one.uid());
        }
        out.writeBoolean(kept.wasSending());
        out.writeLong(kept.time());
        out.writeBoolean(draft.isSigned());
        out.writeBoolean(draft.isEncrypted());
        out.writeInt(draft.files().size());
        for (Draft.File one : draft.files()) {
            string(out, one.name());
            string(out, one.type() == null ? "" : one.type());
            out.writeInt(known.get(one.content()));
            out.write(hash(one.content()));
        }
        write(file(kept.key(), -1), bytes.toByteArray());
        // What was detached again goes only now, when nothing speaks of it any more.
        for (var one : List.copyOf(known.entrySet())) {
            if (draft.files().stream().noneMatch(file -> file.content() == one.getKey())) {
                known.remove(one.getKey());
                Files.deleteIfExists(file(kept.key(), one.getValue()));
            }
        }
    }

    public synchronized void remove(String key) throws IOException {
        Files.deleteIfExists(file(key, -1));
        written.remove(key);
        try (DirectoryStream<Path> all = Files.newDirectoryStream(directory, key + "_*.bin")) {
            for (Path one : all) {
                Files.deleteIfExists(one);
            }
        }
    }

    /** What was left behind, the newest first. What cannot be read is left alone. */
    public synchronized List<Kept> all() throws IOException {
        List<Kept> found = new ArrayList<>();
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.bin")) {
            for (Path file : files) {
                String key = file.getFileName().toString().replace(".bin", "");
                if (key.contains("_")) {
                    continue;
                }
                try {
                    found.add(read(key, new DataInputStream(new ByteArrayInputStream(read(file(key, -1))))));
                } catch (IOException | IllegalArgumentException e) {
                    complaints.accept("a draft cannot be read", e);
                }
            }
        }
        found.sort(Comparator.comparingLong(Kept::time).reversed());
        return found;
    }

    /** Of all that can be read, without what is attached. */
    public synchronized Map<String, Long> times() throws IOException {
        Map<String, Long> times = new HashMap<>();
        if (!Files.isDirectory(directory)) {
            return times;
        }
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.bin")) {
            for (Path file : files) {
                String key = file.getFileName().toString().replace(".bin", "");
                if (!key.contains("_")) {
                    try {
                        times.put(key, read(key, new DataInputStream(new ByteArrayInputStream(read(file(key, -1)))), false).time());
                    } catch (IOException | IllegalArgumentException e) {
                        // nor will it be offered
                    }
                }
            }
        }
        return times;
    }

    private Kept read(String key, DataInputStream in) throws IOException {
        return read(key, in, true);
    }

    private Kept read(String key, DataInputStream in, boolean withFiles) throws IOException {
        int version = in.readByte();
        if (version < 1 || version > VERSION) {
            throw new IOException("of another version");
        }
        String[] texts = new String[7];
        for (int i = 0; i < texts.length; i++) {
            texts[i] = string(in);
        }
        List<List<Address>> people = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            List<Address> some = new ArrayList<>();
            for (int n = in.readInt(); n > 0; n--) {
                some.add(new Address(string(in), string(in)));
            }
            people.add(some);
        }
        List<String> references = new ArrayList<>();
        for (int n = in.readInt(); n > 0; n--) {
            references.add(string(in));
        }
        Spot answered = new Spot(string(in), in.readLong(), in.readLong());
        Spot replaced = new Spot(string(in), in.readLong(), in.readLong());
        boolean wasSending = in.readBoolean();
        long time = in.readLong();
        boolean isSigned = version >= 3 && in.readBoolean();
        boolean isEncrypted = version >= 3 && in.readBoolean();
        List<Draft.File> files = new ArrayList<>();
        Map<byte[], Integer> known = new IdentityHashMap<>();
        for (int n = withFiles ? in.readInt() : 0; n > 0; n--) {
            String name = string(in);
            String type = string(in);
            int number = in.readInt();
            byte[] hash = version == 1 ? null : in.readNBytes(32);
            byte[] content = read(file(key, number));
            if (hash != null && !java.util.Arrays.equals(hash, hash(content))) {
                throw new IOException("another file than the one attached");
            }
            known.put(content, number);
            files.add(new Draft.File(name, type, content));
        }
        if (withFiles) {
            written.put(key, known);
        }
        return new Kept(key, texts[0], texts[1], new Draft(new Address(texts[2], texts[3]), people.get(0), people.get(1),
                people.get(2), texts[4], texts[5], texts[6], references, files, isSigned, isEncrypted), answered, replaced, wasSending, time);
    }

    private static byte[] hash(byte[] content) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(content);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void string(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String string(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > in.available()) {
            throw new IOException("damaged");
        }
        return new String(in.readNBytes(length), StandardCharsets.UTF_8);
    }
}
