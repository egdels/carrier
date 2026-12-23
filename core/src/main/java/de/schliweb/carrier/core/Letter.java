package de.schliweb.carrier.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A letter, read and ready to be shown.
 *
 * @param bcc only in the copies of one's own letters
 * @param messageId as {@code <...@...>}, or empty
 * @param references those of the letters before it in the conversation
 * @param date as the sender says, or empty
 * @param remoteImages pictures that were not fetched
 * @param isCut there was more than is shown
 * @param plain the text as it was written, if there is nothing else and it did not come by mail: a draft
 * @param seal whether it was encrypted or signed, and what came of it
 */
public record Letter(String subject, List<Address> from, List<Address> to, List<Address> cc, List<Address> bcc, List<Address> replyTo,
        String messageId, List<String> references, String date, List<Block> blocks, List<Attachment> attachments,
        int remoteImages, boolean isCut, String plain, Envelope.State seal) {

    /** One that was neither encrypted nor signed. */
    public Letter(String subject, List<Address> from, List<Address> to, List<Address> cc, List<Address> bcc, List<Address> replyTo,
            String messageId, List<String> references, String date, List<Block> blocks, List<Attachment> attachments,
            int remoteImages, boolean isCut, String plain) {
        this(subject, from, to, cc, bcc, replyTo, messageId, references, date, blocks, attachments, remoteImages, isCut, plain,
                Envelope.State.NONE);
    }

    /**
     * @param number its place in the letter, for asking for it
     * @param isShown a picture that is in the text already
     */
    public record Attachment(int number, String name, String type, int size, boolean isShown) {}

    private static final int MOST_ATTACHMENTS = 500;
    private static final int MOST_TEXT = 2_000_000;

    /** A letter and what is attached to it. */
    public static final class Opened {
        private final Letter letter;
        private final List<Part> parts;

        Opened(Letter letter, List<Part> parts) {
            this.letter = letter;
            this.parts = parts;
        }

        public Letter letter() {
            return letter;
        }

        List<Part> parts() {
            return parts;
        }

        /** By the numbers of {@link Attachment}; null if there is none of that number. */
        public byte[] content(int number) {
            return number < 0 || number >= parts.size() ? null : parts.get(number).content();
        }
    }

    public static Opened open(byte[] raw) {
        return open(raw, null);
    }

    /** @param opener for letters that are encrypted or signed; null if there is none */
    public static Opened open(byte[] raw, Envelope.Opener opener) {
        Part root = Part.of(raw);
        Part inner = root;
        Envelope.State seal = Envelope.State.NONE;
        if (isEncrypted(root)) {
            seal = new Envelope.State(Envelope.Lock.NO_KEY, Envelope.Proof.NONE, "", List.of());
            if (opener != null) {
                Envelope.Result result = opener.open(root.parts.get(1).content());
                seal = result.state();
                if (result.content() != null && seal.lock() == Envelope.Lock.OPENED) {
                    inner = Part.of(result.content());
                } else if (seal.lock() == Envelope.Lock.OPENED || seal.lock() == Envelope.Lock.NONE) {
                    seal = new Envelope.State(Envelope.Lock.DAMAGED, Envelope.Proof.NONE, "", List.of()); // says opened, gives nothing
                }
            }
        }
        if (isSigned(inner)) {
            // Signed inside what was encrypted, or only signed. The signature itself is nothing to show.
            Part body = inner.parts.get(0);
            if (seal.proof() == Envelope.Proof.NONE) {
                Envelope.State checked = opener == null ? null : opener.check(body.whole(), inner.parts.get(1).content());
                seal = checked == null ? new Envelope.State(seal.lock(), Envelope.Proof.UNCHECKED, "", List.of())
                        : new Envelope.State(seal.lock(), checked.proof(), checked.fingerprint(), checked.users());
            }
            inner = body;
        }
        // Some put the real subject inside and "..." outside, where every server reads it.
        Part named = inner != root && seal.lock() == Envelope.Lock.OPENED && !inner.header("subject").isBlank() ? inner : root;
        Reading reading = new Reading();
        reading.look(inner, false, 0);
        List<Block> blocks = new ArrayList<>();
        int remote = 0;
        boolean isCut = false;
        for (Part body : reading.bodies) {
            String text = body.text();
            if (text.length() > MOST_TEXT) {
                text = text.substring(0, MOST_TEXT);
                isCut = true;
            }
            if (body.type.equals("text/html")) {
                Html.Result html = Html.read(text, reading::byContentId);
                blocks.addAll(html.blocks);
                if (html.blocks.isEmpty() && html.hasHidden) { // better too much than an empty letter
                    isCut = reading.plain == null;
                    if (reading.plain != null) {
                        blocks.addAll(plain(reading.plain, reading.plain.text()));
                    }
                }
                remote += html.remoteImages;
                isCut |= html.isCut;
            } else {
                blocks.addAll(plain(body, text));
            }
        }
        List<Integer> shown = blocks.stream().filter(b -> b.kind() == Block.Kind.IMAGE).map(Block::image).toList();
        List<Attachment> attachments = new ArrayList<>();
        for (int i = 0; i < reading.others.size(); i++) {
            Part part = reading.others.get(i);
            attachments.add(new Attachment(i, name(part), part.type, part.size(), shown.contains(i)));
        }
        Letter letter = new Letter(Clean.line(Codes.words(named.header("subject"))),
                Address.list(root.header("from")), Address.list(root.header("to")), Address.list(root.header("cc")),
                Address.list(root.header("bcc")), Address.list(root.header("reply-to")),
                Draft.ids(root.header("message-id")).stream().findFirst().orElse(""), references(root), Clean.line(root.header("date")), blocks, attachments, remote, isCut,
                reading.bodies.size() == 1 && reading.bodies.get(0).type.equals("text/plain") && !isFlowed(reading.bodies.get(0))
                        && root.header("received").isEmpty() ? Clean.text(Digest.cut(reading.bodies.get(0).text(), MOST_TEXT)) : "",
                seal);
        return new Opened(letter, reading.others);
    }

    /** RFC 3156: a part that says how, and the message itself. */
    private static boolean isEncrypted(Part part) {
        return part.type.equals("multipart/encrypted") && part.parts.size() >= 2
                && (part.parts.get(0).type.equals("application/pgp-encrypted")
                        || "application/pgp-encrypted".equalsIgnoreCase(part.parameters.get("protocol")));
    }

    /** RFC 3156: what was signed, and the signature beside it. */
    private static boolean isSigned(Part part) {
        return part.type.equals("multipart/signed") && part.parts.size() >= 2
                && part.parts.get(1).type.equals("application/pgp-signature");
    }

    private static boolean isFlowed(Part body) {
        return "flowed".equalsIgnoreCase(body.parameters.get("format"));
    }

    private static List<Block> plain(Part body, String text) {
        return PlainText.blocks(Digest.cut(text, MOST_TEXT), isFlowed(body), "yes".equalsIgnoreCase(body.parameters.get("delsp")));
    }

    private static List<String> references(Part root) {
        List<String> all = Draft.ids(root.header("references"));
        return all.isEmpty() ? Draft.ids(root.header("in-reply-to")) : all;
    }

    private static String name(Part part) {
        String name = part.fileName();
        if (name.isBlank() && part.type.equals("message/rfc822")) {
            Part inside = Part.of(part.content());
            name = Codes.words(inside.header("subject")) + ".eml";
        }
        if (name.isBlank()) {
            String kind = part.type.substring(part.type.indexOf('/') + 1);
            name = "attachment" + (part.type.startsWith("image/") || kind.equals("pdf") ? "." + kind
                    : part.type.equals("text/calendar") ? ".ics" : part.type.equals("text/html") ? ".html"
                    : part.type.startsWith("text/") ? ".txt" : "");
        }
        return Clean.fileName(name);
    }

    private static final class Reading {
        final List<Part> bodies = new ArrayList<>();
        final List<Part> others = new ArrayList<>();
        final Map<String, Integer> byId = new HashMap<>();
        /** The same without HTML, or null. */
        Part plain;

        int byContentId(String id) {
            return byId.getOrDefault(id.strip().toLowerCase(Locale.ROOT), -1);
        }

        void look(Part part, boolean isInside, int depth) {
            boolean isText = part.type.equals("text/html") || part.type.equals("text/plain");
            if (part.type.equals("multipart/alternative")) {
                // The last one that can be shown is the best one (RFC 2046); HTML wins, as with everybody.
                Part best = null;
                for (Part one : part.parts) {
                    if (canShow(one) && (best == null || !hasHtml(best) || hasHtml(one))) {
                        best = one;
                    }
                }
                for (Part one : part.parts) {
                    if (one == best) {
                        look(one, true, depth + 1);
                    } else {
                        plain = plain == null && one.type.equals("text/plain") && !one.isAttachment() ? one : plain;
                        attachRest(one); // an invitation, for example
                    }
                }
            } else if (!part.parts.isEmpty()) {
                part.parts.forEach(one -> look(one, true, depth + 1));
            } else if (isText && !part.isAttachment() && (part.fileName().isEmpty() || bodies.isEmpty())) {
                bodies.add(part);
            } else if (part.type.startsWith("multipart/")) {
                bodies.add(part); // without its parts: better as it is than not at all
            } else {
                attach(part);
            }
        }

        /** All but the text, which is shown in another form. */
        private void attachRest(Part part) {
            if (!part.parts.isEmpty()) {
                part.parts.forEach(this::attachRest);
            } else if (!canShow(part)) {
                attach(part);
            }
        }

        private void attach(Part part) {
            if (!part.parts.isEmpty()) {
                part.parts.forEach(this::attach);
            } else if (others.size() < MOST_ATTACHMENTS) {
                String id = part.header("content-id").replaceAll("[<>\\s]", "").toLowerCase(Locale.ROOT);
                if (!id.isEmpty()) {
                    byId.putIfAbsent(id, others.size());
                }
                others.add(part);
            }
        }

        private static boolean canShow(Part part) {
            return (part.type.equals("text/html") || part.type.equals("text/plain")) && !part.isAttachment()
                    || part.parts.stream().anyMatch(Reading::canShow);
        }

        private static boolean hasHtml(Part part) {
            return part.type.equals("text/html") && !part.isAttachment() || part.parts.stream().anyMatch(Reading::hasHtml);
        }
    }
}
