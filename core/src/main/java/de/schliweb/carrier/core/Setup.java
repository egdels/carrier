package de.schliweb.carrier.core;

import java.io.IOException;
import java.net.IDN;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which servers belong to an address, so that nobody has to know their names. Only the domain of the address
 * is asked: for the description many of them offer under a well-known name, and, if there is none, whether the
 * usual names of servers exist there. Nobody else learns that an account is being set up. What is found is a
 * proposal for the fields; the connection that follows shows whether it is right.
 */
public final class Setup {
    /** More than this is no description of two servers. */
    private static final int LARGEST = 64 << 10;

    private static final Pattern NAME = Pattern.compile("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+");

    /**
     * @param host for reading; never empty
     * @param user the name to log in with
     * @param sendHost for sending; empty if none was found that is encrypted from the first byte on
     * @param isSaid whether the domain has said so itself; otherwise the names are the usual ones, and they exist
     */
    public record Found(String host, int port, String user, String sendHost, int sendPort, boolean isSaid) {}

    /** Whether a name exists. */
    public interface Names {
        boolean has(String host);
    }

    private Setup() {}

    /** The domain of an address in ASCII and small letters, or null if this is no address. */
    static String domain(String address) {
        String exact = address.strip();
        int at = exact.lastIndexOf('@');
        if (at < 1 || at == exact.length() - 1) {
            return null;
        }
        try {
            String domain = IDN.toASCII(exact.substring(at + 1), IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            return NAME.matcher(domain).matches() && domain.length() <= 253 ? domain : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Where a domain describes its servers: first at the host that is there for it, then at the domain itself. */
    public static List<URI> places(String address) {
        String domain = domain(address);
        return domain == null ? List.of()
                : List.of(URI.create("https://autoconfig." + domain + "/mail/config-v1.1.xml"),
                        URI.create("https://" + domain + "/.well-known/autoconfig/mail/config-v1.1.xml"));
    }

    /** The servers for this address, or null if the domain names none and has none of the usual names. */
    public static Found find(String address, Wkd.Web web, Names names) {
        String domain = domain(address);
        if (domain == null) {
            return null;
        }
        for (URI place : places(address)) {
            try {
                byte[] said = web.get(place);
                Found found = said == null || said.length > LARGEST ? null : read(new String(said, StandardCharsets.UTF_8), address.strip());
                if (found != null) {
                    return found;
                }
            } catch (IOException | RuntimeException e) {
                // no such host, no such page, or nothing that can be read: the next one
            }
        }
        String host = usual(domain, names, "imap.", "mail.");
        return host == null ? null : new Found(host, Account.PORT, address.strip(), orEmpty(usual(domain, names, "smtp.", "mail.")),
                Account.Sender.PORT, false);
    }

    private static String usual(String domain, Names names, String... beginnings) {
        for (String beginning : beginnings) {
            if (names.has(beginning + domain)) {
                return beginning + domain;
            }
        }
        return null;
    }

    private static String orEmpty(String text) {
        return text == null ? "" : text;
    }

    /**
     * Reads the description as mail programs have agreed on it. Only servers that are encrypted from the first
     * byte on count: Carrier speaks to no others.
     */
    static Found read(String xml, String address) {
        String plain = xml.replaceAll("(?s)<!--.*?-->", "");
        String[] in = server(plain, "incomingServer", "imap", address);
        if (in == null) {
            return null;
        }
        String[] out = server(plain, "outgoingServer", "smtp", address);
        return new Found(in[0], Integer.parseInt(in[1]), in[2].isEmpty() ? address : in[2], out == null ? "" : out[0],
                out == null ? Account.Sender.PORT : Integer.parseInt(out[1]), true);
    }

    /** Host, port and user name of the first server of this kind that can be used, or null. */
    private static String[] server(String xml, String tag, String type, String address) {
        Matcher blocks = Pattern.compile("(?is)<" + tag + "\\b[^>]*\\btype\\s*=\\s*[\"']" + type + "[\"'][^>]*>(.*?)</" + tag + "\\s*>").matcher(xml);
        while (blocks.find()) {
            String block = blocks.group(1);
            String host = filled(value(block, "hostname"), address).toLowerCase(Locale.ROOT);
            String port = value(block, "port");
            if (!"SSL".equalsIgnoreCase(value(block, "socketType")) || !NAME.matcher(host).matches() || host.length() > 253
                    || !port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535) {
                continue;
            }
            String user = filled(value(block, "username"), address);
            return new String[] {host, port, user.contains("%") || user.chars().anyMatch(c -> c < ' ' || c == 127) ? "" : user};
        }
        return null;
    }

    private static String value(String block, String tag) {
        Matcher one = Pattern.compile("(?is)<" + tag + "\\s*>\\s*([^<]{0,300}?)\\s*</" + tag + "\\s*>").matcher(block);
        return one.find() ? one.group(1).replace("&amp;", "&") : "";
    }

    private static String filled(String text, String address) {
        int at = address.lastIndexOf('@');
        return text.replace("%EMAILADDRESS%", address).replace("%EMAILLOCALPART%", address.substring(0, at))
                .replace("%EMAILDOMAIN%", address.substring(at + 1));
    }

    /** The names as they are: whether the system finds an address for one. */
    public static boolean has(String host) {
        try {
            return Tls.resolver.all(host).length > 0;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** With the web and the names as they are. */
    public static Found find(String address) {
        return find(address, Wkd::get, Setup::has);
    }
}
