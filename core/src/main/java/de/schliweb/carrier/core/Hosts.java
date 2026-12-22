package de.schliweb.carrier.core;

import java.net.IDN;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Names of servers in ASCII. Java follows the rules of 2003, by which "straße.example" is "strasse.example";
 * since 2010 these are two names, which may belong to two people (RFC 5891).
 */
final class Hosts {
    private static final String NOW_ALLOWED = "\u00df\u03c2\u200c\u200d";

    private Hosts() {}

    /** @throws IllegalArgumentException if that cannot be a name */
    static String ascii(String host, int flags) {
        String small = host.replace('\u1e9e', '\u00df');
        if (small.chars().noneMatch(c -> NOW_ALLOWED.indexOf(c) >= 0)) {
            return IDN.toASCII(host, flags);
        }
        List<String> labels = new ArrayList<>();
        for (String label : small.split("[.\u3002\uff0e\uff61]", -1)) {
            String plain = label.replaceAll("[\u200c\u200d]", "").replace("\u00df", "ss").replace('\u03c2', '\u03c3');
            String usual = IDN.toASCII(plain, flags); // checks all other signs
            if (label.chars().noneMatch(c -> NOW_ALLOWED.indexOf(c) >= 0)) {
                labels.add(usual);
                continue;
            }
            String coded = "xn--" + punycode(Normalizer.normalize(label.toLowerCase(Locale.ROOT), Normalizer.Form.NFKC));
            if (coded.length() > 63) {
                throw new IllegalArgumentException("too long");
            }
            labels.add(coded);
        }
        return String.join(".", labels);
    }

    /** RFC 3492. */
    static String punycode(String label) {
        int[] signs = label.codePoints().toArray();
        StringBuilder out = new StringBuilder();
        for (int sign : signs) {
            if (sign < 128) {
                out.append((char) sign);
            }
        }
        int basic = out.length();
        int done = basic;
        if (basic > 0) {
            out.append('-');
        }
        int n = 128;
        int delta = 0;
        int bias = 72;
        while (done < signs.length) {
            int least = Integer.MAX_VALUE;
            for (int sign : signs) {
                least = sign >= n ? Math.min(least, sign) : least;
            }
            delta = Math.addExact(delta, Math.multiplyExact(least - n, done + 1));
            n = least;
            for (int sign : signs) {
                delta += sign < n ? 1 : 0;
                if (sign == n) {
                    int q = delta;
                    for (int k = 36;; k += 36) {
                        int t = Math.max(1, Math.min(26, k - bias));
                        if (q < t) {
                            break;
                        }
                        out.append(digit(t + (q - t) % (36 - t)));
                        q = (q - t) / (36 - t);
                    }
                    out.append(digit(q));
                    delta = done == basic ? delta / 700 : delta / 2;
                    delta += delta / (done + 1);
                    int k = 0;
                    for (; delta > 455; k += 36) {
                        delta /= 35;
                    }
                    bias = k + 36 * delta / (delta + 38);
                    delta = 0;
                    done++;
                }
            }
            delta++;
            n++;
        }
        return out.toString();
    }

    private static char digit(int value) {
        return (char) (value < 26 ? 'a' + value : '0' + value - 26);
    }
}
