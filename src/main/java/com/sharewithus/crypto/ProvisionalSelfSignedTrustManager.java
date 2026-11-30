package com.sharewithus.crypto;

import javax.net.ssl.X509TrustManager;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;

/**
 * Allows a valid, self-signed certificate to complete TLS so the application
 * can perform its explicit user-ID-to-fingerprint pin check before any payload
 * is accepted or sent.
 */
public final class ProvisionalSelfSignedTrustManager implements X509TrustManager {

    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        validate(chain);
    }

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType)
            throws CertificateException {
        validate(chain);
    }

    @Override
    public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
    }

    private static void validate(X509Certificate[] chain) throws CertificateException {
        if (chain == null || chain.length != 1) {
            throw new CertificateException("Expected one self-signed peer certificate");
        }
        X509Certificate certificate = chain[0];
        certificate.checkValidity();
        if (!certificate.getSubjectX500Principal().equals(certificate.getIssuerX500Principal())) {
            throw new CertificateException("Peer certificate is not self-signed");
        }
        try {
            certificate.verify(certificate.getPublicKey());
        } catch (Exception e) {
            throw new CertificateException("Peer certificate has an invalid self-signature", e);
        }
    }
}
