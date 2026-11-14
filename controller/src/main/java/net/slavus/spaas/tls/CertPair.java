package net.slavus.spaas.tls;

import java.time.Instant;

/**
 * Certifikat s lancem i privatni ključ (PEM) iz Caddyjevog storagea. {@code sha256} je sažetak lanca i ključa
 * zajedno (mijenja se pri svakoj obnovi). {@link #toString()} ne ispisuje ključ.
 */
public record CertPair(byte[] chainPem, byte[] keyPem, Instant notAfter, String issuer, String sha256) {

    public static CertPair of(byte[] chainPem, byte[] keyPem, Instant notAfter, String issuer) {
        return new CertPair(chainPem, keyPem, notAfter, issuer, Pem.sha256(chainPem, keyPem));
    }

    @Override
    public String toString() {
        return "CertPair[issuer=" + issuer + ", notAfter=" + notAfter + ", sha256=" + sha256 + "]";
    }
}
