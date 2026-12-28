package de.schliweb.carrier.core;

import java.io.ByteArrayOutputStream;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A letter to be sent: plain text and files.
 *
 * @param answered the {@code Message-ID} of the letter this answers, or empty
 * @param references those of the whole conversation
 * @param isSigned it is to be signed with the sender's OpenPGP key
 * @param isEncrypted it is to be encrypted to the OpenPGP keys of all it goes to; it is never sent otherwise then
 */
public record Draft(Address from, List<Address> to, List<Address> cc, List<Address> bcc, String subject, String text,
        String answered, List<String> references, List<File> files, boolean isSigned, boolean isEncrypted) {

    public Draft(Address from, List<Address> to, List<Address> cc, List<Address> bcc, String subject, String text,
            String answered, List<String> references, List<File> files) {
        this(from, to, cc, bcc, subject, text, answered, references, files, false, false);
    }

    public Draft sealed(boolean signed, boolean encrypted) {
        return new Draft(from, to, cc, bcc, subject, text, answered, references, files, signed, encrypted);
    }

    /** Something attached, as it was when it was attached. */
    public record File(String name, String type, byte[] content) {}

    private static final Pattern LOCAL = Pattern.compile("[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+(?:\\.[A-Za-z0-9!#$%&'*+/=?^_`{|}~-]+)*");
    private static final Pattern DOMAIN =
            Pattern.compile("(?:[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?\\.)*[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?");
    private static final Pattern ID = Pattern.compile("<[!-;=?-~]{1,250}>");
    private static final Pattern IS_ANSWER = Pattern.compile("(?i)^\\s*(?:re|aw|antw)(?:\\[\\d+\\])?\\s*:.*");
    private static final Pattern IS_FORWARDED = Pattern.compile("(?i)^\\s*(?:fwd?|wg)\\s*:.*");
    private static final int MOST_REFERENCES = 20;
    private static final int LONGEST_QUOTE = 200_000;
    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.US).withZone(ZoneOffset.UTC);
    private static final SecureRandom RANDOM = new SecureRandom();

    // ---- Addresses

    /** The addresses somebody has written into a field. */
    public static List<Address> addresses(String written) {
        return Address.list(Clean.line(written.replace('\n', ',')));
    }

    /** See {@link Address#unclear}: what in there cannot be read for sure, or empty. */
    public static String unclear(String written) {
        return Address.unclear(Clean.line(written.replace('\n', ',')));
    }

    /** As it has to stand in a field, so that {@link #addresses} finds the same again. */
    public static String written(List<Address> all) {
        return String.join(", ", all.stream().map(one -> one.address().isEmpty() ? one.name() : one.name().isEmpty() || one.name().equalsIgnoreCase(one.address())
                ? one.address() : quoted(one.name()) + " <" + one.address() + ">").toList());
    }

    private static String quoted(String name) {
        return name.matches("[\\p{L}\\p{N} _'-]+") ? name : '"' + name.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
    }

    /** The address as servers take it, or empty if it is none. */
    static String exact(String address) {
        int at = address.lastIndexOf('@');
        if (at < 1 || at > 64 || address.length() > 254 || !LOCAL.matcher(address.substring(0, at)).matches()) {
            return "";
        }
        try {
            String domain = Hosts.ascii(address.substring(at + 1), IDN.USE_STD3_ASCII_RULES);
            return DOMAIN.matcher(domain).matches() ? address.substring(0, at) + '@' + domain : "";
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    public static boolean isGood(Address address) {
        return !exact(address.address()).isEmpty();
    }

    /** Everybody who gets it, each once. */
    public List<String> recipients() {
        Set<String> all = new LinkedHashSet<>();
        for (List<Address> some : List.of(to, cc, bcc)) {
            some.forEach(one -> all.add(exact(one.address())));
        }
        return List.copyOf(all);
    }

    // ---- Answers

    /** Those {@code Message-ID}s in a header that can be sent on. */
    static List<String> ids(String header) {
        List<String> ids = new ArrayList<>();
        Matcher found = ID.matcher(header);
        while (found.find() && ids.size() < 200) {
            ids.add(found.group());
        }
        return ids;
    }

    /**
     * Whether an answer may quote the letter. What was encrypted to the reader can be sent on by anybody as a
     * letter of their own, and the answer would hand them its text. So what came encrypted is quoted only if
     * those the answer goes to have signed it, with a key that is known here.
     */
    public static boolean mayBeQuoted(Letter letter) {
        Envelope.State seal = letter.seal();
        if (seal.lock() != Envelope.Lock.OPENED) {
            return true;
        }
        List<Address> to = letter.replyTo().isEmpty() ? letter.from() : letter.replyTo();
        List<String> signed = seal.addresses();
        return seal.proof() == Envelope.Proof.GOOD && !to.isEmpty()
                && to.stream().allMatch(one -> signed.contains(one.address().toLowerCase(java.util.Locale.ROOT)));
    }

    /**
     * An answer. It goes where the letter wants it to go; that is shown before it is sent.
     *
     * @param intro the line before what is quoted
     */
    public static Draft answer(Letter letter, Address me, boolean isToAll, String intro) {
        return answer(letter, me, isToAll, intro, List.of(me.address()));
    }

    /** @param own all addresses of the one who answers: none of them gets a copy */
    public static Draft answer(Letter letter, Address me, boolean isToAll, String intro, List<String> own) {
        List<Address> mine = new ArrayList<>(List.of(me));
        own.forEach(one -> mine.add(new Address("", one)));
        List<Address> to = letter.replyTo().isEmpty() ? letter.from() : letter.replyTo();
        if (letter.from().stream().anyMatch(one -> isIn(one, mine))) {
            to = letter.to(); // my own letter: this goes on with it
        }
        List<Address> cc = new ArrayList<>();
        if (isToAll) {
            for (List<Address> some : List.of(letter.to(), letter.cc())) {
                for (Address one : some) {
                    if (!isIn(one, mine) && !isIn(one, to) && !isIn(one, cc) && isGood(one)) {
                        cc.add(one);
                    }
                }
            }
        }
        List<String> references = new ArrayList<>(letter.references());
        if (!letter.messageId().isEmpty()) {
            references.remove(letter.messageId());
            references.add(letter.messageId());
        }
        String subject = IS_ANSWER.matcher(letter.subject()).matches() ? letter.subject() : "Re: " + letter.subject();
        StringBuilder text = new StringBuilder("\n\n").append(intro).append('\n');
        for (String line : quotable(letter).split("\n", -1)) {
            text.append(line.startsWith(">") ? ">" : line.isEmpty() ? ">" : "> ").append(line).append('\n');
        }
        return new Draft(me, List.copyOf(to), cc, List.of(), subject, text.toString(), letter.messageId(), references, List.of());
    }

    /** @param intro what is said about the letter before its text */
    public static Draft forward(Letter letter, Address me, String intro) {
        String subject = IS_FORWARDED.matcher(letter.subject()).matches() ? letter.subject() : "Fwd: " + letter.subject();
        return new Draft(me, List.of(), List.of(), List.of(), subject, "\n\n" + intro + "\n\n" + quotable(letter) + "\n", "",
                List.of(), List.of());
    }

    /** To go on with one that is on the server. */
    public static Draft resumed(Letter letter, Address me) {
        String answered = letter.references().isEmpty() ? "" : letter.references().get(letter.references().size() - 1);
        String text = (letter.plain().isEmpty() ? Block.text(letter.blocks(), true) : letter.plain()).stripTrailing();
        // as it was kept: what was encrypted goes on encrypted
        return new Draft(me, letter.to(), letter.cc(), letter.bcc(), letter.subject(), text,
                answered, letter.references(), List.of(), letter.seal().proof() == Envelope.Proof.GOOD,
                letter.seal().lock() == Envelope.Lock.OPENED);
    }

    /** With the signature under what will be written, and before what is quoted. */
    public Draft signed(String signature) {
        return signature.isBlank() ? this : new Draft(from, to, cc, bcc, subject, "\n\n-- \n" + signature.strip() + "\n" + text,
                answered, references, files, isSigned, isEncrypted);
    }

    private static String quotable(Letter letter) {
        String text = Block.text(letter.blocks(), true).stripTrailing();
        return text.length() > LONGEST_QUOTE ? text.substring(0, LONGEST_QUOTE) + "\n…" : text;
    }

    private static boolean isSame(Address one, Address other) {
        return one.address().equalsIgnoreCase(other.address());
    }

    private static boolean isIn(Address one, List<Address> all) {
        return all.stream().anyMatch(other -> isSame(one, other));
    }

    // ---- As it is sent (RFC 5322 and MIME), in ASCII only

    /** For {@link #message}. It says nothing about the computer. */
    public static String newId(Address from) {
        byte[] random = new byte[16];
        RANDOM.nextBytes(random);
        String address = exact(from.address());
        return '<' + HexFormat.of().formatHex(random) + '@' + address.substring(address.lastIndexOf('@') + 1) + '>';
    }

    /** One that is neither signed nor encrypted. */
    byte[] message(String id, Instant when, boolean withBcc) {
        try {
            return message(id, when, withBcc, null, false);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether it can be encrypted at all: who gets a blind copy would be named by the key it is encrypted to. */
    public boolean canBeEncrypted() {
        return bcc.isEmpty();
    }

    private static byte[] lines(byte[] armored) throws java.io.IOException {
        String text = new String(armored, StandardCharsets.US_ASCII).replace("\r\n", "\n").strip();
        // Counted here and not by a pattern: Android's takes no number that large, and a long text overflows its stack.
        boolean isPlain = !text.isEmpty() && text.length() <= 200 << 20 && text.chars().allMatch(c -> c == '\n' || c >= 0x20 && c <= 0x7e);
        if (!text.startsWith("-----BEGIN PGP ") || !isPlain || text.contains("\n--=_")) {
            throw new java.io.IOException("not what a letter can carry");
        }
        return ascii(text.replace("\n", "\r\n") + "\r\n");
    }

    /**
     * @param withBcc only for the copy one keeps
     * @param sealer signs and encrypts; needed if the draft is to be either, and it fails rather than leave one out
     * @param isForOneself a draft that is kept: encrypted to the sender only
     */
    byte[] message(String id, Instant when, boolean withBcc, Envelope.Sealer sealer, boolean isForOneself) throws java.io.IOException {
        if ((isSigned || isEncrypted) && sealer == null) {
            throw new java.io.IOException("nothing here signs or encrypts");
        }
        if (isEncrypted && !isForOneself && !canBeEncrypted()) {
            throw new java.io.IOException("not encrypted with blind copies");
        }
        StringBuilder head = new StringBuilder();
        head.append("Date: ").append(DATE.format(when)).append("\r\n");
        people(head, "From", List.of(from));
        if (to.isEmpty() && cc.isEmpty() && !bcc.isEmpty()) {
            head.append("To: undisclosed-recipients:;\r\n"); // without any, it looks like spam
        }
        people(head, "To", to);
        people(head, "Cc", cc);
        if (withBcc) {
            people(head, "Bcc", bcc);
        }
        head.append("Subject: ").append(words(Clean.line(subject), "Subject: ".length())).append("\r\n");
        head.append("Message-ID: ").append(ids(id).get(0)).append("\r\n");
        ids(answered).stream().limit(1).forEach(one -> head.append("In-Reply-To: ").append(one).append("\r\n"));
        List<String> before = references.stream().filter(one -> ID.matcher(one).matches()).toList();
        if (before.size() > MOST_REFERENCES) { // the first and the last ones
            List<String> some = new ArrayList<>(before.subList(before.size() - MOST_REFERENCES + 1, before.size()));
            some.add(0, before.get(0));
            before = some;
        }
        if (!before.isEmpty()) {
            head.append("References: ").append(String.join("\r\n ", before)).append("\r\n");
        }
        head.append("MIME-Version: 1.0\r\n");
        byte[] part = part();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(ascii(head.toString()));
        if (isEncrypted) {
            // Signed inside what is encrypted, in one: who signed is then not seen from outside.
            byte[] message = lines(sealer.encrypt(from, isForOneself ? List.of() : recipients(), isSigned, part));
            String boundary = boundary();
            out.writeBytes(ascii("Content-Type: multipart/encrypted; protocol=\"application/pgp-encrypted\";\r\n boundary=\"" + boundary
                    + "\"\r\n\r\n--" + boundary + "\r\nContent-Type: application/pgp-encrypted\r\n\r\nVersion: 1\r\n\r\n--" + boundary
                    + "\r\nContent-Type: application/octet-stream; name=\"encrypted.asc\"\r\n"
                    + "Content-Disposition: inline; filename=\"encrypted.asc\"\r\n\r\n"));
            out.writeBytes(message);
            out.writeBytes(ascii("\r\n--" + boundary + "--\r\n"));
        } else if (isSigned) {
            Envelope.Signature signature = sealer.sign(from, part);
            if (!signature.micalg().matches("pgp-[a-z0-9-]{3,12}")) {
                throw new java.io.IOException("not what a letter can carry");
            }
            String boundary = boundary();
            out.writeBytes(ascii("Content-Type: multipart/signed; micalg=" + signature.micalg()
                    + ";\r\n protocol=\"application/pgp-signature\"; boundary=\"" + boundary + "\"\r\n\r\n--" + boundary + "\r\n"));
            out.writeBytes(part); // exactly what was signed; the line end before the boundary is the boundary's
            out.writeBytes(ascii("\r\n--" + boundary + "\r\nContent-Type: application/pgp-signature; name=\"signature.asc\"\r\n"
                    + "Content-Disposition: attachment; filename=\"signature.asc\"\r\n\r\n"));
            out.writeBytes(lines(signature.armored()));
            out.writeBytes(ascii("\r\n--" + boundary + "--\r\n"));
        } else {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    private static String boundary() {
        byte[] random = new byte[12];
        RANDOM.nextBytes(random);
        return "=_" + HexFormat.of().formatHex(random); // "=_" is in no quoted-printable, no base64 and no OpenPGP message
    }

    /** The text and the files: what a signature is about, and what is encrypted. ASCII, lines ending as letters do. */
    private byte[] part() {
        String body = "Content-Type: text/plain; charset=utf-8\r\nContent-Transfer-Encoding: quoted-printable\r\n\r\n"
                + quotedPrintable(text);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (files.isEmpty()) {
            out.writeBytes(ascii(body));
            return out.toByteArray();
        }
        String boundary = boundary();
        out.writeBytes(ascii("Content-Type: multipart/mixed; boundary=\"" + boundary + "\"\r\n\r\n--" + boundary + "\r\n" + body));
        for (File file : files) {
            String type = file.type() != null && file.type().matches("[a-zA-Z0-9.+-]{1,60}/[a-zA-Z0-9.+-]{1,100}")
                    && !file.type().toLowerCase(Locale.ROOT).startsWith("multipart/")
                    && !file.type().toLowerCase(Locale.ROOT).startsWith("message/") ? file.type() : "application/octet-stream";
            if (type.toLowerCase(Locale.ROOT).startsWith("text/")) { // the reader would take it for ASCII
                type = isUtf8(file.content()) ? type + "; charset=utf-8" : "application/octet-stream";
            }
            out.writeBytes(ascii("\r\n--" + boundary + "\r\nContent-Type: " + type + typeName(Clean.fileName(file.name()))
                    + "\r\nContent-Disposition: attachment"
                    + fileName(Clean.fileName(file.name())) + "\r\nContent-Transfer-Encoding: base64\r\n\r\n"));
            out.writeBytes(Base64.getMimeEncoder().encode(file.content()));
        }
        out.writeBytes(ascii("\r\n--" + boundary + "--\r\n"));
        return out.toByteArray();
    }

    private static boolean isUtf8(byte[] content) {
        try {
            StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(content));
            return true;
        } catch (java.nio.charset.CharacterCodingException e) {
            return false;
        }
    }

    private static byte[] ascii(String text) {
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    private static void people(StringBuilder head, String name, List<Address> all) {
        if (all.isEmpty()) {
            return;
        }
        int used = name.length() + 2;
        head.append(name).append(": ").append(String.join(",\r\n ", all.stream().map(one -> {
            String who = Clean.line(one.name());
            String address = exact(one.address());
            if (address.isEmpty()) { // not finished yet: only in drafts, others are not sent
                return words(Clean.line((who + " " + one.address()).strip()).replaceAll("[<>,;:\"()@]", " "), used);
            }
            return who.isEmpty() ? address : (isAscii(who) ? '"' + folded(who.replace("\\", "\\\\").replace("\"", "\\\""), used + 1) + '"' : words(who, used))
                    + "\r\n <" + address + '>';
        }).toList())).append("\r\n");
    }

    private static boolean isPlain(String text) {
        return text.length() <= 60 && !text.contains("=?") && text.chars().allMatch(c -> c >= ' ' && c < 0x7F);
    }

    /** What can stand in a header as it is, however long: it is {@link #folded}. One word without end cannot. */
    private static boolean isAscii(String text) {
        return !text.contains("=?") && text.chars().allMatch(c -> c >= ' ' && c < 0x7F)
                && java.util.Arrays.stream(text.split(" ")).allMatch(word -> word.length() <= 200);
    }

    /** With a new line in place of a space wherever a line would get longer than 76 signs. */
    private static String folded(String text, int used) {
        StringBuilder out = new StringBuilder();
        int length = used;
        for (String word : text.split(" ", -1)) {
            if (out.length() > 0) {
                boolean isNext = length + 1 + word.length() > 76 && !word.isEmpty();
                out.append(isNext ? "\r\n " : " ");
                length = isNext ? 0 : length;
                length++;
            }
            out.append(word);
            length += word.length();
        }
        return out.toString();
    }

    /**
     * As it is if it is ASCII, with lines of 76 signs at most, else in encoded words (RFC 2047), none of which
     * cuts a sign in two. Only what needs it is encoded: spam filters count a long plain subject in base64.
     *
     * @param used how much of the first line is taken already
     */
    static String words(String text, int used) {
        if (isAscii(text)) {
            return folded(text, used);
        }
        StringBuilder out = new StringBuilder();
        StringBuilder word = new StringBuilder();
        int bytes = 0;
        // "=?utf-8?B?" and "?=" are twelve signs, and three bytes become four.
        int first = Math.max(3, Math.min(42, (76 - used - 12) / 4 * 3));
        for (int i = 0; i <= text.length();) {
            int sign = i < text.length() ? text.codePointAt(i) : -1;
            int size = sign < 0 ? 0 : new String(Character.toChars(sign)).getBytes(StandardCharsets.UTF_8).length;
            if (bytes > 0 && (sign < 0 || bytes + size > (out.length() == 0 ? first : 42))) {
                out.append(out.length() == 0 ? "" : "\r\n ").append("=?utf-8?B?")
                        .append(Base64.getEncoder().encodeToString(word.toString().getBytes(StandardCharsets.UTF_8))).append("?=");
                word.setLength(0);
                bytes = 0;
            }
            if (sign < 0) {
                break;
            }
            word.appendCodePoint(sign);
            bytes += size;
            i += Character.charCount(sign);
        }
        return out.toString();
    }

    /**
     * The name once more beside the kind, where it stood before RFC 2231: some programs look only there, and show
     * a file without a name otherwise. With other signs than ASCII in encoded words, which the rules do not
     * allow between quotes and everybody reads.
     */
    private static String typeName(String name) {
        int used = " name=\"".length();
        return ";\r\n name=\"" + (isAscii(name) ? folded(name.replace("\\", "\\\\").replace("\"", "\\\""), used) : words(name, used)) + '"';
    }

    /** RFC 2231, in pieces if it is long. */
    private static String fileName(String name) {
        if (isPlain(name)) {
            return ";\r\n filename=\"" + name.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
        }
        List<String> signs = new ArrayList<>();
        for (byte b : name.getBytes(StandardCharsets.UTF_8)) {
            boolean isSafe = b >= '0' && b <= '9' || b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b == '.' || b == '-' || b == '_';
            signs.add(isSafe ? String.valueOf((char) b) : String.format("%%%02X", b & 0xFF));
        }
        List<String> pieces = new ArrayList<>();
        StringBuilder piece = new StringBuilder("utf-8''");
        for (String sign : signs) {
            if (piece.length() + sign.length() > 60) {
                pieces.add(piece.toString());
                piece.setLength(0);
            }
            piece.append(sign);
        }
        pieces.add(piece.toString());
        if (pieces.size() == 1) {
            return ";\r\n filename*=" + pieces.get(0);
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < pieces.size(); i++) {
            out.append(";\r\n filename*").append(i).append("*=").append(pieces.get(i));
        }
        return out.toString();
    }

    static String quotedPrintable(String text) {
        StringBuilder out = new StringBuilder(text.length() + text.length() / 10);
        String[] lines = text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        int last = lines.length > 1 && lines[lines.length - 1].isEmpty() ? lines.length - 1 : lines.length;
        for (int n = 0; n < last; n++) {
            byte[] line = lines[n].getBytes(StandardCharsets.UTF_8);
            int length = 0;
            for (int i = 0; i < line.length; i++) {
                int b = line[i] & 0xFF;
                boolean isSpace = b == ' ' || b == '\t';
                // Not needed by the rules, but "From " and "." at a line's beginning were changed by some on the way.
                boolean isRisky = length == 0 && (b == '.' || b == 'F' && i + 1 < line.length && line[i + 1] == 'r');
                boolean isPlain = (b > ' ' && b < 0x7F && b != '=' || isSpace && i + 1 < line.length) && !isRisky;
                int size = isPlain ? 1 : 3;
                if (length + size > 75) {
                    out.append("=\r\n");
                    length = 0;
                    i--;
                    continue;
                }
                if (isPlain) {
                    out.append((char) b);
                } else {
                    out.append(String.format("=%02X", b));
                }
                length += size;
            }
            out.append("\r\n");
        }
        return out.toString();
    }
}
