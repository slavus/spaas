package net.slavus.spaas.node;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.util.security.SecurityUtils;

public final class SshKeys {

    private SshKeys() {}

    public static KeyPair generateEd25519() {
        try {
            return KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Generiranje Ed25519 ključa nije uspjelo", e);
        }
    }

    /** Sprema privatni ključ u OpenSSH formatu s pravima 0600 (prava se postavljaju prije upisa). */
    public static void save(Path priv, KeyPair kp) {
        try {
            var out = new ByteArrayOutputStream();
            OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "spaas", null, out);
            Files.deleteIfExists(priv);
            Files.createFile(priv, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(priv, out.toByteArray());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Spremanje SSH ključa nije uspjelo: " + priv, e);
        }
    }

    public static KeyPair load(Path priv) {
        try (InputStream in = Files.newInputStream(priv)) {
            var keys = SecurityUtils.loadKeyPairIdentities(null, () -> priv.toString(), in, null);
            var it = keys.iterator();
            if (!it.hasNext()) {
                throw new IllegalStateException("Datoteka ne sadrži SSH ključ: " + priv);
            }
            return it.next();
        } catch (IOException e) {
            throw new UncheckedIOException("Čitanje SSH ključa nije uspjelo: " + priv, e);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Neispravan SSH ključ: " + priv, e);
        }
    }

    /** Jedan redak za authorized_keys, npr. {@code ssh-ed25519 AAAA...}. */
    public static String publicOpenSsh(KeyPair kp) {
        return PublicKeyEntry.toString(kp.getPublic());
    }
}
