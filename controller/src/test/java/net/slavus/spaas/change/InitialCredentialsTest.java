package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.slavus.spaas.secrets.EnvEntry;
import org.junit.jupiter.api.Test;

/** Početne lozinke novog servisa: šifrirane u memoriji, jednom preuzimljive, 15 minuta. */
class InitialCredentialsTest {

    static final String PW = "Lozinka1234567890abcdefghijklmno";

    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-10T10:00:00Z"));
    final Clock clock = new Clock() {
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    @Test
    void takenOnceByTheCreatorThenGone() {
        InitialCredentials store = new InitialCredentials(clock);
        store.put("demo", "ana", List.of(new EnvEntry("DEMO_ADMIN_PASSWORD", PW, true)));

        assertEquals(Optional.empty(), store.take("demo", "marko"), "samo onaj tko je stvorio servis");
        assertEquals(List.of(new EnvEntry("DEMO_ADMIN_PASSWORD", PW, true)), store.take("demo", "ana").orElseThrow());
        assertEquals(Optional.empty(), store.take("demo", "ana"), "drugo preuzimanje ne vraća ništa");
    }

    @Test
    void expiresAfterFifteenMinutes() {
        InitialCredentials store = new InitialCredentials(clock);
        store.put("demo", "ana", List.of(new EnvEntry("K", PW, true)));
        now.set(now.get().plus(Duration.ofMinutes(15)).plusSeconds(1));

        assertEquals(Optional.empty(), store.take("demo", "ana"));
        assertEquals(0, store.size(), "istekle se brišu");
    }

    @Test
    void storedEncryptedNotInPlainText() {
        InitialCredentials store = new InitialCredentials(clock);
        store.put("demo", "ana", List.of(new EnvEntry("K", PW, true)));

        byte[] stored = store.storedBytes("demo");
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains(PW));
        assertFalse(new String(stored, StandardCharsets.ISO_8859_1).contains("\"K\""));
    }

    @Test
    void emptyCredentialsAreNotStored() {
        InitialCredentials store = new InitialCredentials(clock);
        store.put("demo", "ana", List.of());
        assertEquals(0, store.size());
    }
}
