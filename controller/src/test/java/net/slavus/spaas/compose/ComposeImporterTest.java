package net.slavus.spaas.compose;


import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvEntry;
import org.junit.jupiter.api.Test;

class ComposeImporterTest {

    static final String PROTOTYPE = """
            services:
              web:
                image: ghcr.io/me/web:1.0.0
                ports: ["8080:8080"]
                volumes: ["./uploads:/app/uploads"]
              db:
                image: postgres:16.6
                volumes: ["pgdata:/var/lib/postgresql/data"]
            volumes:
              pgdata: {}
            """;

    @Test
    void importsPrototypeCustomCompose() {
        ImportResult r = ComposeImporter.importCompose(PROTOTYPE.getBytes(StandardCharsets.UTF_8), "proto");

        assertEquals("web", r.exposedContainer());
        assertEquals(8080, r.exposedPort());
        assertFalse(r.notes().isEmpty());

        ComposeFile f = ComposeFile.parse(r.compose());
        assertTrue(f.ports("web").isEmpty());
        assertEquals(List.of("./_data/web:/app/uploads"), f.volumes("web"));
        assertTrue(f.volumes("db").contains("./_data/db:/var/lib/postgresql/data"));
        assertEquals("postgres", f.labels("db").get("spaas.backup"));
        assertEquals("files", f.labels("web").get("spaas.backup"));
        assertFalse(new String(r.compose(), StandardCharsets.UTF_8).contains("pgdata: {}"));

        ServiceSpec spec = new ServiceSpec("proto", "edge1", null, "proto.example.com",
                new ServiceSpec.Expose(r.exposedContainer(), r.exposedPort()), null, null, null);
        assertTrue(ComposeValidator.validate(f, spec, ComposeValidatorTest.CLUSTER, ComposeValidatorTest.EDGE).isEmpty());
    }

    @Test
    void movesEnvironmentToEnvFileAndMarksSecrets() {
        String yaml = """
                services:
                  db:
                    image: postgres:16
                    environment:
                      POSTGRES_PASSWORD: s3cret
                      TZ: Europe/Zagreb
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "db1");

        assertEquals(List.of(
                new EnvEntry("POSTGRES_PASSWORD", "s3cret", true),
                new EnvEntry("TZ", "Europe/Zagreb", false)), r.env().entries());
        assertFalse(new String(r.compose(), StandardCharsets.UTF_8).contains("s3cret"));
        assertNull(r.exposedContainer());
    }

    @Test
    void numbersSecondVolumeAndParsesHostBoundPort() {
        String yaml = """
                services:
                  web:
                    image: x/web
                    ports: ["127.0.0.1:80:8080"]
                    volumes: ["a:/a", "b:/b"]
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");
        assertEquals(8080, r.exposedPort());
        assertEquals(List.of("./_data/web:/a", "./_data/web-2:/b"), ComposeFile.parse(r.compose()).volumes("web"));
    }

    @Test
    void rejectsInvalidServiceName() {
        assertThrows(IllegalArgumentException.class, () -> ComposeImporter.importCompose(PROTOTYPE.getBytes(StandardCharsets.UTF_8), "../x"));
    }

    @Test
    void detectsBackupKindByImageName() {
        assertEquals(BackupKind.POSTGRES, BackupKind.detect("docker.io/library/postgres:16", false));
        assertEquals(BackupKind.MARIADB, BackupKind.detect("ghcr.io/x/mariadb:11", false));
        assertEquals(BackupKind.MARIADB, BackupKind.detect("mysql:8", true));
        assertEquals(BackupKind.REDIS, BackupKind.detect("redis:7", true));
        assertEquals(BackupKind.FILES, BackupKind.detect("nginx", true));
        assertEquals(BackupKind.NONE, BackupKind.detect("nginx", false));
    }

    @Test
    void singleFileBindMountStaysFileMountWithCopyNote() {
        String yaml = """
                services:
                  web:
                    image: nginx
                    volumes: ["./nginx.conf:/etc/nginx/nginx.conf:ro", "./html:/usr/share/nginx/html"]
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");

        assertEquals(List.of("./_data/web/nginx.conf:/etc/nginx/nginx.conf:ro", "./_data/web-2:/usr/share/nginx/html"),
                ComposeFile.parse(r.compose()).volumes("web"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("nginx.conf") && n.contains("kopirati")),
                r.notes().toString());
    }

    @Test
    void convertedVolumeAvoidsCollisionWithExistingDataDir() {
        String yaml = """
                services:
                  web:
                    image: x/web
                    volumes: ["./_data/web:/keep", "uploads:/up"]
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");

        assertEquals(List.of("./_data/web:/keep", "./_data/web-2:/up"), ComposeFile.parse(r.compose()).volumes("web"));
    }

