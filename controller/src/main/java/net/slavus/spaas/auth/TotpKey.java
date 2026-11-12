package net.slavus.spaas.auth;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Šifriranje TOTP tajni u bazi: AES-256-GCM ključem {@code <keys-dir>/totp.key} (32 bajta, 0600, nije u gitu).
 * Zapečaćeno je {@code nonce (12 B) || šifrat s oznakom}. Ključ se stvara pri prvoj upotrebi.
 */
@ApplicationScoped
public class TotpKey {

    static final String FILE = "totp.key";
    private static final int KEY_BYTES = 32;
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;

    private final Path file;
    private volatile byte[] key;

    @Inject
    TotpKey(@ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(Path.of(keysDir, FILE));
    }

    TotpKey(Path file) {
        this.file = file;
    }

    public byte[] seal(byte[] plain) {
        byte[] nonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, nonce));
            byte[] ct = c.doFinal(plain);
            byte[] out = Arrays.copyOf(nonce, NONCE_BYTES + ct.length);
            System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Šifriranje TOTP tajne nije uspjelo", e);
        }
    }

    public byte[] open(byte[] sealed) {
        if (sealed == null || sealed.length <= NONCE_BYTES) {
            throw new IllegalStateException("TOTP tajna nije ispravno zapisana");
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"),
                    new GCMParameterSpec(TAG_BITS, sealed, 0, NONCE_BYTES));
            return c.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("TOTP tajna se ne može dešifrirati (zamijenjen " + FILE + "?)", e);
        }
    }

    private byte[] key() {
        byte[] k = key;
        if (k == null) {
            synchronized (this) {
                if (key == null) {
                    key = loadOrCreate();
                }
                k = key;
            }
        }
        return k;
    }

    private byte[] loadOrCreate() {
        try {
            if (!Files.exists(file)) {
                create();
            }
            byte[] k = Files.readAllBytes(file);
            if (k.length != KEY_BYTES) {
                throw new IllegalStateException(file + " nema " + KEY_BYTES + " bajtova");
            }
            return k;
        } catch (IOException e) {
            throw new UncheckedIOException("Ključ TOTP tajni " + file + " nije dostupan", e);
        }
    }

    /** Novi ključ: privremena datoteka s 0600 pa atomsko preimenovanje (bez kratkog prozora s 0644). */
    private void create() throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        byte[] k = new byte[KEY_BYTES];
        new SecureRandom().nextBytes(k);
        Path tmp = Files.createTempFile(dir, FILE, ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.write(tmp, k);
            try {
                // link, a ne move: ne prepisuje ključ koji je u međuvremenu nastao (njime su možda šifrirane tajne)
                Files.createLink(file, tmp);
            } catch (FileAlreadyExistsException e) {
                // drugi proces je stvorio ključ u međuvremenu: vrijedi njegov
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
