package net.slavus.spaas.auth;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * TOTP po RFC 6238 (HMAC-SHA1, korak 30 s, 6 znamenki) nad JDK {@link Mac}. Tajna je base32 (RFC 4648) bez
 * {@code =}. Provjera prihvaća prozor ±1 korak i odbija korak koji nije veći od zadnjeg prihvaćenog (ponovna
 * upotreba koda).
 */
public final class Totp {

    public static final int PERIOD_SECONDS = 30;
    static final int DIGITS = 6;
    private static final int SECRET_BYTES = 20;
    private static final int WINDOW = 1;
    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();

    private Totp() {}

    /** 20 nasumičnih bajtova kao base32 bez {@code =}. */
    public static String newSecret() {
        byte[] raw = new byte[SECRET_BYTES];
        // SecureRandom po pozivu: native image ne smije zapeći sjeme u image heap
        new SecureRandom().nextBytes(raw);
        return base32(raw);
    }

    /**
     * Prihvaćeni korak ako je {@code code} ispravan za {@code now} ±1 korak i veći od {@code lastStep}; inače prazno.
     */
    public static OptionalLong verify(String secret, String code, Instant now, long lastStep) {
        if (code == null || code.length() != DIGITS || !isAsciiDigits(code)) {
            return OptionalLong.empty();
        }
        byte[] key;
        try {
            key = base32Decode(secret);
        } catch (IllegalArgumentException e) {
            return OptionalLong.empty();
        }
        byte[] given = code.getBytes(StandardCharsets.US_ASCII);
        long current = Math.floorDiv(now.getEpochSecond(), PERIOD_SECONDS);
        long accepted = -1;
        // svi koraci prozora se računaju (bez ranog izlaska), usporedba je u konstantnom vremenu
        for (long step = current - WINDOW; step <= current + WINDOW; step++) {
            boolean match = MessageDigest.isEqual(given, code(key, step).getBytes(StandardCharsets.US_ASCII));
            if (match && step > lastStep && accepted < 0) {
                accepted = step;
            }
        }
        return accepted < 0 ? OptionalLong.empty() : OptionalLong.of(accepted);
    }

    /** {@code otpauth://totp/<issuer>:<user>?secret=…&issuer=…&algorithm=SHA1&digits=6&period=30}. */
    public static String uri(String issuer, String user, String secret) {
        String iss = encode(issuer);
        return "otpauth://totp/" + iss + ":" + encode(user) + "?secret=" + secret + "&issuer=" + iss
                + "&algorithm=SHA1&digits=" + DIGITS + "&period=" + PERIOD_SECONDS;
    }

    /** Kod za korak {@code step} (za testove i upis). */
    static String code(String secret, long step) {
        return code(base32Decode(secret), step);
    }

    private static String code(byte[] key, long step) {
        byte[] msg = new byte[8];
        for (int i = 7; i >= 0; i--) {
            msg[i] = (byte) (step & 0xff);
            step >>>= 8;
        }
        byte[] h;
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(key, "HmacSHA1"));
            h = mac.doFinal(msg);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA1 nije dostupan", e);
        }
        int off = h[h.length - 1] & 0x0f;
        int bin = ((h[off] & 0x7f) << 24) | ((h[off + 1] & 0xff) << 16) | ((h[off + 2] & 0xff) << 8)
                | (h[off + 3] & 0xff);
        String s = Integer.toString(bin % 1_000_000);
        return "0".repeat(DIGITS - s.length()) + s;
    }

    private static boolean isAsciiDigits(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static String encode(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String base32(byte[] data) {
        StringBuilder sb = new StringBuilder((data.length * 8 + 4) / 5);
        int buffer = 0;
        int bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                sb.append(ALPHABET[(buffer >>> (bits - 5)) & 0x1f]);
                bits -= 5;
            }
        }
        if (bits > 0) {
            sb.append(ALPHABET[(buffer << (5 - bits)) & 0x1f]);
        }
        return sb.toString();
    }

    static byte[] base32Decode(String s) {
        if (s == null || s.isEmpty()) {
            throw new IllegalArgumentException("prazna tajna");
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            int v;
            if (c >= 'A' && c <= 'Z') {
                v = c - 'A';
            } else if (c >= '2' && c <= '7') {
                v = c - '2' + 26;
            } else {
                throw new IllegalArgumentException("tajna nije base32");
            }
            buffer = (buffer << 5) | v;
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >>> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }
}