    @Test
    void notesDroppedNetworksAndExtraEnvFiles() {
        String yaml = """
                services:
                  web:
                    image: x/web
                    networks: [proxy, internal]
                    env_file: [.env, extra.env]
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");

        assertTrue(r.notes().stream().anyMatch(n -> n.contains("uklonjeno") && n.contains("proxy")),
                r.notes().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("uklonjeno") && n.contains("extra.env")),
                r.notes().toString());
        assertEquals(List.of(".env"), ComposeFile.parse(r.compose()).envFiles("web"));
    }

    @Test
    void dotfileIsFileMountAndDotDDirectoryIsDirectory() {
        String yaml = """
                services:
                  web:
                    image: nginx
                    volumes: ["./.htpasswd:/etc/nginx/.htpasswd", "./conf.d:/etc/nginx/conf.d", "./.cache:/cache"]
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");

        assertEquals(List.of("./_data/web/.htpasswd:/etc/nginx/.htpasswd", "./_data/web-2:/etc/nginx/conf.d",
                "./_data/web-3/.cache:/cache"), ComposeFile.parse(r.compose()).volumes("web"));
    }

    @Test
    void stripsContainerNameAndReplicasWithNotes() {
        String yaml = """
                services:
                  web:
                    image: x/web
                    container_name: moj-web
                    deploy:
                      replicas: 3
                """;
        ImportResult r = ComposeImporter.importCompose(yaml.getBytes(StandardCharsets.UTF_8), "web1");

        String out = new String(r.compose(), StandardCharsets.UTF_8);
        assertFalse(out.contains("container_name"), out);
        assertFalse(out.contains("replicas"), out);
        assertTrue(out.contains("limits"), out);
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("uklonjeno") && n.contains("container_name")),
                r.notes().toString());
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("uklonjeno") && n.contains("replicas")),
                r.notes().toString());
    }

    @Test
    void importOnNonEdgePublishesOnWgIp() {
        ImportResult r = ComposeImporter.importCompose(PROTOTYPE.getBytes(StandardCharsets.UTF_8), "proto",
                new ComposeImporter.WgPublish("10.10.0.2", 18004));

        ComposeFile f = ComposeFile.parse(r.compose());
        assertEquals(List.of("10.10.0.2:18004:8080"), f.ports("web"));
        assertEquals(List.of("internal"), f.networks("web"));
        assertEquals(List.of("internal"), f.networks("db"));
        assertFalse(f.definitions("networks").containsKey("edge"));
        assertTrue(r.notes().stream().anyMatch(n -> n.contains("10.10.0.2:18004:8080")), r.notes().toString());

        ServiceSpec spec = new ServiceSpec("proto", "remote1", null, "proto.example.com",
                new ServiceSpec.Expose(r.exposedContainer(), r.exposedPort()), 18004, null, null);
        assertEquals(List.of(), ComposeValidator.validate(f, spec, ComposeValidatorTest.CLUSTER,
                ComposeValidatorTest.REMOTE));
    }

    @Test
    void importWithoutWgPublishIsUnchangedForEdge() {
        byte[] yaml = PROTOTYPE.getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(ComposeImporter.importCompose(yaml, "proto").compose(),
                ComposeImporter.importCompose(yaml, "proto", null).compose());
    }

    @Test
    void publishOnWgReplacesEdgeNetworkAndPortsOfExposedOnly() {
        ComposeFile f = ComposeFile.parse(ComposeValidatorTest.VALID.replace("  app:\n",
                "  app:\n    ports: [\"8080:5678\", \"9090:9090\"]\n").getBytes(StandardCharsets.UTF_8));

        ComposeFile out = f.publishOnWg("app", "10.10.0.2", 18001, 5678);

        assertEquals(List.of("10.10.0.2:18001:5678"), out.ports("app"));
        assertEquals(List.of("internal"), out.networks("app"));
        assertEquals(List.of("internal"), out.networks("db"));
        assertFalse(out.definitions("networks").containsKey("edge"));
        // original se ne mijenja; ponovna primjena ne mijenja ništa
        assertEquals(List.of("internal", "edge"), f.networks("app"));
        assertArrayEquals(out.toYaml(), out.publishOnWg("app", "10.10.0.2", 18001, 5678).toYaml());
    }
}
