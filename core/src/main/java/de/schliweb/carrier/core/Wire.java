package de.schliweb.carrier.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * How the process that reads letters and the app talk. The app does not trust what it gets: a letter may
 * have taken the process over. So everything has a limit, texts are cleaned once more, and links and numbers
 * are checked again.
 */
public final class Wire {
    private static final int MOST_ITEMS = 300_000;
    private static final int LONGEST = 50_000_000;

    /** All of one letter together: each part has its limit, but there may be very many parts. */
    static final long MOST_BYTES = 200_000_000;
    /** What a part costs besides its bytes, so that a great many empty ones are not for free. */
    private static final int EACH = 64;
    /** What is left for the letter this thread reads just now, or null outside of one. */
    private static final ThreadLocal<long[]> LEFT = new ThreadLocal<>();

    private Wire() {}

    private static void spend(long bytes) throws IOException {
        long[] left = LEFT.get();
        if (left != null && (left[0] -= bytes + EACH) < 0) {
            throw new IOException("the answer is too large");
        }
    }

    private interface Get<T> {
        T get() throws IOException;
    }

    private interface Put<T> {
        void put(T value) throws IOException;
    }

    public static void bytes(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    public static byte[] bytes(DataInputStream in, int most) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > most) {
            throw new IOException("bad size " + size);
        }
        spend(size);
        // The size is checked, and comes from a process that is cut off if it claims too much: not collected in pieces, which takes twice the room.
        byte[] bytes = new byte[size];
        in.readFully(bytes);
        return bytes;
    }

    private static void text(DataOutputStream out, String text) throws IOException {
        bytes(out, text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(DataInputStream in) throws IOException {
        return Clean.text(new String(bytes(in, LONGEST), StandardCharsets.UTF_8));
    }

    private static <T> void all(DataOutputStream out, List<T> all, Put<T> put) throws IOException {
        out.writeInt(all.size());
        for (T one : all) {
            put.put(one);
        }
    }

    private static <T> List<T> all(DataInputStream in, Get<T> get) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > MOST_ITEMS) {
            throw new IOException("bad count " + size);
        }
        List<T> all = new ArrayList<>(Math.min(size, 1000));
        for (int i = 0; i < size; i++) {
            spend(0);
            all.add(get.get());
        }
        return all;
    }

    public static void write(DataOutputStream out, Digest digest) throws IOException {
        text(out, digest.from());
        text(out, digest.to());
        text(out, digest.subject());
        text(out, digest.text());
        out.writeBoolean(digest.hasAttachments());
        out.writeBoolean(digest.isReadable());
    }

    public static Digest digest(DataInputStream in) throws IOException {
        return new Digest(Clean.line(text(in)), Clean.line(text(in)), Clean.line(text(in)), text(in), in.readBoolean(),
                in.readBoolean());
    }

    public static void write(DataOutputStream out, Letter letter) throws IOException {
        text(out, letter.subject());
        for (List<Address> some : List.of(letter.from(), letter.to(), letter.cc(), letter.bcc(), letter.replyTo())) {
            all(out, some, address -> {
                text(out, address.name());
                text(out, address.address());
            });
        }
        text(out, letter.messageId());
        all(out, letter.references(), one -> text(out, one));
        text(out, letter.date());
        all(out, letter.blocks(), block -> {
            out.writeByte(block.kind().ordinal());
            out.writeInt(block.quote());
            out.writeInt(block.indent());
            text(out, block.bullet());
            runs(out, block.runs());
            out.writeInt(block.image());
            all(out, block.rows(), row -> all(out, row, cell -> runs(out, cell)));
        });
        all(out, letter.attachments(), one -> {
            out.writeInt(one.number());
            text(out, one.name());
            text(out, one.type());
            out.writeInt(one.size());
            out.writeBoolean(one.isShown());
        });
        out.writeInt(letter.remoteImages());
        out.writeBoolean(letter.isCut());
        text(out, letter.plain());
        out.writeByte(letter.seal().lock().ordinal());
        out.writeByte(letter.seal().proof().ordinal());
        text(out, letter.seal().fingerprint());
        all(out, letter.seal().users(), one -> text(out, one));
    }

    private static void runs(DataOutputStream out, List<Block.Run> runs) throws IOException {
        all(out, runs, run -> {
            text(out, run.text());
            out.writeByte((run.bold() ? 1 : 0) | (run.italic() ? 2 : 0) | (run.mono() ? 4 : 0) | (run.struck() ? 8 : 0));
            text(out, run.link());
        });
    }

    private static List<Block.Run> runs(DataInputStream in) throws IOException {
        return all(in, () -> {
            String text = text(in);
            int style = in.readByte();
            return new Block.Run(text, (style & 1) != 0, (style & 2) != 0, (style & 4) != 0, (style & 8) != 0,
                    Links.allowed(text(in)));
        });
    }

    public static Letter letter(DataInputStream in) throws IOException {
        LEFT.set(new long[] {MOST_BYTES});
        try {
            return letterWithin(in);
        } finally {
            LEFT.remove();
        }
    }

    private static Letter letterWithin(DataInputStream in) throws IOException {
        String subject = Clean.line(text(in));
        List<List<Address>> people = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            people.add(all(in, () -> new Address(Clean.line(text(in)), Clean.line(text(in)))));
        }
        String id = Draft.ids(text(in)).stream().findFirst().orElse("");
        List<String> references = Draft.ids(String.join(" ", all(in, () -> text(in))));
        String date = Clean.line(text(in));
        List<Block> blocks = all(in, () -> {
            int kind = in.readByte();
            if (kind < 0 || kind >= Block.Kind.values().length) {
                throw new IOException("bad kind");
            }
            return new Block(Block.Kind.values()[kind], Math.max(0, Math.min(20, in.readInt())),
                    Math.max(0, Math.min(20, in.readInt())), Clean.line(text(in)), runs(in), in.readInt(),
                    all(in, () -> all(in, () -> runs(in))));
        });
        List<Letter.Attachment> attachments = all(in, () -> new Letter.Attachment(in.readInt(),
                Clean.fileName(text(in)), Clean.line(text(in)), Math.max(0, in.readInt()), in.readBoolean()));
        int remote = in.readInt();
        boolean isCut = in.readBoolean();
        String plain = text(in);
        int lock = in.readByte();
        int proof = in.readByte();
        if (lock < 0 || lock >= Envelope.Lock.values().length || proof < 0 || proof >= Envelope.Proof.values().length) {
            throw new IOException("bad seal");
        }
        String fingerprint = text(in);
        List<String> users = all(in, () -> Clean.line(text(in)));
        Envelope.State seal = new Envelope.State(Envelope.Lock.values()[lock], Envelope.Proof.values()[proof],
                fingerprint.matches("[0-9A-F]{0,128}") ? fingerprint : "", users.size() > 20 ? users.subList(0, 20) : users);
        return new Letter(subject, people.get(0), people.get(1), people.get(2), people.get(3), people.get(4), id, references, date, blocks,
                attachments, remote, isCut, plain, seal);
    }
}
