package de.schliweb.carrier.core;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * One part of a letter as it is sent (MIME). Letters come from anybody, so everything here has a
 * limit, nothing is an error, and a letter may end anywhere: only the first piece of it may have been
 * fetched.
 */
final class Part {
    private static final int MOST_DEPTH = 20;
    private static final int MOST_PARTS = 1000;
    private static final int MOST_HEADERS = 1000;
    private static final int LONGEST_HEADER = 1 << 18;

    final byte[] raw;
    final Map<String, String> headers = new HashMap<>();
    final String type;
    final Map<String, String> parameters;
    final List<Part> parts = new ArrayList<>();
    /** Where its head begins, {@link #start} its content. */
    private final int first;
    private final int start;
    private final int end;

    static Part of(byte[] raw) {
        return new Part(raw, 0, raw.length, 0, new int[] {MOST_PARTS}, "text/plain");
    }

    private Part(byte[] raw, int from, int to, int depth, int[] room, String usual) {
        this.raw = raw;
        first = from;
        end = to;
        start = readHeaders(from);
        String value = headers.getOrDefault("content-type", "");
        parameters = parameters(value);
        String kind = first(value);
        type = kind.matches("[!-~]+/[!-~]+") ? kind : usual;
        String boundary = parameters.get("boundary");
        if (type.startsWith("multipart/") && boundary != null && !boundary.isEmpty() && depth < MOST_DEPTH) {
            split(boundary, depth, room);
        }
    }

    private int readHeaders(int from) {
        int at = from;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (at < end) {
            int stop = at;
            while (stop < end && raw[stop] != '\n') {
                stop++;
            }
            int next = Math.min(end, stop + 1);
            int last = stop > at && raw[stop - 1] == '\r' ? stop - 1 : stop;
            if (last == at) {
                add(line);
                return next;
            }
            if (raw[at] != ' ' && raw[at] != '\t') {
                add(line);
            }
            if (line.size() < LONGEST_HEADER) {
                line.write(raw, at, Math.min(last - at, LONGEST_HEADER));
            }
            at = next;
        }
        add(line);
        return end;
    }

    private void add(ByteArrayOutputStream line) {
        if (line.size() > 0 && headers.size() < MOST_HEADERS) {
            byte[] bytes = line.toByteArray();
            String text = isAscii(bytes) ? new String(bytes, StandardCharsets.US_ASCII) : Codes.guess(bytes);
            int colon = text.indexOf(':');
            if (colon > 0) {
                // The first one counts: a second From must not be shown in place of the real one.
                headers.putIfAbsent(text.substring(0, colon).strip().toLowerCase(Locale.ROOT),
                        text.substring(colon + 1).replace('\t', ' ').strip());
            }
        }
        line.reset();
    }

    private static boolean isAscii(byte[] bytes) {
        for (byte b : bytes) {
            if (b < 0) {
                return false;
            }
        }
        return true;
    }

    private void split(String boundary, int depth, int[] room) {
        byte[] mark = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        String usual = type.equals("multipart/digest") ? "message/rfc822" : "text/plain";
        int open = -1;
        int at = start;
        while (at < end) {
            int stop = at;
            while (stop < end && raw[stop] != '\n') {
                stop++;
            }
            int next = Math.min(end, stop + 1);
            int kind = kind(at, stop, mark);
            if (kind > 0) {
                if (open >= 0) {
                    // the line's end before the boundary belongs to the boundary
                    int to = at > open && raw[at - 1] == '\n' ? at - 1 : at;
                    to = to > open && raw[to - 1] == '\r' ? to - 1 : to;
                    child(open, to, depth, room, usual);
                }
                open = kind == 1 ? next : -1;
                if (kind == 2) {
                    return;
                }
            }
            at = next;
        }
        if (open >= 0) {
            child(open, end, depth, room, usual);
        }
    }

    private void child(int from, int to, int depth, int[] room, String usual) {
        if (room[0]-- > 0) {
            parts.add(new Part(raw, from, to, depth + 1, room, usual));
        }
    }

    /** 0: no boundary, 1: one, 2: the last one. */
    private int kind(int from, int to, byte[] mark) {
        if (to - from < mark.length || raw[from] != '-') {
            return 0;
        }
        for (int i = 0; i < mark.length; i++) {
            if (raw[from + i] != mark[i]) {
                return 0;
            }
        }
        int at = from + mark.length;
        boolean isLast = at + 1 < to && raw[at] == '-' && raw[at + 1] == '-';
        for (int i = isLast ? at + 2 : at; i < to; i++) {
            if (raw[i] != ' ' && raw[i] != '\t' && raw[i] != '\r') {
                return 0;
            }
        }
        return isLast ? 2 : 1;
    }

