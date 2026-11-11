package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class ImageRefTest {

    private static final String DIGEST = "sha256:" + "a".repeat(64);

    @Test
    void parsesDockerHubOfficial() {
        var r = ImageRef.parse("postgres:16-alpine");
        assertEquals("docker.io", r.registry());
        assertEquals("library/postgres", r.repository());
        assertEquals("16-alpine", r.tag());
        assertNull(r.digest());
        assertEquals("registry-1.docker.io", r.apiHost());
        assertEquals("docker.io/library/postgres", r.cacheKey());
    }

    @Test
    void parsesDockerHubUserRepo() {
        var r = ImageRef.parse("docker.io/grafana/grafana:11.0.0");
        assertEquals("docker.io", r.registry());
        assertEquals("grafana/grafana", r.repository());
        assertEquals("registry-1.docker.io", r.apiHost());
        var u = ImageRef.parse("grafana/grafana");
        assertEquals("docker.io", u.registry());
        assertEquals("grafana/grafana", u.repository());
        assertEquals("latest", u.tag());
    }

    @Test
    void parsesRegistryWithPortAndDigest() {
        var r = ImageRef.parse("registry.example.hr:8443/team/app@" + DIGEST);
        assertEquals("registry.example.hr:8443", r.registry());
        assertEquals("team/app", r.repository());
        assertNull(r.tag());
        assertEquals(DIGEST, r.digest());
        assertEquals("registry.example.hr:8443", r.apiHost());

        var l = ImageRef.parse("localhost:5000/x/y:1");
        assertEquals("localhost:5000", l.registry());
        assertEquals("x/y", l.repository());
        assertEquals("1", l.tag());
    }

    @Test
    void parsesGhcrAndDefaultsTagToLatest() {
        var r = ImageRef.parse("ghcr.io/owner/app");
        assertEquals("ghcr.io", r.registry());
        assertEquals("owner/app", r.repository());
        assertEquals("latest", r.tag());
        assertEquals("ghcr.io/owner/app", r.cacheKey());
    }

    @Test
    void withTagKeepsOriginalSpelling() {
        assertEquals("postgres:16", ImageRef.parse("postgres:15").withTag("16"));
        assertEquals("ghcr.io/owner/app:2", ImageRef.parse("ghcr.io/owner/app").withTag("2"));
        assertEquals("localhost:5000/x/y:2", ImageRef.parse("localhost:5000/x/y:1").withTag("2"));
        assertEquals("r.hr:8443/team/app:3", ImageRef.parse("r.hr:8443/team/app@" + DIGEST).withTag("3"));
    }

    @Test
    void invalidImagesRejected() {
        assertThrows(IllegalArgumentException.class, () -> ImageRef.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ImageRef.parse("Postgres:16"));
        assertThrows(IllegalArgumentException.class, () -> ImageRef.parse("postgres:" + "1".repeat(129)));
        assertThrows(IllegalArgumentException.class, () -> ImageRef.parse("postgres@sha256:short"));
    }
}
