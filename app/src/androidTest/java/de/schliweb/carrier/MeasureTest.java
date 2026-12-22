package de.schliweb.carrier;

import android.os.Debug;
import android.util.Log;
import de.schliweb.carrier.core.Account;
import de.schliweb.carrier.core.Collector;
import de.schliweb.carrier.core.Entry;
import de.schliweb.carrier.core.Folded;
import de.schliweb.carrier.core.Letter;
import de.schliweb.carrier.core.Post;
import de.schliweb.carrier.core.Shelf;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * How long it takes and how much memory, with invented letters in a real number. Not one of the tests that
 * always run: {@code -e only MeasureTest -e letters 20000}. What it finds is in the log, as "Measure".
 */
public class MeasureTest {
    static int letters = 5000;
    static int megabytes = 10;

    private static void say(String what, Object... values) {
        Log.i("Measure", String.format(java.util.Locale.ROOT, what, values));
    }

    private static long pssMb() {
        Debug.MemoryInfo info = new Debug.MemoryInfo();
        Debug.getMemoryInfo(info);
        return info.getTotalPss() >> 10;
    }

    private static long heapMb() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory() >> 20;
    }

    private static long size(Path folder) throws Exception {
        try (Stream<Path> all = Files.walk(folder)) {
            return all.filter(Files::isRegularFile).mapToLong(one -> one.toFile().length()).sum();
        }
    }

    @Test
    public void manyLetters() throws Exception {
        Path folder = CoreOnAndroid.app.getCacheDir().toPath().resolve("measure");
        Path file = folder.resolve("secrets.bin");
        Stored.deleteAll(folder);
        Files.createDirectories(folder);
        Secrets.startAnew(file, "carrier-measure");
        Random random = new Random(1);
        String[] words = new String[20_000];
        for (int i = 0; i < words.length; i++) {
            StringBuilder word = new StringBuilder();
            for (int k = 3 + random.nextInt(9); k > 0; k--) {
                word.append((char) ('a' + random.nextInt(26)));
            }
            words[i] = word.toString();
        }
        String attached = java.util.Base64.getMimeEncoder().encodeToString(new byte[300_000]);
        AtomicLong peakPss = new AtomicLong();
        AtomicLong peakHeap = new AtomicLong();
        AtomicBoolean isOver = new AtomicBoolean();
        try (Post post = new Post(); Workshop arriving = new Workshop(CoreOnAndroid.app, "measure");
                Workshop reading = new Workshop(CoreOnAndroid.app, "measure_reading")) {
            for (int i = 1; i <= letters; i++) {
                StringBuilder text = new StringBuilder();
                while (text.length() < 3000) {
                    text.append("<p>");
                    for (int k = 0; k < 40; k++) {
                        text.append(words[random.nextInt(words.length)]).append(' ');
                    }
                    text.append("</p>\n");
                }
                if (i % 500 == 0) {
                    text.append("<p>Stromrechnung aus Köln</p>");
                }
                String head = "Subject: " + words[random.nextInt(words.length)] + " " + i + "\nFrom: Absender " + i % 300
                        + " <a" + i % 300 + "@example.org>\nTo: erika@example.org\n";
                String raw = i % 50 != 0 ? head + "Content-Type: text/html; charset=utf-8\n\n" + text
                        : head + "Content-Type: multipart/mixed; boundary=x\n\n--x\nContent-Type: text/html; charset=utf-8\n\n" + text
                                + "\n--x\nContent-Type: application/octet-stream\nContent-Disposition: attachment; filename=a.bin\n"
                                + "Content-Transfer-Encoding: base64\n\n" + attached + "\n--x--\n";
                post.put("INBOX", raw.getBytes(StandardCharsets.UTF_8), i % 4 == 0 ? "" : "\\Seen",
                        Instant.ofEpochSecond(1_700_000_000L + i * 600L));
            }
            System.gc();
            long basePss = pssMb();
            long baseHeap = heapMb();
            say("%d letters on the invented server; this process holds them: %d MB in all, %d MB heap", letters, basePss, baseHeap);
            Thread watch = new Thread(() -> {
                while (!isOver.get()) {
                    peakPss.accumulateAndGet(pssMb(), Math::max);
                    peakHeap.accumulateAndGet(heapMb(), Math::max);
                    try {
                        Thread.sleep(250);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            watch.start();
            Account account = new Account(Desk.newId(), "Messung", "localhost", post.port(), Post.USER, post.fingerprint());
            Desk.Listener nobody = new Desk.Listener() {
                @Override
                public void changed(String id) {}

                @Override
                public void state(String id, Collector.State state) {}
            };
            long start = System.nanoTime();
            try (Desk desk = new Desk(folder, new Secrets(file, "carrier-measure"), arriving, nobody)) {
                desk.put(account, Post.PASSWORD);
                Collector collector = desk.collector(account.id());
                while (collector.state().doing() != Collector.Doing.WAITING) {
                    if (collector.state().doing() == Collector.Doing.FAILED) {
                        throw new AssertionError(collector.state().reason());
                    }
                    Thread.sleep(100);
                }
                double took = (System.nanoTime() - start) / 1e9;
                Shelf shelf = collector.shelf();
                int inbox = shelf.folders().get(0).number();
                say("fetched and read %d letters in %.1f s (%.0f a second); on disk %d MB", shelf.count(inbox), took,
                        shelf.count(inbox) / took, size(folder) >> 20);
                say("memory while fetching: at most %d MB in all (%d more than before), heap at most %d MB (%d more)",
                        peakPss.get(), peakPss.get() - basePss, peakHeap.get(), peakHeap.get() - baseHeap);
                look(shelf, inbox);
                List<Entry> all = shelf.list(inbox);
                start = System.nanoTime();
                byte[] raw = collector.letter(all.get(all.size() / 2));
                Letter letter = reading.open(raw);
                say("a letter of %d KB opened in %d ms: %s", raw.length >> 10, (System.nanoTime() - start) / 1_000_000,
                        letter == null ? null : letter.subject());
                Entry large = all.stream().filter(one -> one.is(Entry.HAS_ATTACHMENTS)).findFirst().orElseThrow();
                start = System.nanoTime();
                raw = collector.letter(large);
                letter = reading.open(raw);
                byte[] content = reading.content(letter.attachments().get(0).number());
                say("a letter of %d KB with %d KB attached opened and handed out in %d ms", raw.length >> 10, content.length >> 10,
                        (System.nanoTime() - start) / 1_000_000);
            }
            isOver.set(true);
            watch.join();
            System.gc();
            start = System.nanoTime();
            try (Desk desk = new Desk(folder, new Secrets(file, "carrier-measure"), arriving, nobody)) {
                Shelf shelf = desk.collector(account.id()).shelf();
                say("opened again in %d ms; this process now: %d MB in all, %d MB heap (the server's letters included)",
                        (System.nanoTime() - start) / 1_000_000, pssMb(), heapMb());
                look(shelf, shelf.folders().get(0).number());
            }
        } finally {
            isOver.set(true);
            Secrets.startAnew(file, "carrier-measure");
            Stored.deleteAll(folder);
        }
    }

    /** Whole letters lie in the memory, here and in the process that reads them: how large may one be? */
    @Test
    public void largeLetters() throws Exception {
        Path folder = CoreOnAndroid.app.getCacheDir().toPath().resolve("measure");
        Path file = folder.resolve("secrets.bin");
        Stored.deleteAll(folder);
        Files.createDirectories(folder);
        Secrets.startAnew(file, "carrier-measure");
        // One at a time: the invented server holds them in this same process, whose memory is what is measured.
        int[] sizes = {megabytes};
        try (Post post = new Post(); Workshop arriving = new Workshop(CoreOnAndroid.app, "measure");
                Workshop reading = new Workshop(CoreOnAndroid.app, "measure_reading")) {
            for (int i = 0; i < sizes.length; i++) {
                byte[] head = ("Subject: " + sizes[i] + " MB\r\nFrom: a@example.org\r\nContent-Type: multipart/mixed; boundary=x\r\n\r\n"
                        + "--x\r\nContent-Type: text/plain\r\n\r\nText\r\n--x\r\nContent-Type: application/octet-stream\r\n"
                        + "Content-Disposition: attachment; filename=a.bin\r\nContent-Transfer-Encoding: base64\r\n\r\n").getBytes(StandardCharsets.UTF_8);
                byte[] line = ("QUJD".repeat(19) + "\r\n").getBytes(StandardCharsets.UTF_8);
                byte[] tail = "--x--\r\n".getBytes(StandardCharsets.UTF_8);
                int lines = (sizes[i] << 20) / line.length;
                byte[] raw = new byte[head.length + lines * line.length + tail.length];
                System.arraycopy(head, 0, raw, 0, head.length);
                for (int k = 0; k < lines; k++) {
                    System.arraycopy(line, 0, raw, head.length + k * line.length, line.length);
                }
                System.arraycopy(tail, 0, raw, raw.length - tail.length, tail.length);
                post.put("INBOX", raw, "", Instant.ofEpochSecond(1_700_000_000L + i));
            }
            System.gc();
            say("a letter of %d MB on the invented server; this process holds them: %d MB in all, %d MB heap, of at most %d MB",
                    megabytes, pssMb(), heapMb(), Runtime.getRuntime().maxMemory() >> 20);
            Account account = new Account(Desk.newId(), "Messung", "localhost", post.port(), Post.USER, post.fingerprint());
            Desk.Listener nobody = new Desk.Listener() {
                @Override
                public void changed(String id) {}

                @Override
                public void state(String id, Collector.State state) {}
            };
            try (Desk desk = new Desk(folder, new Secrets(file, "carrier-measure"), arriving, nobody)) {
                desk.put(account, Post.PASSWORD);
                Collector collector = desk.collector(account.id());
                while (collector.state().doing() != Collector.Doing.WAITING) {
                    Thread.sleep(100);
                }
                List<Entry> all = collector.shelf().list(collector.shelf().folders().get(0).number());
                for (int i = all.size() - 1; i >= 0; i--) {
                    Entry entry = all.get(i);
                    long start = System.nanoTime();
                    try {
                        byte[] raw = collector.letter(entry);
                        long fetched = (System.nanoTime() - start) / 1_000_000;
                        Letter letter = reading.open(raw);
                        long opened = (System.nanoTime() - start) / 1_000_000;
                        raw = null;
                        byte[] content = letter == null ? null : reading.content(letter.attachments().get(0).number());
                        say("%s: fetched in %d ms, opened after %d ms, attachment of %s MB after %d ms; heap %d MB", entry.subject(), fetched,
                                opened, content == null ? "no" : String.valueOf(content.length >> 20), (System.nanoTime() - start) / 1_000_000, heapMb());
                    } catch (Exception | OutOfMemoryError e) {
                        say("%s: FAILED after %d ms with %s", entry.subject(), (System.nanoTime() - start) / 1_000_000, e);
                    }
                    System.gc();
                }
            }
        } finally {
            Secrets.startAnew(file, "carrier-measure");
            Stored.deleteAll(folder);
        }
    }

    private static void look(Shelf shelf, int inbox) throws Exception {
        long start = System.nanoTime();
        int listed = shelf.list(inbox).size();
        say("listed %d in %d ms", listed, (System.nanoTime() - start) / 1_000_000);
        for (String asked : List.of("stromrechnung", "koln", "strom koln", "qqqq", "a")) {
            for (int i = 0; i < 2; i++) {
                start = System.nanoTime();
                int found = shelf.find(Folded.terms(asked), () -> false).size();
                say("search \"%s\" (%d): %d hits in %d ms", asked, i + 1, found, (System.nanoTime() - start) / 1_000_000);
            }
        }
    }
}
