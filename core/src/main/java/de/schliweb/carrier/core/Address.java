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

    private static void add(List<Address> all, String text, String comment, String inside) {
        // Read only now: an encoded name that holds "<other@address>" stays a name.
        String name = Clean.line(Codes.words(text.strip()));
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

    /** Always with the address: a name can be anything, also somebody else's address. */
    @Override
    public String toString() {
        return name.isEmpty() || name.equalsIgnoreCase(address) ? address
                : address.isEmpty() ? name : name + " <" + address + ">";
    }
}
