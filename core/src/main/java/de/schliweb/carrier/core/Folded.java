package de.schliweb.carrier.core;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Text as the search compares it, as in FindAPage: small letters, no accents, "ß" as "ss"; and where in the
 * original each letter came from.
 */
public final class Folded {
    private static final Pattern TERM = Pattern.compile("[\"„“”]([^\"„“”]+)[\"„“”]?|[^\\s\"„“”]+");

    final String text;
    private final int[] origin;
    private final int length;

    Folded(String original) {
        StringBuilder out = new StringBuilder(original.length());
        int[] map = new int[original.length() + 8];
        for (int i = 0; i < original.length(); i++) {
            int before = out.length();
            fold(original.charAt(i), out);
            if (out.length() > map.length) {
                map = java.util.Arrays.copyOf(map, out.length() * 2);
            }
            for (int k = before; k < out.length(); k++) {
                map[k] = i;
            }
        }
        text = out.toString();
        origin = map;
        length = original.length();
    }

    public static String of(String text) {
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            fold(text.charAt(i), out);
        }
        return out.toString();
    }

    /** The words of a search, and what stands in quotes as one. */
    public static List<String> terms(String search) {
        List<String> terms = new ArrayList<>();
        Matcher found = TERM.matcher(search);
        while (found.find()) {
            String term = of(found.group(1) == null ? found.group() : found.group(1).strip());
            if (!term.isBlank() && !terms.contains(term)) {
                terms.add(term);
            }
        }
        return terms;
    }

    /** Where the terms are in {@code text}: pairs of begin and end, in order, not overlapping. */
    public static List<int[]> places(String text, List<String> terms) {
        List<int[]> all = new ArrayList<>();
        Folded folded = terms.isEmpty() ? null : new Folded(text);
        for (String term : terms) {
            for (int at = folded.text.indexOf(term); at >= 0; at = folded.text.indexOf(term, at + term.length())) {
                int end = at + term.length();
                int last = end < folded.text.length() ? Math.max(folded.origin[end], folded.origin[end - 1] + 1)
                        : folded.length;
                all.add(new int[] {folded.origin[at], last});
            }
        }
        all.sort(java.util.Comparator.comparingInt(place -> place[0]));
        List<int[]> places = new ArrayList<>();
        for (int[] place : all) {
            int[] last = places.isEmpty() ? null : places.get(places.size() - 1);
            if (last != null && place[0] <= last[1]) {
                last[1] = Math.max(last[1], place[1]);
            } else {
                places.add(place);
            }
        }
        return places;
    }

    private static void fold(char c, StringBuilder out) {
        if (c < 0x80) {
            out.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c == 0 || c == '\n' || c == '\t' ? ' ' : c);
            return;
        }
        switch (c) {
            case 'ß', 'ẞ' -> out.append("ss");
            case 'æ', 'Æ' -> out.append("ae");
            case 'œ', 'Œ' -> out.append("oe");
            case 'ø', 'Ø' -> out.append('o');
            case 'ł', 'Ł' -> out.append('l');
            case 'ς' -> out.append('σ');
            case '\u2010', '\u2011' -> out.append('-');
            case '\u00a0', '\u202f' -> out.append(' ');
            case 'ä', 'Ä', 'à', 'á', 'â' -> out.append('a');
            case 'ö', 'Ö', 'ó', 'ô' -> out.append('o');
            case 'ü', 'Ü', 'ú', 'û' -> out.append('u');
            case 'é', 'è', 'ê', 'É' -> out.append('e');
            default -> {
                if (Character.isSurrogate(c)) {
                    out.append(c);
                    return;
                }
                String parts = Normalizer.normalize(String.valueOf(c), Normalizer.Form.NFKD);
                for (int i = 0; i < parts.length(); i++) {
                    if (Character.getType(parts.charAt(i)) != Character.NON_SPACING_MARK) {
                        out.append(Character.toLowerCase(parts.charAt(i)));
                    }
                }
            }
        }
    }
}
