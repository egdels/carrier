package de.schliweb.carrier.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * The letters of one account on this computer: a copy of what the server has, encrypted. The list of the
 * letters is in memory, their text is not.
 *
 * <p>Two files that only grow: "letters" says what happened (a letter came, was read, is gone), "text" has
 * the texts. A text is on the disk before the letter that needs it. When too much in them is out of date,
 * both are written anew under the next number.
 */
public final class Shelf implements Closeable {
    /** What of a folder is known. {@code modSeq}: the server's count of changes, 0 if it was not read whole. */
    public record Folder(int number, String name, String shown, String role, long uidValidity, long modSeq) {
        Folder with(long validity, long seq) {
            return new Folder(number, name, shown, role, validity, seq);
        }
    }

    /** A new letter with its text. */
    record Fresh(Entry entry, String text) {}

    private static final int FOLDER = 1;
    private static final int FOLDER_GONE = 2;
    private static final int LETTER = 3;
    private static final int FLAGS = 4;
    private static final int GONE = 5;
    private static final int EMPTIED = 6;
    /** Of that many bytes of text pieces are made; a search goes through them side by side. */
    private static final int PIECE = 1 << 20;

    private static final int WASTE_ALLOWED = 20_000;

    private final Path directory;
    private final byte[] key;
    private Sealed letters;
    private Sealed texts;
    private int generation;
    /** By their numbers. */
    private final Map<Integer, Folder> folders = new LinkedHashMap<>();
    private final Map<Integer, TreeMap<Long, Entry>> entries = new HashMap<>();
    private int nextFolder = 1;
    private int events;
    private final Map<Integer, Integer> unread = new HashMap<>();
    /** The piece read last: opening a letter and going to the next one need it again and again. */
    private int keptPiece = -1;
    private byte[] kept;

    public static Shelf open(Path directory, byte[] key) throws IOException {
        return open(directory, key, null);
    }

    /** How many bytes are free where this is kept. The tests have less. */
    static volatile java.util.function.ToLongFunction<Path> room = where -> where.toFile().getUsableSpace();

    /**
     * Opens it; what cannot be read is thrown away, since the server has it all.
     *
     * @param mark the last {@link #mark} somebody has kept elsewhere, or null: files from before that are not taken
     */
    static Shelf open(Path directory, byte[] key, String mark) throws IOException {
        Files.createDirectories(directory);
        try {
            Shelf shelf = new Shelf(directory, key);
            if (mark != null && shelf.isBefore(mark)) {
                shelf.close();
                throw new IOException("an older state was put back");
            }
            return shelf;
        } catch (IOException | RuntimeException e) {
            deleteAll(directory, -1);
            return new Shelf(directory, key);
        }
    }

