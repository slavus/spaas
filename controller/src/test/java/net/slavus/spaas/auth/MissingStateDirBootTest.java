package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Aplikacija mora krenuti i kad state direktorij ne postoji. */
@QuarkusTest
@TestProfile(MissingStateDirBootTest.MissingDir.class)
class MissingStateDirBootTest {

    static final Path DIR = Path.of("target/missing-state-boot/a/b");

    public static class MissingDir implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            try {
                Path root = Path.of("target/missing-state-boot");
                if (Files.exists(root)) {
                    try (Stream<Path> s = Files.walk(root)) {
                        s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return Map.of(
                    "spaas.state-dir", DIR.toString(),
                    "quarkus.datasource.jdbc.url", "jdbc:sqlite:" + DIR + "/spaas.db");
        }
    }

    @Test
    void bootsAndCreatesDatabase() {
        assertTrue(Files.exists(DIR.resolve("spaas.db")));
    }
}