    /** Some put a ";" behind it where none belongs, or forget the one that does. */
    private static String first(String value) {
        return value.strip().split("[\\s;(]", 2)[0].toLowerCase(Locale.ROOT);
    }

    String header(String name) {
        return headers.getOrDefault(name, "");
    }

    byte[] content() {
        return switch (first(header("content-transfer-encoding"))) {
            case "base64" -> Codes.base64(raw, start, end);
            case "quoted-printable" -> Codes.quotedPrintable(raw, start, end);
            default -> java.util.Arrays.copyOfRange(raw, start, end);
        };
    }

    /** Head and content as they came, byte for byte: what a signature over this part was made of. */
    byte[] whole() {
        return java.util.Arrays.copyOfRange(raw, first, end);
    }

    /** How many bytes its content has as it came. */
    int length() {
        return end - start;
    }

    /** About as many bytes as {@link #content} has. */
    int size() {
        return first(header("content-transfer-encoding")).equals("base64")
                ? (int) ((end - start) * 73L / 100) : end - start;
    }

    String text() {
        return Codes.text(content(), parameters.get("charset"));
    }

    boolean isAttachment() {
        return header("content-disposition").toLowerCase(Locale.ROOT).startsWith("attachment");
    }

    String fileName() {
        String name = parameters(header("content-disposition")).get("filename");
        if (name == null) {
            name = parameters.get("name");
        }
        return name == null ? "" : name;
    }

    /** What stands behind the first semicolon, also in pieces and with a character set (RFC 2231). */
    static Map<String, String> parameters(String value) {
        Map<String, String> found = new HashMap<>();
        Map<String, TreeMap<Integer, String>> pieces = new HashMap<>();
        int at = value.indexOf(';');
        while (at >= 0 && at < value.length() && found.size() + pieces.size() < 100) {
            int equal = value.indexOf('=', at);
            if (equal < 0) {
                break;
            }
            String name = value.substring(at + 1, equal).replace(';', ' ').strip().toLowerCase(Locale.ROOT);
            int i = equal + 1;
            while (i < value.length() && value.charAt(i) == ' ') {
                i++;
            }
            StringBuilder text = new StringBuilder();
            boolean isQuoted = i < value.length() && value.charAt(i) == '"';
            if (isQuoted) {
                for (i++; i < value.length() && value.charAt(i) != '"'; i++) {
                    if (value.charAt(i) == '\\' && i + 1 < value.length()) {
                        i++;
                    }
                    text.append(value.charAt(i));
                }
                at = value.indexOf(';', i);
            } else {
                at = value.indexOf(';', i);
                text.append(value, i, at < 0 ? value.length() : at);
            }
            String content = isQuoted ? text.toString() : text.toString().strip();
            int star = name.indexOf('*');
            if (star < 0) {
                found.putIfAbsent(name, Codes.words(content));
                continue;
            }
            String number = name.substring(star + 1).replace("*", "");
            boolean isEncoded = name.endsWith("*");
            try {
                pieces.computeIfAbsent(name.substring(0, star), k -> new TreeMap<>())
                        .put(number.isEmpty() ? 0 : Integer.parseInt(number), (isEncoded ? "%" : "=") + content);
            } catch (NumberFormatException e) {
                // no number: left out
            }
        }
        pieces.forEach((name, all) -> found.put(name, joined(all)));
        return found;
    }

    private static String joined(TreeMap<Integer, String> pieces) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        String set = null;
        boolean isFirst = true;
        for (String piece : pieces.values()) {
            String text = piece.substring(1);
            if (piece.charAt(0) == '%') {
                int second = text.indexOf('\'', text.indexOf('\'') + 1);
                if (isFirst && second > 0) { // utf-8'de'Name
                    set = text.substring(0, text.indexOf('\''));
                    text = text.substring(second + 1);
                }
                byte[] in = text.getBytes(StandardCharsets.UTF_8);
                for (int i = 0; i < in.length; i++) {
                    if (in[i] == '%' && i + 2 < in.length && Codes.hex(in[i + 1]) >= 0 && Codes.hex(in[i + 2]) >= 0) {
                        bytes.write(Codes.hex(in[i + 1]) << 4 | Codes.hex(in[i + 2]));
                        i += 2;
                    } else {
                        bytes.write(in[i]);
                    }
                }
            } else {
                bytes.writeBytes(text.getBytes(StandardCharsets.UTF_8));
            }
            isFirst = false;
        }
        return Codes.text(bytes.toByteArray(), set);
    }
}
