package net.slavus.spaas.compose;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ComposeEditTest {

    private static ComposeEdit edit(String text) {
        return ComposeEdit.of(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String text(ComposeEdit e) {
        assertTrue(e.matchesModel(), "tekst i model se razlikuju");
        return new String(e.bytes(), StandardCharsets.UTF_8);
    }

    @Test
    void blockLimitsKeepCommentsAndQuoting() {
        String in = """
                services:
                  app:
                    image: x  # slika
                    deploy:
                      # resursi
                      resources:
                        limits:
                          'cpus': '2'   # dvije
                          memory: 1g
                        reservations: {memory: 64M}
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setLimits("app", "0.5", "640M"));

        assertEquals(in.replace("'cpus': '2'   # dvije", "'cpus': \"0.5\"   # dvije").replace("memory: 1g", "memory: 640M"),
                text(e));
    }

    @Test
    void missingLimitKeyIsAddedToBlock() {
        String in = """
                services:
                  app:
                    deploy:
                      resources:
                        limits:
                          cpus: "1"
                    restart: unless-stopped
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setLimits("app", "1", "128M"));

        assertEquals(in.replace("cpus: \"1\"\n", "cpus: \"1\"\n          memory: 128M\n"), text(e));
    }

    @Test
    void networksAsBlockListAndMap() {
        String in = """
                services:
                  a:
                    networks:
                      - internal
                      - edge  # za Caddy
                  b:
                    networks:
                      internal:
                        aliases: [baza]
                    image: y
                networks:
                  internal: {}
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.removeNetwork("a", "edge"));
        assertTrue(e.addNetwork("b", "edge"));
        assertTrue(e.ensureExternalNetwork("edge"));

        assertEquals("""
                services:
                  a:
                    networks:
                      - internal
                  b:
                    networks:
                      internal:
                        aliases: [baza]
                      edge: {}
                    image: y
                networks:
                  internal: {}
                  edge:
                    external: true
                """, text(e));
    }

    @Test
    void existingExternalNetworkIsKept() {
        String in = "services:\n  a:\n    networks: [internal]\nnetworks:\n  edge:\n    external: true\n";
        ComposeEdit e = edit(in);

        assertTrue(e.ensureExternalNetwork("edge"));

        assertEquals(in, text(e));
    }

    @Test
    void anchorsAndAliasesInEditedRegionAreRefused() {
        String limitsAnchor = """
                services:
                  a:
                    networks: [internal]
                    deploy:
                      resources:
                        limits:
                          cpus: &c "1"
                          memory: 64M
                  b:
                    cpus: *c
                """;
        assertFalse(edit(limitsAnchor).setLimits("a", "2", "128M"));
        assertFalse(edit("services:\n  a:\n    deploy:\n      resources:\n        limits: {cpus: &c \"1\", memory: 64M}\n")
                .setLimits("a", "2", "128M"));

        String netAnchor = """
                services:
                  a:
                    networks:
                      - internal
                      - &e edge
                  b:
                    networks: [internal, *e]
                """;
        assertFalse(edit(netAnchor).removeNetwork("a", "edge"));
        assertFalse(edit("services:\n  a:\n    networks: [internal, &e edge]\n").removeNetwork("a", "edge"));
    }

    @Test
    void resultWithUndefinedAliasIsNotACompose() {
        assertTrue(ComposeEdit.composes("services:\n  a:\n    image: &i x\n  b:\n    image: *i\n"));
        assertFalse(ComposeEdit.composes("services:\n  b:\n    image: *i\n"));
    }

    @Test
    void legacyLimitKeysAreMigratedToDeployLimits() {
        String in = """
                services:
                  app:
                    image: x
                    mem_limit: 512m   # staro
                    cpus: 1.0
                    memswap_limit: 1g
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 512M}
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setLimits("app", "2", "1024M"));

        assertEquals("""
                services:
                  app:
                    image: x
                    deploy:
                      resources:
                        limits: {cpus: "2", memory: 1024M}
                """, text(e));
    }

    @Test
    void legacyLimitKeyWithBlockValueIsRefused() {
        String in = """
                services:
                  app:
                    mem_limit:
                      512m
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 512M}
                """;
        assertFalse(edit(in).setLimits("app", "2", "1024M"));
    }

    @Test
    void edgeRemovedFromBlockListWithCommentsAndQuotes() {
        String in = """
                services:
                  a:
                    networks:
                      - internal
                      # Caddy ide preko edge
                      - "edge"  # vanjska
                    image: x
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.removeNetwork("a", "edge"));

        assertEquals("""
                services:
                  a:
                    networks:
                      - internal
                      # Caddy ide preko edge
                    image: x
                """, text(e));
    }

    @Test
    void wgPublishMovesBetweenContainersKeepingComments() {
        String in = """
                services:
                  web:  # aplikacija
                    image: x
                    ports:
                      - "10.10.0.2:18000:80"  # za Caddy
                    networks: [internal]
                  db:
                    image: y
                    networks: [internal]
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.removePublishes("web", "10.10.0.2:18000:"));
        assertTrue(e.publishOnly("db", "10.10.0.2:18000:5432", "10.10.0.2:18000:"));

        assertEquals("""
                services:
                  web:  # aplikacija
                    image: x
                    networks: [internal]
                  db:
                    image: y
                    networks: [internal]
                    ports: ["10.10.0.2:18000:5432"]
                """, text(e));
    }

    @Test
    void wgPublishReplacesOwnEntryAndRefusesOtherPorts() {
        String in = """
                services:
                  web:
                    ports: ["10.10.0.2:18000:80"]  # wg
                    networks: [internal]
                """;
        ComposeEdit e = edit(in);
        assertTrue(e.publishOnly("web", "10.10.0.2:18000:8080", "10.10.0.2:18000:"));
        assertEquals(in.replace(":80\"]", ":8080\"]"), text(e));

        ComposeEdit other = edit("services:\n  web:\n    ports:\n      - \"8080:80\"\n    networks: [internal]\n");
        assertFalse(other.publishOnly("web", "10.10.0.2:18000:80", "10.10.0.2:18000:"));
    }

    @Test
    void memoryUnitsAreBinary() {
        ComposeFile f = ComposeFile.parse("""
                services:
                  a: {deploy: {resources: {limits: {cpus: "1", memory: 1GiB}}}}
                  b: {deploy: {resources: {limits: {cpus: "1", memory: 512MiB}}}}
                  c: {deploy: {resources: {limits: {cpus: "1", memory: 524288k}}}}
                  d: {deploy: {resources: {limits: {cpus: "1", memory: 2g}}}}
                  e: {mem_limit: 256m, cpus: 0.5}
                """.getBytes(StandardCharsets.UTF_8));
        assertEquals(1024L, f.memoryLimitMb("a"));
        assertEquals(512L, f.memoryLimitMb("b"));
        assertEquals(512L, f.memoryLimitMb("c"));
        assertEquals(2048L, f.memoryLimitMb("d"));
        // stari ključevi za prikaz kad deploy limita nema
        assertEquals(256L, f.memoryLimitMb("e"));
        assertEquals(0, new java.math.BigDecimal("0.5").compareTo(f.cpusLimit("e")));
    }

    @Test
    void unusualLayoutIsRefused() {
        ComposeEdit e = edit("services:\n  a:\n    deploy: {resources: {limits: {cpus: \"1\", memory: 64M}}}\n");

        assertFalse(e.setLimits("a", "2", "128M"));
        assertFalse(e.setLimits("nema", "2", "128M"));
        assertFalse(e.addNetwork("a", "edge"));
    }

    @Test
    void setImageKeepsComments() {
        String in = """
                # servis
                services:
                  app:
                    image: "ghcr.io/o/app:1.0"   # glavni
                    restart: unless-stopped
                  db:
                    # baza
                    image: postgres:16-alpine
                    volumes: ["./_data/db:/var/lib/postgresql/data"]
                """;
        ComposeEdit e = edit(in);

        assertTrue(e.setImage("db", "postgres:16.4-alpine"));
        assertTrue(e.setImage("app", "ghcr.io/o/app:1.1"));

        assertEquals(in.replace("postgres:16-alpine", "postgres:16.4-alpine")
                .replace("\"ghcr.io/o/app:1.0\"", "\"ghcr.io/o/app:1.1\""), text(e));
    }

    @Test
    void setImageRefusesUnknownOrAnchored() {
        String in = """
                x-img: &img nginx:1.25
                services:
                  a:
                    image: *img
                  b:
                    build: .
                """;
        ComposeEdit e = edit(in);

        assertFalse(e.setImage("a", "nginx:1.27"));
        assertFalse(e.setImage("b", "nginx:1.27"));
        assertFalse(e.setImage("nema", "nginx:1.27"));
        assertEquals(in, text(e));
    }

    @Test
    void setVolumeChangesOnlyThatEntry() {
        String flow = """
                services:
                  db:
                    image: postgres:16
                    volumes: [ "./_data/pg:/var/lib/postgresql/data:Z",./_data/x:/x ]  # baza
                """;
        ComposeEdit e = edit(flow);
        assertTrue(e.setVolume("db", "./_data/pg:/var/lib/postgresql/data:Z", "./_data/pg:/var/lib/postgresql:Z"));
        assertTrue(e.matchesModel());
        assertEquals(flow.replace("postgresql/data:Z", "postgresql:Z"), text(e));

        String block = """
                services:
                  db:
                    image: postgres:16
                    volumes:
                      - ./_data/conf:/etc/postgresql   # konfiguracija
                      - './_data/pg:/var/lib/postgresql/data'  # podaci
                      - ./_data/pg2:/var/lib/postgresql/data2
                """;
        e = edit(block);
        assertTrue(e.setVolume("db", "./_data/pg:/var/lib/postgresql/data", "./_data/pg:/var/lib/postgresql"));
        assertTrue(e.matchesModel());
        assertEquals(block.replace("'./_data/pg:/var/lib/postgresql/data'", "'./_data/pg:/var/lib/postgresql'"),
                text(e));

        // nepoznat zapis, duga sintaksa ili sidro: ništa se ne mijenja
        assertFalse(edit(block).setVolume("db", "./_data/nema:/x", "./_data/nema:/y"));
        String long_ = """
                services:
                  db:
                    image: postgres:16
                    volumes:
                      - type: bind
                        source: ./_data/pg
                        target: /var/lib/postgresql/data
                """;
        e = edit(long_);
        assertFalse(e.setVolume("db", "./_data/pg:/var/lib/postgresql/data", "./_data/pg:/var/lib/postgresql"));
        assertEquals(long_, text(e));
    }
}
