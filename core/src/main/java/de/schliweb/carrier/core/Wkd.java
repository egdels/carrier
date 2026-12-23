package de.schliweb.carrier.core;

import java.io.IOException;
import java.io.InputStream;
import java.net.IDN;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Locale;

/**
 * Where the domain of an address offers the public key for it: the OpenPGP Web Key Directory. Whoever runs the
 * domain says there which key belongs to an address of theirs, over a connection the domain's certificate
 * vouches for. It is asked only for an address somebody is about to write to, never because a letter says so.
 */
public final class Wkd {
    /** More than this is no key for one address. */
    public static final int LARGEST = 256 << 10;
    private static final int PATIENCE = 6000;
    private static final String LETTERS = "ybndrfg8ejkmcpqxot1uwisza345h769";

    /** Fetches what is at an address of the web. */
    public interface Web {
        /** What is there; null if nothing is. Fails with {@link UnknownHostException} if there is no such host. */
        byte[] get(URI where) throws IOException;
    }

    private Wkd() {}

    /** Where the key for this address is looked for: first at the host that is there for keys, then at the domain itself. */
    public static List<URI> places(String address) {
        String exact = address.strip();
        int at = exact.lastIndexOf('@');
        if (at < 1 || at == exact.length() - 1) {
            return List.of();
        }
        String name = exact.substring(0, at);
        String domain;
        try {
            domain = IDN.toASCII(exact.substring(at + 1), IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        if (!domain.matches("[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+") || domain.length() > 253
                || name.chars().anyMatch(c -> c <= ' ' || c == 127)) {
            return List.of();
        }
        String hashed = hashed(name);
        String asked = "?l=" + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        return List.of(URI.create("https://openpgpkey." + domain + "/.well-known/openpgpkey/" + domain + "/hu/" + hashed + asked),
                URI.create("https://" + domain + "/.well-known/openpgpkey/hu/" + hashed + asked));
    }

    /** The name before the at sign as the directory files it: its small letters, hashed, in letters and digits. */
    static String hashed(String name) {
        StringBuilder small = new StringBuilder();
        name.chars().forEach(c -> small.append((char) (c >= 'A' && c <= 'Z' ? c + 32 : c)));
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-1").digest(small.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        StringBuilder all = new StringBuilder();
        int bits = 0;
        int count = 0;
        for (byte one : hash) {
            bits = bits << 8 | one & 0xFF;
            count += 8;
            while (count >= 5) {
                all.append(LETTERS.charAt(bits >> count - 5 & 31));
                count -= 5;
            }
        }
        return all.toString();
    }

    /**
     * What the domain offers as the key for this address; null if it offers none. The domain itself is asked
     * only if there is no host for keys: if there is one, what it says counts, also when it says nothing.
     */
    public static byte[] find(String address, Web web) throws IOException {
        List<URI> places = places(address);
        if (places.isEmpty()) {
            return null;
        }
        try {
            return web.get(places.get(0));
        } catch (UnknownHostException e) {
            return web.get(places.get(1));
        }
    }

    /** The web as it is: only with a certificate the system trusts for that name, nowhere else than asked, not for long. */
    public static byte[] get(URI where) throws IOException {
        if (!"https".equals(where.getScheme())) {
            throw new IOException("not https");
        }
        javax.net.ssl.HttpsURLConnection asked = (javax.net.ssl.HttpsURLConnection) where.toURL().openConnection(java.net.Proxy.NO_PROXY);
        try {
            asked.setInstanceFollowRedirects(false); // what is somewhere else is not what this domain says
            asked.setConnectTimeout(PATIENCE);
            asked.setReadTimeout(PATIENCE);
            asked.setUseCaches(false);
            asked.setRequestProperty("User-Agent", "Carrier");
            asked.setRequestProperty("Accept", "application/octet-stream");
            if (asked.getResponseCode() != 200) {
                return null;
            }
            try (InputStream in = asked.getInputStream()) {
                byte[] all = in.readNBytes(LARGEST + 1);
                if (all.length > LARGEST) {
                    throw new IOException("too large");
                }
                return all.length == 0 ? null : all;
            }
        } finally {
            asked.disconnect();
        }
    }
}
