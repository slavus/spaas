package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

class WebhookVerifierTest {

    static final String SECRET = "tajna-za-webhook-1234567890abcdef";
    static final byte[] BODY = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);

    static String hmacHex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void githubSignature() {
        String sig = "sha256=" + hmacHex(SECRET, BODY);
        assertTrue(WebhookVerifier.verify(SECRET, BODY, sig, null, null));
        assertTrue(WebhookVerifier.verify(SECRET, BODY, sig.toUpperCase().replace("SHA256=", "sha256="), null, null));
        assertFalse(WebhookVerifier.verify("druga", BODY, sig, null, null));
        assertFalse(WebhookVerifier.verify(SECRET, "{}".getBytes(StandardCharsets.UTF_8), sig, null, null));
        // bez prefiksa, krivi algoritam, skraćen ili neispravan hex
        assertFalse(WebhookVerifier.verify(SECRET, BODY, hmacHex(SECRET, BODY), null, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, "sha1=" + hmacHex(SECRET, BODY), null, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, sig.substring(0, sig.length() - 2), null, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, "sha256=zz" + sig.substring(9), null, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, "sha256=", null, null));
    }

    @Test
    void giteaSignature() {
        String sig = hmacHex(SECRET, BODY);
        assertTrue(WebhookVerifier.verify(SECRET, BODY, null, sig, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, hmacHex("druga", BODY), null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, "sha256=" + sig, null));
    }

    @Test
    void gitlabToken() {
        assertTrue(WebhookVerifier.verify(SECRET, BODY, null, null, SECRET));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, null, SECRET + "x"));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, null, SECRET.substring(1)));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, null, ""));
    }

    @Test
    void missingOrEmptyHeadersRejected() {
        assertFalse(WebhookVerifier.verify(SECRET, BODY, null, null, null));
        assertFalse(WebhookVerifier.verify(SECRET, BODY, "", "", ""));
        // potpis koji postoji mora biti ispravan: krivi GitHub potpis ne spašava ispravan GitLab token
        assertFalse(WebhookVerifier.verify(SECRET, BODY, "sha256=" + hmacHex("druga", BODY), null, SECRET));
    }

    @Test
    void emptySecretNeverVerifies() {
        assertFalse(WebhookVerifier.verify("", BODY, "sha256=" + hmacHex("x", BODY), null, null));
        assertFalse(WebhookVerifier.verify("", BODY, null, null, ""));
        assertFalse(WebhookVerifier.verify(null, BODY, null, null, null));
    }
}
