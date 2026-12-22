package de.schliweb.carrier.core;

import java.util.List;
import java.util.stream.Collectors;

/** What is kept of every letter, for the list and the search. */
public record Digest(String from, String to, String subject, String text, boolean hasAttachments, boolean isReadable) {
    private static final int MOST_TEXT = 200_000;
    private static final int MOST_LINE = 2_000;

    /** For a letter that nothing could be made of. */
    public static final Digest NONE = new Digest("", "", "", "", false, false);

    /** Makes them out of letters. In the app that is a process of its own. */
    public interface Maker {
        /** One for each, in their order; those that cannot be read are {@link #NONE}. */
        List<Digest> digest(List<byte[]> letters) throws java.io.IOException;
    }

    public static Digest of(byte[] raw) {
        Letter letter = Letter.open(raw).letter();
        List<Address> to = new java.util.ArrayList<>(letter.to());
        to.addAll(letter.cc());
        return new Digest(cut(join(letter.from()), MOST_LINE), cut(join(to), MOST_LINE), cut(letter.subject(), MOST_LINE),
                cut(Block.text(letter.blocks()), MOST_TEXT),
                letter.attachments().stream().anyMatch(a -> !a.isShown()), true);
    }

    private static String join(List<Address> all) {
        return all.stream().limit(100).map(Address::toString).collect(Collectors.joining(", "));
    }

    static String cut(String text, int most) {
        if (text.length() <= most) {
            return text;
        }
        return text.substring(0, Character.isHighSurrogate(text.charAt(most - 1)) ? most - 1 : most);
    }

    /** The first words, in one line. */
    String preview() {
        return cut(Clean.line(cut(text, 600)), 140);
    }
}
