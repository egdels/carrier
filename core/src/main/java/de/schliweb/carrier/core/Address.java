package de.schliweb.carrier.core;

import java.util.ArrayList;
import java.util.List;

/** A name and an address, either of which may be empty. */
public record Address(String name, String address) {
    private static final int MOST = 500;

    /** The addresses of a header such as From or To. */
    static List<Address> list(String header) {
        List<Address> all = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        StringBuilder comment = new StringBuilder();
        String inside = null;
        int depth = 0;
        for (int i = 0; i <= header.length() && all.size() < MOST; i++) {
            char c = i < header.length() ? header.charAt(i) : ',';
            if (depth > 0 && i < header.length()) {
                if (c == '\\' && i + 1 < header.length()) {
                    comment.append(header.charAt(++i));
                } else {
                    depth += c == '(' ? 1 : c == ')' ? -1 : 0;
                    if (depth > 0) {
                        comment.append(c);
                    }
                }
            } else if (c == '=' && header.startsWith("=?", i) && word(header, i) > 0) {
                int end = word(header, i); // as one: some forget that no "," may stand in there
                text.append(header, i, end);
                i = end - 1;
            } else if (c == '(') {
                depth++;
            } else if (c == '"') {
                for (i++; i < header.length() && header.charAt(i) != '"'; i++) {
                    if (header.charAt(i) == '\\' && i + 1 < header.length()) {
                        i++;
                    }
                    text.append(header.charAt(i));
                }
            } else if (c == '<') {
                int end = header.indexOf('>', i);
                end = end < 0 ? header.length() : end;
                inside = header.substring(i + 1, end);
                i = end;
            } else if (c == ':' && inside == null && text.indexOf("@") < 0) {
                text.setLength(0); // the name of a group
            } else if (c == ',' || c == ';') {
                add(all, text.toString(), comment.toString(), inside);
                text.setLength(0);
                comment.setLength(0);
                inside = null;
                depth = 0;
            } else {
                text.append(c);
            }
        }
        return all;
    }

    private static final java.util.regex.Pattern WORD = java.util.regex.Pattern.compile("=\\?[^?\\s]{1,80}\\?[BbQq]\\?[^?\\s]{0,1000}\\?=");
    private static final int LONGEST_WORD = 1087;

    /** Where the encoded word that begins there ends, or -1. */
    private static int word(String header, int at) {
        // Only as much as such a word can be long: Android copies all a matcher is given, and a header may have thousands of them.
        java.util.regex.Matcher found = WORD.matcher(header.substring(at, Math.min(header.length(), at + LONGEST_WORD)));
        return found.lookingAt() ? at + found.end() : -1;
    }

    /**
     * What a person has written into a field is not to be guessed at as a header is: whoever is left out does not
     * get the letter, and nobody notices.
     *
     * @return the piece in which a comma or something else is missing, or empty if all is well
     */
    static String unclear(String written) {
        int start = 0;
        boolean isQuoted = false;
        int depth = 0;
        int count = 0;
        boolean isInside = false;
        boolean isOver = false;
        boolean hasAt = false;
        for (int i = 0; i <= written.length(); i++) {
            char c = i < written.length() ? written.charAt(i) : ',';
            boolean isEnd = i == written.length();
            boolean isBad = false;
            if (isEnd && (isQuoted || depth > 0 || isInside)) {
                isBad = true;
            } else if (isQuoted) {
                i += c == '\\' ? 1 : 0;
                isQuoted = c != '"';
            } else if (depth > 0) {
                depth += c == '(' ? 1 : c == ')' ? -1 : 0;
                isBad = c == '@'; // rather an address than a remark
            } else if (isInside) {
                isInside = c != '>';
                isOver = c == '>';
                isBad = c == ',' || c == ';' || c == '<';
            } else if (c == ',' || c == ';') {
                isBad = ++count > MOST && !written.substring(start, i).isBlank();
                start = i + 1;
                isOver = false;
                hasAt = false;
            } else if (c == '(') {
                depth++;
            } else if (c == '<') {
                isBad = isOver || hasAt;
                isInside = true;
            } else if (c == '"') {
                isBad = isOver;
                isQuoted = true;
            } else {
                isBad = isOver && c != ' ' || c == '>';
                hasAt |= c == '@';
            }
            if (isBad) {
                int end = written.indexOf(',', i);
                end = end < 0 ? written.length() : end;
                return written.substring(Math.min(start, end), end).strip() + (count > MOST ? " …" : "");
            }
        }
        return "";
    }

    /** In signs of Java. Longer names are cut, so that the address after them is always shown. */
    static final int LONGEST_NAME = 100;

    private static void add(List<Address> all, String text, String comment, String inside) {
        // Read only now: an encoded name that holds "<other@address>" stays a name.
        String name = Clean.line(Codes.words(text.strip()));
        if (inside != null && name.length() > LONGEST_NAME) {
            // Nobody is called that; it is there to push the address out of sight.
            name = name.substring(0, name.offsetByCodePoints(0, name.codePointCount(0, LONGEST_NAME) - 1)) + "…";
        }
        if (inside != null) {
            all.add(new Address(name, Clean.line(inside)));
        } else if (name.contains("@")) {
            all.add(new Address(Clean.line(Codes.words(comment)), name));
        } else if (!name.isEmpty()) {
            all.add(new Address(name, ""));
        }
    }

    /** For a list, where there is room for one of the two only. */
    public String shortly() {
        return name.isEmpty() ? address : name;
    }

    /**
     * Always with the address: a name can be anything, also somebody else's address. One that holds an address
     * or its brackets only serves to be taken for the sender, also by whoever reads this line again: it is left out.
     */
    @Override
    public String toString() {
        String shown = plain(address);
        boolean isOdd = name.indexOf('@') >= 0 || name.indexOf('<') >= 0 || name.indexOf('>') >= 0;
        return name.isEmpty() || name.equalsIgnoreCase(address) || isOdd && !address.isEmpty() ? shown
                : address.isEmpty() ? name : name + " <" + shown + ">";
    }

    /**
     * The address as it is shown. A server's name with letters of another writing than the Latin one, or of
     * two at once, can look exactly like a known one: it is shown the way the net spells it, with "xn--".
     * So is one with Latin letters no language of Europe writes, such as those for sounds: "\u0251" is not "a".
     * Names with umlauts and the like stay as they are.
     */
    static String plain(String address) {
        int at = address.lastIndexOf('@');
        String host = address.substring(at + 1);
        if (at < 0 || host.chars().allMatch(c -> c < 128)) {
            return address;
        }
        boolean isLatin = host.codePoints().allMatch(c -> {
            // Latin-1 and Latin Extended-A: what the languages of Europe are written with.
            return c < 128 || c >= 0xC0 && c <= 0x17F && c != 0xD7 && c != 0xF7;
        });
        if (isLatin) {
            return address;
        }
        try {
            return address.substring(0, at + 1) + Hosts.ascii(host, 0);
        } catch (IllegalArgumentException e) {
            return address;
        }
    }
}
