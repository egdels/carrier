package de.schliweb.carrier.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DraftsTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();
    private static final Address ME = new Address("Erika Müller", "erika@example.org");
    private static final String KEY = "00000000-0000-0000-0000-000000000001";
    private final byte[] secret = new byte[32];

    private static Drafts.Kept kept(String key, Draft draft, long time) {
        return new Drafts.Kept(key, "konto", "<1@x>", draft, new Drafts.Spot("INBOX", 7, 8), Drafts.Spot.NONE, true, time);
    }

    private static Draft draft(String text, Draft.File... files) {
        return new Draft(ME, Draft.addresses("karl@example.org, eri"), List.of(), Draft.addresses("\"Böll, J.\" <b@example.org>"), "Geheimer Betreff", text,
                "<a@b>", List.of("<x@y>", "<a@b>"), List.of(files));
    }

    private List<Path> files() throws Exception {
        try (var all = Files.list(folder.getRoot().toPath())) {
            return all.toList();
        }
    }

    @Test
    public void aCrashLosesNothing() throws Exception {
        Drafts drafts = new Drafts(folder.getRoot().toPath(), secret);
        Draft.File one = new Draft.File("a.txt", "text/plain", "eins".getBytes(StandardCharsets.UTF_8));
        Draft.File two = new Draft.File("b.bin", null, new byte[0]);
        drafts.save(kept(KEY, draft("erst"), 1));
        drafts.save(kept(KEY, draft("Geheimer Text", one, two).sealed(false, true), 2));
        drafts.save(kept(KEY.replace('1', '2'), draft("anderer"), 3));
        for (Path file : files()) {
            assertFalse(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1).matches("(?s).*(Geheim|eins|karl).*"));
        }
        List<Drafts.Kept> all = new Drafts(folder.getRoot().toPath(), secret).all();
        assertEquals(List.of(3L, 2L), all.stream().map(Drafts.Kept::time).toList());
        Drafts.Kept again = all.get(1);
        assertEquals("Geheimer Text", again.draft().text());
        // What was to be encrypted stays so: else it would be sent readable after going on with it.
        assertTrue(again.draft().isEncrypted());
        assertFalse(again.draft().isSigned());
        assertFalse(all.get(0).draft().isEncrypted());
        assertEquals("karl@example.org, eri", Draft.written(again.draft().to()));
        assertEquals("Böll, J.", again.draft().bcc().get(0).name());
        assertEquals(new Drafts.Spot("INBOX", 7, 8), again.answered());
        assertTrue(again.wasSending());
        assertArrayEquals(one.content(), again.draft().files().get(0).content());
        // going on with it: what is detached goes, the rest is not written again
        Drafts other = new Drafts(folder.getRoot().toPath(), secret);
        Draft now = other.all().get(1).draft();
        other.save(kept(KEY, draft("Geheimer Text", now.files().get(0)), 4));
        assertEquals(3, files().size());
        assertArrayEquals(one.content(), other.all().get(0).draft().files().get(0).content());
        other.remove(KEY);
        other.remove(KEY.replace('1', '2'));
        assertEquals(List.of(), files());
        assertThrows(IllegalArgumentException.class, () -> other.save(kept("../x", draft(""), 1)));
    }

    @Test
    public void oneDamagedKeepsNoOtherAway() throws Exception {
        Drafts drafts = new Drafts(folder.getRoot().toPath(), secret);
        drafts.save(kept(KEY, draft("gut"), 1));
        Files.write(folder.getRoot().toPath().resolve(KEY.replace('1', '3') + ".bin"), new byte[200]);
        assertEquals(1, new Drafts(folder.getRoot().toPath(), secret).all().size());
        assertEquals("another key", 0, new Drafts(folder.getRoot().toPath(), new byte[] {1}).all().size());
    }

    /** As another program, or this one later, finds it on the server. */
    @Test
    public void anUnfinishedOneComesBackFromTheServer() {
        String text = "Hallo,\n\nangefangen\n\n-- \nErika\n\nAm Montag schrieb Karl:\n> Passt es?\n> > alt";
        Letter letter = Letter.open(draft(text).message("<1@x>", Instant.EPOCH, true)).letter();
        Draft again = Draft.resumed(letter, ME);
        assertEquals(text, again.text());
        assertEquals("karl@example.org, eri", Draft.written(again.to()));
        assertEquals("b@example.org", again.bcc().get(0).address());
        assertEquals("<a@b>", again.answered());
        assertEquals("\n\n-- \nErika\n> alt", draft("> alt").signed("Erika\n").text());
        assertEquals("> alt", draft("> alt").signed(" ").text());
    }

    @Test
    public void thoseOneHasWrittenToComeFirst() throws Exception {
        try (Shelf shelf = Shelf.open(folder.newFolder().toPath(), secret)) {
            shelf.setFolders(List.of(new Shelf.Folder(0, "INBOX", "INBOX", "inbox", 0, 0), new Shelf.Folder(0, "Sent", "Sent", "sent", 0, 0),
                    new Shelf.Folder(0, "Junk", "Junk", "junk", 0, 0)));
            String[][] letters = {{"1", "Karl Fremd <karl@evil.example>", "erika@example.org"}, {"1", "noreply@shop.example", ""},
                {"1", "Müller, Jörg <joerg@example.org>", ""}, {"1", "Falscher Name <karl@example.org>", ""}, {"3", "Karl Spam <k@spam.example>", ""},
                {"2", "erika@example.org", "x@example.org, Böll, J. <boell@example.org>, Karl Richtig <karl@example.org>, y@example.org"}};
            for (int i = 0; i < letters.length; i++) {
                shelf.add(List.of(new Shelf.Fresh(new Entry(Integer.parseInt(letters[i][0]), i + 1, i + 1, 1, 0, letters[i][1], letters[i][2], "", "", null), "")));
            }
            Contacts contacts = new Contacts(List.of(shelf), List.of("Erika@example.org"));
            assertEquals("[Karl Richtig <karl@example.org>, Karl Fremd <karl@evil.example>]", contacts.like("kar", 9).toString());
            assertEquals("[Müller, Jörg <joerg@example.org>]", contacts.like("jorg mul", 9).toString());
            assertEquals("[Böll, J. <boell@example.org>]", contacts.like("bol", 9).toString());
            assertEquals("[karl@evil.example]", contacts.like("karl@ev", 9).stream().map(Address::address).toList().toString());
            assertEquals(6, contacts.like("example", 9).size() + contacts.like("evil", 9).size());
            assertEquals(List.of(), contacts.like("noreply", 9));
            assertEquals(List.of(), contacts.like("erika", 9));
            assertEquals(List.of(), contacts.like("  ", 9));
        }
    }

    @Test
    public void folderNamesAreCodedAsTheServerWantsThem() {
        for (String name : List.of("Projekte", "Ärger & Freude", "日本語", "a👍b", "ä", "Größe-ä")) {
            assertEquals(name, Imap.shown(Imap.coded(name)));
            assertTrue(Imap.coded(name).chars().allMatch(c -> c >= ' ' && c <= '~'));
        }
        assertEquals("&AMQ-rger &- x", Imap.coded("Ärger & x"));
    }

    @Test
    public void anOlderAttachmentIsNotSentInstead() throws Exception {
        Path at = folder.getRoot().toPath();
        Drafts drafts = new Drafts(at, secret);
        drafts.save(kept(KEY, draft("x", new Draft.File("a", "x/y", new byte[] {1})), 1));
        Path file = files().stream().filter(p -> p.getFileName().toString().contains("_")).findFirst().orElseThrow();
        byte[] old = Files.readAllBytes(file);
        drafts.remove(KEY);
        new Drafts(at, secret).save(kept(KEY, draft("x", new Draft.File("a", "x/y", new byte[] {2})), 2));
        assertEquals(java.util.Map.of(KEY, 2L), drafts.times());
        assertEquals(1, new Drafts(at, secret).all().size());
        Files.write(file, old);
        assertEquals(0, new Drafts(at, secret).all().size());
    }
}