    private Shelf(Path directory, byte[] key) throws IOException {
        this.directory = directory;
        this.key = key.clone();
        generation = newest(directory);
        letters = new Sealed(file("letters", generation), key);
        try {
            texts = new Sealed(file("text", generation), key);
            for (int i = 0; i < letters.count(); i++) {
                replay(letters.get(i));
            }
            check();
            int alive = entries.values().stream().mapToInt(Map::size).sum();
            long used = entries.values().stream().flatMap(all -> all.values().stream())
                    .mapToLong(e -> (long) e.place().foldedSize() + e.place().textSize()).sum();
            // Tidied only where there is room for a second copy. Without it this would fail half way, and
            // a store that cannot be opened is thrown away: a full disk would cost all letters kept here.
            if ((events > 2 * alive + WASTE_ALLOWED || texts.size() > 1.6 * used + (4 << 20))
                    && room.applyAsLong(directory) >= texts.size() + letters.size() + (1 << 20)) {
                try {
                    compact();
                } catch (IOException e) {
                    // The room went to somebody else meanwhile. What was there is whole: it goes on with that,
                    // and what was begun is cleared away the next time.
                }
            } else {
                deleteAll(directory, generation);
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    /** How far it has come. It only grows, but for being written anew under a higher number. */
    synchronized String mark() throws IOException {
        sync();
        return generation + " " + letters.id() + " " + letters.count();
    }

    private boolean isBefore(String mark) {
        String[] parts = mark.split(" ");
        int its = Integer.parseInt(parts[0]);
        return generation < its || generation == its && (!letters.id().equals(parts[1]) || letters.count() < Integer.parseInt(parts[2]));
    }

    private Path file(String name, int number) {
        return directory.resolve(name + "-" + number + ".bin");
    }

    /** The highest number with its mark that it was finished; 0 to begin with. */
    private static int newest(Path directory) throws IOException {
        int newest = 0;
        try (DirectoryStream<Path> all = Files.newDirectoryStream(directory, "whole-*")) {
            for (Path one : all) {
                newest = Math.max(newest, Integer.parseInt(one.getFileName().toString().substring(6)));
            }
        }
        return newest;
    }

    private static void deleteAll(Path directory, int but) throws IOException {
        try (DirectoryStream<Path> all = Files.newDirectoryStream(directory, "{letters,text}-*.bin")) {
            for (Path one : all) {
                if (!one.getFileName().toString().endsWith("-" + but + ".bin")) {
                    Files.deleteIfExists(one);
                }
            }
        }
        try (DirectoryStream<Path> all = Files.newDirectoryStream(directory, "whole-*")) {
            for (Path one : all) {
                if (!one.getFileName().toString().equals("whole-" + but)) {
                    Files.deleteIfExists(one);
                }
            }
        }
    }

    /** Every letter's text has to be there: a text file cut short means to begin again. */
    private void check() throws IOException {
        for (TreeMap<Long, Entry> folder : entries.values()) {
            for (Entry entry : folder.values()) {
                if (entry.place().piece() + 1 >= texts.count()) {
                    throw new IOException("text is missing");
                }
            }
        }
    }

    // ---- What happened

    private void replay(byte[] piece) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(piece));
        while (in.available() > 0) {
            int what = in.readByte();
            events++;
            switch (what) {
                case FOLDER -> {
                    Folder folder = new Folder(in.readInt(), string(in), string(in), string(in), in.readLong(), in.readLong());
                    folders.put(folder.number(), folder);
                    entries.computeIfAbsent(folder.number(), k -> new TreeMap<>());
                    nextFolder = Math.max(nextFolder, folder.number() + 1);
                }
                case FOLDER_GONE -> {
                    int number = in.readInt();
                    folders.remove(number);
                    entries.remove(number);
                    unread.remove(number);
                }
                case LETTER -> put(new Entry(in.readInt(), in.readLong(), in.readLong(), in.readInt(), in.readInt(),
                        string(in), string(in), string(in), string(in),
                        new Entry.Place(in.readInt(), in.readInt(), in.readInt(), in.readInt(), in.readInt())));
                case FLAGS -> {
                    Entry entry = entry(in.readInt(), in.readLong());
                    int flags = in.readInt();
                    if (entry != null) {
                        put(entry.withFlags(flags));
                    }
                }
                case GONE -> drop(in.readInt(), in.readLong());
                case EMPTIED -> {
                    int number = in.readInt();
                    entries.put(number, new TreeMap<>());
                    unread.remove(number);
                }
                default -> throw new IOException("unknown " + what);
            }
        }
        show();
    }

    private void put(Entry entry) throws IOException {
        TreeMap<Long, Entry> folder = entries.get(entry.folder());
        if (folder == null) {
            return; // it went while its letters were on their way
        }
        Entry before = folder.put(entry.uid(), entry);
        count(entry.folder(), (entry.is(Entry.SEEN) ? 0 : 1) - (before == null || before.is(Entry.SEEN) ? 0 : 1));
    }

    private void drop(int folder, long uid) {
        Entry gone = entries.getOrDefault(folder, new TreeMap<>()).remove(uid);
        count(folder, gone == null || gone.is(Entry.SEEN) ? 0 : -1);
    }

    private void count(int folder, int change) {
        unread.merge(folder, change, Integer::sum);
    }

    private interface Writing {
        void to(DataOutputStream out) throws IOException;
    }

    /** What the last search found, and at which state of all this. */
    private record Found(List<String> terms, List<Entry> all, long changes) {}

    private Found lastFound;
    /** Counts whatever changes here. */
    private long changes;
    /** How many letters the last search looked at. For the tests. */
    volatile int lookedAt;

    /** First to the disk, then into the list, so that both can never differ. */
    private void happen(Writing writing) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        writing.to(new DataOutputStream(bytes));
        if (bytes.size() > 0) {
            changes++;
            byte[] piece = bytes.toByteArray();
            letters.add(piece);
            replay(piece);
        }
    }

