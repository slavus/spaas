package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupInstallerTest {

    static final String PASSWORD = "restic-lozinka-alfa";
    static final String NODE_SECRET = "node-tajna-123";
    static final String ADMIN_SECRET = "admin-tajna-brisanje-999";
    static final String PS = "{\"Service\":\"alfa\",\"State\":\"running\",\"Health\":\"\"}\n";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    RecordingExecutor edge;
    byte[] envAge;

    static String compose(String name) {
        return """
                services:
                  %s:
                    image: nginx:1
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "1", memory: 256M}
                networks:
                  internal: {}
                """.formatted(name);
    }

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        List<String> rcpt = List.of(age.recipient());
        envAge = crypto.encrypt(new EnvFile(List.of()).with("A", "1").serialize(), rcpt);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                backup:
                  url: s3:https://s3.example/bucket
                """));
        files.put(Recipients.PATH, utf8(age.recipient() + "\n"));
        files.put("nodes/edge.yml", utf8("name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n"));
        files.put("caddy/Caddyfile", utf8("# caddy v1\n"));
        files.put("services/alfa/compose.yml", utf8(compose("alfa")));
        files.put("services/alfa/app.yml", spec("alfa", null));
        files.put("services/alfa/.env.age", envAge);
        files.put("services/legacy/app.yml", RepoYaml.write(new ServiceSpec("legacy", "edge", null, null, null, null,
                null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/legacy", "legacy",
                        List.of("docker-compose.yml"), List.of()))));
        files.put(RepoPaths.resticPassword("alfa"), crypto.encrypt(utf8(PASSWORD), rcpt));
        files.put(RepoPaths.nodeBackupCreds("edge"),
                crypto.encrypt(new EnvFile(List.of()).with("AWS_SECRET_ACCESS_KEY", NODE_SECRET).serialize(), rcpt));
        files.put(RepoPaths.backupAdmin(),
                crypto.encrypt(new EnvFile(List.of()).with("AWS_SECRET_ACCESS_KEY", ADMIN_SECRET).serialize(), rcpt));
        remoteCommit(files);
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor()
                .spaasCaddy("/services/caddy")
                .when(" ps --format json", new ExecResult(0, PS, ""))
                .when("docker inspect", new ExecResult(0, "true\n", ""));
    }

    private BackupInstaller installer() {
        return new BackupInstaller(store, n -> edge, crypto, age::identity);
    }

    private static byte[] spec(String name, ServiceSpec.Backup backup) {
        return RepoYaml.write(new ServiceSpec(name, "edge", null, null, null, null, backup, null));
    }

    private static ServiceSpec.Backup schedule(String cron) {
        return new ServiceSpec.Backup(null, cron, null, null, null, null);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private Optional<RecordingExecutor.Event> lastWrite(String path) {
        return edge.writes().stream().filter(e -> e.path().equals(path)).reduce((a, b) -> b);
    }

    private String crontab() {
        return text(edge.read(BackupInstaller.CRONTAB).orElseThrow());
    }

    private static String line(String cron, String svc) {
        return cron + " /etc/spaas/backup/" + svc + ".sh >> /backups/" + svc + "/backup.log 2>&1";
    }

    private void remoteCommit(Map<String, byte[]> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    @Test
    void installsScriptPasswordCrontabWithJitter() {
        int off = BackupInstaller.minuteOffset("alfa");
        assertTrue(off >= 0 && off <= 9);

        installer().installService("alfa");

        RecordingExecutor.Event script = lastWrite("/etc/spaas/backup/alfa.sh").orElseThrow();
        assertEquals("700", script.mode());
        assertTrue(text(script.content()).contains("SVC=alfa"));
        assertTrue(text(script.content()).contains("s3:https://s3.example/bucket/spaas/alfa"), "offsite cilj");
        RecordingExecutor.Event env = lastWrite("/etc/spaas/backup/alfa/env.age").orElseThrow();
        assertArrayEquals(envAge, env.content());
        RecordingExecutor.Event pass = lastWrite("/etc/spaas/restic/alfa.pass").orElseThrow();
        assertEquals("600", pass.mode());
        assertEquals(PASSWORD, text(pass.content()));
        RecordingExecutor.Event nodeEnv = lastWrite("/etc/spaas/restic/node.env").orElseThrow();
        assertEquals("600", nodeEnv.mode());
        assertTrue(text(nodeEnv.content()).contains("AWS_SECRET_ACCESS_KEY=" + NODE_SECRET));
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line(off + " */6 * * *", "alfa"))), crontab());
        assertTrue(edge.commands().stream().anyMatch(c -> c.startsWith("mkdir -p") && c.contains("/backups/alfa")),
                edge.commands().toString());
        assertTrue(installer().errors().isEmpty());

        // veliki _data: jednom dnevno u 3
        edge.when("du -sb", new ExecResult(0, (200L * 1000 * 1000 * 1000) + "\t/services/alfa/_data\n", ""));
        edge.events().clear();
        installer().installService("alfa");
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line(off + " 3 * * *", "alfa"))), crontab());
    }

    @Test
    void scheduleOffsetRules() {
        assertEquals("37 2 * * *", BackupInstaller.withOffset("30 2 * * *", 7));
        assertEquals("3 0 * * *", BackupInstaller.withOffset("56 0 * * *", 7));
        assertEquals("3-59/15 * * * *", BackupInstaller.withOffset("*/15 * * * *", 3));
        assertEquals("*/5 * * * *", BackupInstaller.withOffset("*/5 * * * *", 5));
        assertEquals("1-59/5 * * * *", BackupInstaller.withOffset("*/5 * * * *", 6));
        assertEquals("* * * * *", BackupInstaller.withOffset("* * * * *", 4));
        assertEquals("0,30 * * * *", BackupInstaller.withOffset("0,30 * * * *", 4));
        assertEquals("4 0 * * *", BackupInstaller.withOffset("@daily", 4));
        assertEquals("4 3 * * mon-fri", BackupInstaller.withOffset("0 3 * * mon-fri", 4));
        for (String bad : List.of("0 3 * *", "61 * * * *", "0 3 * * * /bin/sh", "0 3 * * *\n* * * * * x",
                "0 25 * * *", "*/0 * * * *", "0 3 ? * *", "@reboot")) {
            assertThrows(IllegalArgumentException.class, () -> BackupInstaller.withOffset(bad, 1), bad);
        }
    }

    @Test
    void invalidPlanKeepsOldScript() throws Exception {
        String oldLine = line("5 4 * * *", "alfa");
        edge.seed("/etc/spaas/backup/alfa.sh", utf8("# stara skripta\n"));
        edge.seed(BackupInstaller.CRONTAB, utf8(oldLine + "\n"));
        remoteCommit(Map.of("services/alfa/app.yml",
                spec("alfa", new ServiceSpec.Backup("nepostojeci", null, null, null, null, null))));
        store.fetchAndFastForward();
        BackupInstaller installer = installer();

        installer.installService("alfa");

        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isEmpty(), "postojeća skripta ostaje");
        assertEquals("# stara skripta\n", text(edge.read("/etc/spaas/backup/alfa.sh").orElseThrow()));
        assertTrue(crontab().lines().anyMatch(oldLine::equals), crontab());
        assertTrue(installer.errors().get("alfa").contains("Nepoznat način backupa"), installer.errors().toString());

        // neispravan raspored jednako: stara skripta i redak ostaju
        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa", schedule("0 3 * * * rm -rf /"))));
        store.fetchAndFastForward();
        installer.installService("alfa");
        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isEmpty());
        assertTrue(crontab().lines().anyMatch(oldLine::equals), crontab());
        assertTrue(installer.errors().get("alfa").contains("raspored"), installer.errors().toString());

        // ispravak briše grešku
        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa", schedule("0 2 * * *"))));
        store.fetchAndFastForward();
        installer.installService("alfa");
        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isPresent());
        assertFalse(installer.errors().containsKey("alfa"));
    }

    @Test
    void deploysSpaasNodeWhenMissing() throws Exception {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object: spaas-node"));

        installer().installNode("edge");

        byte[] expected = Files.readAllBytes(Path.of("..", "deploy", "node", "compose.yml"));
        assertArrayEquals(expected, lastWrite("/etc/spaas/node/compose.yml").orElseThrow().content());
        String env = text(lastWrite("/etc/spaas/node/.env").orElseThrow().content());
        assertTrue(env.lines().anyMatch("SPAAS_BASE=/services"::equals), env);
        assertTrue(edge.commands().stream().anyMatch(c -> c.equals(
                "docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d")),
                edge.commands().toString());

        // radi i ništa se nije promijenilo: bez ponovnog deploya
        RecordingExecutor running = new RecordingExecutor()
                .seed("/etc/spaas/node/compose.yml", expected)
                .seed("/etc/spaas/node/.env", utf8(env))
                .when("docker inspect", new ExecResult(0, "true\n", ""));
        edge = running;
        installer().installNode("edge");
        assertTrue(running.writes().stream().noneMatch(e -> e.path().startsWith("/etc/spaas/node/")));
        assertTrue(running.commands().stream().noneMatch(c -> c.contains("spaas-node up")));

        // promijenjen .env (druga osnovna putanja): ponovni deploy iako radi
        running.seed("/etc/spaas/node/.env", utf8("SPAAS_BASE=/stara\n"));
        installer().installNode("edge");
        assertTrue(running.commands().stream().anyMatch(c -> c.contains("--project-name spaas-node up -d")));
    }

    @Test
    void unmanagedServiceGetsNoSchedule() {
        edge.seed(BackupInstaller.CRONTAB, utf8(line("1 1 * * *", "legacy") + "\n" + line("2 2 * * *", "obrisan")
                + "\n"));

        installer().installNode("edge");

        assertTrue(edge.writes().stream().noneMatch(e -> e.path().contains("legacy")), edge.writes().toString());
        String crontab = crontab();
        assertFalse(crontab.contains("legacy"), crontab);
        assertFalse(crontab.contains("obrisan"), crontab);
        assertTrue(crontab.contains("/etc/spaas/backup/alfa.sh"), crontab);
    }

    @Test
    void appYmlBackupChangeViaWatcherReinstalls() throws Exception {
        ApplyState applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        BackupInstaller installer = installer();
        RepoWatcher w = new RepoWatcher(store, n -> edge, deployer, new CaddyApplier(), crypto, age::identity,
                applyState, installer);
        w.sync();
        assertNull(w.lastError());
        edge.events().clear();
        int off = BackupInstaller.minuteOffset("alfa");

        remoteCommit(Map.of("services/alfa/app.yml",
                spec("alfa", new ServiceSpec.Backup("online", "15 1 * * *", null, null, null, null))));
        w.sync();

        assertNull(w.lastError());
        String script = text(lastWrite("/etc/spaas/backup/alfa.sh").orElseThrow().content());
        assertTrue(script.contains("PLANNED_MODE=online"), script);
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line((15 + off) + " 1 * * *", "alfa"))), crontab());

        // greška instalacije ne ruši primjenu
        RecordingExecutor failing = edge.when("mkdir -p /etc/spaas/backup", new ExecResult(1, "", "disk pun"));
        edge = failing;
        remoteCommit(Map.of("services/alfa/compose.yml", utf8(compose("alfa").replace("nginx:1", "nginx:2"))));
        w.sync();
        assertNull(w.lastError());
        assertTrue(applyState.pendingServices().isEmpty());
        assertFalse(installer.errors().isEmpty());
    }

    @Test
    void adminCredsNeverWritten() {
        BackupInstaller installer = installer();
        installer.installNode("edge");
        installer.installService("alfa");
        installer.installAll();

        assertFalse(edge.writes().isEmpty());
        for (RecordingExecutor.Event e : edge.writes()) {
            assertFalse(e.path().contains("backup-admin"), e.path());
            assertFalse(text(e.content()).contains(ADMIN_SECRET), e.path());
        }
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains(ADMIN_SECRET) || c.contains("backup-admin")));
    }
}
