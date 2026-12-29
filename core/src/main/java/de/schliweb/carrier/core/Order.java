package de.schliweb.carrier.core;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * In which order a list of letters is shown. The newest first is the usual one; in the others, what is equal
 * stands newest first as well.
 */
public enum Order {
    NEWEST, OLDEST, SENDER, SUBJECT, LARGEST;

    /** What stands before a subject without belonging to it: an answer is sorted to what it answers. */
    private static final Pattern BEFORE = Pattern.compile("(?i)^(?:\\s*(?:re|aw|antw|fwd?|wg)(?:\\[\\d+\\])?\\s*:)+\\s*");

    /** The one of this name, as it was kept; the usual one if there is none. */
    public static Order of(String name) {
        for (Order one : values()) {
            if (one.name().equalsIgnoreCase(name)) {
                return one;
            }
        }
        return NEWEST;
    }

    /** The subject as it is sorted: without what marks it as an answer or as passed on. */
    static String bare(String subject) {
        return BEFORE.matcher(subject).replaceFirst("").strip();
    }

    /** The sender as it is sorted: the name if there is one, else the address. */
    static String name(String from) {
        String first = from.strip();
        int open = first.indexOf('<');
        String name = open > 0 ? first.substring(0, open) : first.replaceAll("[<>]", "");
        return name.replace("\"", "").strip();
    }

    /**
     * The same letters in this order, in a new list. {@code entry} says which entry a row of the list is about:
     * a list may hold letters of several accounts.
     *
     * @param in the language of whoever reads the list: its letters decide what comes first
     */
    public <T> List<T> sorted(List<T> rows, Function<T, Entry> entry, Locale in) {
        List<T> all = new ArrayList<>(rows);
        Comparator<Entry> newest = Comparator.comparingLong(Entry::arrived).reversed();
        Comparator<Entry> by;
        switch (this) {
            case OLDEST -> by = Comparator.comparingLong(Entry::arrived);
            case LARGEST -> by = Comparator.comparingInt(Entry::size).reversed().thenComparing(newest);
            case SENDER, SUBJECT -> {
                Collator collator = Collator.getInstance(in);
                collator.setStrength(Collator.SECONDARY); // capitals do not count, accents do
                // The keys are made once for each letter: comparing texts anew each time takes much longer.
                java.util.Map<Entry, java.text.CollationKey> keys = new java.util.IdentityHashMap<>();
                for (T row : all) {
                    Entry one = entry.apply(row);
                    keys.put(one, collator.getCollationKey(this == SENDER ? name(one.from()) : bare(one.subject())));
                }
                by = Comparator.comparing((Entry one) -> keys.get(one)).thenComparing(newest);
            }
            default -> by = newest;
        }
        all.sort(Comparator.comparing(entry, by));
        return all;
    }
}
