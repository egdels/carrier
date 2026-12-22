package de.schliweb.carrier.core;

/**
 * A letter as it stands in a list.
 *
 * @param folder the number of its folder in the {@link Shelf}
 * @param uid its number on the server, within the folder
 * @param arrived when it came to the server, in milliseconds
 * @param size bytes on the server
 * @param flags {@link #SEEN} and the others
 * @param preview how its text begins
 * @param place where its text is in the shelf
 */
public record Entry(int folder, long uid, long arrived, int size, int flags, String from, String to, String subject,
        String preview, Place place) {
    public static final int SEEN = 1;
    public static final int ANSWERED = 2;
    public static final int FLAGGED = 4;
    public static final int DELETED = 8;
    public static final int DRAFT = 16;
    /** Known here only, and kept when the server's flags change. */
    public static final int HAS_ATTACHMENTS = 1 << 16;
    /** It could not be read. */
    public static final int UNREADABLE = 1 << 17;

    /** It was not handed out: asked for again later. */
    static final int NOT_FETCHED = 1 << 18;

    /** Read as it is read since 1.4.0. The ones before may lack text, which nobody would find by searching. */
    static final int READ_WELL = 1 << 19;

    static final int OF_SERVER = 0xFFFF;

    /** Piece of the text file with the folded text; the text as it is, is in the piece after it. */
    public record Place(int piece, int folded, int foldedSize, int text, int textSize) {}

    /** Any of them, if there are several. */
    public boolean is(int flag) {
        return (flags & flag) != 0;
    }

    Entry withFlags(int ofServer) {
        return new Entry(folder, uid, arrived, size, flags & ~OF_SERVER | ofServer & OF_SERVER, from, to, subject,
                preview, place);
    }

    Entry withPlace(Place other) {
        return new Entry(folder, uid, arrived, size, flags, from, to, subject, preview, other);
    }
}
