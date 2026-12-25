package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstallErrors;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.backup.BackupSecrets;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.backup.RestorePlan;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.backup.ResticMaintenance;
import net.slavus.spaas.backup.ResticProcess;
import net.slavus.spaas.backup.VerifyService;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.MountableFile;

/**
 * Backup i vraćanje na pravom Dockeru: dind node sa sshd-om (kao {@link SingleNodeE2EIT}) i uz njega
 * {@code restic/rest-server} kao offsite cilj na istoj docker mreži. Kontroler (servisi backupa) radi u ovom JVM-u,
 * a na nodeu radi pravi {@code spaas-node} (supercronic, skripte, restic 0.16.4 iz imagea {@code spaas/node}).
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BackupE2EIT {

    private static final String BASE = "/apps";
    private static final String NOTES = "notes";
    private static final String WIKI = "wiki";
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration T = Duration.ofMinutes(5);
    private static final String REST_IMAGE = "restic/rest-server:0.13.0";
    /** Ista verzija kao u imageu kontrolera (Dockerfile.native), zakucana digestom. */
    private static final String CONTROLLER_RESTIC_IMAGE =
            "restic/restic:0.20.0@sha256:93999df80d4ac6cb148e82d2ef1fe6a81996f17ff535e772723538211b31555a";
    private static final String CRONTAB = "/etc/spaas/backup/crontab";
    private static final Pattern SNAP_TS = Pattern.compile("\\d{8}T\\d{6}Z");
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Tajne testa: nijedna se ne smije pojaviti u argumentima procesa na nodeu ni u datotekama noda. */
    private static final String PG_PASSWORD = "pg-tajna-7c1e4b92";
    private static final String MARIADB_PASSWORD = "mariadb-tajna-3f8a0d15";
    private static final String NODE_REST_USER = "node-edge";
    private static final String NODE_REST_PASSWORD = "rest-node-tajna-5b2d7e40";
    private static final String ADMIN_REST_USER = "spaas-admin";
    private static final String ADMIN_REST_PASSWORD = "rest-admin-tajna-91c3f6a8";

    private static final String NOTES_COMPOSE = """
            services:
              db:
                image: postgres:16
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes:
                  - ./_data/db:/var/lib/postgresql/data
                labels:
                  spaas.backup: postgres
                healthcheck:
                  test: ["CMD-SHELL", "pg_isready -h 127.0.0.1 -U notes -d notes"]
                  interval: 2s
                  timeout: 5s
                  retries: 60
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
              web:
                image: traefik/whoami
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes:
                  - ./_data/web:/data
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "0.5", memory: 128M}
            networks:
              internal: {}
            """;

    private static final String WIKI_COMPOSE = """
            services:
              db:
                image: mariadb:11.4
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes:
                  - ./_data/db:/var/lib/mysql
                labels:
                  spaas.backup: mariadb
                healthcheck:
                  test: ["CMD", "healthcheck.sh", "--connect", "--innodb_initialized"]
                  interval: 2s
                  timeout: 5s
                  retries: 60
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
            """;

    @TempDir static Path tmp;
    private static Network network;
    private static GenericContainer<?> rest;
    private static GenericContainer<?> node;
    private static String restUrl;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static DataSource db;
    private static JobService jobs;
    private static ChangeService changes;
    private static BackupInstaller installer;
    private static BackupStatusService status;
    private static RestoreService restore;
    private static VerifyService verify;
    private static ResticMaintenance maintenance;
    private static BackupTargetService targets;
    private static final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeAll
    static void start() throws Exception {
        Path keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);

        network = Network.newNetwork();
        // rest-server s htpasswd korisnicima: korisnik noda i administrator (bez append-only, za test)
        rest = new GenericContainer<>(REST_IMAGE)
                .withNetwork(network)
                .withNetworkAliases("rest")
                .withExposedPorts(8000)
                .withCreateContainerCmdModifier(c -> c.withEntrypoint("sh", "-c",
                        "touch \"$PASSWORD_FILE\" && create_user " + NODE_REST_USER + " " + NODE_REST_PASSWORD
                                + " && create_user " + ADMIN_REST_USER + " " + ADMIN_REST_PASSWORD
                                + " && exec /entrypoint.sh"))
                .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));
        rest.start();
        // kontejneri unutar dinda ne vide DNS vanjske docker mreže, pa cilj ide preko IP adrese
        String restIp = rest.getContainerInfo().getNetworkSettings().getNetworks().values().iterator().next()
                .getIpAddress();
        restUrl = "rest:http://" + restIp + ":8000/";

        node = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withNetwork(network)
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(sshKey))
                .withExposedPorts(22)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        node.start();
        loadNodeImage();
        assertEquals(0, host(300, "docker", "pull", "-q", CONTROLLER_RESTIC_IMAGE),
                "pull " + CONTROLLER_RESTIC_IMAGE);

        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        int code = InitCommand.init(List.of("init",
                        "--base-domain", "test.local",
                        "--acme-email", "admin@test.local",
                        "--repo", repo,
                        "--tls", "internal",
                        "--edge-address", node.getHost(),
                        "--edge-port", String.valueOf(node.getMappedPort(22)),
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(node.getHost(), node.getMappedPort(22))),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        Supplier<String> identity = () -> AgeKeys.load(keys.resolve("age.key"));
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        db = TestDb.create(tmp.resolve("spaas.db"));
        jobs = new JobService(audit);
        BackupInstallErrors installErrors = new BackupInstallErrors(db);
        installer = new BackupInstaller(git, executors, crypto, identity, installErrors);
        ServiceBusy busy = new ServiceBusy();
        changes = new ChangeService(git, executors, audit, crypto, identity, new ServiceDeployer(),
                new CaddyApplier(), new ApplyState(db), installer, busy);
        status = new BackupStatusService(git, executors, db, installErrors, jobs);
        restore = new RestoreService(git, executors, jobs, changes, status, busy, new net.slavus.spaas.node.NodeOps(), crypto, identity,
                new ServiceDeployer());
        verify = new VerifyService(git, executors, jobs, status, busy, db, crypto, identity, new ServiceDeployer(),
                Instant::now);
        maintenance = new ResticMaintenance(git, executors, db, jobs, crypto, identity, Instant::now,
                new ResticProcess(controllerRestic(), state));
        targets = new BackupTargetService(git, audit, new BackupSecrets(git, crypto), identity);
    }

    @AfterAll
    static void stop() {
        try {
            if (node != null) {
                node.stop();
            }
        } finally {
            try {
                if (rest != null) {
                    rest.stop();
                }
            } finally {
                if (network != null) {
                    network.close();
                }
            }
        }
    }

    @Test
    @Order(1)
    void backupRestoreVerifyAndMaintenanceOfPostgresService() throws Exception {
        startCaddy();

        // 1. cilj rest-server, vjerodajnice noda i administratora; instalacija na sve nodeove (kao BackupResource)
        targets.putTarget(new ClusterConfig.BackupTarget(null, restUrl, null, false), "e2e");
        targets.putNodeCredentials("gateway", Map.of("RESTIC_REST_USERNAME", NODE_REST_USER,
                "RESTIC_REST_PASSWORD", NODE_REST_PASSWORD), "e2e");
        targets.putAdminCredentials(Map.of("RESTIC_REST_USERNAME", ADMIN_REST_USER,
                "RESTIC_REST_PASSWORD", ADMIN_REST_PASSWORD), "e2e");
        installer.installAll();
        assertEquals(Map.of(), installer.errors());

        // 2. servis notes (postgres + whoami s datotekom u _data), način online
        ChangeResult saved = save(NOTES, NOTES_COMPOSE, List.of(
                new EnvEntry("POSTGRES_USER", "notes", false),
                new EnvEntry("POSTGRES_DB", "notes", false),
                new EnvEntry("POSTGRES_PASSWORD", PG_PASSWORD, true)));
        assertNull(saved.applyError(), saved.applyError());
        assertTrue(saved.applied());
        psql(NOTES, "create table notes(id int primary key, body text);"
                + " insert into notes select g, md5(g::text) || md5((g * 7)::text) from generate_series(1, 400000) g;");
        onNode("printf 'bilješka iz _data\\n' > " + BASE + "/notes/_data/web/note.txt");

        // 3. instalacija: skripta, crontab i kontejner spaas-node
        assertEquals(Map.of(), installer.errors());
        assertEquals("700", onNode("stat -c %a /etc/spaas/backup/notes.sh").strip());
        assertTrue(onNode("cat " + CRONTAB).contains("/etc/spaas/backup/notes.sh >> /backups/notes/backup.log"),
                onNode("cat " + CRONTAB));
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' spaas-node").strip());
        assertTrue(onNode("docker exec spaas-node pgrep -x supercronic").strip().matches("\\d+"));
        assertEquals(String.valueOf(1024L * 1024 * 1024),
                onNode("docker inspect -f '{{.HostConfig.Memory}}' spaas-node").strip());

        // 4. ručni backup; dok radi, argumenti svih procesa na nodeu ne sadrže lozinke
        Set<String> seen = new LinkedHashSet<>();
        Job.Snapshot first = awaitJobWatchingProcesses(status.run(NOTES, "e2e"), seen,
                List.of(PG_PASSWORD, NODE_REST_PASSWORD, ADMIN_REST_PASSWORD));
        assertEquals(Job.OK, first.status(), first.log());
        assertTrue(seen.stream().anyMatch(l -> l.contains("pg_dump")),
                "nijedan uzorak procesa nije uhvatio pg_dump: " + seen);
        JsonNode last = JSON.readTree(onNode("cat /backups/notes/last.json"));
        assertEquals("ok", last.get("status").asText(), last.toString());
        List<String> snaps = snapshots(NOTES);
        assertEquals(1, snaps.size(), snaps.toString());
        String s1 = snaps.get(0);
        JsonNode manifest = JSON.readTree(onNode("cat /backups/notes/" + s1 + "/manifest.json"));
        JsonNode files = manifest.get("files");
        assertTrue(files.has("db/db-notes.dump"), manifest.toString());
        assertTrue(files.has("db/db-globals.sql"), manifest.toString());
        assertTrue(files.has("data/web/note.txt"), manifest.toString());
        assertTrue(files.has("config/env.age"), manifest.toString());
        for (Iterator<String> it = files.fieldNames(); it.hasNext(); ) {
            String f = it.next();
            assertTrue(files.get(f).asText().matches("[0-9a-f]{64}"), f + ": " + files.get(f));
        }
        assertEquals(onNode("sha256sum /backups/notes/" + s1 + "/data/web/note.txt").split(" ")[0],
                files.get("data/web/note.txt").asText());
        assertEquals(1, resticSnapshots(NOTES).size());
        List<BackupStatusService.Snapshot> synced = status.snapshots(NOTES);
        assertEquals(1, synced.size(), synced.toString());
        assertEquals(iso(s1), synced.get(0).ts());
        assertEquals(List.of(), status.attention(NOTES));

        // 5. DROP TABLE, vraćanje inplace samo baza: tablica je natrag, sigurnosna snimka postoji i nije obrisana
        psql(NOTES, "drop table notes;");
        Job.Snapshot inplace = awaitJob(restore.start(NOTES, s1, RestorePlan.DB, RestorePlan.INPLACE, null, NOTES,
                "e2e"));
        assertEquals(Job.OK, inplace.status(), inplace.log());
        assertEquals("400000", psql(NOTES, "select count(*) from notes;"));
        List<String> afterInplace = snapshots(NOTES);
        assertEquals(2, afterInplace.size(), afterInplace.toString());
        assertTrue(afterInplace.contains(s1), afterInplace.toString());
        String safety = afterInplace.get(1);
        assertEquals("full-stop", JSON.readTree(onNode("cat /backups/notes/" + safety + "/manifest.json"))
                .get("mode").asText());
        assertTrue(inplace.log().contains(iso(safety)) || inplace.log().contains(safety), inplace.log());
        assertNoRestoreLeftovers(NOTES);
        assertEquals("bilješka iz _data\n", onNode("cat " + BASE + "/notes/_data/web/note.txt"));

        // 6. vraćanje kao kopija na isti node: notes-restore radi s istim podacima, original netaknut
        Job.Snapshot copy = awaitJob(restore.start(NOTES, s1, RestorePlan.ALL, RestorePlan.COPY, null, null, "e2e"));
        assertEquals(Job.OK, copy.status(), copy.log());
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' notes-restore-db-1").strip());
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' notes-restore-web-1").strip());
        assertEquals("400000", psql("notes-restore", "select count(*) from notes;"));
        assertEquals(psql(NOTES, "select md5(string_agg(body, ',' order by id)) from notes;"),
                psql("notes-restore", "select md5(string_agg(body, ',' order by id)) from notes;"));
        assertEquals("bilješka iz _data\n", onNode("cat " + BASE + "/notes-restore/_data/web/note.txt"));
        assertEquals("", onNode("docker port notes-restore-web-1").strip());
        git.fetchAndFastForward();
        assertNull(ClusterState.load(git).services().get("notes-restore").domain());
        assertNoRestoreLeftovers("notes-restore");

        // 5b. lokalne snimke nema: vraćanje iz restica (restic restore latest:<putanja>)
        onNode("rm -rf /backups/notes/" + s1);
        psql(NOTES, "drop table notes;");
        RestorePlan fromRestic = restore.plan(NOTES, s1, RestorePlan.DB, RestorePlan.INPLACE, null);
        assertEquals(restUrl.replaceAll("/+$", "") + "/spaas/notes", fromRestic.repository());
        Job.Snapshot offsite = awaitJob(restore.start(NOTES, s1, RestorePlan.DB, RestorePlan.INPLACE, null, NOTES,
                "e2e"));
        assertEquals(Job.OK, offsite.status(), offsite.log());
        assertEquals("400000", psql(NOTES, "select count(*) from notes;"));
        assertNoRestoreLeftovers(NOTES);
        List<String> afterOffsite = snapshots(NOTES);
        assertEquals(2, afterOffsite.size(), afterOffsite.toString());
        assertTrue(afterOffsite.contains(safety), "prva sigurnosna snimka je obrisana: " + afterOffsite);

        // 7. bez kontrolera: crontab na svaku minutu (zapis kao instalater: tmp + mv), nova snimka nastaje sama
        String crontab = onNode("cat " + CRONTAB);
        String everyMinute = crontab.lines()
                .map(l -> l.contains("/etc/spaas/backup/notes.sh") ? "* * * * * " + l.split(" ", 6)[5] : l)
                .reduce("", (a, b) -> a + b + "\n");
        assertTrue(everyMinute.contains("* * * * * /etc/spaas/backup/notes.sh"), everyMinute);
        Set<String> before = new LinkedHashSet<>(snapshots(NOTES));
        String lastBefore = JSON.readTree(onNode("cat /backups/notes/last.json")).get("ts").asText();
        writeOnNode(CRONTAB, everyMinute, "644");
        String cronSnap = awaitNewSnapshot(NOTES, before, Duration.ofMinutes(3));
        writeOnNode(CRONTAB, crontab, "644");
        awaitBackupIdle(NOTES);
        JsonNode cronLast = JSON.readTree(onNode("cat /backups/notes/last.json"));
        assertEquals("ok", cronLast.get("status").asText(), cronLast.toString());
        assertTrue(Instant.parse(cronLast.get("ts").asText()).isAfter(Instant.parse(lastBefore)));
        assertTrue(onNode("cat /backups/notes/backup.log").contains("Backup gotov: /backups/notes/" + cronSnap));
        status.sync();
        assertTrue(status.snapshots(NOTES).stream().anyMatch(s -> s.ts().equals(iso(cronSnap))),
                status.snapshots(NOTES).toString());
        assertTrue(resticSnapshots(NOTES).size() >= 4, "cron snimka nije u resticu");
        String latest = snapshots(NOTES).getLast();

        // 8. provjera vraćanja: verified=1, kopija notes-verify i .verify su obrisani
        Job.Snapshot verified = awaitJob(verify.start(NOTES, "e2e"));
        assertEquals(Job.OK, verified.status(), verified.log());
        assertTrue(status.snapshots(NOTES).stream().anyMatch(s -> s.ts().equals(iso(latest)) && s.verified()),
                status.snapshots(NOTES).toString());
        assertEquals("", onNode("docker ps -aq --filter label=com.docker.compose.project=notes-verify").strip());
        assertFalse(onNode("docker compose ls --all -q").contains("notes-verify"));
        assertEquals("", onNode("ls -A " + BASE + "/.verify 2>/dev/null; true").strip());
        assertEquals("", onNode("ls -d /backups/notes/.verify-* 2>/dev/null; true").strip());
        assertEquals("", onNode("docker volume ls -q --filter label=com.docker.compose.project=notes-verify").strip());
        assertEquals(List.of(), status.attention(NOTES));

        // 9. restic check i prune s administratorskim vjerodajnicama samo u procesu kontrolera (ništa na nodeu)
        Job.Snapshot check = awaitJob(maintenance.start(ResticMaintenance.Kind.CHECK, "e2e"));
        assertEquals(Job.OK, check.status(), check.log());
        Job.Snapshot prune = awaitJob(maintenance.start(ResticMaintenance.Kind.PRUNE, "e2e"));
        assertEquals(Job.OK, prune.status(), prune.log());
        assertTrue(maintenanceOk(NOTES, "check"), check.log());
        assertTrue(maintenanceOk(NOTES, "prune"), prune.log());
        assertEquals("", onNode("ls -d /dev/shm/spaas-restic.* /tmp/spaas-restic.* 2>/dev/null; true").strip());
        assertEquals(List.of(), status.attention(NOTES));
        assertSecretsNotOnNodeFiles();
        assertFalse(check.log().contains(ADMIN_REST_PASSWORD) || prune.log().contains(ADMIN_REST_PASSWORD));
    }

    @Test
    @Order(2)
    void mariadbDatabaseRestoreInPlace() throws Exception {
        ChangeResult saved = save(WIKI, WIKI_COMPOSE, List.of(
                new EnvEntry("MARIADB_DATABASE", "wiki", false),
                new EnvEntry("MARIADB_ROOT_PASSWORD", MARIADB_PASSWORD, true)));
        assertNull(saved.applyError(), saved.applyError());
        assertEquals(Map.of(), installer.errors());
        mariadb("create table pages(id int primary key, title varchar(64));"
                + " insert into pages values (1, 'Početna'), (2, 'O nama');");

        Set<String> seen = new LinkedHashSet<>();
        Job.Snapshot backup = awaitJobWatchingProcesses(status.run(WIKI, "e2e"), seen,
                List.of(MARIADB_PASSWORD, NODE_REST_PASSWORD, ADMIN_REST_PASSWORD));
        assertEquals(Job.OK, backup.status(), backup.log());
        List<String> snaps = snapshots(WIKI);
        assertEquals(1, snaps.size(), snaps.toString());
        assertTrue(JSON.readTree(onNode("cat /backups/wiki/" + snaps.get(0) + "/manifest.json")).get("files")
                .has("db/db.sql.zst"));

        mariadb("drop table pages;");
        Job.Snapshot restored = awaitJob(restore.start(WIKI, snaps.get(0), RestorePlan.DB, RestorePlan.INPLACE, null,
                WIKI, "e2e"));
        assertEquals(Job.OK, restored.status(), restored.log());
        assertEquals("1 Početna\n2 O nama", mariadb("select id, title from pages order by id;"));
        assertEquals(2, snapshots(WIKI).size(), "sigurnosna snimka nedostaje");
        assertNoRestoreLeftovers(WIKI);
        assertSecretsNotOnNodeFiles();
    }

    // ---- koraci ----

    /**
     * {@code spaas/node} u dind node: image se gradi lokalno (kao {@link net.slavus.spaas.backup.NodeImageIT}, ako ga
     * nema) i učitava kroz {@code docker save/load}, pa test ne ovisi o dohvatu supercronica s GitHuba unutar dinda.
     * Instalater tada vidi da image postoji i ne gradi ga.
     */
    private static void loadNodeImage() throws Exception {
        if (host(60, "docker", "image", "inspect", SpaasImages.node()) != 0) {
            assertEquals(0, host(600, "docker", "build", "--network", "host", "-t", SpaasImages.node(),
                    Path.of("../images/node").toString()), "build " + SpaasImages.node());
        }
        Path tar = tmp.resolve("spaas-node.tar");
        assertEquals(0, host(300, "docker", "save", "-o", tar.toString(), SpaasImages.node()));
        node.copyFileToContainer(MountableFile.forHostPath(tar), "/root/spaas-node.tar");
        onNode("docker load -q -i /root/spaas-node.tar && rm -f /root/spaas-node.tar");
        Files.delete(tar);
    }

    /**
     * restic „u kontroleru“: test nema restic na hostu, pa omotač pokreće restic 0.20.0 (kao image kontrolera) u
     * testnoj mreži (kao kontroler na edgeu, koji vidi cilj). Tajne idu samo kroz okolinu ({@code -e IME} bez vrijednosti
     * preuzima vrijednost iz okoline omotača), nikad u argv.
     */
    private static Path controllerRestic() throws IOException {
        Path script = tmp.resolve("restic-wrapper.sh");
        // ResticProcess daje resticu prazan privremeni HOME; docker CLI zadržava svoju konfiguraciju i kontekst
        String dockerConfig = System.getenv().getOrDefault("DOCKER_CONFIG",
                Path.of(System.getProperty("user.home"), ".docker").toString());
        String dockerHost = System.getenv("DOCKER_HOST");
        Files.writeString(script, "#!/bin/sh\n"
                + "export DOCKER_CONFIG='" + dockerConfig + "'\n"
                + (dockerHost == null ? "" : "export DOCKER_HOST='" + dockerHost + "'\n")
                + "exec docker run --rm --pull never --network " + network.getId()
                + " -e RESTIC_REPOSITORY -e RESTIC_PASSWORD -e RESTIC_REST_USERNAME -e RESTIC_REST_PASSWORD"
                + " -e AWS_ACCESS_KEY_ID -e AWS_SECRET_ACCESS_KEY -e GOMEMLIMIT " + CONTROLLER_RESTIC_IMAGE
                + " \"$@\"\n");
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        return script;
    }

    private static int host(int timeoutSec, String... cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }

    /** Caddy na edge nodeu kao u {@link SingleNodeE2EIT} (ChangeService ga reloada nakon svake primjene). */
    private static void startCaddy() throws Exception {
        String compose = Files.readString(Path.of("../deploy/gateway/caddy/compose.yml"));
        String dir = BASE + "/caddy";
        try (NodeExecutor edge = executors.forNode("gateway")) {
            exec(edge, "docker pull -q caddy:2.10 && docker tag caddy:2.10 " + net.slavus.spaas.SpaasImages.caddy());
            exec(edge, "mkdir -p " + dir + "/conf " + dir + "/_data/data " + dir + "/_data/config");
            edge.write(dir + "/compose.yml", compose.getBytes(StandardCharsets.UTF_8), "0644");
            edge.write(dir + "/.env", new byte[0], "0600");
            edge.write(dir + "/conf/Caddyfile", git.read(RepoPaths.caddyfile()).orElseThrow(), "0644");
            exec(edge, "docker network create spaas-network");
            exec(edge, "docker compose -f " + dir + "/compose.yml up -d --wait");
        }
    }

    private static ChangeResult save(String svc, String compose, List<EnvEntry> env) {
        git.fetchAndFastForward();
        ServiceSpec spec = new ServiceSpec(svc, "gateway", null, null, null, null,
                new ServiceSpec.Backup("online", null, null, null, null, null), null);
        return changes.save(new ChangeRequest(svc, compose.getBytes(StandardCharsets.UTF_8), spec, env,
                svc + ": prvi deploy", true, git.head(), "e2e", true));
    }

    /**
     * Čeka posao i dok radi uzorkuje argumente svih procesa na nodeu ({@code /proc/<pid>/cmdline}, kao
     * {@code ps -eo args}): nijedan ne smije sadržavati tajnu. {@code seen} dobiva sve viđene retke.
     */
    private static Job.Snapshot awaitJobWatchingProcesses(String id, Set<String> seen, List<String> secrets)
            throws Exception {
        Job job = jobs.get(id).orElseThrow();
        long deadline = System.nanoTime() + JOB_TIMEOUT.toNanos();
        while (!job.await(Duration.ofMillis(1)) && System.nanoTime() < deadline) {
            Container.ExecResult r = node.execInContainer("sh", "-c",
                    "for p in /proc/[0-9]*; do tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null; echo; done");
            for (String line : r.getStdout().split("\n")) {
                if (line.isBlank() || line.contains("/proc/[0-9]*")) {
                    continue;
                }
                for (String s : secrets) {
                    assertFalse(line.contains(s), "tajna u argumentima procesa na nodeu: " + line);
                }
                seen.add(line.strip());
            }
        }
        assertTrue(job.await(Duration.ZERO), "posao nije završio: " + job.snapshot().log());
        assertTrue(seen.stream().anyMatch(l -> l.contains("/etc/spaas/backup/")),
                "nijedan uzorak procesa nije uhvatio skriptu backupa");
        return job.snapshot();
    }

    private static Job.Snapshot awaitJob(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(JOB_TIMEOUT), "posao nije završio: " + job.snapshot().log());
        return job.snapshot();
    }

    /** Potpune lokalne snimke servisa (s manifest.json), od najstarije. */
    private static List<String> snapshots(String svc) throws Exception {
        List<String> out = new ArrayList<>();
        for (String d : onNode("ls -1 /backups/" + svc).split("\n")) {
            if (SNAP_TS.matcher(d.strip()).matches()
                    && node.execInContainer("test", "-f", "/backups/" + svc + "/" + d.strip() + "/manifest.json")
                            .getExitCode() == 0) {
                out.add(d.strip());
            }
        }
        out.sort(null);
        return out;
    }

    private static String awaitNewSnapshot(String svc, Set<String> before, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            for (String s : snapshots(svc)) {
                if (!before.contains(s)) {
                    return s;
                }
            }
            Thread.sleep(3000);
        }
        throw new AssertionError("supercronic nije napravio novu snimku: " + onNode("cat " + CRONTAB)
                + onNode("docker logs --tail 50 spaas-node 2>&1")
                + onNode("tail -n 50 /backups/" + svc + "/backup.log 2>/dev/null; true"));
    }

    /** Čeka dok skripta servisa ne drži flock (cron backup je završio). */
    private static void awaitBackupIdle(String svc) throws Exception {
        for (int i = 0; i < 120; i++) {
            if (node.execInContainer("sh", "-c", "docker exec spaas-node flock -n /backups/" + svc
                    + "/.lock true").getExitCode() == 0) {
                return;
            }
            Thread.sleep(1000);
        }
        throw new AssertionError("backup servisa " + svc + " i dalje radi");
    }

    /** Snimke u resticovom repozitoriju servisa, s vjerodajnicama noda (kao skripta). */
    private static List<JsonNode> resticSnapshots(String svc) throws Exception {
        String repo = restUrl.replaceAll("/+$", "") + "/spaas/" + svc;
        String script = "set -a; . /etc/spaas/restic/node.env; set +a; RESTIC_REPOSITORY=" + repo
                + " RESTIC_PASSWORD_FILE=/etc/spaas/restic/" + svc + ".pass restic snapshots --json";
        JsonNode arr = JSON.readTree(onNode("docker exec spaas-node sh -c '" + script + "'"));
        List<JsonNode> out = new ArrayList<>();
        arr.forEach(out::add);
        return out;
    }

    private static void assertNoRestoreLeftovers(String svc) throws Exception {
        assertEquals("", onNode("ls -d /backups/" + svc + "/.restore-* 2>/dev/null; true").strip(),
                "oznaka ili radni direktorij vraćanja je ostao");
    }

    /**
     * Nijedna tajna (admin vjerodajnice, lozinke baza) nije zapisana u datoteke noda izvan .env servisa. Podaci
     * servisa ({@code _data}, snimke) se ne pretražuju: tamo kontroler ne piše, a pretraga baza traje minutama.
     */
    private static void assertSecretsNotOnNodeFiles() throws Exception {
        for (String s : List.of(ADMIN_REST_PASSWORD, ADMIN_REST_USER)) {
            assertEquals("", onNode("grep -rlF --exclude-dir=_data -- '" + s + "' /etc/spaas /root /tmp /dev/shm "
                    + BASE + " /backups/*/backup.log /backups/*/last.json 2>/dev/null; true").strip(),
                    "administratorske vjerodajnice na nodeu");
        }
        for (String s : List.of(PG_PASSWORD, MARIADB_PASSWORD)) {
            assertEquals("", onNode("grep -rlF -- '" + s + "' /etc/spaas 2>/dev/null; true").strip(),
                    "lozinka baze u /etc/spaas");
        }
    }

    private static boolean maintenanceOk(String svc, String kind) throws Exception {
        try (Connection c = db.getConnection();
                PreparedStatement st = c.prepareStatement("SELECT ok, output FROM restic_maintenance WHERE service = ?"
                        + " AND kind = ? ORDER BY ts DESC LIMIT 1")) {
            st.setString(1, svc);
            st.setString(2, kind);
            try (ResultSet rs = st.executeQuery()) {
                assertTrue(rs.next(), "nema retka restic " + kind + " za " + svc);
                assertNotNull(rs.getString("output"));
                return rs.getInt("ok") == 1;
            }
        }
    }

    private static String psql(String svc, String sql) throws Exception {
        return onNodeArgs("docker", "exec", svc + "-db-1", "psql", "-v", "ON_ERROR_STOP=1", "-U", "notes", "-d",
                "notes", "-Atc", sql).strip();
    }

    /** Lozinka iz okoline kontejnera (MYSQL_PWD), ne u argumentima. */
    private static String mariadb(String sql) throws Exception {
        return onNodeArgs("docker", "exec", "wiki-db-1", "sh", "-c",
                "MYSQL_PWD=\"$MARIADB_ROOT_PASSWORD\" exec mariadb -uroot -N -B wiki -e \"$1\"", "sh", sql)
                .strip().replace('\t', ' ');
    }

    private static String onNodeArgs(String... cmd) throws IOException, InterruptedException {
        Container.ExecResult r = node.execInContainer(cmd);
        assertEquals(0, r.getExitCode(), String.join(" ", cmd) + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private static String iso(String dirTs) {
        return dirTs.substring(0, 4) + "-" + dirTs.substring(4, 6) + "-" + dirTs.substring(6, 8) + "T"
                + dirTs.substring(9, 11) + ":" + dirTs.substring(11, 13) + ":" + dirTs.substring(13, 15) + "Z";
    }

    private static void writeOnNode(String path, String content, String mode) {
        try (NodeExecutor edge = executors.forNode("gateway")) {
            edge.write(path, content.getBytes(StandardCharsets.UTF_8), mode);
        }
    }

    private static String onNode(String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }

    private static void exec(NodeExecutor ex, String cmd) {
        ExecResult r = ex.exec(cmd, T);
        assertTrue(r.ok(), cmd + ": " + r.stdout() + r.stderr());
    }
}
