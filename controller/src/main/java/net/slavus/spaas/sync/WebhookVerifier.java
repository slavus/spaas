package net.slavus.spaas.sync;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Provjera poziva webhooka prema formatu pošiljatelja. Provjerava se samo prvo zaglavlje koje postoji, redom
 * {@code X-Hub-Signature-256} (GitHub, Gitea: {@code sha256=<hex>} HMAC-SHA256 sirovog tijela),
 * {@code X-Gitea-Signature} (Gitea: isti HMAC, hex bez prefiksa) i {@code X-Gitlab-Token} (GitLab: tajna doslovno).
 * Sve usporedbe su u konstantnom vremenu.
 */
final class WebhookVerifier {

    private static final String PREFIX = "sha256=";

    private WebhookVerifier() {}

    static boolean verify(String secret, byte[] body, String hubSignature256, String giteaSignature,
            String gitlabToken) {
        if (secret == null || secret.isEmpty()) {
            return false;
        }
        byte[] key = secret.getBytes(StandardCharsets.UTF_8);
        if (present(hubSignature256)) {
            return hubSignature256.startsWith(PREFIX)
                    && hmacMatches(key, body, hubSignature256.substring(PREFIX.length()));
        }
        if (present(giteaSignature)) {
            return hmacMatches(key, body, giteaSignature);
        }
        if (present(gitlabToken)) {
            // sažeci jednake duljine: usporedba ne otkriva ni duljinu tajne
            return MessageDigest.isEqual(sha256(key), sha256(gitlabToken.getBytes(StandardCharsets.UTF_8)));
        }
        return false;
    }

    private static boolean present(String header) {
        return header != null && !header.isEmpty();
    }

    private static boolean hmacMatches(byte[] key, byte[] body, String hex) {
        byte[] given;
        try {
            given = HexFormat.of().parseHex(hex.strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(hmac(key, body), given);
    }

    private static byte[] hmac(byte[] key, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 nije dostupan", e);
        }
    }

    private static byte[] sha256(byte[] in) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(in);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 nije dostupan", e);
        }
    }
}
