package net.slavus.spaas.secrets;

import com.exceptionfactory.jagged.x25519.X25519KeyPairGenerator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Set;

public final class AgeKeys {

    public record KeyPair(String identity, String recipient) {
    }

    private AgeKeys() {
    }

    public static KeyPair generate() {
        try {
            java.security.KeyPair kp = new X25519KeyPairGenerator().generateKeyPair();
            // jagged kodira ključeve već kao bech32 tekst (AGE-SECRET-KEY-1... / age1...)
            String identity = new String(kp.getPrivate().getEncoded(), StandardCharsets.US_ASCII)
                    .toUpperCase(Locale.ROOT);
            String recipient = new String(kp.getPublic().getEncoded(), StandardCharsets.US_ASCII)
                    .toLowerCase(Locale.ROOT);
            return new KeyPair(identity, recipient);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("generiranje age ključa nije uspjelo", e);
        }
    }

    public static String load(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            throw new IllegalStateException("čitanje age ključa nije uspjelo: " + path, e);
        }
    }

    public static void save(Path path, String identity) {
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Set<PosixFilePermission> perms = PosixFilePermissions.fromString("rw-------");
            FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(perms);
            Files.deleteIfExists(path);
            Files.createFile(path, attr);
            Files.writeString(path, identity + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("spremanje age ključa nije uspjelo: " + path, e);
        }
    }
}
