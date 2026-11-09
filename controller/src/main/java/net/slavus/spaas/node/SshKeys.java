package net.slavus.spaas.node;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.Base64;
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

    /**
     * Redak za authorized_keys ({@code ssh-ed25519 AAAA...}) iz nešifriranog OpenSSH privatnog ključa, bez kripto
     * providera: javni ključ je u zaglavlju datoteke ({@code openssh-key-v1}). Ne učitava privatni ključ, pa ne dira
     * globalnu registraciju EdDSA providera (u testnom JVM-u Quarkus i obični testovi imaju različite classloadere).
     */
    public static String publicOpenSsh(Path priv) {
        try {
            String text = Files.readString(priv, StandardCharsets.US_ASCII);
            String b64 = text.replace("-----BEGIN OPENSSH PRIVATE KEY-----", "")
                    .replace("-----END OPENSSH PRIVATE KEY-----", "").replaceAll("\\s", "");
            ByteBuffer buf = ByteBuffer.wrap(Base64.getDecoder().decode(b64));
            byte[] magic = "openssh-key-v1\0".getBytes(StandardCharsets.US_ASCII);
            byte[] head = new byte[magic.length];
            buf.get(head);
            if (!Arrays.equals(head, magic)) throw new IllegalStateException("Nije OpenSSH privatni ključ: " + priv);
            sshString(buf); // ime šifre
            sshString(buf); // kdf
            sshString(buf); // opcije kdf-a
            if (buf.getInt() < 1) throw new IllegalStateException("Datoteka ne sadrži SSH ključ: " + priv);
            byte[] pub = sshString(buf);
            String type = new String(sshString(ByteBuffer.wrap(pub)), StandardCharsets.US_ASCII);
            return type + " " + Base64.getEncoder().encodeToString(pub);
        } catch (IOException e) {
            throw new UncheckedIOException("Čitanje SSH ključa nije uspjelo: " + priv, e);
        } catch (RuntimeException e) {
            if (e instanceof IllegalStateException) throw e;
            throw new IllegalStateException("Neispravan SSH ključ: " + priv, e);
        }
    }

    private static byte[] sshString(ByteBuffer buf) {
        int len = buf.getInt();
        if (len < 0 || len > buf.remaining()) throw new IllegalStateException("Neispravna duljina u SSH ključu");
        byte[] out = new byte[len];
        buf.get(out);
        return out;
    }

    /** Jedan redak za authorized_keys, npr. {@code ssh-ed25519 AAAA...}. */
    public static String publicOpenSsh(KeyPair kp) {
        return PublicKeyEntry.toString(kp.getPublic());
    }
}
