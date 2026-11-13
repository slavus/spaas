package net.slavus.spaas.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.junit.jupiter.api.Test;

/** Spremnost kontrolera: pomoćni kontejner nadogradnje čeka {@code /q/health/ready} prije nego zadrži novi image. */
class StartupReadinessTest {

    @Test
    void downUntilMigrated() {
        AtomicBoolean migrated = new AtomicBoolean(false);
        StartupReadiness r = new StartupReadiness(migrated::get, () -> false);
        // prije StartupEventa (Flyway i ostatak pokretanja nisu gotovi) uvijek DOWN
        migrated.set(true);
        assertFalse(r.isReady());
        assertEquals(HealthCheckResponse.Status.DOWN, r.call().getStatus());
        r.started();
        assertTrue(r.isReady());
        migrated.set(false);
        assertFalse(r.isReady());
        assertEquals(HealthCheckResponse.Status.DOWN, r.call().getStatus());
        migrated.set(true);
        assertEquals(HealthCheckResponse.Status.UP, r.call().getStatus());
    }

    @Test
    void upWhenFormatNewer() {
        // stariji kontroler nakon povratka: repo je u novijem formatu, kontroler radi samo za čitanje i mora biti
        // spreman (inače bi i povratak „pao“)
        StartupReadiness r = new StartupReadiness(() -> false, () -> true);
        r.started();
        assertTrue(r.isReady());
        assertEquals(HealthCheckResponse.Status.UP, r.call().getStatus());
        // greška pri čitanju formata nije spremnost
        StartupReadiness broken = new StartupReadiness(() -> false, () -> {
            throw new IllegalStateException("nema radne kopije");
        });
        broken.started();
        assertFalse(broken.isReady());
    }
}
