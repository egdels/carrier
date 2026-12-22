package de.schliweb.carrier.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import org.junit.Test;

/** With TLS 1.2 only what keeps earlier letters secret and has no CBC is spoken; a server that knows nothing else is left. */
public class SuitesTest {
    /** A server of TLS 1.2 that offers only the suites whose names hold the given word; answers one caller. */
    private static SSLServerSocket server(String word) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(Post.store(), "geheim".toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        SSLServerSocket server = (SSLServerSocket) context.getServerSocketFactory().createServerSocket(0, 5, Post.here());
        server.setEnabledProtocols(new String[] {"TLSv1.2"});
        String[] offered = Arrays.stream(server.getSupportedCipherSuites())
                .filter(one -> one.startsWith("TLS_ECDHE_ECDSA_") && one.contains(word)).toArray(String[]::new);
        assertTrue("the platform knows such suites", offered.length > 0);
        server.setEnabledCipherSuites(offered);
        Thread answering = new Thread(() -> {
            try (SSLSocket one = (SSLSocket) server.accept()) {
                one.startHandshake();
                one.getInputStream().read();
            } catch (IOException e) {
                // the caller has left, as it should where nothing good is offered
            }
        }, "suites");
        answering.setDaemon(true);
        answering.start();
        return server;
    }

    private static String pin() throws Exception {
        return Tls.fingerprint((X509Certificate) Post.store().getCertificate("post"));
    }

    @Test
    public void aServerThatOnlyKnowsCbcIsLeft() throws Exception {
        try (SSLServerSocket server = server("_CBC_")) {
            try (SSLSocket socket = Tls.connect("localhost", server.getLocalPort(), pin(), 5000)) {
                fail("spoken with " + socket.getSession().getCipherSuite());
            } catch (IOException e) {
                // nothing in common
            }
        }
    }

    @Test
    public void withGcmItIsSpokenTo() throws Exception {
        try (SSLServerSocket server = server("_GCM_"); SSLSocket socket = Tls.connect("localhost", server.getLocalPort(), pin(), 5000)) {
            assertEquals("TLSv1.2", socket.getSession().getProtocol());
            assertTrue(socket.getSession().getCipherSuite(), socket.getSession().getCipherSuite().contains("_GCM_"));
        }
    }
}
