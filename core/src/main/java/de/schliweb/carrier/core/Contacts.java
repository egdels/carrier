package de.schliweb.carrier.core;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Whom one may want to write to: taken from the letters that are here, and kept nowhere. Those one has written
 * to come first; anybody can write to one and call himself anything.
 */
public final class Contacts {
    private static final Pattern NAMED = Pattern.compile("([^<>]*)<([^<>\\s]+@[^<>\\s]+)>");
    private static final Pattern MACHINE =
            Pattern.compile("(?i)(?:.*[._+-])?(?:no-?_?reply|do-?not-?reply|bounces?|mailer-daemon|notifications?)(?:[._+-].*)?@.*");

    private static final class Person {
        Address address;
        String folded;
        int written;
        long last;
    }

    private final List<Person> all;

    /** @param own addresses that are left out */
    public Contacts(List<Shelf> shelves, List<String> own) {
        Map<String, Person> people = new HashMap<>();
        for (Shelf shelf : shelves) {
            for (Shelf.Folder folder : shelf.folders()) {
                boolean isSent = folder.role().equals("sent");
                if (folder.role().equals("junk") || folder.role().equals("trash") || folder.role().equals("drafts")) {
                    continue;
                }
                for (Entry entry : shelf.list(folder.number())) {
                    for (Address one : listed(isSent ? entry.to() : entry.from())) {
                        String key = one.address().toLowerCase(Locale.ROOT);
                        if (!Draft.isGood(one) || !isSent && MACHINE.matcher(key).matches()
                                || own.stream().anyMatch(key::equalsIgnoreCase)) {
                            continue;
                        }
                        Person person = people.computeIfAbsent(key, k -> new Person());
                        // The name one has used oneself counts more than the one somebody gives himself.
                        boolean isBetter = person.address == null || person.address.name().isEmpty()
                                || (isSent || person.written == 0) && entry.arrived() > person.last && !one.name().isEmpty();
                        if (isBetter) {
                            person.address = one;
                        }
                        person.written += isSent ? 1 : 0;
                        person.last = Math.max(person.last, entry.arrived());
                    }
                }
            }
        }
        all = new ArrayList<>(people.values());
        all.forEach(one -> one.folded = " " + Folded.of(one.address.name()).replaceAll("[^\\p{L}\\p{N}]+", " ") + " "
                + one.address.address().toLowerCase(Locale.ROOT).replaceFirst("@(.*)", " @$1 $1"));
        all.sort(Comparator.comparingInt((Person one) -> one.written).thenComparingLong(one -> one.last).reversed());
    }

    /** As {@link Digest} has joined them: names with a comma in them are not in quotes there. */
    static List<Address> listed(String joined) {
        List<Address> found = new ArrayList<>();
        Matcher named = NAMED.matcher(joined);
        int end = 0;
        while (named.find()) {
            String name = bare(named.group(1), found);
            found.add(new Address(name, named.group(2)));
            end = named.end();
        }
        bare(joined.substring(end), found);
        return found;
    }

    /** Takes the addresses without a name off the beginning, and gives the rest. */
    private static String bare(String text, List<Address> found) {
        String rest = text.replaceFirst("^\\s*,\\s*", "").strip();
        while (true) {
            int comma = rest.indexOf(", ");
            String first = comma < 0 ? rest : rest.substring(0, comma);
            if (!first.matches("[^\\s<>,]+@[^\\s<>,]+")) {
                return rest;
            }
            found.add(new Address("", first));
            if (comma < 0) {
                return "";
            }
            rest = rest.substring(comma + 2).strip();
        }
    }

    /** Those with a word that begins like each one typed. */
    public List<Address> like(String typed, int most) {
        List<String> words = new ArrayList<>();
        for (String word : Folded.of(typed).strip().split("[\\s\"<>,]+")) {
            if (!word.isEmpty()) {
                words.add(word.indexOf('@') > 0 ? word.replace("@", " @") : word);
            }
        }
        return words.isEmpty() ? List.of() : all.stream()
                .filter(one -> words.stream().allMatch(word -> one.folded.contains(" " + word)))
                .limit(most).map(one -> one.address).toList();
    }
}
