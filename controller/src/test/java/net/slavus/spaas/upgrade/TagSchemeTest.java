package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import net.slavus.spaas.upgrade.TagScheme.Candidate;
import net.slavus.spaas.upgrade.TagScheme.Kind;
import org.junit.jupiter.api.Test;

class TagSchemeTest {

    @Test
    void parsesVersionAndFamily() {
        var v = TagScheme.parse("v16.4-alpine3.20").orElseThrow();
        assertEquals("v", v.prefix());
        assertEquals(List.of(16, 4), v.numbers());
        assertEquals("-alpine3.20", v.suffix());
        assertEquals("-alpine#.#", v.family());
        assertTrue(TagScheme.parse("latest").isEmpty());
        assertTrue(TagScheme.parse("1".repeat(129)).isEmpty());
    }

    @Test
    void alpineStaysAlpine() {
        assertEquals(List.of(new Candidate("17-alpine", Kind.MAJOR)),
                TagScheme.newer("16-alpine", List.of("15-alpine", "16-alpine", "17-alpine", "17.1-alpine",
                        "17-bookworm", "18beta1-alpine", "latest", "alpine")));
    }

    @Test
    void semverKinds() {
        assertEquals(List.of(new Candidate("1.11.1", Kind.PATCH), new Candidate("1.12.0", Kind.MINOR),
                        new Candidate("2.0.0", Kind.MAJOR)),
                TagScheme.newer("1.11.0", List.of("v1.12.0", "1.12.0", "1.11.1", "2.0.0-rc1", "2.0.0")));
    }

    @Test
    void vPrefixKept() {
        assertEquals(List.of(new Candidate("v1.12.0", Kind.MINOR)),
                TagScheme.newer("v1.11.0", List.of("1.12.0", "v1.12.0")));
    }

    @Test
    void suffixVersionIsPatch() {
        assertEquals(List.of(new Candidate("16.4-alpine3.21", Kind.PATCH)),
                TagScheme.newer("16.4-alpine3.20", List.of("16.4-alpine3.21", "16.4-alpine3.19")));
    }

    @Test
    void preReleaseAllowedWhenCurrentIsPreRelease() {
        assertEquals(List.of(new Candidate("2.0.0-rc2", Kind.PATCH)),
                TagScheme.newer("2.0.0-rc1", List.of("2.0.0-rc2", "2.0.0-rc0", "2.0.0")));
    }

    @Test
    void unversionedAndDigestHaveNoCandidates() {
        assertEquals(List.of(), TagScheme.newer("latest", List.of("1.0", "2.0")));
        assertEquals(List.of(), TagScheme.newer("stable", List.of("1.0", "2.0")));
        assertEquals(List.of(), TagScheme.newer(null, List.of("1.0", "2.0")));
        var pinned = ImageRef.parse("postgres@sha256:" + "b".repeat(64));
        assertEquals(List.of(), TagScheme.newer(pinned.tag(), List.of("16", "17")));
    }

    @Test
    void majorOfPostgresTags() {
        assertEquals(Optional.of(15), TagScheme.major("15"));
        assertEquals(Optional.of(15), TagScheme.major("15.4-bookworm"));
        assertEquals(Optional.of(16), TagScheme.major("16-alpine3.20"));
        assertEquals(Optional.empty(), TagScheme.major("latest"));
    }
}
