package de.schliweb.carrier.core;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * Connections that are encrypted from the first byte on; there are no others. A certificate is good if an
 * authority Java knows vouches for it and for the server's name, or if it is the very one the user has
 * accepted. Then no other one is, not even one from an authority.
 */
public final class Tls {
    /**
     * Whom to believe; null, as always outside the tests, means those the system believes. A test
     * cannot say it another way that Android heeds as well.
     */
    static volatile KeyStore authorities;

    private Tls() {}

    /** Nobody Java knows vouches for the server. The user may know it by its fingerprint. */
    public static final class Unknown extends IOException {
        private static final long serialVersionUID = 1L;
        private final String fingerprint;
        private final String subject;
        private final String issuer;
        private final String until;
        private final boolean isChanged;
        private final ArrayList<String> names;

        Unknown(X509Certificate certificate, boolean isChanged, List<String> names, Throwable cause) {
            super("unknown certificate", cause);
            this.fingerprint = Tls.fingerprint(certificate);
            this.subject = Clean.line(certificate.getSubjectX500Principal().getName());
            this.issuer = Clean.line(certificate.getIssuerX500Principal().getName());
            this.until = certificate.getNotAfter().toInstant().toString().substring(0, 10);
            this.isChanged = isChanged;
            this.names = new ArrayList<>(names);
        }

        /** SHA-256 in hexadecimal, as {@code openssl x509 -fingerprint -sha256} shows it. */
        public String fingerprint() {
            return fingerprint;
        }

        public String subject() {
            return subject;
        }

        public String issuer() {
            return issuer;
        }

        public String until() {
            return until;
        }

        /** Another one was accepted before. */
        public boolean isChanged() {
            return isChanged;
        }

        /**
         * Not empty if an authority does vouch for the certificate, but for these servers and not for the one
         * asked for. Then there is nothing to accept: the name is wrong, or somebody is in between.
         */
        public List<String> names() {
            return List.copyOf(names);
        }

        /** The one of {@link #names} that is likely meant by {@code host}: below it, or right above it; else empty. */
        public String likely(String host) {
            String own = host.toLowerCase(Locale.ROOT);
            // Not one beside it: with "me.dyndns.example", the neighbour is somebody else.
            return names.stream().filter(name -> !name.startsWith("*") && (name.endsWith("." + own)
                            || name.contains(".") && own.endsWith("." + name)))
                    .min(Comparator.comparingInt((String name) -> name.startsWith("mail.") ? 0 : name.startsWith("imap.") ? 1 : 2))
                    .orElse("");
        }
    }

    static String fingerprint(X509Certificate certificate) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            return HexFormat.ofDelimiter(":").withUpperCase().formatHex(hash);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * What BSI TR-02102-2 names: AES-GCM for TLS 1.3, and for TLS 1.2 the same with ECDHE. Every server of
     * TLS 1.3 has to know the second one, so nobody is shut out by leaving ChaCha20 away.
     */
    private static final List<String> SUITES = List.of("TLS_AES_256_GCM_SHA384", "TLS_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256");

    /** Says where a name leads. The tests have their own. */
    interface Resolver {
        java.net.InetAddress[] all(String host) throws IOException;
    }

    static volatile Resolver resolver = java.net.InetAddress::getAllByName;
    private static final int MOST_ADDRESSES = 6;

