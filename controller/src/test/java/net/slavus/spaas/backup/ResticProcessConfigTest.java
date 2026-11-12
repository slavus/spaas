package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** U profilu test {@code spaas.restic-binary} ne postoji: testovi nikad ne pokreću restic s hosta. */
@QuarkusTest
class ResticProcessConfigTest {

    @Inject ResticProcess process;

    @Test
    void testProfileNeverRunsHostRestic() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> process.run(List.of("version"),
                Map.of("RESTIC_REPOSITORY", "s3:https://s3.example/b"), Duration.ofSeconds(5)));
        assertTrue(e.getMessage().contains("nema-restica-u-testovima"), e.getMessage());
    }
}
