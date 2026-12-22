package de.schliweb.carrier.core;

import java.net.IDN;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Which addresses a letter may lead to, and whether it says honestly where. */
public final class Links {
    private static final int LONGEST = 4000;
    private static final Pattern IN_TEXT =
            Pattern.compile("\\bhttps?://[^\\s<>\"\\\\^`{|}]+|\\bwww\\.[^\\s<>\"\\\\^`{|}]+", Pattern.CASE_INSENSITIVE);
    private static final Pattern LIKE_A_HOST = Pattern.compile(
            "(?i)^\\s*(?:https?://)?((?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?\\.)+\\p{L}{2,})(?:[/:?#].*)?\\s*$");

    private Links() {}

    /** The address if it is one to open, else empty: no javascript:, no file:, nothing of an app. */
    static String allowed(String address) {
        String clean = address == null ? "" : Clean.text(address).replaceAll("[\\s\\\\]", "");
        String small = clean.toLowerCase(Locale.ROOT);
        if (clean.length() > LONGEST) {
            return "";
        }
        if (small.startsWith("mailto:")) {
            return clean;
        }
        return (small.startsWith("http://") || small.startsWith("https://")) && !host(clean).isEmpty() ? clean : "";
    }

    /** Where it leads, in ASCII: "xn--pypal-4ve.com" gives away what looks like "paypal.com". */
    public static String host(String address) {
        int start = address.indexOf("://");
        if (start < 0) {
            return "";
        }
        int end = start + 3;
        while (end < address.length() && "/?#".indexOf(address.charAt(end)) < 0) {
            end++;
        }
        String host = address.substring(start + 3, end);
        host = host.substring(host.lastIndexOf('@') + 1); // https://bank.de@evil.example
        int colon = host.lastIndexOf(':');
        if (colon >= 0 && !host.endsWith("]")) {
            host = host.substring(0, colon);
        }
        try {
            return IDN.toASCII(host, IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    /** The text names one server, and the link leads to another. */
    public static boolean isMisleading(String text, String link) {
        Matcher named = LIKE_A_HOST.matcher(Clean.text(text));
        if (!named.matches() || !link.toLowerCase(Locale.ROOT).startsWith("http")) {
            return false;
        }
        String shown = bare(host("http://" + named.group(1)));
        String real = bare(host(link));
        return !shown.equals(real) && !real.endsWith("." + shown);
    }

    private static String bare(String host) {
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    private static long count(String text, char what) {
        return text.chars().filter(c -> c == what).count();
    }

    /** Makes the addresses in a plain text links. */
    static List<Block.Run> inText(String text) {
        List<Block.Run> runs = new ArrayList<>();
        Matcher found = IN_TEXT.matcher(text);
        int at = 0;
        while (found.find()) {
            String address = found.group();
            while (!address.isEmpty() && (".,;:!?'*_".indexOf(address.charAt(address.length() - 1)) >= 0
                    || address.endsWith(")") && count(address, ')') > count(address, '(')
                    || address.endsWith("]") && count(address, ']') > count(address, '['))) {
                address = address.substring(0, address.length() - 1);
            }
            String link = allowed(address.regionMatches(true, 0, "www.", 0, 4) ? "https://" + address : address);
            if (link.isEmpty()) {
                continue;
            }
            if (found.start() > at) {
                runs.add(Block.Run.plain(text.substring(at, found.start())));
            }
            runs.add(new Block.Run(address, false, false, false, false, link));
            at = found.start() + address.length();
        }
        if (at < text.length()) {
            runs.add(Block.Run.plain(text.substring(at)));
        }
        return runs;
    }
}
