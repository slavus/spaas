package net.slavus.spaas.tls;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;

/**
 * Certifikat s lancem i privatni ključ (PEM) iz Caddyjevog storagea. {@code sha256} je sažetak lanca i ključa
 * zajedno (mijenja se pri svakoj obnovi). Ključ ne smije u API, log ni audit: {@link #toString()} ga ne ispisuje,
 * JSON ga preskače ({@code @JsonIgnore}), a zapis se ne koristi kao DTO.
 */
public record CertPair(byte[] chainPem, @JsonIgnore byte[] keyPem, Instant notAfter, String issuer, String sha256) {

    public static CertPair of(byte[] chainPem, byte[] keyPem, Instant notAfter, String issuer) {
        return new CertPair(chainPem, keyPem, notAfter, issuer, Pem.sha256(chainPem, keyPem));
    }

    @Override
    public String toString() {
        return "CertPair[issuer=" + issuer + ", notAfter=" + notAfter + ", sha256=" + sha256 + "]";
    }
}