    /**
     * A name may lead to several addresses, and not every one of them need be reachable from here: where IPv6
     * is set up but leads nowhere, the first one is of no use. So one after the other, each with its share of
     * the time, at least five seconds.
     */
    private static Socket reach(String host, int port, int timeout, java.util.function.Consumer<Socket> below) throws IOException {
        java.net.InetAddress[] all = resolver.all(host);
        int count = Math.min(all.length, MOST_ADDRESSES);
        IOException first = null;
        for (int i = 0; i < count; i++) {
            Socket plain = new Socket();
            below.accept(plain);
            try {
                plain.connect(new InetSocketAddress(all[i], port), Math.max(timeout / count, Math.min(timeout, 5_000)));
                return plain;
            } catch (IOException e) {
                plain.close();
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        throw first != null ? first : new java.net.UnknownHostException(host);
    }

    /** @param pin the fingerprint of the certificate the user has accepted, or empty */
    static SSLSocket connect(String host, int port, String pin, int timeout) throws IOException {
        return connect(host, port, pin, timeout, below -> { });
    }

    /**
     * @param below is given the connection underneath, before anything is said: closing that one ends
     *     at once whatever waits, also a write that the encrypted one would wait for
     */
    static SSLSocket connect(String host, int port, String pin, int timeout, java.util.function.Consumer<Socket> below)
            throws IOException {
        Trust trust = new Trust(pin);
        SSLContext context;
        try {
            context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {trust}, null);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
        Socket plain = reach(host, port, timeout, below);
        try {
            plain.setSoTimeout(timeout);
            plain.setTcpNoDelay(true);
            plain.setKeepAlive(true);
            SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket(plain, host, port, true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {"TLSv1.3", "TLSv1.2"});
            parameters.setEndpointIdentificationAlgorithm("HTTPS"); // the name has to be right
            // With TLS 1.2 only what keeps earlier letters secret if the server's key gets out later, and no CBC.
            java.util.Set<String> offered = java.util.Set.of(socket.getSupportedCipherSuites());
            String[] good = SUITES.stream().filter(offered::contains).toArray(String[]::new);
            if (good.length == 0) {
                throw new IOException("this system knows none of the ways to encrypt that are good enough"); // not: then any
            }
            parameters.setCipherSuites(good);
            socket.setSSLParameters(parameters);
            try {
                socket.startHandshake();
            } catch (SSLException e) {
                if (trust.refused != null) {
                    throw new Unknown(trust.refused, !pin.isEmpty(), trust.names, e);
                }
                throw e;
            }
            return socket;
        } catch (IOException | RuntimeException e) {
            plain.close();
            throw e;
        }
    }

    private static final class Trust extends X509ExtendedTrustManager {
        private final String pin;
        private final X509ExtendedTrustManager system;
        private X509Certificate refused;
        private List<String> names = List.of();

        Trust(String pin) {
            this.pin = pin.toUpperCase(Locale.ROOT);
            try {
                TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                factory.init(authorities);
                system = (X509ExtendedTrustManager) factory.getTrustManagers()[0];
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket) throws CertificateException {
            if (!pin.isEmpty()) {
                if (!fingerprint(chain[0]).equals(pin)) {
                    refused = chain[0];
                    throw new CertificateException("another certificate than the accepted one");
                }
                return;
            }
            try {
                system.checkServerTrusted(chain, type, socket);
            } catch (CertificateException e) {
                refused = chain[0];
                names = isGoodElsewhere(chain, type) ? names(chain[0]) : List.of();
                throw e;
            }
        }

        /** Whether only the name is wrong. */
        private boolean isGoodElsewhere(X509Certificate[] chain, String type) {
            try {
                system.checkServerTrusted(chain, type);
                return true;
            } catch (CertificateException e) {
                return false;
            }
        }

        private static List<String> names(X509Certificate certificate) throws CertificateException {
            List<String> names = new ArrayList<>();
            var all = certificate.getSubjectAlternativeNames();
            for (List<?> one : all == null ? List.<List<?>>of() : all) {
                if (one.get(0).equals(2) && names.size() < 100) { // 2: a DNS name
                    names.add(Clean.line(one.get(1).toString()).toLowerCase(Locale.ROOT));
                }
            }
            return names;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine) throws CertificateException {
            throw new CertificateException("not used");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
            throw new CertificateException("not used");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket) throws CertificateException {
            throw new CertificateException("not used");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine) throws CertificateException {
            throw new CertificateException("not used");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
            throw new CertificateException("not used");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return system.getAcceptedIssuers();
        }
    }
}
