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
 */
public record Letter(String subject, List<Address> from, List<Address> to, List<Address> cc, List<Address> bcc, List<Address> replyTo,
        String messageId, List<String> references, String date, List<Block> blocks, List<Attachment> attachments,
        int remoteImages, boolean isCut, String plain) {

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
        Part root = Part.of(raw);
        Reading reading = new Reading();
        reading.look(root, false, 0);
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
        Letter letter = new Letter(Clean.line(Codes.words(root.header("subject"))),
                Address.list(root.header("from")), Address.list(root.header("to")), Address.list(root.header("cc")),
                Address.list(root.header("bcc")), Address.list(root.header("reply-to")),
                Draft.ids(root.header("message-id")).stream().findFirst().orElse(""), references(root), Clean.line(root.header("date")), blocks, attachments, remote, isCut,
                reading.bodies.size() == 1 && reading.bodies.get(0).type.equals("text/plain") && !isFlowed(reading.bodies.get(0))
                        && root.header("received").isEmpty() ? Clean.text(Digest.cut(reading.bodies.get(0).text(), MOST_TEXT)) : "");
        return new Opened(letter, reading.others);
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
