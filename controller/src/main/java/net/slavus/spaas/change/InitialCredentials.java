package net.slavus.spaas.change;

import net.slavus.spaas.Mappers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import net.slavus.spaas.secrets.EnvEntry;

/**
 * Početne lozinke novog servisa za jedno preuzimanje ({@code GET /api/services/{n}/initial-credentials}), ako se
 * odgovor na stvaranje izgubi. Čuvaju se samo u memoriji, šifrirane AES-GCM ključem koji nastaje pri pokretanju i
 * nikad ne napušta proces; preuzeti ih može samo korisnik koji je stvorio servis, jednom i najviše
 * {@value #TTL_MINUTES} minuta. Restart kontrolera ih briše (lozinke su i dalje u {@code .env.age}).
 */
@ApplicationScoped
public class InitialCredentials {

    static final int TTL_MINUTES = 15;
    private static final Duration TTL = Duration.ofMinutes(TTL_MINUTES);
    private static final ObjectMapper JSON = Mappers.json();
    private static final int IV_BYTES = 12;

    private record Sealed(String user, Instant expires, byte[] iv, byte[] data) {}

    private final Clock clock;
    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Sealed> byService = new HashMap<>();

    @Inject
    public InitialCredentials() {
        this(Clock.systemUTC());
    }

    public InitialCredentials(Clock clock) {
        this.clock = clock;
        try {
            KeyGenerator g = KeyGenerator.getInstance("AES");
            g.init(256, random);
            this.key = g.generateKey();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES nije dostupan", e);
        }
    }

    /** Sprema (zamjenjuje) lozinke servisa; prazan popis ne sprema ništa. */
    public synchronized void put(String svc, String user, List<EnvEntry> credentials) {
        purge();
        byService.remove(svc);
        if (credentials == null || credentials.isEmpty()) {
            return;
        }
        byte[] iv = new byte[IV_BYTES];
        random.nextBytes(iv);
        byte[] plain = null;
        try {
            plain = JSON.writeValueAsBytes(credentials);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            c.updateAAD(aad(svc, user));
            byService.put(svc, new Sealed(user, clock.instant().plus(TTL), iv, c.doFinal(plain)));
        } catch (tools.jackson.core.JacksonException | GeneralSecurityException e) {
            throw new IllegalStateException("Početne lozinke se ne mogu spremiti", e);
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    /** Vraća i briše lozinke servisa; prazno kad ih nema, istekle su ili ih traži drugi korisnik. */
    public synchronized Optional<List<EnvEntry>> take(String svc, String user) {
        purge();
        Sealed s = byService.get(svc);
        if (s == null || !s.user().equals(user)) {
            return Optional.empty();
        }
        byService.remove(svc);
        byte[] plain = null;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, s.iv()));
            c.updateAAD(aad(svc, user));
            plain = c.doFinal(s.data());
            return Optional.of(JSON.readValue(plain, new TypeReference<List<EnvEntry>>() {}));
        } catch (tools.jackson.core.JacksonException | GeneralSecurityException e) {
            throw new IllegalStateException("Početne lozinke se ne mogu pročitati", e);
        } finally {
            if (plain != null) Arrays.fill(plain, (byte) 0);
        }
    }

    synchronized int size() {
        purge();
        return byService.size();
    }

    /** Šifrirani zapis (za test da vrijednost nije u čistom tekstu). */
    synchronized byte[] storedBytes(String svc) {
        Sealed s = byService.get(svc);
        return s == null ? new byte[0] : s.data().clone();
    }

    private void purge() {
        Instant now = clock.instant();
        byService.values().removeIf(s -> now.isAfter(s.expires()));
    }

    private static byte[] aad(String svc, String user) {
        return (svc + "\n" + user).getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
