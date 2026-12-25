package com.github.ozanaaslan.ts3jbridge.shadow;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.function.Consumer;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/** A certificate that nobody has signed is remembered at the first visit; if it changes later, the connection is refused. */
final class Trust extends X509ExtendedTrustManager {

    /** What is remembered for a server whose certificate the system itself trusts. */
    static final String SIGNED = "signed";

    private final X509ExtendedTrustManager system;
    private final String known;
    private final Consumer<String> seen;

    private Trust(X509ExtendedTrustManager system, String known, Consumer<String> seen) {
        this.system = system;
        this.known = known;
        this.seen = seen;
    }

    /**
     * @param known fingerprint from last time, or empty
     * @param seen gets the one of now
     */
    static SSLContext context(String known, Consumer<String> seen) throws GeneralSecurityException {
        TrustManagerFactory usual = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        usual.init((KeyStore) null);
        X509ExtendedTrustManager system = null;
        for (TrustManager t : usual.getTrustManagers()) {
            if (t instanceof X509ExtendedTrustManager x) {
                system = x;
            }
        }
        SSLContext c = SSLContext.getInstance("TLS");
        c.init(null, new TrustManager[] {new Trust(system, known, seen)}, null);
        return c;
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine) throws CertificateException {
        try {
            if (system != null) {
                system.checkServerTrusted(chain, type, engine); // with the name of the server
                seen.accept(SIGNED);
                return;
            }
        } catch (CertificateException e) {
            // one of its own
        }
        String shown = Identity.hash(chain[0].getEncoded());
        seen.accept(shown);
        if (!known.isEmpty() && !known.equals(shown)) {
            throw new CertificateException("Not the certificate from last time");
        }
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type, Socket s) throws CertificateException {
        throw new CertificateException("Not used");
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
        throw new CertificateException("Not used");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type, Socket s) throws CertificateException {
        throw new CertificateException("Not used");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine) throws CertificateException {
        throw new CertificateException("Not used");
    }

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
        throw new CertificateException("Not used");
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }
}
