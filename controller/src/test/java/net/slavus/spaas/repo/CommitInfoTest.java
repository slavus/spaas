package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;

class CommitInfoTest {

    @Test
    void serviceIsDerivedFromPaths() {
        assertEquals("demo", CommitInfo.serviceOf(List.of("caddy/Caddyfile", "services/demo/app.yml",
                "services/demo/compose.yml")));
        assertNull(CommitInfo.serviceOf(List.of("cluster.yml")));
        assertNull(CommitInfo.serviceOf(List.of("services/a/app.yml", "services/b/app.yml")));
    }

    @Test
    void sourceParsingDefaultsToPush() {
        assertEquals(CommitSource.GUI, CommitSource.parse("gui"));
        assertEquals(CommitSource.PUSH, CommitSource.parse(null));
        assertEquals(CommitSource.PUSH, CommitSource.parse("nešto"));
        assertEquals("a\n\nSpaas-Source: job", CommitSource.JOB.tag("a"));
        assertEquals("a", CommitSource.PUSH.tag("a"));
    }
}
