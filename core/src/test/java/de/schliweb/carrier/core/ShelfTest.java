package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ShelfTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private final byte[] key = new byte[32];

    private static Shelf.Fresh fresh(int folder, long uid, String subject, String text) {
        return new Shelf.Fresh(new Entry(folder, uid, uid * 1000, 100, 0, "Erika <erika@example.org>", "", subject, "", null), text);
    }

    private Shelf filled(Path at) throws IOException {
        Shelf shelf = Shelf.open(at, key);
        shelf.setFolders(List.of(new Shelf.Folder(0, "INBOX", "INBOX", "inbox", 0, 0), new Shelf.Folder(0, "Alt", "Alt", "", 0, 0)));
        shelf.setState(1, 5, 0);
        shelf.add(List.of(fresh(1, 1, "Stromrechnung", "Betrag 40 €"), fresh(1, 2, "Grüße", "aus KÖLN\nund Umgebung"), fresh(2, 1, "Alt", "Straße")));
        return shelf;
    }

    @Test
    public void whatWasKeptIsThereAgain() throws Exception {
        Path at = folder.getRoot().toPath().resolve("a");
        try (Shelf shelf = filled(at)) {
            shelf.setFlags(1, Map.of(1L, Entry.SEEN));
            shelf.remove(2, List.of(1L));
            shelf.setState(1, 5, 77);
        }
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals(List.of(2L, 1L), shelf.list(1).stream().map(Entry::uid).toList());
            assertTrue(shelf.entry(1, 1).is(Entry.SEEN));
            assertEquals(1, shelf.unread(1));
            assertEquals(0, shelf.count(2));
            assertEquals(77, shelf.folder(1).modSeq());
            assertEquals("aus KÖLN\nund Umgebung", shelf.text(shelf.entry(1, 2)));
            shelf.setState(1, 6, 0);
            assertEquals("other numbers, other letters", 0, shelf.count(1));
            shelf.setFolders(List.of());
            assertEquals(0, shelf.folders().size());
        }
    }

    private static List<Entry> find(Shelf shelf, List<String> terms) throws IOException {
        return shelf.find(terms, () -> false);
    }

    /** A window asks for folders and numbers with every notice: it must not stand still while letters are written. */
    @Test
    public void foldersAndNumbersAreHadWhileSomethingIsWritten() throws Exception {
        try (Shelf shelf = filled(folder.newFolder().toPath())) {
            int inbox = shelf.folders().get(0).number();
            int count = shelf.count(inbox);
            int unread = shelf.unread(inbox);
            assertTrue(count > 0 && unread > 0);
            java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            Thread writer = new Thread(() -> {
                synchronized (shelf) { // as a long change holds it
                    held.countDown();
                    try {
                        done.await();
                    } catch (InterruptedException e) {
                        // over
                    }
                }
            });
            writer.start();
            held.await();
            java.util.concurrent.atomic.AtomicReference<String> got = new java.util.concurrent.atomic.AtomicReference<>();
            Thread window = new Thread(() -> got.set(shelf.folders().size() + " " + shelf.folder(inbox).name() + " "
                    + shelf.count(inbox) + " " + shelf.unread(inbox)));
            window.start();
            window.join(5000);
            boolean waited = window.isAlive();
            done.countDown();
            writer.join();
            assertFalse("it waited for the change", waited);
            assertEquals("2 INBOX " + count + " " + unread, got.get());
            // and what changes is seen at once by who changed it
            shelf.mark(inbox, List.of(shelf.list(inbox).get(0).uid()), Entry.SEEN);
            assertEquals(unread - 1, shelf.unread(inbox));
            shelf.remove(inbox, List.of(shelf.list(inbox).get(0).uid()));
            assertEquals(count - 1, shelf.count(inbox));
        }
    }

    /** Who types on finds less: only what was found before is looked at again, until something changes here. */
    @Test
    public void typingOnLooksOnlyAtWhatWasFound() throws Exception {
        try (Shelf shelf = filled(folder.getRoot().toPath())) {
            List<Shelf.Fresh> some = new ArrayList<>();
            for (int k = 10; k < 310; k++) {
                some.add(fresh(1, k, "Brief " + k, k % 10 == 0 ? "die Zwiebelsuppe vom Mai" : k % 10 == 1 ? "der Zwieback im Keller" : "nichts weiter"));
            }
            shelf.add(some);
            int all = find(shelf, List.of("zwie")).size();
            int everything = shelf.lookedAt;
            assertEquals(60, all);
            assertEquals(30, find(shelf, List.of("zwiebe")).size());
            assertEquals("only what was found for less", 60, shelf.lookedAt);
            assertEquals(30, find(shelf, List.of("zwiebe", "mai")).size());
            assertEquals(30, shelf.lookedAt);
            // another question, or less of it, is asked of everything
            assertEquals(30, find(shelf, List.of("zwieba")).size());
            assertEquals(everything, shelf.lookedAt);
            assertEquals(60, find(shelf, List.of("zwie")).size());
            assertEquals(everything, shelf.lookedAt);
            // and so is any after something has changed
            shelf.add(List.of(fresh(1, 999, "Brief 999", "noch eine Zwiebel")));
            assertEquals(31, find(shelf, List.of("zwiebe")).size());
            assertEquals(everything + 1, shelf.lookedAt);
            // a search that was given up is no ground for the next one
            find(shelf, List.of("zwie"));
            shelf.find(List.of("zwieb"), () -> true);
            assertEquals(31, find(shelf, List.of("zwiebe")).size());
        }
    }

    /** As with every letter that is typed. */
    @Test
    public void aSearchGivenUpHarmsNothing() throws Exception {
        try (Shelf shelf = filled(folder.getRoot().toPath())) {
            for (int i = 10; i < 400; i += 10) {
                List<Shelf.Fresh> some = new ArrayList<>();
                for (int k = i; k < i + 10; k++) {
                    some.add(fresh(1, k, "Brief " + k, "x".repeat(20_000)));
                }
                shelf.add(some);
            }
            for (int i = 0; i < 100; i++) {
                java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
                int most = i;
                shelf.find(List.of("brief"), () -> asked.incrementAndGet() > most);
            }
            assertEquals(390, find(shelf, List.of("brief")).size());
            assertEquals("Betrag 40 €", shelf.text(shelf.entry(1, 1)));
        }
    }

    @Test
    public void partsOfWordsAreFound() throws Exception {
        try (Shelf shelf = filled(folder.getRoot().toPath())) {
            assertEquals(1, find(shelf, Folded.terms("RECHNUNG betrag")).size());
            assertEquals(1, find(shelf, Folded.terms("koln")).size());
            assertEquals(1, find(shelf, Folded.terms("strasse")).size());
            assertEquals(1, find(shelf, Folded.terms("\"köln und\"")).size());
            assertEquals(3, find(shelf, Folded.terms("erika@")).size());
            assertEquals(1, find(shelf, Folded.terms("€")).size());
            assertEquals(3, find(shelf, Folded.terms("e")).size());
            assertEquals(0, find(shelf, Folded.terms("rechnung koln")).size());
            assertEquals(0, find(shelf, Folded.terms("")).size());
        }
        assertArrayEquals(new int[] {1, 6}, Folded.places("„Straße“", List.of("strass")).get(0).clone());
    }

    @Test
    public void nothingCanBeReadOnTheDisk() throws Exception {
        Path at = folder.getRoot().toPath();
        filled(at).close();
        new Cache(at.resolve("opened"), key, 1000).put("Geheimbrief", "Stromrechnung".getBytes(StandardCharsets.UTF_8));
        try (Stream<Path> all = Files.walk(at)) {
            for (Path file : all.filter(Files::isRegularFile).toList()) {
                String text = new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1) + file;
                for (String word : List.of("echnung", "INBOX", "example", "Betrag", "Geheim")) {
                    assertFalse(file + " " + word, text.contains(word));
                }
            }
        }
    }

    @Test
    public void everyChangeIsNoticed() throws Exception {
        Path at = folder.getRoot().toPath().resolve("x");
        try (Sealed sealed = new Sealed(at, key)) {
            sealed.add("eins".getBytes(StandardCharsets.UTF_8));
            sealed.add("zwei".getBytes(StandardCharsets.UTF_8));
        }
        byte[] good = Files.readAllBytes(at);
        for (int i = 0; i < good.length; i++) {
            byte[] bad = good.clone();
            bad[i] ^= 1;
            Files.write(at, bad);
            assertThrows("byte " + i, IOException.class, () -> {
                try (Sealed sealed = new Sealed(at, key)) {
                    sealed.get(0);
                    sealed.get(1);
                }
            });
        }
        // Both have the same length: changing their places would not be seen from outside.
        byte[] swapped = good.clone();
        int one = (good.length - 20) / 2;
        System.arraycopy(good, 20, swapped, 20 + one, one);
        System.arraycopy(good, 20 + one, swapped, 20, one);
        Files.write(at, swapped);
        try (Sealed sealed = new Sealed(at, key)) {
            assertThrows(IOException.class, () -> sealed.get(0));
        }
        Files.write(at, good);
        byte[] other = new byte[32];
        other[0] = 1;
        try (Sealed sealed = new Sealed(at, other)) {
            assertThrows(IOException.class, () -> sealed.get(0));
        }
    }

    /** The power goes at any moment: the files may end anywhere. */
    @Test
    public void filesCutShortAreNoTrouble() throws Exception {
        Path whole = folder.getRoot().toPath().resolve("whole");
        filled(whole).close();
        for (String name : List.of("letters-0.bin", "text-0.bin")) {
            byte[] good = Files.readAllBytes(whole.resolve(name));
            for (int size = 0; size < good.length; size += 7) {
                Path at = folder.newFolder().toPath();
                for (String one : List.of("letters-0.bin", "text-0.bin")) {
                    Files.copy(whole.resolve(one), at.resolve(one));
                }
                Files.write(at.resolve(name), Arrays.copyOf(good, size));
                try (Shelf shelf = Shelf.open(at, key)) {
                    for (Shelf.Folder f : shelf.folders()) {
                        for (Entry entry : shelf.list(f.number())) {
                            shelf.text(entry);
                        }
                    }
                    find(shelf, List.of("rechnung"));
                    if (shelf.folders().isEmpty()) {
                        shelf.setFolders(List.of(new Shelf.Folder(0, "INBOX", "INBOX", "inbox", 0, 0)));
                    }
                    shelf.add(List.of(fresh(1, 9, "neu", "neu")));
                    assertEquals("neu", shelf.text(shelf.entry(1, 9)));
                }
            }
        }
    }

    @Test
    public void whatIsOutOfDateIsLeftBehind() throws Exception {
        Path at = folder.getRoot().toPath();
        try (Shelf shelf = filled(at)) {
            for (int i = 0; i < 30_000; i += 10_000) {
                List<Shelf.Fresh> many = new ArrayList<>();
                for (int k = 0; k < 10_000; k++) {
                    many.add(fresh(1, 100 + i + k, "Werbung", "unnütz " + k));
                }
                shelf.add(many);
                shelf.remove(1, many.stream().map(f -> f.entry().uid()).toList());
            }
        }
        long before = size(at);
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals(2, shelf.count(1));
            assertEquals("Betrag 40 €", shelf.text(shelf.entry(1, 1)));
            assertEquals(1, find(shelf, List.of("rechnung")).size());
            shelf.setFlags(1, Map.of(1L, Entry.SEEN));
        }
        assertTrue(size(at) < before / 20);
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals(1, shelf.unread(1));
            assertEquals("Straße", shelf.text(shelf.entry(2, 1)));
        }
    }

    /** Tidying needs room for a second copy. On a full disk it is put off, and nothing kept is lost over it. */
    @Test
    public void withoutRoomNothingIsTidiedAndNothingLost() throws Exception {
        Path at = folder.getRoot().toPath();
        try (Shelf shelf = filled(at)) {
            List<Shelf.Fresh> many = new ArrayList<>();
            for (int k = 0; k < 30_000; k++) {
                many.add(fresh(1, 100 + k, "Werbung", "unnütz " + k));
            }
            shelf.add(many);
            shelf.remove(1, many.stream().map(f -> f.entry().uid()).toList());
        }
        long before = size(at);
        Shelf.room = where -> 1000;
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals(2, shelf.count(1));
            assertEquals("Betrag 40 €", shelf.text(shelf.entry(1, 1)));
        } finally {
            Shelf.room = where -> where.toFile().getUsableSpace();
        }
        assertTrue("as it was", size(at) >= before);
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals("Straße", shelf.text(shelf.entry(2, 1)));
        }
        assertTrue("tidied once there is room", size(at) < before / 20);
    }

    /** Tidying that fails half way, at the start, costs nothing: what was there before is whole and is used. */
    @Test
    public void tidyingThatFailsLeavesWhatWasThere() throws Exception {
        Path at = folder.getRoot().toPath();
        try (Shelf shelf = filled(at)) {
            List<Shelf.Fresh> many = new ArrayList<>();
            for (int k = 0; k < 30_000; k++) {
                many.add(fresh(1, 100 + k, "Werbung", "unnütz " + k));
            }
            shelf.add(many);
            shelf.remove(1, many.stream().map(f -> f.entry().uid()).toList());
        }
        // Something is in the way of the next file, as a disk is that fills up while it is written.
        Path inTheWay;
        try (Stream<Path> all = Files.list(at)) {
            String now = all.map(one -> one.getFileName().toString()).filter(name -> name.startsWith("text-")).findFirst().orElseThrow();
            int next = Integer.parseInt(now.substring(5, now.length() - 4)) + 1;
            inTheWay = at.resolve("text-" + next + ".bin");
        }
        Files.createDirectory(inTheWay);
        Files.createFile(inTheWay.resolve("x"));
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals(2, shelf.count(1));
            assertEquals("Betrag 40 €", shelf.text(shelf.entry(1, 1)));
            assertEquals("Straße", shelf.text(shelf.entry(2, 1)));
        }
        Files.delete(inTheWay.resolve("x"));
        Files.delete(inTheWay);
        try (Shelf shelf = Shelf.open(at, key)) {
            assertEquals("Betrag 40 €", shelf.text(shelf.entry(1, 1)));
        }
    }

    private static long size(Path at) throws IOException {
        long sum = 0;
        try (Stream<Path> all = Files.list(at)) {
            for (Path one : all.toList()) {
                sum += Files.size(one);
            }
        }
        return sum;
    }

    @Test
    public void openedLettersMakeRoomForOthers() throws Exception {
        Path at = folder.getRoot().toPath();
        Cache cache = new Cache(at, key, 2500);
        for (int i = 0; i < 5; i++) {
            cache.put("n" + i, new byte[1000]);
            Files.setLastModifiedTime(newest(at), java.nio.file.attribute.FileTime.fromMillis(1000L * i));
        }
        assertEquals(null, cache.get("n0"));
        assertEquals(1000, cache.get("n4").length);
    }

    private static Path newest(Path at) throws IOException {
        try (Stream<Path> all = Files.list(at)) {
            return all.max(java.util.Comparator.comparing(p -> p.toFile().lastModified())).orElseThrow();
        }
    }

    /** -Pmeasure: how fast it is with very many letters. */
    @Test
    public void measure() throws Exception {
        Assume.assumeNotNull(System.getProperty("measure"));
        Path at = folder.getRoot().toPath();
        java.util.Random random = new java.util.Random(1);
        String[] words = new String[20_000];
        for (int i = 0; i < words.length; i++) {
            StringBuilder word = new StringBuilder();
            for (int k = 3 + random.nextInt(9); k > 0; k--) {
                word.append((char) ('a' + random.nextInt(26)));
            }
            words[i] = word.toString();
        }
        int count = 100_000;
        long start = System.nanoTime();
        try (Shelf shelf = Shelf.open(at, key)) {
            shelf.setFolders(List.of(new Shelf.Folder(0, "INBOX", "INBOX", "inbox", 0, 0)));
            for (int i = 0; i < count; i += 1000) {
                List<Shelf.Fresh> some = new ArrayList<>();
                for (int k = 0; k < 1000; k++) {
                    StringBuilder text = new StringBuilder();
                    while (text.length() < 2000) {
                        text.append(words[random.nextInt(words.length)]).append(' ');
                    }
                    if ((i + k) % 5000 == 0) {
                        text.append("Stromrechnung");
                    }
                    some.add(fresh(1, i + k + 1, words[random.nextInt(words.length)], text.toString()));
                }
                shelf.add(some);
            }
            System.out.printf("MEASURE added %d letters in %.1f s, %d MB%n", count, (System.nanoTime() - start) / 1e9, size(at) >> 20);
        }
        start = System.nanoTime();
        try (Shelf shelf = Shelf.open(at, key)) {
            System.out.printf("MEASURE opened in %d ms%n", (System.nanoTime() - start) / 1_000_000);
            start = System.nanoTime();
            shelf.list(1);
            System.out.printf("MEASURE listed in %d ms%n", (System.nanoTime() - start) / 1_000_000);
            for (int i = 0; i < 6; i++) {
                start = System.nanoTime();
                int found = find(shelf, List.of("rechnung")).size();
                System.out.printf("MEASURE search %d: %d hits in %d ms%n", i + 1, found, (System.nanoTime() - start) / 1_000_000);
            }
        }
        start = System.nanoTime();
        Sealed.warmUp();
        System.out.printf("MEASURE warming up once more: %d ms%n", (System.nanoTime() - start) / 1_000_000);
    }

    /** A copy of one file in the place of another: with the same key it could be read. */
    @Test
    public void noFileCanBePutInThePlaceOfAnother() throws Exception {
        Path at = folder.newFolder().toPath();
        Cache cache = new Cache(at, key, 1 << 20);
        cache.put("a", new byte[] {1});
        Path one = at.resolve(java.util.Objects.requireNonNull(at.toFile().list())[0]);
        cache.put("b", new byte[] {2});
        for (String name : java.util.Objects.requireNonNull(at.toFile().list())) {
            Files.copy(one, at.resolve(name), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
        assertEquals(1, cache.get("a")[0]);
        assertEquals(null, cache.get("b"));
    }

    /** The disk was full, and then it was not: what was left behind the end is no harm. */
    @Test
    public void restsBehindTheEndAreTakenOff() throws Exception {
        Path at = folder.getRoot().toPath().resolve("y");
        try (Sealed sealed = new Sealed(at, key)) {
            sealed.add(new byte[10]);
        }
        byte[] rest = new byte[50];
        java.util.Arrays.fill(rest, (byte) 0xFF);
        Files.write(at, rest, java.nio.file.StandardOpenOption.APPEND);
        try (Sealed sealed = new Sealed(at, key)) {
            assertEquals(1, sealed.count());
            sealed.add(new byte[3]);
        }
        try (Sealed sealed = new Sealed(at, key)) {
            assertEquals(3, sealed.get(1).length);
        }
    }

    /** What 1.3.0 has written stays readable: 24,000 letters are not fetched again for nothing. */
    @Test
    public void filesOfTheVersionBeforeAreRead() throws Exception {
        Path at = folder.getRoot().toPath().resolve("old");
        byte[] id = new byte[16];
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
        mac.update("Carrier file".getBytes(StandardCharsets.US_ASCII));
        var cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(mac.doFinal(id), "AES"),
                new javax.crypto.spec.GCMParameterSpec(128, new byte[12]));
        cipher.updateAAD(java.nio.ByteBuffer.allocate(24).put(id).putLong(20).array());
        byte[] sealed = cipher.doFinal("alt".getBytes(StandardCharsets.UTF_8));
        Files.write(at, java.nio.ByteBuffer.allocate(20 + 4 + 12 + sealed.length).put(new byte[] {'O', 'A', 'L', 1}).put(id)
                .putInt(12 + sealed.length).put(new byte[12]).put(sealed).array());
        try (Sealed now = new Sealed(at, key)) {
            assertEquals("alt", new String(now.get(0), StandardCharsets.UTF_8));
            now.add(new byte[] {7});
        }
        try (Sealed now = new Sealed(at, key)) {
            assertEquals(7, now.get(1)[0]);
        }
    }

    @Test
    public void olderFilesPutBackAreNotTaken() throws Exception {
        java.nio.file.Path at = folder.newFolder().toPath();
        java.nio.file.Path old = folder.newFolder().toPath();
        byte[] key = new byte[32];
        String mark;
        try (Shelf shelf = Shelf.open(at, key)) {
            shelf.setFolders(List.of(new Shelf.Folder(0, "INBOX", "INBOX", "inbox", 0, 0)));
        }
        copy(at, old);
        try (Shelf shelf = Shelf.open(at, key)) {
            int inbox = shelf.folders().get(0).number();
            shelf.add(List.of(new Shelf.Fresh(new Entry(inbox, 1, 1, 9, 0, "a", "", "b", "c", null), "d")));
            mark = shelf.mark();
        }
        try (Shelf shelf = Shelf.open(at, key, mark)) {
            assertEquals(1, shelf.count(shelf.folders().get(0).number()));
        }
        copy(old, at);
        try (Shelf shelf = Shelf.open(at, key, mark)) {
            assertEquals("everything comes anew", List.of(), shelf.folders());
        }
    }

    private static void copy(java.nio.file.Path from, java.nio.file.Path to) throws Exception {
        try (var all = java.nio.file.Files.list(from)) {
            for (java.nio.file.Path one : all.toList()) {
                java.nio.file.Files.copy(one, to.resolve(one.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }
}
