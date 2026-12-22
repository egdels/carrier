package de.schliweb.carrier.core;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Base64, quoted-printable, encoded words and character sets, as letters really have them. */
final class Codes {
    private static final Charset WINDOWS = Charset.forName("windows-1252");

    private static final int MOST_WORDS = 5000;

    private Codes() {}

    /** Whatever is not Base64 in it is passed over. */
    static byte[] base64(byte[] in, int from, int to) {
        byte[] out = new byte[(int) ((to - from) * 3L / 4 + 3)];
        int size = 0;
        int bits = 0;
        int count = 0;
        for (int i = from; i < to; i++) {
            int v = value(in[i]);
            if (v < 0) {
                if (in[i] == '=') { // the end of a piece; some programs put several behind each other
                    bits = 0;
                    count = 0;
                }
                continue;
            }
            bits = bits << 6 | v;
            count += 6;
            if (count >= 8) {
                count -= 8;
                out[size++] = (byte) (bits >> count);
            }
        }
        return Arrays.copyOf(out, size);
    }

    private static int value(byte c) {
        if (c >= 'A' && c <= 'Z') {
            return c - 'A';
        }
        if (c >= 'a' && c <= 'z') {
            return c - 'a' + 26;
        }
        if (c >= '0' && c <= '9') {
            return c - '0' + 52;
        }
        return c == '+' || c == '-' ? 62 : c == '/' || c == '_' ? 63 : -1;
    }

    static byte[] quotedPrintable(byte[] in, int from, int to) {
        byte[] out = new byte[Math.max(0, to - from)]; // it only becomes shorter
        int size = 0;
        for (int i = from; i < to; i++) {
            if (in[i] != '=') {
                out[size++] = in[i];
                continue;
            }
            int end = i + 1; // spaces behind the = at a line's end do not count
            while (end < to && (in[end] == ' ' || in[end] == '\t')) {
                end++;
            }
            if (end >= to) {
                break;
            }
            if (in[end] == '\n') {
                i = end;
            } else if (in[end] == '\r') {
                i = end + 1 < to && in[end + 1] == '\n' ? end + 1 : end;
            } else if (i + 2 < to && hex(in[i + 1]) >= 0 && hex(in[i + 2]) >= 0) {
                out[size++] = (byte) (hex(in[i + 1]) << 4 | hex(in[i + 2]));
                i += 2;
            } else {
                out[size++] = '=';
            }
        }
        return java.util.Arrays.copyOf(out, size);
    }

    static int hex(int c) {
        return c >= '0' && c <= '9' ? c - '0' : c >= 'A' && c <= 'F' ? c - 'A' + 10
                : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    }

    /** In the character set it says it has; if that is unknown or wrong, in the likeliest. */
    static String text(byte[] bytes, String name) {
        String wanted = name == null ? "" : name.strip().toLowerCase(Locale.ROOT);
        Charset set = null;
        if (!wanted.isEmpty() && !wanted.equals("us-ascii") && !wanted.equals("ascii")) {
            set = set(wanted);
        }
        if (set == null || set.equals(StandardCharsets.UTF_8) || set.equals(StandardCharsets.US_ASCII)) {
            return guess(bytes);
        }
        if (set.equals(StandardCharsets.ISO_8859_1)) {
            set = WINDOWS; // what is really meant wherever the two differ
        }
        return new String(bytes, set);
    }

    /** Java looks for an unknown one everywhere each time, which takes long. */
    private static final Map<String, Optional<Charset>> SETS = new ConcurrentHashMap<>();

    private static Charset set(String name) {
        if (SETS.size() > 1000) {
            SETS.clear();
        }
        return SETS.computeIfAbsent(name, k -> {
            try {
                Charset its = Charset.forName(k);
                // What is meant has more signs than what is said.
                String wider = switch (its.name()) {
                    case "GB2312", "GBK" -> "GB18030";
                    case "EUC-KR" -> "x-windows-949";
                    case "Shift_JIS" -> "windows-31j";
                    default -> its.name();
                };
                return Optional.of(Charset.isSupported(wider) ? Charset.forName(wider) : its);
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }).orElse(null);
    }

    /** UTF-8 if it is that, else as Windows in the west writes. */
    static String guess(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            int bad = 0;
            String text = new String(bytes, StandardCharsets.UTF_8);
            for (int i = 0; i < text.length(); i++) {
                bad += text.charAt(i) == '\uFFFD' ? 1 : 0;
            }
            int high = 0;
            for (byte b : bytes) {
                high += b < 0 ? 1 : 0;
            }
            return bad * 10 < high ? text : new String(bytes, WINDOWS); // cut off, but UTF-8
        }
    }

    /** The value of a header, with its encoded words ("=?utf-8?Q?Gr=C3=BC=C3=9Fe?=") read. */
    static String words(String raw) {
        if (!raw.contains("=?")) {
            return raw;
        }
        StringBuilder out = new StringBuilder();
        ByteArrayOutputStream open = new ByteArrayOutputStream();
        String openSet = null;
        int at = 0;
        int count = 0;
        while (at < raw.length()) {
            int start = count++ < MOST_WORDS ? raw.indexOf("=?", at) : -1;
            int set = start < 0 ? -1 : raw.indexOf('?', start + 2);
            int kind = set < 0 ? -1 : raw.indexOf('?', set + 1);
            int end = kind < 0 ? -1 : raw.indexOf("?=", kind + 1);
            if (end < 0 || kind != set + 2 || set - start > 80) {
                int until = start < 0 ? raw.length() : start + 2;
                if (openSet != null) {
                    out.append(text(open.toByteArray(), openSet));
                    openSet = null;
                }
                out.append(raw, at, until);
                at = until;
                continue;
            }
            String between = raw.substring(at, start);
            String name = raw.substring(start + 2, set).replaceFirst("\\*.*", "");
            // Between two encoded words the space only stands for the line's end. A sign may even
            // be cut in two by them, so words in one set are put together first.
            if (openSet != null && (!between.isBlank() || !name.equalsIgnoreCase(openSet))) {
                out.append(text(open.toByteArray(), openSet));
                open.reset();
                if (!between.isBlank()) {
                    out.append(between);
                }
            } else if (openSet == null) {
                open.reset();
                out.append(between);
            }
            openSet = name;
            byte[] body = raw.substring(kind + 1, end).getBytes(StandardCharsets.ISO_8859_1);
            char how = Character.toUpperCase(raw.charAt(set + 1));
            if (how == 'B') {
                open.writeBytes(base64(body, 0, body.length));
            } else {
                for (int i = 0; i < body.length; i++) {
                    if (body[i] == '_') {
                        body[i] = ' ';
                    }
                }
                open.writeBytes(quotedPrintable(body, 0, body.length));
            }
            at = end + 2;
        }
        if (openSet != null) {
            out.append(text(open.toByteArray(), openSet));
        }
        return out.toString();
    }
}