    private static void write(DataOutputStream out, Folder folder) throws IOException {
        out.writeByte(FOLDER);
        out.writeInt(folder.number());
        string(out, folder.name());
        string(out, folder.shown());
        string(out, folder.role());
        out.writeLong(folder.uidValidity());
        out.writeLong(folder.modSeq());
    }

    private static void write(DataOutputStream out, Entry e) throws IOException {
        out.writeByte(LETTER);
        out.writeInt(e.folder());
        out.writeLong(e.uid());
        out.writeLong(e.arrived());
        out.writeInt(e.size());
        out.writeInt(e.flags());
        string(out, e.from());
        string(out, e.to());
        string(out, e.subject());
        string(out, e.preview());
        out.writeInt(e.place().piece());
        out.writeInt(e.place().folded());
        out.writeInt(e.place().foldedSize());
        out.writeInt(e.place().text());
        out.writeInt(e.place().textSize());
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

    // ---- Folders

    /**
     * What a window asks for again and again, as it was after the last change. It is read without waiting:
     * while many letters are written, whoever draws the window must not stand still for them.
     */
    private record Seen(List<Folder> folders, Map<Integer, Folder> byNumber, Map<Integer, Integer> unread, Map<Integer, Integer> counts) {}

    private volatile Seen seen = new Seen(List.of(), Map.of(), Map.of(), Map.of());

    private void show() {
        Map<Integer, Integer> counts = new HashMap<>();
        entries.forEach((folder, all) -> counts.put(folder, all.size()));
        seen = new Seen(List.copyOf(folders.values()), Map.copyOf(folders), Map.copyOf(unread), Map.copyOf(counts));
    }

    /** Does not wait for a change that is under way. */
    public List<Folder> folders() {
        return seen.folders();
    }

    /** Does not wait for a change that is under way. */
    public int unread(int folder) {
        return seen.unread().getOrDefault(folder, 0);
    }

    /** Takes over the server's folders: new ones are added, those that are gone go with their letters. */
    synchronized void setFolders(List<Folder> now) throws IOException {
        Map<String, Folder> known = new HashMap<>();
        folders.values().forEach(folder -> known.put(folder.name(), folder));
        happen(out -> {
            Set<String> names = new HashSet<>();
            for (Folder folder : now) {
                names.add(folder.name());
                Folder before = known.get(folder.name());
                if (before == null) {
                    write(out, new Folder(nextFolder++, folder.name(), folder.shown(), folder.role(), 0, 0));
                } else if (!before.role().equals(folder.role()) || !before.shown().equals(folder.shown())) {
                    write(out, new Folder(before.number(), folder.name(), folder.shown(), folder.role(),
                            before.uidValidity(), before.modSeq()));
                }
            }
            for (Folder folder : known.values()) {
                if (!names.contains(folder.name())) {
                    out.writeByte(FOLDER_GONE);
                    out.writeInt(folder.number());
                }
            }
        });
    }

    /** They keep their letters. */
    synchronized void rename(Map<String, String> names) throws IOException {
        happen(out -> {
            for (Folder one : folders.values()) {
                String now = names.get(one.name());
                if (now != null) {
                    write(out, new Folder(one.number(), now, one.shown(), one.role(), one.uidValidity(), one.modSeq()));
                }
            }
        });
    }

    /**
     * Notes up to which change the folder was read. Another uidValidity: its letters are others now. Then the folder
     * gets another number, so that whoever still speaks of the old ones means none of the new.
     *
     * @return its number
     */
    synchronized int setState(int folder, long uidValidity, long modSeq) throws IOException {
        Folder before = folders.get(folder);
        if (before == null || before.uidValidity() == uidValidity && before.modSeq() == modSeq) {
            return folder;
        }
        if (before.uidValidity() != uidValidity && before.uidValidity() != 0) {
            int fresh = nextFolder;
            happen(out -> {
                out.writeByte(FOLDER_GONE);
                out.writeInt(folder);
                write(out, new Folder(fresh, before.name(), before.shown(), before.role(), uidValidity, modSeq));
            });
            return fresh;
        }
        happen(out -> {
            if (before.uidValidity() != uidValidity && !entries.get(folder).isEmpty()) {
                out.writeByte(EMPTIED);
                out.writeInt(folder);
            }
            write(out, before.with(uidValidity, modSeq));
        });
        return folder;
    }

    /** Does not wait for a change that is under way. */
    public Folder folder(int number) {
        return seen.byNumber().get(number);
    }

    // ---- Letters

    synchronized Entry entry(int folder, long uid) {
        TreeMap<Long, Entry> all = entries.get(folder);
        return all == null ? null : all.get(uid);
    }

    synchronized Map<Long, Integer> flags(int folder) {
        Map<Long, Integer> all = new HashMap<>();
        entries.getOrDefault(folder, new TreeMap<>()).forEach((uid, e) -> all.put(uid, e.flags() & Entry.OF_SERVER));
        return all;
    }

    /** Does not wait for a change that is under way. */
    public int count(int folder) {
        return seen.counts().getOrDefault(folder, 0);
    }

    static final Comparator<Entry> NEWEST_FIRST = Comparator.comparingLong(Entry::arrived).reversed()
            .thenComparing(Comparator.comparingLong(Entry::uid).reversed());

    /** The letters of a folder, the newest first. */
    public List<Entry> list(int folder) {
        List<Entry> all;
        synchronized (this) {
            all = new ArrayList<>(entries.getOrDefault(folder, new TreeMap<>()).values());
        }
        all.sort(NEWEST_FIRST);
        return all;
    }

    synchronized void add(List<Fresh> all) throws IOException {
        add(all, false);
    }

    /** @param isAgain they were here before; one that has gone meanwhile does not come back by this */
    synchronized void add(List<Fresh> all, boolean isAgain) throws IOException {
        List<Fresh> fresh = new ArrayList<>();
        for (Fresh one : all) {
            Entry before = entry(one.entry().folder(), one.entry().uid());
            if (folders.containsKey(one.entry().folder()) && (before != null || !isAgain)) {
                // its marks may have changed while it was on its way
                fresh.add(before == null ? one : new Fresh(one.entry().withFlags(before.flags()), one.text()));
            }
        }
        int at = 0;
        while (at < fresh.size()) {
            ByteArrayOutputStream folded = new ByteArrayOutputStream();
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            List<Entry> placed = new ArrayList<>();
            int piece = texts.count();
            for (; at < fresh.size() && (placed.isEmpty() || folded.size() < PIECE); at++) {
                Entry e = fresh.get(at).entry();
                byte[] forSearch = (Folded.of(e.subject()) + "\n" + Folded.of(e.from()) + "\n" + Folded.of(e.to())
                        + "\n" + Folded.of(fresh.get(at).text())).getBytes(StandardCharsets.UTF_8);
                byte[] asIs = fresh.get(at).text().getBytes(StandardCharsets.UTF_8);
                placed.add(e.withPlace(new Entry.Place(piece, folded.size(), forSearch.length, text.size(), asIs.length)));
                folded.writeBytes(forSearch);
                text.writeBytes(asIs);
            }
            texts.add(folded.toByteArray());
            texts.add(text.toByteArray());
            texts.sync();
            happen(out -> {
                for (Entry entry : placed) {
                    write(out, entry);
                }
            });
        }
    }

    synchronized void setFlags(int folder, Map<Long, Integer> flags) throws IOException {
        happen(out -> {
            for (Map.Entry<Long, Integer> one : flags.entrySet()) {
                Entry entry = entry(folder, one.getKey());
                if (entry != null && (entry.flags() & Entry.OF_SERVER) != one.getValue()) {
                    out.writeByte(FLAGS);
                    out.writeInt(folder);
                    out.writeLong(one.getKey());
                    out.writeInt(one.getValue());
                }
            }
        });
    }

    /** For flags that are known here only. */
    synchronized void mark(int folder, Collection<Long> uids, int flag) throws IOException {
        happen(out -> {
            for (long uid : uids) {
                Entry e = entry(folder, uid);
                if (e != null && !e.is(flag)) {
                    write(out, new Entry(folder, uid, e.arrived(), e.size(), e.flags() | flag, e.from(), e.to(), e.subject(), e.preview(), e.place()));
                }
            }
        });
    }

    synchronized void remove(int folder, Collection<Long> uids) throws IOException {
        happen(out -> {
            for (long uid : uids) {
                if (entry(folder, uid) != null) {
                    out.writeByte(GONE);
                    out.writeInt(folder);
                    out.writeLong(uid);
                }
            }
        });
    }

    /**
     * Letters that are in another folder now, under other numbers. Their texts stay where they are.
     *
     * @param before as they were before that: meanwhile they may have been missed there and removed here
     */
    synchronized void move(List<Entry> before, Map<Long, Long> uids, int to) throws IOException {
        happen(out -> {
            for (Entry e : before) {
                Long uid = uids.get(e.uid());
                if (uid == null || !folders.containsKey(to)) {
                    continue;
                }
                if (entry(to, uid) == null) {
                    write(out, new Entry(to, uid, e.arrived(), e.size(), e.flags(), e.from(), e.to(), e.subject(),
                            e.preview(), e.place()));
                }
                if (entry(e.folder(), e.uid()) != null) {
                    out.writeByte(GONE);
                    out.writeInt(e.folder());
                    out.writeLong(e.uid());
                }
            }
        });
    }

    /** The text of a letter, as far as it is kept. */
    public String text(Entry entry) throws IOException {
        byte[] piece;
        synchronized (this) {
            Entry now = entry(entry.folder(), entry.uid()); // its place may have changed
            Entry.Place place = (now == null ? entry : now).place();
            if (keptPiece != place.piece()) {
                kept = texts.get(place.piece() + 1);
                keptPiece = place.piece();
            }
            piece = kept;
            return new String(piece, place.text(), place.textSize(), StandardCharsets.UTF_8);
        }
    }

    synchronized void sync() throws IOException {
        letters.sync();
    }

    // ---- Search

    /**
     * The letters that have all the terms (see {@link Folded#terms}), in parts of words as well, the newest
     * first.
     *
     * @param isOutdated asked again and again; if it says yes, the search ends, and what it gives is of no
     *     use. Threads that read are never interrupted: Java would close the file under all others.
     */
    public List<Entry> find(List<String> terms, BooleanSupplier isOutdated) throws IOException {
        if (terms.isEmpty()) {
            return List.of();
        }
        Map<Integer, List<Entry>> byPiece = new TreeMap<>();
        Sealed from;
        long state;
        synchronized (this) {
            from = texts;
            state = changes;
            // Who types on asks for less than before: what was not found then is not found now. So only what
            // was found is looked at again, as long as nothing has changed here since.
            Found before = lastFound;
            if (before != null && before.changes == state
                    && before.terms.stream().allMatch(old -> terms.stream().anyMatch(now -> now.contains(old)))) {
                for (Entry entry : before.all) {
                    byPiece.computeIfAbsent(entry.place().piece(), k -> new ArrayList<>()).add(entry);
                }
            } else {
                for (TreeMap<Long, Entry> folder : entries.values()) {
                    for (Entry entry : folder.values()) {
                        byPiece.computeIfAbsent(entry.place().piece(), k -> new ArrayList<>()).add(entry);
                    }
                }
            }
            lookedAt = byPiece.values().stream().mapToInt(List::size).sum();
        }
        java.util.concurrent.atomic.AtomicBoolean isGivenUp = new java.util.concurrent.atomic.AtomicBoolean();
        List<Map.Entry<Integer, List<Entry>>> pieces = List.copyOf(byPiece.entrySet());
        Finder finder = new Finder(terms);
        AtomicInteger next = new AtomicInteger();
        int count = Math.max(1, Math.min(pieces.size(), Runtime.getRuntime().availableProcessors()));
        ExecutorService threads = Executors.newFixedThreadPool(count, run -> {
            Thread thread = new Thread(run, "search");
            thread.setDaemon(true);
            return thread;
        });
        try {
            List<Future<List<Entry>>> parts = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                parts.add(threads.submit(() -> {
                    List<Entry> found = new ArrayList<>();
                    Sealed.Room room = new Sealed.Room();
                    for (int p = next.getAndIncrement(); p < pieces.size(); p = next.getAndIncrement()) {
                        if (isOutdated.getAsBoolean()) {
                            isGivenUp.set(true);
                            break;
                        }
                        int size = from.get(pieces.get(p).getKey(), room);
                        for (Entry entry : pieces.get(p).getValue()) {
                            int at = entry.place().folded();
                            if (finder.hasAll(room.clear, at, Math.min(size, at + entry.place().foldedSize()))) {
                                found.add(entry);
                            }
                        }
                    }
                    return found;
                }));
            }
            List<Entry> all = new ArrayList<>();
            for (Future<List<Entry>> part : parts) {
                all.addAll(part.get());
            }
            all.sort(NEWEST_FIRST);
            if (!isGivenUp.get()) {
                synchronized (this) {
                    lastFound = changes == state ? new Found(List.copyOf(terms), List.copyOf(all), state) : null;
                }
            }
            return all;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof IOException io ? io : new IOException(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new java.io.InterruptedIOException();
        } finally {
            threads.shutdown();
        }
    }

    // ---- Writing anew

    private void compact() throws IOException {
        changes++;
        lastFound = null;
        int next = generation + 1;
        Files.deleteIfExists(file("letters", next));
        Files.deleteIfExists(file("text", next));
        List<Entry> all = new ArrayList<>();
        entries.values().forEach(folder -> all.addAll(folder.values()));
        all.sort(Comparator.comparingInt((Entry e) -> e.place().piece()).thenComparingInt(e -> e.place().folded()));
        Sealed oldTexts = texts;
        Sealed oldLetters = letters;
        Sealed newTexts = null;
        Sealed newLetters = null;
        boolean isDone = false;
        try {
            newTexts = new Sealed(file("text", next), key);
            newLetters = new Sealed(file("letters", next), key);
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            for (Folder folder : folders.values()) {
                write(new DataOutputStream(head), folder);
            }
            newLetters.add(head.toByteArray());
            int piece = -1;
            byte[] folded = null;
            byte[] text = null;
            List<Entry> placed = new ArrayList<>();
            int at = 0;
            while (at < all.size()) {
                ByteArrayOutputStream foldedOut = new ByteArrayOutputStream();
                ByteArrayOutputStream textOut = new ByteArrayOutputStream();
                DataOutputStream out;
                ByteArrayOutputStream list = new ByteArrayOutputStream();
                out = new DataOutputStream(list);
                for (; at < all.size() && foldedOut.size() < PIECE; at++) {
                    Entry e = all.get(at);
                    Entry.Place old = e.place();
                    if (old.piece() != piece) {
                        piece = old.piece();
                        folded = oldTexts.get(piece);
                        text = oldTexts.get(piece + 1);
                    }
                    Entry moved = e.withPlace(new Entry.Place(newTexts.count(), foldedOut.size(), old.foldedSize(),
                            textOut.size(), old.textSize()));
                    foldedOut.write(folded, old.folded(), old.foldedSize());
                    textOut.write(text, old.text(), old.textSize());
                    write(out, moved);
                    placed.add(moved);
                }
                newTexts.add(foldedOut.toByteArray());
                newTexts.add(textOut.toByteArray());
                newLetters.add(list.toByteArray());
            }
            newTexts.sync();
            newLetters.sync();
            Files.createFile(directory.resolve("whole-" + next)); // from now on it counts
            isDone = true;
            texts = newTexts;
            letters = newLetters;
            generation = next;
            for (Entry entry : placed) {
                entries.get(entry.folder()).put(entry.uid(), entry);
            }
            events = placed.size() + folders.size();
            keptPiece = -1;
        } finally {
            if (isDone) {
                oldTexts.close();
                oldLetters.close();
                deleteAll(directory, next);
            } else {
                if (newTexts != null) {
                    newTexts.close();
                }
                if (newLetters != null) {
                    newLetters.close();
                }
            }
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (letters != null) {
            letters.close();
        }
        if (texts != null) {
            texts.close();
        }
    }
}
