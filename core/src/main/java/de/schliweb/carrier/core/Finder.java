package de.schliweb.carrier.core;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Finds several words in one go: a table of their first two bytes, and only there the rest is compared. */
final class Finder {
    static final int MOST = 64;

    private final byte[][] words;
    private final byte[] first = new byte[1 << 16];
    private final int[] following;
    private long singles;

    Finder(List<String> terms) {
        words = terms.stream().limit(MOST).map(t -> t.getBytes(StandardCharsets.UTF_8)).toArray(byte[][]::new);
        following = new int[words.length];
        for (int i = 0; i < words.length; i++) {
            if (words[i].length > 1) {
                int key = (words[i][0] & 255) << 8 | words[i][1] & 255;
                following[i] = first[key];
                first[key] = (byte) (i + 1);
            } else {
                singles |= 1L << i;
            }
        }
    }

    /** Whether every word is in this part of the text. */
    boolean hasAll(byte[] text, int from, int to) {
        long missing = words.length == 64 ? -1L : (1L << words.length) - 1;
        if (singles == 0) { // nearly always, and much faster
            for (int i = from; i + 1 < to; i++) {
                int k = first[(text[i] & 255) << 8 | text[i + 1] & 255];
                if (k != 0) {
                    missing = without(missing, k, text, i, to);
                    if (missing == 0) {
                        return true;
                    }
                }
            }
            return false;
        }
        for (int i = from; i < to; i++) {
            if ((missing & singles) != 0) {
                for (int k = 0; k < words.length; k++) {
                    if (words[k].length == 1 && words[k][0] == text[i]) {
                        missing &= ~(1L << k);
                    }
                }
            }
            if (i + 1 < to) {
                missing = without(missing, first[(text[i] & 255) << 8 | text[i + 1] & 255], text, i, to);
            }
            if (missing == 0) {
                return true;
            }
        }
        return missing == 0;
    }

    private long without(long missing, int candidate, byte[] text, int at, int to) {
        long left = missing;
        for (int k = candidate; k != 0; k = following[k - 1]) {
            if (at + words[k - 1].length <= to && matches(text, at, words[k - 1])) {
                left &= ~(1L << k - 1);
            }
        }
        return left;
    }

    private static boolean matches(byte[] text, int at, byte[] word) {
        for (int i = 2; i < word.length; i++) {
            if (text[at + i] != word[i]) {
                return false;
            }
        }
        return true;
    }
}
