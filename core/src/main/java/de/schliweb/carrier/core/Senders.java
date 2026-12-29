package de.schliweb.carrier.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Which address a letter is written from, where there are several accounts. The address chosen decides about the
 * account: its server sends the letter, it keeps the copy and the draft, and its signature stands below.
 */
public final class Senders {
    private Senders() {}

    /**
     * The addresses to choose from: those of the letter's own account first. An address that two accounts have is
     * there once, for the one that comes first.
     *
     * @param own as it was when the letter was begun
     * @param all the accounts there are now; none but {@code own} where the letter belongs to its account
     */
    public static List<Address> of(Account own, List<Account> all) {
        List<Address> found = new ArrayList<>();
        for (Account one : ordered(own, all)) {
            for (String address : one.sender().addresses()) {
                if (found.stream().noneMatch(other -> other.address().equalsIgnoreCase(address))) {
                    found.add(one.sender().from(address));
                }
            }
        }
        return found;
    }

    /** The account a letter from this address belongs to; its own one if no other has the address. */
    public static Account account(Address from, Account own, List<Account> all) {
        return ordered(own, all).stream().filter(one -> one.sender().isOwn(from.address())).findFirst().orElse(own);
    }

    private static List<Account> ordered(Account own, List<Account> all) {
        List<Account> ordered = new ArrayList<>();
        ordered.add(own);
        all.stream().filter(one -> !one.id().equals(own.id())).forEach(ordered::add);
        ordered.removeIf(one -> one.sender() == null);
        return ordered;
    }

    /**
     * The text with the signature of another account in place of the one before. One that was changed by hand is
     * left alone, and so is all else.
     *
     * @param quoted what stood below the signature when the letter was begun: a new one goes above it
     */
    public static String resigned(String text, String was, String is, String quoted) {
        String old = block(was);
        String fresh = block(is);
        if (old.equals(fresh)) {
            return text;
        }
        if (old.isEmpty()) {
            int at = text.endsWith(quoted) ? text.length() - quoted.length() : text.length();
            return text.substring(0, at) + fresh + text.substring(at);
        }
        int at = text.indexOf(old);
        return at < 0 ? text : text.substring(0, at) + fresh + text.substring(at + old.length());
    }

    /** What stands below the signature in a letter just begun. */
    public static String quoted(String text, String signature) {
        String block = block(signature);
        return text.startsWith(block) ? text.substring(block.length()) : text;
    }

    /** A signature as it is put into a letter; nothing if there is none. */
    static String block(String signature) {
        return signature.isBlank() ? "" : "\n\n-- \n" + signature.strip() + "\n";
    }
}
