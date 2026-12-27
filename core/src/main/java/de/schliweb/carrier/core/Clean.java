package de.schliweb.carrier.core;

/** Takes out of a text what is not shown but changes how the rest looks. */
public final class Clean {
    private Clean() {}

    /** One line: for names, subjects, addresses. */
    public static String line(String text) {
        String clean = text(text);
        StringBuilder out = new StringBuilder(clean.length());
        boolean space = false;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            // Every kind of space counts as one: a row of wide ones would push what follows out of sight.
            if (c == ' ' || c == '\n' || c == '\t' || Character.isSpaceChar(c)) {
                space = out.length() > 0;
            } else {
                if (space) {
                    out.append(' ');
                    space = false;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * Without control characters, signs that turn the direction of writing around, and signs that
     * cannot be seen: "exe.tiB" must not look like "Bit.exe". Joiners stay, some writings and emoji
     * need them. Lines end with \n.
     */
    public static String text(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                if (i + 1 >= text.length() || text.charAt(i + 1) != '\n') {
                    out.append('\n');
                }
            } else if (c == '\u2028' || c == '\u2029' || c == '\u0085') {
                out.append('\n');
            } else if (c == '\n' || c == '\t' || !isUnseen(c)) {
                if (Character.isSurrogate(c)) {
                    if (Character.isHighSurrogate(c) && i + 1 < text.length()
                            && Character.isLowSurrogate(text.charAt(i + 1))) {
                        int whole = Character.toCodePoint(c, text.charAt(++i));
                        // U+E0000 and on: tags, a second text nobody sees; and signs for music and shorthand that
                        // only say how others are to be drawn
                        if ((whole < 0xE0000 || whole > 0xE0FFF) && (whole < 0x1D173 || whole > 0x1D17A)
                                && (whole < 0x1BCA0 || whole > 0x1BCA3)) {
                            out.appendCodePoint(whole);
                        }
                    } else {
                        out.append('\uFFFD');
                    }
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    private static boolean isUnseen(char c) {
        return c < 0x20
                || c >= 0x7F && c < 0xA0
                || c == 0xAD
                || c == 0x034F
                || c == 0x17B4 || c == 0x17B5
                || c >= 0x180B && c <= 0x180D || c == 0x180F
                || c >= 0xFE00 && c <= 0xFE0D // not the two after them: they say whether a sign is drawn as an emoji
                || c == 0x061C
                || c == 0x180E
                || c == 0x115F || c == 0x1160 || c == 0x3164 || c == 0xFFA0 // nothing, as wide as a sign
                || c == 0x2800
                || c == 0x200B
                || c == 0x200E
                || c == 0x200F
                || c >= 0x202A && c <= 0x202E
                || c >= 0x2060 && c <= 0x206F
                || c == 0xFEFF
                || c >= 0xFFF0 && c <= 0xFFFB
                || c >= 0xFFFE;
    }

    /** A name for a file on this computer: no folder, nothing a system does not take, not hidden. */
    public static String fileName(String name) {
        StringBuilder out = new StringBuilder();
        for (char c : line(name).toCharArray()) {
            out.append("\\/:*?\"<>|".indexOf(c) >= 0 ? '_' : c);
        }
        String clean = out.toString().strip();
        while (clean.startsWith(".")) {
            clean = clean.substring(1).strip();
        }
        while (clean.endsWith(".") || clean.endsWith(" ")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        if (clean.length() > 150) { // the end says what it is, so it stays
            int dot = clean.lastIndexOf('.');
            String end = dot > 0 && clean.length() - dot <= 12 ? clean.substring(dot) : "";
            int cut = 150 - end.length();
            if (Character.isHighSurrogate(clean.charAt(cut - 1))) {
                cut--;
            }
            clean = clean.substring(0, cut).strip() + end;
        }
        // Devices on Windows, which also takes the small raised digits for digits and ignores spaces at the end.
        String first = (clean.contains(".") ? clean.substring(0, clean.indexOf('.')) : clean).strip();
        if (first.matches("(?i)con|prn|aux|nul|conin\\$|conout\\$|(com|lpt)[0-9\u00b9\u00b2\u00b3]")) {
            clean = "_" + clean;
        }
        return clean.isEmpty() ? "attachment" : clean;
    }
}
