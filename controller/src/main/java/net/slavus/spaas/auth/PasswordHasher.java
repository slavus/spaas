package net.slavus.spaas.auth;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;

/** Argon2id lozinke u PHC formatu: {@code $argon2id$v=19$m=19456,t=2,p=1$salt$hash}. */
public final class PasswordHasher {

    private static final int MEMORY_KIB = 19456;
    private static final int ITERATIONS = 2;
    private static final int PARALLELISM = 1;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder B64 = Base64.getEncoder().withoutPadding();

    private PasswordHasher() {}

    public static String hash(char[] password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] out = derive(password, salt, MEMORY_KIB, ITERATIONS, PARALLELISM, HASH_BYTES);
        return "$argon2id$v=19$m=" + MEMORY_KIB + ",t=" + ITERATIONS + ",p=" + PARALLELISM
                + "$" + B64.encodeToString(salt) + "$" + B64.encodeToString(out);
    }

    public static boolean verify(char[] password, String phc) {
        try {
            String[] p = phc.split("\\$");
            // "", argon2id, v=19, m=..,t=..,p=.., salt, hash
            if (p.length != 6 || !p[1].equals("argon2id") || !p[2].equals("v=19")) {
                return false;
            }
            int m = 0;
            int t = 0;
            int par = 0;
            for (String kv : p[3].split(",")) {
                String[] e = kv.split("=");
                switch (e[0]) {
                    case "m" -> m = Integer.parseInt(e[1]);
                    case "t" -> t = Integer.parseInt(e[1]);
                    case "p" -> par = Integer.parseInt(e[1]);
                    default -> {
                        return false;
                    }
                }
            }
            byte[] salt = Base64.getDecoder().decode(p[4]);
            byte[] expected = Base64.getDecoder().decode(p[5]);
            byte[] actual = derive(password, salt, m, t, par, expected.length);
            return MessageDigest.isEqual(expected, actual);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int memKib, int iterations, int parallelism, int len) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(memKib)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .withSalt(salt)
                .build();
        Argon2BytesGenerator gen = new Argon2BytesGenerator();
        gen.init(params);
        byte[] out = new byte[len];
        gen.generateBytes(password, out, 0, len);
        return out;
    }
}
