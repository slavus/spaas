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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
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
    static final String PS = "{\"Service\":\"alfa\",\"State\":\"running\",\"Health\":\"\"}\n"
            + "{\"Service\":\"gama\",\"State\":\"running\",\"Health\":\"\"}\n";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    RecordingExecutor edge;
    BackupInstallErrors errorStore;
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
        errorStore = new BackupInstallErrors(TestDb.create(tmp.resolve("errors.db")));
        edge = new RecordingExecutor()
                .spaasCaddy("/services/caddy")
                .when(" ps --format json", new ExecResult(0, PS, ""))
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""));
    }

    private BackupInstaller installer() {
        return new BackupInstaller(store, n -> edge, crypto, age::identity, errorStore);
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

    /**
     * {@code restic backup} u {@code spaas-node} (paketi od 16 MiB, više istovremenih uploada) prelazi 128 MiB već na
     * snimci od ~100 MB i jezgra ga ubije (izlaz 137; BackupE2EIT, sigurnosna snimka postgresa): granica mora
     * ostaviti mjesta resticu.
     */
    @Test
    void spaasNodeMemoryLimitLeavesRoomForRestic() throws Exception {
        String compose;
        try (var in = BackupInstaller.class.getResourceAsStream(BackupInstaller.NODE_COMPOSE_RESOURCE)) {
            compose = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var m = java.util.regex.Pattern.compile("(?m)^\\s*mem_limit:\\s*(\\d+)([mg])\\s*$").matcher(compose);
        assertTrue(m.find(), compose);
        long mib = Long.parseLong(m.group(1)) * (m.group(2).equals("g") ? 1024 : 1);
        assertTrue(mib >= 1024, "mem_limit spaas-node: " + mib + " MiB");
        // Go runtime resticа čisti memoriju prije granice kontejnera, umjesto da ga jezgra ubije
        assertTrue(compose.contains("GOMEMLIMIT: 768MiB"), compose);
    }

    static final String BACKUP_PUB = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl"
            + " spaas-backup@edge";

    /**
     * SSH ključ backupa (SFTP) generira se na nodeu pod {@code umask 077} i ne napušta ga, kao WG ključ: kontroler
     * čita samo {@code .pub}, koji ide u {@code nodes/<n>.yml backupSshKey}. Ponovna instalacija ne mijenja ključ.
     */
    @Test
    void backupKeyNeverLeavesNode() throws Exception {
        edge.when(c -> c.contains("ssh-keygen"), () -> new ExecResult(0, BACKUP_PUB + "\n", ""));

        installer().installNode("edge");

        String keygen = edge.commands().stream().filter(c -> c.contains("ssh-keygen")).findFirst().orElseThrow();
        assertTrue(keygen.startsWith("umask 077 && mkdir -p /etc/spaas/ssh && chmod 700 /etc/spaas/ssh"), keygen);
        assertTrue(keygen.contains("ssh-keygen -q -t ed25519 -N '' -C spaas-backup@edge"
                + " -f /etc/spaas/ssh/backup_ed25519"), keygen);
        // postojeći ključ se nikad ne prepisuje
        assertTrue(keygen.contains("[ -f /etc/spaas/ssh/backup_ed25519 ]"), keygen);
        assertTrue(keygen.endsWith("cat /etc/spaas/ssh/backup_ed25519.pub"), keygen);
        for (String c : edge.commands()) {
            assertFalse(c.matches("(?s).*\\bcat\\b[^|;&]*/etc/spaas/ssh/backup_ed25519(\\s.*)?$"), c);
        }
        assertFalse(edge.reads().stream().anyMatch(p -> p.startsWith("/etc/spaas/ssh/backup_ed25519")),
                edge.reads().toString());
        assertTrue(edge.writes().stream().noneMatch(w -> w.path().startsWith("/etc/spaas/ssh/")),
                "kontroler ne piše ključ (ni known_hosts bez sftp cilja)");
        assertTrue(errorStore.all().isEmpty(), errorStore.all().toString());

        store.fetchAndFastForward();
        assertEquals(BACKUP_PUB, net.slavus.spaas.change.ClusterState.load(store).nodes().get("edge").backupSshKey());
        assertTrue(store.log(1, null).get(0).message().contains("edge"), store.log(1, null).get(0).message());

        // ista javna polovica: nema novog commita
        String head = store.head();
        installer().installNode("edge");
        store.fetchAndFastForward();
        assertEquals(head, store.head());
    }

    /** Uz SFTP cilj svaki node dobiva known_hosts samo s potvrđenim host ključem cilja (port iz adrese). */
    @Test
    void sftpKnownHostsPinnedOnNode() throws Exception {
        remoteCommit(Map.of("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                backup:
                  url: sftp:u123456@u123456.your-storagebox.de:/spaas
                  sftpHostKey: %s
                """.formatted(BackupTargetServiceTest.HOST_KEY))));
        store.fetchAndFastForward();
        edge.when(c -> c.contains("ssh-keygen"), () -> new ExecResult(0, BACKUP_PUB + "\n", ""));

        installer().installNode("edge");

        RecordingExecutor.Event kh = lastWrite(SftpTarget.KNOWN_HOSTS).orElseThrow();
        assertEquals("[u123456.your-storagebox.de]:23 " + BackupTargetServiceTest.HOST_KEY + "\n", text(kh.content()));
        assertEquals("644", kh.mode());
        // redoslijed: spaas-node (novi image) pa ključ noda pa known_hosts
        List<RecordingExecutor.Event> ev = edge.events();
        int up = eventIndex(ev, e -> !e.isWrite() && e.command().contains("--project-name spaas-node up -d"));
        int keygen = eventIndex(ev, e -> !e.isWrite() && e.command().contains("ssh-keygen"));
        int known = eventIndex(ev, e -> e.isWrite() && e.path().equals(SftpTarget.KNOWN_HOSTS));
        assertTrue(up >= 0 && up < keygen && keygen < known, ev.toString());
        assertTrue(errorStore.all().isEmpty(), errorStore.all().toString());
        String script = text(edge.read("/etc/spaas/backup/alfa.sh").orElseThrow());
        assertTrue(script.contains("restic" + SftpTarget.resticOption("sftp:u123456@u123456.your-storagebox.de:/spaas")
                + " backup "), script);
    }

    /** Bez SFTP cilja neuspjelo generiranje ključa (npr. nema ssh-keygena) ne ruši pripremu noda. */
    @Test
    void keygenFailureOnlyFailsNodeWithSftpTarget() throws Exception {
        edge.when(c -> c.contains("ssh-keygen"), () -> new ExecResult(127, "", "ssh-keygen: not found"));
        installer().installNode("edge");
        assertFalse(errorStore.all().containsKey(BackupInstaller.NODE_ERROR_PREFIX + "edge"), errorStore.all().toString());

        remoteCommit(Map.of("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                backup:
                  url: sftp:u123456@u123456.your-storagebox.de:/spaas
                  sftpHostKey: %s
                """.formatted(BackupTargetServiceTest.HOST_KEY))));
        store.fetchAndFastForward();
        installer().installNode("edge");
        assertTrue(errorStore.all().getOrDefault(BackupInstaller.NODE_ERROR_PREFIX + "edge", "")
                .contains("ssh-keygen"), errorStore.all().toString());
    }

    /**
     * Neuspjeh SFTP koraka (ključ noda) ne smije ostaviti stari spaas-node: novi image i compose primjenjuju se prije
     * ključa, pa nakon greške noda kontejner već radi s novim imageom (ssh).
     */
    @Test
    void spaasNodeUpdatedBeforeSftpKeyWork() throws Exception {
        remoteCommit(Map.of("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                backup:
                  url: sftp:u123456@u123456.your-storagebox.de:/spaas
                  sftpHostKey: %s
                """.formatted(BackupTargetServiceTest.HOST_KEY))));
        store.fetchAndFastForward();
        edge.when(c -> c.contains("ssh-keygen"), () -> new ExecResult(1, "", "ssh-keygen: disk pun"));

        installer().installNode("edge");

        assertTrue(errorStore.all().getOrDefault(BackupInstaller.NODE_ERROR_PREFIX + "edge", "")
                .contains("ssh-keygen"), errorStore.all().toString());
        List<RecordingExecutor.Event> ev = edge.events();
        int up = eventIndex(ev, e -> !e.isWrite() && e.command().contains("--project-name spaas-node up -d"));
        int keygen = eventIndex(ev, e -> !e.isWrite() && e.command().contains("ssh-keygen"));
        assertTrue(up >= 0 && up < keygen, "spaas-node prije ključa: " + ev);
        assertTrue(lastWrite(BackupInstaller.NODE_DOTENV).map(w -> text(w.content()))
                .orElseThrow().contains(net.slavus.spaas.SpaasImages.node()));
    }

    /**
     * Instalacija pozvana unutar RepoLocka (npr. iz drugog toka nad repoom) ne commita odmah, ali javni ključ se
     * zapiše čim pozivatelj otpusti bravu.
     */
    @Test
    void backupKeyRecordedAfterCallerReleasesRepoLock() throws Exception {
        edge.when(c -> c.contains("ssh-keygen"), () -> new ExecResult(0, BACKUP_PUB + "\n", ""));
        BackupInstaller installer = installer();
        String head = store.head();

        RepoLock.run(() -> {
            installer.installNode("edge");
            assertEquals(head, store.head(), "nema commita dok pozivatelj drži RepoLock");
        });

        String key = null;
        long end = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while (key == null && System.nanoTime() < end) {
            Thread.sleep(50);
            key = RepoLock.run(() -> {
                store.fetchAndFastForward();
                return net.slavus.spaas.change.ClusterState.load(store).nodes().get("edge").backupSshKey();
            });
        }
        assertEquals(BACKUP_PUB, key);
    }

    private static int eventIndex(List<RecordingExecutor.Event> events,
            java.util.function.Predicate<RecordingExecutor.Event> p) {
        for (int i = 0; i < events.size(); i++) {
            if (p.test(events.get(i))) {
                return i;
            }
        }
        return -1;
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

        // veliki _data (servis još nije u rasporedu): jednom dnevno u 3
        edge.when("du -sb", new ExecResult(0, (200L * 1000 * 1000 * 1000) + "\t/services/alfa/_data\n", ""));
        edge.seed(BackupInstaller.CRONTAB, new byte[0]);
        edge.events().clear();
        installer().installService("alfa");
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line(off + " 3 * * *", "alfa"))), crontab());
    }

    /**
     * Instalacija cijelog noda preskače zauzete i neprimijenjene servise (npr. premještanje s nepoznatim stanjem
     * commita): njihova skripta i redak crontaba se ne diraju.
     */
    @Test
    void installNodeSkipsBusyOrUnappliedServices() {
        BackupInstaller i = installer();
        i.skipWith(() -> java.util.Set.of("alfa"));

        i.installNode("edge");

        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isEmpty(), "skripta zauzetog servisa nije dirana");
        String cron = edge.read(BackupInstaller.CRONTAB).map(BackupInstallerTest::text).orElse("");
        assertTrue(cron.lines().noneMatch(l -> l.contains("/alfa.sh")), cron);

        i.skipWith(java.util.Set::of);
        i.installNode("edge");
        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isPresent());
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
                "0 25 * * *", "*/0 * * * *", "0 3 ? * *", "@reboot", "50-10 * * * *", "*/90 * * * *",
                "0 */24 * * *", "0 0 * * fri-mon")) {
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

    /**
     * Hook s neispravnim navodnicima: skripta ne prolazi {@code bash -n}, pa se ne instalira (radna skripta ostaje),
     * a greška je zabilježena za servis. Hook s komentarom na kraju prolazi.
     */
    @Test
    void scriptFailingBashSyntaxCheckKeepsOldScript() throws Exception {
        edge.seed("/etc/spaas/backup/alfa.sh", utf8("# stara skripta\n"));
        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa",
                new ServiceSpec.Backup(null, null, null, null, List.of("echo \"nezatvoreno"), null))));
        store.fetchAndFastForward();
        BackupInstaller installer = installer();

        installer.installService("alfa");

        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isEmpty(), "postojeća skripta ostaje");
        assertTrue(installer.errors().get("alfa").contains("bash -n"), installer.errors().toString());

        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa",
                new ServiceSpec.Backup(null, null, null, null, List.of("echo pre # komentar"), null))));
        store.fetchAndFastForward();
        installer.installService("alfa");
        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isPresent());
        assertFalse(installer.errors().containsKey("alfa"), installer.errors().toString());
    }

    /**
     * spaas-node se ne obnavlja dok neki backup drži svoj flock (obnova bi ga ubila usred zaustavljenog servisa):
     * greška noda ostaje, a sljedeća instalacija pokušava ponovno.
     */
    @Test
    void spaasNodeNotRecreatedWhileBackupHoldsLock() throws Exception {
        java.util.concurrent.atomic.AtomicBoolean busy = new java.util.concurrent.atomic.AtomicBoolean(true);
        edge = new RecordingExecutor()
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.contains("flock -n"),
                        () -> busy.get() ? new ExecResult(3, "web crm\n", "") : new ExecResult(0, "", ""));
        BackupInstaller installer = installer();

        installer.installNode("edge");

        List<String> cmds = edge.commands();
        String check = cmds.stream().filter(c -> c.contains("flock -n")).findFirst().orElseThrow();
        assertTrue(check.startsWith("docker exec spaas-node bash -c ") && check.contains("/backups/*/.lock"), check);
        assertTrue(cmds.stream().noneMatch(c -> c.contains("spaas-node up -d")), cmds.toString());
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().startsWith("/etc/spaas/node/")));
        assertTrue(installer.errors().get("node:edge").contains("web crm"), installer.errors().toString());

        // backup završio: obnova
        busy.set(false);
        installer.installNode("edge");
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("spaas-node up -d")));
        assertFalse(installer.errors().containsKey("node:edge"), installer.errors().toString());
    }

    /**
     * Node sa starim imageom (npr. spaas/node:0.5.0) i kolektorom koji radi: dok backup drži flock, uvođenje (rollout)
     * ga ne prebacuje — nema pulla, builda ni {@code up}, a greška dolazi iz same instalacije.
     */
    @Test
    void oldImageNodeNotSwitchedWhileBackupRuns() throws Exception {
        edge = new RecordingExecutor()
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.contains("flock -n"), () -> new ExecResult(3, "web\n", ""));
        edge.seed(BackupInstaller.NODE_DOTENV, utf8("SPAAS_BASE=/srv\nSPAAS_NODE_IMAGE=spaas/node:0.5.0\n"));
        BackupInstaller installer = installer();

        String error = installer.installNodeChecked("edge");

        assertTrue(error != null && error.contains("web"), String.valueOf(error));
        List<String> cmds = edge.commands();
        assertTrue(cmds.stream().noneMatch(c -> c.contains("docker pull") || c.startsWith("docker build")
                || c.contains("spaas-node up -d")), cmds.toString());
        assertTrue(installer.nodeImageOutdated("edge"));
    }

    /**
     * Jednokratni kontejneri (vraćanje, SFTP održavanje) dobivaju vjerodajnice backupa, pa image biraju samo iz onoga
     * što je spaas sam zapisao: {@link net.slavus.spaas.SpaasImages#node()}, inače {@code SPAAS_NODE_IMAGE} iz
     * {@code .env} spaas-nodea ako je ime spaas-node imagea i postoji na nodeu; inače jasna greška (izlaz 1).
     */
    @Test
    void nodeImageSelectUsesOnlySpaasWrittenImage(@org.junit.jupiter.api.io.TempDir Path tmp) throws Exception {
        Path docker = tmp.resolve("docker");
        Path present = Files.createDirectories(tmp.resolve("present"));
        // docker image inspect <ref>: postoji ako u present/ postoji datoteka s imenom ref (/ -> _)
        Files.writeString(docker, "#!/bin/sh\n"
                + "if [ \"$1 $2\" = \"image inspect\" ]; then f=$(printf '%s' \"$3\" | tr / _); [ -f " + present
                + "/\"$f\" ]; exit $?; fi\n"
                + "if [ \"$1\" = inspect ]; then echo evil/thing:1; exit 0; fi\nexit 9\n");
        docker.toFile().setExecutable(true);
        Path env = tmp.resolve("node.env");
        record R(int code, String out, String err) {}
        java.util.function.Supplier<R> run = () -> {
            try {
                ProcessBuilder pb = new ProcessBuilder("sh", "-c",
                        BackupInstaller.nodeImageSelect(env.toString()) + "printf '%s' " + BackupInstaller.nodeImageRef());
                pb.environment().put("PATH", tmp + ":" + System.getenv("PATH"));
                Process pr = pb.start();
                String out = new String(pr.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                String err = new String(pr.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
                return new R(pr.waitFor(), out, err);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        String node = net.slavus.spaas.SpaasImages.node();
        // ništa: jasna greška, docker run se ne izvodi
        R none = run.get();
        assertEquals(1, none.code());
        assertTrue(none.err().contains("spaas-node image nije na nodeu"), none.err());
        // tuđi image u .env (ili tuđi kontejner spaas-node): ne
        Files.writeString(env, "SPAAS_BASE=/srv\nSPAAS_NODE_IMAGE=evil/thing:1\n");
        Files.writeString(present.resolve("evil_thing:1"), "");
        assertEquals(1, run.get().code());
        // stari spaas-node iz .env, postoji na nodeu
        Files.writeString(env, "SPAAS_BASE=/srv\nSPAAS_NODE_IMAGE=spaas/node:0.5.0\n");
        assertEquals(1, run.get().code(), "iz .env, ali ga nema na nodeu");
        Files.writeString(present.resolve("spaas_node:0.5.0"), "");
        assertEquals(new R(0, "spaas/node:0.5.0", ""), run.get());
        // trenutni image ima prednost
        Files.writeString(present.resolve(node.replace('/', '_')), "");
        assertEquals(new R(0, node, ""), run.get());
    }

    /** Korak posla kaže kako je image došao na node i zašto (npr. registry odbio pull). */
    @Test
    void installStepShowsImageOutcome() {
        edge = new RecordingExecutor()
                .when("docker image inspect '", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(1, "", "denied: permission_denied"))
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        net.slavus.spaas.jobs.JobService jobs = new net.slavus.spaas.jobs.JobService(
                new net.slavus.spaas.auth.Audit() {
                    @Override
                    public void record(String user, String action, String object) {}
                });
        BackupInstaller installer = installer();
        String id = jobs.start("instalacija", "ana", job -> installer.installNode("edge", job.step("spaas-node")));
        net.slavus.spaas.jobs.Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(java.time.Duration.ofSeconds(20)));
        String detail = job.snapshot().steps().get(0).detail();
        assertTrue(detail.contains(net.slavus.spaas.SpaasImages.node()) && detail.contains("izgrađen")
                && detail.contains("permission_denied"), detail);
    }

    /**
     * Provjera prije obnove spaas-node s pravim bashom i flockom: zauzet lock (backup radi) i svježa oznaka vraćanja
     * (vraćanje ili provjera vraćanja u tijeku) blokiraju obnovu; zastarjela oznaka i slobodan lock ne.
     */
    @Test
    void busyCheckSeesHeldLocksAndFreshRestoreMarkers() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(new ProcessBuilder("flock", "--version").start().waitFor() == 0);
        Path backups = Files.createDirectories(tmp.resolve("backups"));
        for (String svc : List.of("web", "crm", "idle", "old")) {
            Files.createDirectories(backups.resolve(svc));
            Files.writeString(backups.resolve(svc + "/.lock"), "");
        }
        Files.writeString(backups.resolve("crm/.restore-running"), "");
        Path stale = backups.resolve("old/.restore-running");
        Files.writeString(stale, "");
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.from(
                java.time.Instant.now().minus(Duration.ofHours(13))));
        // -o: lock drži samo flock, ne i sleep, pa destroy() oslobađa lock
        Process holder = new ProcessBuilder("flock", "-o", backups.resolve("web/.lock").toString(), "sleep", "30")
                .start();
        try {
            Thread.sleep(300);
            Process p = new ProcessBuilder("bash", "-c", BackupInstaller.busyCheck(backups.toString()))
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            assertEquals(3, p.waitFor(), out);
            assertTrue(out.contains("web") && out.contains("crm"), out);
            assertFalse(out.contains("idle") || out.contains("old"), out);
        } finally {
            holder.destroy();
        }
        holder.waitFor();
        Files.delete(backups.resolve("crm/.restore-running"));
        Process p = new ProcessBuilder("bash", "-c", BackupInstaller.busyCheck(backups.toString())).start();
        assertEquals(0, p.waitFor());
    }

    @Test
    void installNodeStepReportsItsOwnResult() throws Exception {
        var jobs = new net.slavus.spaas.jobs.JobService(new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        // zajednička tablica grešaka može imati tuđi (zastarjeli ili istodobni) unos za node: korak ga ne čita
        BackupInstallErrors shared = new BackupInstallErrors(TestDb.create(tmp.resolve("shared.db"))) {
            @Override
            public java.util.Map<String, String> all() {
                return java.util.Map.of(BackupInstaller.NODE_ERROR_PREFIX + "edge", "tuđa greška");
            }
        };
        BackupInstaller installer = new BackupInstaller(store, n -> edge, crypto, age::identity, shared);
        boolean[] ok = new boolean[1];
        var job = jobs.get(jobs.start("t", "admin", j -> ok[0] = installer.installNode("edge", j.step("s"))))
                .orElseThrow();
        assertTrue(job.await(java.time.Duration.ofSeconds(30)));
        assertTrue(ok[0], job.snapshot().log());
        assertEquals("ok", job.snapshot().steps().get(0).status());

        edge = new RecordingExecutor().when("mkdir -p /etc/spaas/backup", new ExecResult(1, "", "disk pun"));
        var failed = jobs.get(jobs.start("t", "admin", j -> ok[0] = installer.installNode("edge", j.step("s"))))
                .orElseThrow();
        assertTrue(failed.await(java.time.Duration.ofSeconds(30)));
        assertFalse(ok[0]);
        assertTrue(failed.snapshot().steps().get(0).detail().contains("disk pun"),
                failed.snapshot().steps().get(0).detail());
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
                "docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d node")),
                edge.commands().toString());

        // radi i ništa se nije promijenilo: bez ponovnog deploya
        RecordingExecutor running = new RecordingExecutor()
                .seed("/etc/spaas/node/compose.yml", expected)
                .seed("/etc/spaas/node/.env", utf8(env))
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""));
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

    /** GitStore koji broji dohvate s remotea. */
    private static GitStore countingFetches(GitStore delegate, AtomicInteger fetches) {
        return (GitStore) Proxy.newProxyInstance(GitStore.class.getClassLoader(), new Class<?>[] {GitStore.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("fetchAndFastForward")) {
                        fetches.incrementAndGet();
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** Naredba ili zapis instalatera backupa (ne deployera ni Caddyja). */
    private static boolean installerWork(String s) {
        return s != null && (s.contains("/etc/spaas") || s.startsWith("du -sb") || s.contains("spaas-node")
                || s.contains("spaas/node"));
    }

    /** Bilježi rad instalatera obavljen dok se drži RepoLock. */
    private static NodeExecutor lockChecking(RecordingExecutor delegate, List<String> violations) {
        return new NodeExecutor() {
            private void check(String what) {
                if (installerWork(what) && RepoLock.heldByCurrentThread()) {
                    violations.add(what);
                }
            }

            @Override
            public ExecResult exec(String command, Duration timeout) {
                check(command);
                return delegate.exec(command, timeout);
            }

            @Override
            public ExecResult exec(String command, byte[] stdin, Duration timeout) {
                check(command);
                return delegate.exec(command, stdin, timeout);
            }

            @Override
            public void write(String path, byte[] content, String mode) {
                check(path);
                delegate.write(path, content, mode);
            }

            @Override
            public Optional<byte[]> read(String path) {
                return delegate.read(path);
            }

            @Override
            public void close() {}
        };
    }

    @Test
    void watcherInstallNeverFetchesAndRunsOutsideRepoLock() throws Exception {
        AtomicInteger fetches = new AtomicInteger();
        GitStore git = countingFetches(store, fetches);
        List<String> violations = new java.util.ArrayList<>();
        ApplyState applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        BackupInstaller installer = new BackupInstaller(git, n -> lockChecking(edge, violations), crypto,
                age::identity, errorStore);
        RepoWatcher w = new RepoWatcher(git, n -> lockChecking(edge, violations), deployer, new CaddyApplier(),
                crypto, age::identity, applyState, installer);
        w.sync();
        assertNull(w.lastError());

        // novi servis bez restic lozinke (npr. iz vremena prije backupa)
        remoteCommit(Map.of("services/gama/compose.yml", utf8(compose("gama")),
                "services/gama/app.yml", spec("gama", null), "services/gama/.env.age", envAge));
        edge.events().clear();
        fetches.set(0);
        w.sync();

        // lozinka se generira nakon otpuštanja RepoLocka (vlastiti dohvat i commit), pa se instalira i .pass
        assertNull(w.lastError());
        assertTrue(lastWrite("/etc/spaas/backup/gama.sh").isPresent());
        byte[] cipher = store.read(RepoPaths.resticPassword("gama")).orElseThrow();
        assertEquals(text(crypto.decrypt(cipher, age.identity())),
                text(lastWrite("/etc/spaas/restic/gama.pass").orElseThrow().content()));
        assertTrue(store.log(5, "secrets/restic").stream().anyMatch(c -> c.message().contains("gama: restic lozinka")));
        assertFalse(installer.errors().containsKey("gama"), installer.errors().toString());
        assertEquals(List.of(), violations, "rad na nodeu nakon otpuštanja RepoLocka");

        // sama instalacija servisa nikad ne dohvaća s remotea
        fetches.set(0);
        installer.installService("gama");
        assertEquals(0, fetches.get());
    }

    @Test
    void guiSaveOfServiceWithoutPasswordGeneratesIt() throws Exception {
        remoteCommit(Map.of("services/gama/compose.yml", utf8(compose("gama")),
                "services/gama/app.yml", spec("gama", null), "services/gama/.env.age", envAge));
        store.fetchAndFastForward();
        ApplyState applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        ChangeService changes = new ChangeService(store, n -> edge, audit, crypto, age::identity, deployer,
                new CaddyApplier(), applyState, installer());

        changes.save(new ChangeRequest("gama", utf8(compose("gama").replace("nginx:1", "nginx:2")),
                new ServiceSpec("gama", "edge", null, null, null, null, null, null), null, "gama: gui", true,
                store.head(), "ana"));

        byte[] cipher = store.read(RepoPaths.resticPassword("gama")).orElseThrow();
        assertEquals(text(crypto.decrypt(cipher, age.identity())),
                text(lastWrite("/etc/spaas/restic/gama.pass").orElseThrow().content()));
    }

    @Test
    void changeServiceInstallsAfterRepoLockReleased() {
        List<String> violations = new java.util.ArrayList<>();
        ApplyState applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        BackupInstaller installer = new BackupInstaller(store, n -> lockChecking(edge, violations), crypto,
                age::identity, errorStore);
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        ChangeService changes = new ChangeService(store, n -> lockChecking(edge, violations), audit, crypto,
                age::identity, deployer, new CaddyApplier(), applyState, installer);

        changes.save(new ChangeRequest("alfa", utf8(compose("alfa")), new ServiceSpec("alfa", "edge", null, null,
                null, null, schedule("10 1 * * *"), null), null, "alfa: raspored", true, store.head(), "ana"));

        int off = BackupInstaller.minuteOffset("alfa");
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line((10 + off) + " 1 * * *", "alfa"))), crontab());
        assertEquals(List.of(), violations);
    }

    @Test
    void defaultScheduleReusesExistingLine() {
        int off = BackupInstaller.minuteOffset("alfa");
        String existing = line(BackupInstaller.withOffset(BackupInstaller.SCHEDULE_LARGE, off), "alfa");
        edge.seed(BackupInstaller.CRONTAB, utf8(existing + "\n"));

        installer().installService("alfa");

        assertTrue(edge.commands().stream().noneMatch(c -> c.startsWith("du -sb")), edge.commands().toString());
        assertTrue(crontab().lines().anyMatch(existing::equals), crontab());

        // redak iz nekadašnjeg izričitog rasporeda nije zadani: ponovno se mjeri
        edge.seed(BackupInstaller.CRONTAB, utf8(line("7 7 * * *", "alfa") + "\n"));
        installer().installService("alfa");
        assertTrue(edge.commands().stream().anyMatch(c -> c.startsWith("du -sb")), edge.commands().toString());
        assertTrue(crontab().lines().anyMatch(l -> l.equals(line(off + " */6 * * *", "alfa"))), crontab());
    }

    static final String IMAGE_DIR = "/etc/spaas/image-build/spaas-node";

    @Test
    void buildsNodeImageWhenMissing() throws Exception {
        edge = new RecordingExecutor()
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(1, "", "manifest unknown"))
                .when("docker inspect", new ExecResult(1, "", "No such object"));

        installer().installNode("edge");

        assertArrayEquals(Files.readAllBytes(Path.of("..", "images", "node", "Dockerfile")),
                lastWrite(IMAGE_DIR + "/Dockerfile").orElseThrow().content());
        assertArrayEquals(Files.readAllBytes(Path.of("..", "images", "node", "entrypoint.sh")),
                lastWrite(IMAGE_DIR + "/entrypoint.sh").orElseThrow().content());
        List<String> cmds = edge.commands();
        int pull = cmds.indexOf("timeout 300 docker pull -q '" + net.slavus.spaas.SpaasImages.node() + "'");
        int build = cmds.indexOf("docker build --label 'net.slavus.spaas.context-sha256="
                + net.slavus.spaas.SpaasImages.NODE_CONTEXT_SHA256 + "' -t '" + net.slavus.spaas.SpaasImages.node() + "' '"
                + IMAGE_DIR + "'");
        assertTrue(pull >= 0 && build > pull, cmds.toString());
        int up = cmds.indexOf("docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d node");
        assertTrue(build >= 0 && up > build, cmds.toString());

        // image postoji: bez builda
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        assertTrue(edge.commands().stream().noneMatch(c -> c.startsWith("docker build")), edge.commands().toString());
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().startsWith(IMAGE_DIR)));
        assertTrue(edge.commands().stream().noneMatch(c -> c.contains("docker pull")), edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("spaas-node up -d")));
    }

    // ---- kolektor metrika (plan 8, Task 3) ----

    static final String UP = "docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d ";

    private String deployedEnv() {
        return text(lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content());
    }

    /** Image iz registryja: bez build konteksta na nodeu. */
    @Test
    void pullsNodeImageFromRegistry() {
        edge = new RecordingExecutor()
                .when("docker image inspect -f", new ExecResult(0, net.slavus.spaas.SpaasImages.NODE_CONTEXT_SHA256, ""))
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        assertTrue(edge.commands().contains("timeout 300 docker pull -q '" + net.slavus.spaas.SpaasImages.node() + "'"),
                edge.commands().toString());
        assertTrue(edge.commands().stream().noneMatch(c -> c.startsWith("docker build")), edge.commands().toString());
        assertTrue(edge.writes().stream().noneMatch(e -> e.path().startsWith(IMAGE_DIR)));
        assertTrue(deployedEnv().contains("SPAAS_NODE_IMAGE=" + net.slavus.spaas.SpaasImages.node() + "\n"));
    }

    /** {@code SPAAS_NODE_IMAGE} u {@code .env} noda različit od trenutnog (ili bez .env) je stari image. */
    @Test
    void nodeImageOutdatedFromEnv() {
        edge = new RecordingExecutor();
        assertTrue(installer().nodeImageOutdated("edge"), "bez .env");
        edge.seed(BackupInstaller.NODE_DOTENV, utf8("SPAAS_BASE=/srv\nSPAAS_NODE_IMAGE=spaas/node:0.5.0\n"));
        assertTrue(installer().nodeImageOutdated("edge"));
        edge.seed(BackupInstaller.NODE_DOTENV, utf8("SPAAS_BASE=/srv\nSPAAS_NODE_IMAGE="
                + net.slavus.spaas.SpaasImages.node() + "\nSPAAS_METRICS_INTERVAL=15\n"));
        assertFalse(installer().nodeImageOutdated("edge"));
    }

    @Test
    void buildContextIncludesCollector() throws Exception {
        edge = new RecordingExecutor()
                .when("docker image inspect", new ExecResult(1, "", "No such image"))
                .when("docker pull", new ExecResult(1, "", "manifest unknown"))
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        RecordingExecutor.Event w = lastWrite(IMAGE_DIR + "/spaas-metrics").orElseThrow();
        assertArrayEquals(Files.readAllBytes(Path.of("..", "images", "node", "spaas-metrics")), w.content());
        assertEquals("755", w.mode());
    }

    @Test
    void nodeEnvHasMetricsInterval() {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        List<String> env = deployedEnv().lines().toList();
        assertTrue(env.contains("SPAAS_NODE_IMAGE=" + net.slavus.spaas.SpaasImages.node()), env.toString());
        assertTrue(env.contains("SPAAS_METRICS_INTERVAL=15"), env.toString());
        assertTrue(env.contains("SPAAS_METRICS_DU_INTERVAL=1800"), env.toString());
    }

    /** {@code spaas.metrics.du-interval} ide u {@code .env} kolektora; ispod 60 s (najmanje u skripti) je 60. */
    @Test
    void duIntervalFromProperty() {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        BackupInstaller i = installer();
        i.metricsDuInterval(120);
        i.installNode("edge");
        assertTrue(deployedEnv().lines().anyMatch("SPAAS_METRICS_DU_INTERVAL=120"::equals), deployedEnv());
        assertEquals(60, BackupInstaller.duInterval(10));
        assertEquals(1800, BackupInstaller.duInterval(1800));
    }

    @Test
    void edgeEnvHasCaddyCompose() {
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        assertTrue(deployedEnv().lines().anyMatch("SPAAS_CADDY_COMPOSE=/services/caddy/compose.yml"::equals),
                deployedEnv());
    }

    /**
     * Caddy koji spaas nije preuzeo (korisnikov compose u istom direktoriju, ili ga još nema): bez
     * {@code SPAAS_CADDY_COMPOSE}, pa kolektor nikad ne radi exec u tuđi Caddy.
     */
    @Test
    void edgeWithoutSpaasCaddyHasNoCaddyCompose() {
        edge = new RecordingExecutor()
                .seed("/services/caddy/compose.yml", utf8("services:\n  caddy:\n    image: caddy:2.8\n"))
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        assertFalse(deployedEnv().contains("SPAAS_CADDY_COMPOSE"), deployedEnv());

        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        assertFalse(deployedEnv().contains("SPAAS_CADDY_COMPOSE"), deployedEnv());
    }

    @Test
    void nonEdgeHasNoCaddyCompose() throws Exception {
        remoteCommit(Map.of("nodes/radnik.yml", utf8("name: radnik\naddress: 127.0.0.2\nhostKey: SHA256:y\n"
                + "basePath: /apps\n")));
        store.fetchAndFastForward();
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("radnik");
        String env = deployedEnv();
        assertTrue(env.lines().anyMatch("SPAAS_BASE=/apps"::equals), env);
        assertTrue(env.lines().anyMatch("SPAAS_METRICS_INTERVAL=15"::equals), env);
        assertFalse(env.contains("SPAAS_CADDY_COMPOSE"), env);
    }

    /**
     * Servis {@code metrics} radi i na preuzetim serverima: bez portova i bez privilegija, granice memorije i CPU-a,
     * svi mountovi osim vlastitog direktorija uzoraka i docker.sock samo za čitanje; SELinux oznaka isključena samo
     * za njega. Kontejner {@code node} ostaje kakav je bio.
     */
    @Test
    void composeHasMetricsServiceWithoutPorts() throws Exception {
        var yaml = net.slavus.spaas.Mappers.yaml();
        var compose = yaml.readTree(Path.of("..", "deploy", "node", "compose.yml").toFile());
        var m = compose.path("services").path("metrics");
        assertFalse(m.isMissingNode(), compose.toString());
        assertEquals(BackupInstaller.METRICS_CONTAINER, m.path("container_name").asText());
        assertEquals(compose.path("services").path("node").path("image").asText(), m.path("image").asText());
        assertTrue(m.path("ports").isMissingNode() && m.path("expose").isMissingNode(), m.toString());
        assertFalse(m.path("privileged").asBoolean(false), m.toString());
        assertTrue(m.path("pid").isMissingNode(), m.toString());
        assertEquals("host", m.path("network_mode").asText());
        assertEquals("96m", m.path("mem_limit").asText());
        assertEquals(0.25, m.path("cpus").asDouble());
        assertEquals("[\"spaas-metrics\",\"run\"]", m.path("command").toString());
        assertTrue(m.path("security_opt").toString().contains("label=disable"), m.toString());
        assertTrue(m.path("security_opt").toString().contains("no-new-privileges:true"), m.toString());
        assertEquals("[\"ALL\"]", m.path("cap_drop").toString());
        assertTrue(m.path("read_only").asBoolean(), m.toString());
        List<String> volumes = new java.util.ArrayList<>();
        m.path("volumes").forEach(v -> volumes.add(v.asText()));
        // ključ agenta (agent način) samo za čitanje
        assertEquals(List.of("/var/run/docker.sock:/var/run/docker.sock", "/:/host:ro,rslave",
                "/var/lib/spaas/metrics:/var/lib/spaas/metrics", "/etc/spaas/agent:/etc/spaas/agent:ro"), volumes);
        for (String v : volumes) {
            if (v.startsWith("/var/run/docker.sock:") || v.startsWith("/var/lib/spaas/metrics:")) continue;
            assertTrue(v.split(":")[2].startsWith("ro"), v);
        }
        var env = m.path("environment");
        for (String k : List.of("SPAAS_BASE", "SPAAS_METRICS_INTERVAL", "SPAAS_METRICS_DU_INTERVAL",
                "SPAAS_CADDY_COMPOSE", "SPAAS_AGENT_URL", "SPAAS_NODE")) {
            assertTrue(env.has(k), k);
        }
        assertEquals("2", env.path("GOMAXPROCS").asText(), "Go niti docker CLI-ja unutar pids_limit");
        assertEquals("[\"CMD\",\"spaas-metrics\",\"health\"]", m.path("healthcheck").path("test").toString(),
                "healthcheck imagea (supercronic) ne vrijedi za kolektor");
    }

    @Test
    void upgradeStartsNodeThenMetrics() {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        List<String> cmds = edge.commands();
        int node = cmds.indexOf(UP + "node");
        int metrics = cmds.indexOf(UP + "metrics");
        assertTrue(node >= 0 && metrics > node, cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.equals(UP.strip())), "bez up -d svih servisa: " + cmds);
    }

    /**
     * Kolektor nije obavezan: ako se ne može pokrenuti (npr. / hosta nije shared mount pa rslave ne prolazi), uklanja se
     * samo njegov kontejner, a priprema noda za backup uspijeva.
     */
    @Test
    void metricsStartFailureRemovesOnlyCollector() {
        edge = new RecordingExecutor()
                .when("docker inspect", new ExecResult(1, "", "No such object"))
                .when(UP + "metrics", new ExecResult(1, "", "path / is mounted on / but it is not a shared or slave mount"));
        BackupInstaller installer = installer();
        installer.installNode("edge");
        List<String> cmds = edge.commands();
        assertTrue(cmds.contains("docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node rm -fs metrics"),
                cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains(" rm ") && !c.endsWith("rm -fs metrics")
                && c.startsWith("docker")), cmds.toString());
        assertFalse(installer.errors().containsKey("node:edge"), installer.errors().toString());
        assertTrue(installer.metricsError("edge").orElseThrow().contains("not a shared or slave mount"));

        // ista compose datoteka i .env: bez ponovnog pokušaja pri svakoj instalaciji
        byte[] compose = lastWrite(BackupInstaller.NODE_COMPOSE).orElseThrow().content();
        byte[] env = lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content();
        RecordingExecutor same = new RecordingExecutor()
                .seed(BackupInstaller.NODE_COMPOSE, compose).seed(BackupInstaller.NODE_DOTENV, env)
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-node"),
                        () -> new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-metrics"),
                        () -> new ExecResult(1, "", "No such container"));
        edge = same;
        installer.installNode("edge");
        assertFalse(same.commands().contains(UP + "metrics"), same.commands().toString());
        assertTrue(installer.metricsError("edge").isPresent());

        // nova instanca (restart kontrolera) pokušava ponovno; uspjeh briše grešku
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer.installNode("edge");
        assertTrue(installer.metricsError("edge").isPresent(), "ista instanca, isti ključ");
        BackupInstaller restarted = installer();
        restarted.installNode("edge");
        assertTrue(edge.commands().contains(UP + "metrics"), edge.commands().toString());
        assertTrue(restarted.metricsError("edge").isEmpty());
    }

    /**
     * Promjena samo varijabli kolektora u .env (npr. Caddy preuzet, pa SPAAS_CADDY_COMPOSE): novi .env i samo
     * kolektor, bez provjere backupa i bez obnove spaas-node (backup koji radi se ne prekida).
     */
    @Test
    void collectorOnlyEnvChangeDoesNotTouchSpaasNode() throws Exception {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        byte[] compose = lastWrite(BackupInstaller.NODE_COMPOSE).orElseThrow().content();
        byte[] oldEnv = lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content();
        assertFalse(text(oldEnv).contains("SPAAS_CADDY_COMPOSE"));

        RecordingExecutor running = new RecordingExecutor().spaasCaddy("/services/caddy")
                .seed(BackupInstaller.NODE_COMPOSE, compose).seed(BackupInstaller.NODE_DOTENV, oldEnv)
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.contains("flock -n"), () -> new ExecResult(3, "alfa\n", ""));
        edge = running;
        BackupInstaller installer = installer();
        installer.installNode("edge");
        List<String> cmds = running.commands();
        assertTrue(cmds.contains(UP + "metrics"), cmds.toString());
        assertFalse(cmds.contains(UP + "node"), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains("flock -n")), cmds.toString());
        assertTrue(text(running.read(BackupInstaller.NODE_DOTENV).orElseThrow())
                .contains("SPAAS_CADDY_COMPOSE=/services/caddy/compose.yml"));
        assertFalse(installer.errors().containsKey("node:edge"), installer.errors().toString());
    }

    /** Tuđi kontejner koji se zove spaas-node ili spaas-metrics (bez oznake projekta spaas-node) nije naš. */
    @Test
    void foreignContainerWithSameNameIsNotOurs() throws Exception {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        byte[] compose = lastWrite(BackupInstaller.NODE_COMPOSE).orElseThrow().content();
        byte[] env = lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content();
        RecordingExecutor foreign = new RecordingExecutor()
                .seed(BackupInstaller.NODE_COMPOSE, compose).seed(BackupInstaller.NODE_DOTENV, env)
                .when("docker inspect", new ExecResult(0, "true <no value>\n", ""));
        edge = foreign;
        installer().installNode("edge");
        String inspect = foreign.commands().stream().filter(c -> c.startsWith("docker inspect")).findFirst()
                .orElseThrow();
        assertTrue(inspect.contains("--type container") && inspect.contains("com.docker.compose.project"), inspect);
        assertTrue(foreign.commands().contains(UP + "node"), "nije naš: deploy (up ne uspije zbog imena), "
                + foreign.commands());
        assertTrue(foreign.commands().stream().noneMatch(c -> c.startsWith("docker rm") || c.startsWith("docker stop")),
                foreign.commands().toString());
    }

    /**
     * Promjena edgea, direktorija spaas Caddyja ili preuzimanja: ponovna instalacija starog i novog edgea; prvi poziv
     * samo pamti stanje.
     */
    @Test
    void collectorTargetChangeReinstallsOldAndNewEdge() throws Exception {
        remoteCommit(Map.of("nodes/radnik.yml", utf8("name: radnik\naddress: 127.0.0.2\nhostKey: SHA256:y\n")));
        store.fetchAndFastForward();
        BackupInstaller installer = installer();
        List<String> installed = new java.util.ArrayList<>();
        assertEquals(List.of(), installer.refreshCollectorTarget(installed::add), "prvi poziv: osnova");
        assertEquals(List.of(), installer.refreshCollectorTarget(installed::add), "bez promjene");

        String cluster = text(store.read("cluster.yml").orElseThrow());
        remoteCommit(Map.of("cluster.yml", utf8(cluster.replace("edgeNode: edge", "edgeNode: radnik"))));
        store.fetchAndFastForward();
        assertEquals(List.of("edge", "radnik"), installer.refreshCollectorTarget(installed::add));

        remoteCommit(Map.of("cluster.yml", utf8(cluster.replace("edgeNode: edge", "edgeNode: radnik")
                + "caddy:\n  takenOver: true\n  dir: spaas-caddy\n")));
        store.fetchAndFastForward();
        assertEquals(List.of("radnik"), installer.refreshCollectorTarget(installed::add));
        assertEquals(List.of("edge", "radnik", "radnik"), installed);
    }

    /** spaas-node i .env nepromijenjeni, a kolektor ne radi: pokreće se samo on, bez obnove spaas-node. */
    @Test
    void collectorRestartedWithoutTouchingSpaasNode() throws Exception {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        installer().installNode("edge");
        byte[] compose = lastWrite(BackupInstaller.NODE_COMPOSE).orElseThrow().content();
        byte[] env = lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content();

        RecordingExecutor running = new RecordingExecutor()
                .seed(BackupInstaller.NODE_COMPOSE, compose)
                .seed(BackupInstaller.NODE_DOTENV, env)
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-node"),
                        () -> new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-metrics"),
                        () -> new ExecResult(0, "false spaas-node\n", ""));
        edge = running;
        installer().installNode("edge");
        List<String> cmds = running.commands();
        assertTrue(cmds.contains(UP + "metrics"), cmds.toString());
        assertFalse(cmds.contains(UP + "node"), cmds.toString());
        assertTrue(cmds.stream().noneMatch(c -> c.contains("flock -n")), "bez provjere backupa: " + cmds);
        assertTrue(running.writes().stream().noneMatch(e -> e.path().startsWith("/etc/spaas/node/")));
    }

    /** Novi spaas-node se ne pokrene: vraćaju se prijašnji compose i .env (stari image je lokalno) i greška noda. */
    @Test
    void failedNodeStartRollsBackToPreviousCompose() {
        byte[] oldCompose = utf8("name: spaas-node\nservices:\n  node:\n    image: spaas/node:0.4.0\n");
        byte[] oldEnv = utf8("SPAAS_BASE=/services\nSPAAS_NODE_IMAGE=spaas/node:0.4.0\n");
        java.util.concurrent.atomic.AtomicInteger ups = new java.util.concurrent.atomic.AtomicInteger();
        RecordingExecutor node = new RecordingExecutor()
                .seed(BackupInstaller.NODE_COMPOSE, oldCompose)
                .seed(BackupInstaller.NODE_DOTENV, oldEnv)
                .when("docker inspect", new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.equals(UP + "node"), () -> ups.incrementAndGet() == 1
                        ? new ExecResult(1, "", "Error response from daemon: OCI runtime create failed")
                        : new ExecResult(0, "", ""));
        edge = node;
        BackupInstaller installer = installer();
        installer.installNode("edge");
        assertEquals(2, ups.get(), node.commands().toString());
        assertArrayEquals(oldCompose, node.read(BackupInstaller.NODE_COMPOSE).orElseThrow());
        assertArrayEquals(oldEnv, node.read(BackupInstaller.NODE_DOTENV).orElseThrow());
        assertFalse(node.commands().contains(UP + "metrics"), node.commands().toString());
        assertTrue(installer.errors().getOrDefault("node:edge", "").contains("OCI runtime create failed"),
                installer.errors().toString());
        assertTrue(installer.errors().get("node:edge").contains("vraćen"), installer.errors().toString());
        // skripte i raspored ovise o spaas-node: bez njega se ne pišu (pokazivale bi na image kojeg nema)
        assertTrue(lastWrite("/etc/spaas/backup/alfa.sh").isEmpty(), node.writes().toString());
        assertTrue(node.read(BackupInstaller.CRONTAB).isEmpty(), node.writes().toString());
    }

    /**
     * Izričita instalacija (posao „ponovno instaliraj“) ponovno pokušava kolektor i s istim composeom i .env, a kad se
     * ni tad ne pokrene, korak je uspješan uz upozorenje, ne „spaas-node radi“ bez napomene.
     */
    @Test
    void explicitInstallRetriesCollectorAndWarns() {
        edge = new RecordingExecutor()
                .when("docker inspect", new ExecResult(1, "", "No such object"))
                .when(UP + "metrics", new ExecResult(1, "", "not a shared or slave mount"));
        BackupInstaller installer = installer();
        installer.installNode("edge");
        assertTrue(installer.metricsError("edge").isPresent());
        byte[] compose = lastWrite(BackupInstaller.NODE_COMPOSE).orElseThrow().content();
        byte[] env = lastWrite(BackupInstaller.NODE_DOTENV).orElseThrow().content();
        RecordingExecutor same = new RecordingExecutor()
                .seed(BackupInstaller.NODE_COMPOSE, compose).seed(BackupInstaller.NODE_DOTENV, env)
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-node"),
                        () -> new ExecResult(0, "true spaas-node\n", ""))
                .when(c -> c.startsWith("docker inspect") && c.endsWith(" spaas-metrics"),
                        () -> new ExecResult(1, "", "No such container"))
                .when(UP + "metrics", new ExecResult(1, "", "i dalje nije shared mount"));
        edge = same;
        net.slavus.spaas.jobs.JobStep step = org.mockito.Mockito.mock(net.slavus.spaas.jobs.JobStep.class);

        assertTrue(installer.installNode("edge", step));

        assertTrue(same.commands().contains(UP + "metrics"), same.commands().toString());
        org.mockito.Mockito.verify(step).ok(org.mockito.ArgumentMatchers.contains(
                "kolektor metrika nije pokrenut: Kolektor metrika spaas-metrics na nodeu edge se nije pokrenuo: "
                        + "i dalje nije shared mount"));
        assertTrue(installer.metricsError("edge").orElseThrow().contains("i dalje nije shared mount"));
    }

    /** Kolektor ne mijenja ništa što drift noda uspoređuje (compose i .env spaas-node se namjerno ne uspoređuju). */
    @Test
    void collectorIsNotNodeDrift() {
        edge = new RecordingExecutor().when("docker inspect", new ExecResult(1, "", "No such object"));
        BackupInstaller installer = installer();
        installer.installNode("edge");
        Map<String, byte[]> exp = expected(installer);
        assertTrue(exp.keySet().stream().noneMatch(p -> p.startsWith("/etc/spaas/node") || p.startsWith(
                "/var/lib/spaas")), exp.keySet().toString());
        exp.forEach((path, bytes) -> assertArrayEquals(bytes, edge.read(path).orElseThrow(), path));
    }

    // ---- drift noda (Task 12) ----

    private Map<String, byte[]> expected(BackupInstaller installer) {
        store.fetchAndFastForward();
        return RepoLock.run(() -> installer.expectedNodeFiles(net.slavus.spaas.change.ClusterState.load(store), "edge",
                edge::read));
    }

    @Test
    void expectedNodeFilesAreWhatInstallWrote() throws Exception {
        BackupInstaller installer = installer();
        // bez instalacije: skripta i crontab se očekuju, a na nodeu ih nema
        Map<String, byte[]> before = expected(installer);
        assertEquals(List.of(BackupInstaller.scriptPath("alfa"), BackupInstaller.NODE_CRONTAB),
                List.copyOf(before.keySet()), "preuzeti servis legacy nema skriptu");

        installer.installNode("edge");
        Map<String, byte[]> exp = expected(installer);
        exp.forEach((path, bytes) -> assertArrayEquals(bytes, edge.read(path).orElseThrow(), path));

        // kasniji commit (drugi servis) ne obnavlja skriptu alfa: redak COMMIT= se uzima s noda, pa nema razlike
        remoteCommit(Map.of("services/legacy/notes.txt", utf8("x\n")));
        exp = expected(installer);
        exp.forEach((path, bytes) -> assertArrayEquals(bytes, edge.read(path).orElseThrow(), path));

        // ručna izmjena skripte i crontaba se vidi
        String script = text(edge.read(BackupInstaller.scriptPath("alfa")).orElseThrow());
        edge.seed(BackupInstaller.scriptPath("alfa"), utf8(script.replace("set -euo pipefail", "set -eu")));
        edge.seed(BackupInstaller.CRONTAB, utf8(crontab() + "* * * * * /tmp/x.sh\n"));
        exp = expected(installer);
        assertFalse(java.util.Arrays.equals(exp.get(BackupInstaller.scriptPath("alfa")),
                edge.read(BackupInstaller.scriptPath("alfa")).orElseThrow()));
        assertFalse(java.util.Arrays.equals(exp.get(BackupInstaller.CRONTAB),
                edge.read(BackupInstaller.CRONTAB).orElseThrow()));

        // ponovna instalacija vraća točno očekivano
        installer.installNode("edge");
        expected(installer).forEach((path, bytes) -> assertArrayEquals(bytes, edge.read(path).orElseThrow(), path));
    }

    @Test
    void expectedCrontabKeepsDefaultLargeScheduleFromNode() {
        int off = BackupInstaller.minuteOffset("alfa");
        String large = line(BackupInstaller.withOffset(BackupInstaller.SCHEDULE_LARGE, off), "alfa");
        edge.seed(BackupInstaller.CRONTAB, utf8(large + "\n"));

        String crontab = text(expected(installer()).get(BackupInstaller.NODE_CRONTAB));

        assertTrue(crontab.lines().anyMatch(large::equals), crontab);
        assertTrue(edge.commands().isEmpty(), "bez SSH naredbi: " + edge.commands());
    }

    @Test
    void scriptFailingBashSyntaxIsNotExpected() throws Exception {
        edge.seed(BackupInstaller.scriptPath("alfa"), utf8("# stara skripta\n"));
        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa",
                new ServiceSpec.Backup(null, null, null, null, List.of("echo \"nezatvoreno"), null))));

        Map<String, byte[]> exp = expected(installer());

        assertFalse(exp.containsKey(BackupInstaller.scriptPath("alfa")), "instalacija je ne bi zapisala");
    }

    @Test
    void notAppliedServiceKeepsNodeScriptAndCronLine() throws Exception {
        BackupInstaller installer = installer();
        installer.installNode("edge");
        String cronBefore = crontab();
        byte[] scriptBefore = edge.read(BackupInstaller.scriptPath("alfa")).orElseThrow();
        // samo commitan app.yml s drugim rasporedom: na nodeu i dalje radi stari servis
        remoteCommit(Map.of("services/alfa/app.yml", spec("alfa", schedule("0 2 * * *"))));
        store.fetchAndFastForward();

        Map<String, byte[]> exp = RepoLock.run(() -> installer.expectedNodeFiles(
                net.slavus.spaas.change.ClusterState.load(store), "edge", edge::read, java.util.Set.of("alfa")));
        assertFalse(exp.containsKey(BackupInstaller.scriptPath("alfa")));
        assertEquals(cronBefore, text(exp.get(BackupInstaller.NODE_CRONTAB)), "redak ostaje kakav je na nodeu");
        // bez oznake bi se očekivao novi raspored
        assertFalse(cronBefore.equals(text(expected(installer).get(BackupInstaller.NODE_CRONTAB))));

        var jobs = new net.slavus.spaas.jobs.JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        var job = jobs.get(jobs.start("t", "admin", j -> installer.installNode("edge", j.step("s"),
                java.util.Set.of("alfa")))).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)));
        assertEquals(cronBefore, crontab(), "pregazivanje ne dira samo commitan servis");
        assertArrayEquals(scriptBefore, edge.read(BackupInstaller.scriptPath("alfa")).orElseThrow());
    }

    @Test
    void leftoverScriptsAreScriptsOfServicesNotOnNode() {
        var state = RepoLock.run(() -> net.slavus.spaas.change.ClusterState.load(store));
        assertEquals(java.util.Set.of("obrisan", "legacy"), BackupInstaller.leftoverScripts(state, "edge",
                List.of("alfa.sh", "obrisan.sh", "legacy.sh", "crontab", "alfa", "Los Ime.sh")));
    }

    @Test
    void installGenerationMarksNode() {
        BackupInstaller installer = installer();
        long gen = installer.installGeneration();
        assertFalse(installer.installedSince("edge", gen));
        installer.installNode("edge");
        assertTrue(installer.installedSince("edge", gen));
        assertFalse(installer.installedSince("n9", gen));
        assertFalse(installer.installing("edge"));
    }

    /** Korisnikov Caddy: ni ostavljeni compose spaas Caddyja ne daje kolektoru cilj; promjena načina ponovno instalira. */
    @Test
    void collectorGetsNoCaddyCompose() throws Exception {
        BackupInstaller i = installer();
        i.refreshCollectorTarget(n -> {});
        remoteCommit(Map.of("cluster.yml", utf8(new String(store.read("cluster.yml").orElseThrow(),
                java.nio.charset.StandardCharsets.UTF_8) + "caddy:\n  takenOver: false\n  mode: external\n  container: moj-caddy\n")));
        store.fetchAndFastForward();
        List<String> again = new java.util.ArrayList<>();
        i.refreshCollectorTarget(again::add);
        assertEquals(List.of("edge"), again);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when("docker inspect", new ExecResult(1, "", "No such object"));
        i.installNode("edge");
        assertFalse(deployedEnv().contains("SPAAS_CADDY_COMPOSE"), deployedEnv());
    }
}
