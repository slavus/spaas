package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.ResticMaintenance.Kind;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

class ResticMaintenanceTest {

    static final String ADMIN_KEY = "ADMINKEYID123";
    static final String ADMIN_SECRET = "admin-tajna-xyz-987";
    static final String ALFA_PASSWORD = "alfa-restic-lozinka-123";
    static final String BETA_PASSWORD = "beta-restic-lozinka-456";
    static final String STARI_PASSWORD = "stari-restic-lozinka-789";
    static final String TMP_NAME = "spaas-restic.ab12cd34ef56ab12cd34ef56ab12cd34";
    static final String TMP = "/dev/shm/" + TMP_NAME;
    static final Instant NOW = Instant.parse("2026-11-15T04:00:00Z");

    @TempDir Path tmp;
    JGitStore store;
    SQLiteDataSource ds;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    RecordingExecutor edge;
    RecordingExecutor worker;
    JobService jobs;
    ResticMaintenance maintenance;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        age = AgeKeys.generate();
        List<String> rcpt = List.of(age.recipient());
        write(dir, "cluster.yml", """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                backup:
                  url: s3:https://s3.example/bucket/
                  defaults: {local: 3, daily: 9, weekly: 3, monthly: 2}
                """);
        write(dir, Recipients.PATH, age.recipient() + "\n");
        write(dir, "nodes/edge.yml", "name: edge\naddress: 10.0.0.1\nhostKey: SHA256:x\n");
        write(dir, "nodes/n2.yml", "name: n2\naddress: 10.0.0.2\nhostKey: SHA256:y\n");
        write(dir, "services/alfa/app.yml", """
                name: alfa
                node: n2
                backup: {keep: {local: 2, daily: 10, weekly: 5, monthly: 12}}
                """);
        write(dir, "services/beta/app.yml", "name: beta\nnode: n2\n");
        // usklađen, ali bez restic lozinke: nema repozitorija
        write(dir, "services/gama/app.yml", "name: gama\nnode: n2\n");
        write(dir, "services/legacy/app.yml", """
                name: legacy
                node: n2
                adoption: {state: unmanaged, sourceDir: /opt/legacy, project: legacy, composeFiles: [docker-compose.yml]}
                """);
        writeBytes(dir, RepoPaths.resticPassword("alfa"), crypto.encrypt(utf8(ALFA_PASSWORD), rcpt));
        writeBytes(dir, RepoPaths.resticPassword("beta"), crypto.encrypt(utf8(BETA_PASSWORD), rcpt));
        writeBytes(dir, RepoPaths.resticPassword("legacy"), crypto.encrypt(utf8("legacy-lozinka"), rcpt));
        // obrisani servis: lozinka ostaje u gitu dok se backup trajno ne obriše
        writeBytes(dir, RepoPaths.resticPassword("stari"), crypto.encrypt(utf8(STARI_PASSWORD), rcpt));
        writeBytes(dir, RepoPaths.backupAdmin(), crypto.encrypt(new EnvFile(List.of())
                .with("AWS_ACCESS_KEY_ID", ADMIN_KEY).with("AWS_SECRET_ACCESS_KEY", ADMIN_SECRET).serialize(), rcpt));
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString()))
                    .call();
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("seed").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        store.fetchAndFastForward();
        ds = TestDb.create(tmp.resolve("t.db"));
        edge = edgeExecutor();
        worker = new RecordingExecutor();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        maintenance = maintenance(n -> n.equals("edge") ? edge : worker, NOW);
    }

    private static RecordingExecutor edgeExecutor() {
        return new RecordingExecutor().when("mkdir -m 700", new ExecResult(0, TMP + "\n", ""));
    }

    /** Ime privremenog direktorija je inače nasumično; u testu fiksno. */
    private ResticMaintenance maintenance(net.slavus.spaas.change.NodeExecutors executors, Instant now) {
        ResticMaintenance m = new ResticMaintenance(store, executors, ds, jobs, crypto, age::identity, () -> now);
        m.tempNames = () -> TMP_NAME;
        return m;
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void write(Path dir, String file, String content) throws Exception {
        writeBytes(dir, file, utf8(content));
    }

    private static void writeBytes(Path dir, String file, byte[] content) throws Exception {
        Path f = dir.resolve(file);
        Files.createDirectories(f.getParent());
        Files.write(f, content);
    }

    private record Row(String service, String kind, String ts, boolean ok, String output) {}

    private List<Row> rows() throws Exception {
        List<Row> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
                var ps = c.prepareStatement("SELECT service, kind, ts, ok, output FROM restic_maintenance"
                        + " ORDER BY service, kind, ts");
                ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                out.add(new Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4) != 0,
                        rs.getString(5)));
            }
        }
        return out;
    }

    private List<String> resticCommands() {
        return edge.commands().stream().filter(c -> c.contains(" restic ")).toList();
    }

    /** Glavna naredba održavanja servisa (check ili forget; prije forgeta idu popis i skidanje oznake završne snimke). */
    private String commandFor(String svc) {
        return resticCommands().stream().filter(c -> c.contains("/spaas/" + svc + " ")).reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("nema naredbe za " + svc + ": " + edge.commands()));
    }

    /** Ništa od tajni nije u naredbama (ni u jednoj na bilo kojem nodeu). */
    private void assertNoSecretsInCommands() {
        List<String> all = new ArrayList<>(edge.commands());
        all.addAll(worker.commands());
        for (String c : all) {
            for (String s : List.of(ADMIN_KEY, ADMIN_SECRET, ALFA_PASSWORD, BETA_PASSWORD, STARI_PASSWORD)) {
                assertFalse(c.contains(s), "tajna u naredbi: " + c);
            }
        }
    }

    private void assertTempDirRemovedLast() {
        List<String> cmds = edge.commands();
        assertEquals("rm -rf -- " + TMP + " /tmp/" + TMP_NAME, cmds.get(cmds.size() - 1), cmds.toString());
    }

    @Test
    void checkUsesSubsetAndAdminCredsOnEdgeOnly() throws Exception {
        Map<String, Boolean> result = maintenance.run(Kind.CHECK, null);

        assertEquals(Map.of("alfa", true, "beta", true), result);
        // samo edge node; radni node se ne dira
        assertTrue(worker.events().isEmpty(), worker.events().toString());
        // privatni privremeni direktorij (ime s kontrolera, mkdir -m 700 pod umask 077), po jedna naredba restica
        // za servis s repozitorijem
        assertTrue(edge.commands().get(0).contains("umask 077")
                && edge.commands().get(0).contains("mkdir -m 700 \"$b\"/" + TMP_NAME), edge.commands().get(0));
        assertEquals(2, resticCommands().size(), edge.commands().toString());
        for (String svc : List.of("alfa", "beta")) {
            String c = commandFor(svc);
            assertTrue(c.startsWith("docker run --rm --pull never "), c);
            assertTrue(c.contains("--env-file " + TMP + "/env "), c);
            assertTrue(c.contains("-v " + TMP + "/pass:/p:ro "), c);
            assertTrue(c.contains("-e RESTIC_PASSWORD_FILE=/p "), c);
            assertTrue(c.contains(" " + net.slavus.spaas.SpaasImages.NODE + " restic -r s3:https://s3.example/bucket/spaas/" + svc
                    + " --retry-lock 30m "), c);
            assertTrue(c.endsWith(" check --read-data-subset=5%"), c);
        }
        assertNoSecretsInCommands();

        // vjerodajnice i lozinke idu samo u datoteke 0600 u privremenom direktoriju
        Map<String, String> writes = new LinkedHashMap<>();
        for (RecordingExecutor.Event w : edge.writes()) {
            assertEquals("600", w.mode(), w.path());
            assertTrue(w.path().startsWith(TMP + "/"), w.path());
            writes.merge(w.path(), new String(w.content(), StandardCharsets.UTF_8), (a, b) -> a + "|" + b);
        }
        assertEquals("AWS_ACCESS_KEY_ID=" + ADMIN_KEY + "\nAWS_SECRET_ACCESS_KEY=" + ADMIN_SECRET + "\n",
                writes.get(TMP + "/env"));
        assertEquals(ALFA_PASSWORD + "|" + BETA_PASSWORD, writes.get(TMP + "/pass"));
        assertTempDirRemovedLast();

        assertEquals(List.of(new Row("alfa", "check", "2026-11-15T04:00:00Z", true, ""),
                new Row("beta", "check", "2026-11-15T04:00:00Z", true, "")), rows());
        assertEquals(List.of(), maintenance.attention("alfa"));
    }

    @Test
    void pruneUsesRetention() {
        Map<String, Boolean> result = maintenance.run(Kind.PRUNE, null);

        assertEquals(Map.of("alfa", true, "beta", true), result);
        // repozitorij je po servisu, a snimke imaju različite putanje (/backups/<svc>/<ts>) i oznake: jedna grupa
        assertTrue(commandFor("alfa").contains(
                " forget --group-by '' --keep-daily 10 --keep-weekly 5 --keep-monthly 12 --keep-tag "),
                commandFor("alfa"));
        assertTrue(commandFor("alfa").endsWith(" --prune"), commandFor("alfa"));
        // bez pravila u app.yml vrijede zadana pravila cilja
        assertTrue(commandFor("beta").contains(
                " forget --group-by '' --keep-daily 9 --keep-weekly 3 --keep-monthly 2 --keep-tag "),
                commandFor("beta"));
        assertTrue(worker.events().isEmpty());
        assertNoSecretsInCommands();
        assertTempDirRemovedLast();
    }

    /**
     * Završna snimka ima oznake {@code spaas-final} i {@code keep-until-<datum>}: forget čuva {@code spaas-final}, a
     * prije forgeta se oznaka {@code spaas-final} skida sa snimki čiji je datum prošao, pa one idu pod uobičajena
     * pravila.
     */
    @Test
    void finalSnapshotKeptByResticUntilKeepUntil() {
        edge.when(c -> c.contains("/spaas/alfa ") && c.contains(" snapshots --tag spaas-final --json"),
                () -> new ExecResult(0, """
                        [{"id":"aaa","tags":["alfa","spaas-final","keep-until-20261114"]},
                         {"id":"bbb","tags":["alfa","spaas-final","keep-until-20261115"]},
                         {"id":"ccc","tags":["alfa","spaas-final","keep-until-20261130"]}]
                        """, ""));

        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.PRUNE, null)); // sada je 2026-11-15

        List<String> alfa = resticCommands().stream().filter(c -> c.contains("/spaas/alfa ")).toList();
        List<String> tagged = alfa.stream().filter(c -> c.contains(" tag ")).toList();
        assertEquals(1, tagged.size(), alfa.toString());
        assertTrue(tagged.get(0).endsWith(" tag --tag spaas-final,keep-until-20261114 --remove spaas-final"),
                tagged.get(0));
        String forget = commandFor("alfa");
        assertTrue(alfa.indexOf(tagged.get(0)) < alfa.indexOf(forget), alfa.toString());
        assertTrue(forget.contains(" --keep-tag spaas-final --prune"), forget);
        assertFalse(forget.contains("keep-until"), forget);
        assertNoSecretsInCommands();
    }

    /** Repozitorij obrisanog servisa održava se do isteka čuvanja završne snimke, a zatim čeka trajno brisanje. */
    @Test
    void deletedServiceRepositoryMaintainedUntilKeepUntil() throws Exception {
        DeletedServices deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", "s3:https://s3.example/bucket/spaas/stari",
                "2026-11-01T10:00:00Z", java.time.LocalDate.of(2026, 11, 15), "2026-11-01T10:05:00Z"));

        assertEquals(Map.of("alfa", true, "beta", true, "stari", true), maintenance.run(Kind.CHECK, null));
        assertTrue(commandFor("stari").contains(" -r s3:https://s3.example/bucket/spaas/stari "), commandFor("stari"));
        assertTrue(edge.writes().stream().anyMatch(w -> w.path().equals(TMP + "/pass")
                && new String(w.content(), StandardCharsets.UTF_8).equals(STARI_PASSWORD)));

        edge = edgeExecutor();
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(1)));
        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.CHECK, null));
        assertTrue(resticCommands().stream().noneMatch(c -> c.contains("/spaas/stari ")), resticCommands().toString());
    }

    @Test
    void forgetAllRemovesEverySnapshotOfDeletedService() {
        edge.when(c -> c.contains("/spaas/stari ") && c.endsWith(" snapshots --json"),
                () -> new ExecResult(0, "[{\"id\":\"aaa111\",\"tags\":[\"stari\"]},{\"id\":\"bbb222\",\"tags\":"
                        + "[\"stari\",\"spaas-final\"]}]", ""));

        int n = maintenance.forgetAll("stari", "s3:https://s3.example/bucket/spaas/stari", null);

        assertEquals(2, n);
        assertTrue(commandFor("stari").endsWith(" forget --prune aaa111 bbb222"), commandFor("stari"));
        assertNoSecretsInCommands();
        assertTempDirRemovedLast();
    }

    @Test
    void tempFilesRemovedEvenOnFailure() throws Exception {
        // alfa: restic padne (i ispiše tajnu), beta: izvršitelj baci iznimku (prekinuta veza)
        edge.when(c -> c.contains("/spaas/alfa "), () -> new ExecResult(1, "",
                "Fatal: unable to open repository with key " + ADMIN_SECRET + "\n"));
        edge.when(c -> c.contains("/spaas/beta "), () -> {
            throw new IllegalStateException("SSH veza prekinuta");
        });

        Map<String, Boolean> result = maintenance.run(Kind.CHECK, null);

        assertEquals(Map.of("alfa", false, "beta", false), result);
        assertTempDirRemovedLast();
        List<Row> rows = rows();
        assertEquals(2, rows.size(), rows.toString());
        for (Row r : rows) {
            assertFalse(r.ok(), r.toString());
            assertFalse(r.output().contains(ADMIN_SECRET), r.output());
        }
        assertTrue(rows.get(0).output().contains("Fatal: unable to open repository"), rows.get(0).output());
        assertTrue(rows.get(1).output().contains("SSH veza prekinuta"), rows.get(1).output());

        // zapis datoteke ne uspije: privremeni direktorij se svejedno briše
        edge = edgeExecutor();
        NodeExecutor failingWrites = new NodeExecutor() {
            @Override
            public ExecResult exec(String command, Duration timeout) {
                return edge.exec(command, timeout);
            }

            @Override
            public ExecResult exec(String command, byte[] stdin, Duration timeout) {
                return edge.exec(command, stdin, timeout);
            }

            @Override
            public void write(String path, byte[] content, String mode) {
                edge.write(path, content, mode);
                throw new IllegalStateException("disk pun");
            }

            @Override
            public Optional<byte[]> read(String path) {
                return edge.read(path);
            }

            @Override
            public void close() {}
        };
        maintenance = maintenance(n -> n.equals("edge") ? failingWrites : worker, NOW.plusSeconds(60));
        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.PRUNE, null));
        assertTempDirRemovedLast();
        assertTrue(resticCommands().isEmpty(), edge.commands().toString());
    }

    @Test
    void failureRaisesAttention() throws Exception {
        edge.when(c -> c.contains("/spaas/alfa "),
                () -> new ExecResult(1, "using temporary cache", "Fatal: repository contains errors\n"));

        String jobId = maintenance.start(Kind.CHECK, "admin");
        var job = jobs.get(jobId).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(10)));
        assertEquals("failed", job.status());

        assertEquals(List.of("restic check nije uspio: Fatal: repository contains errors"),
                maintenance.attention("alfa"));
        assertEquals(List.of(), maintenance.attention("beta"));
        // pažnja se vidi i u sažetku backupa
        BackupStatusService status = new BackupStatusService(store, n -> edge, ds, new BackupInstallErrors(ds),
                jobs, () -> NOW);
        assertTrue(status.attention("alfa").contains("restic check nije uspio: Fatal: repository contains errors"),
                status.attention("alfa").toString());

        // uspješna sljedeća provjera briše upozorenje
        edge = edgeExecutor();
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(7)));
        maintenance.run(Kind.CHECK, null);
        assertEquals(List.of(), maintenance.attention("alfa"));
    }

    @Test
    void missingRepositoryIsSkippedAndMissingAdminCredentialsRaiseAttention() throws Exception {
        // servis koji još nema offsite snimku nema ni repozitorij: nije greška
        edge.when(c -> c.contains("/spaas/beta "), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: The specified key does not exist.\n"
                        + "Is there a repository at the following location?\n"));
        assertEquals(Map.of("alfa", true), maintenance.run(Kind.CHECK, null));
        assertEquals(List.of(), maintenance.attention("beta"));
        assertTrue(rows().stream().noneMatch(r -> r.service().equals("beta")));
        // ali ako je offsite snimka već viđena, nestali repozitorij je greška (pogrešan cilj, obrisan bucket)
        try (Connection c = ds.getConnection(); var st = c.createStatement()) {
            st.executeUpdate("INSERT INTO backup_snapshot(service, ts, status, location) VALUES"
                    + " ('beta', '2026-11-14T03:00:00Z', 'ok', 'offsite')");
        }
        assertEquals(Map.of("alfa", true, "beta", false), maintenance.run(Kind.CHECK, null));
        assertEquals(1, maintenance.attention("beta").size(), maintenance.attention("beta").toString());

        // bez administratorskih vjerodajnica se ništa ne pokreće na nodeu, a servisi dobivaju upozorenje
        try (Git g = Git.open(tmp.resolve("seed").toFile())) {
            g.rm().addFilepattern(RepoPaths.backupAdmin()).call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("bez admina").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();
        edge = new RecordingExecutor();
        maintenance = maintenance(n -> edge, NOW.plusSeconds(60));
        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.PRUNE, null));
        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertEquals(List.of("restic prune nije uspio: administratorske vjerodajnice backupa nisu postavljene"),
                maintenance.attention("alfa"));
    }

    @Test
    void accessDeniedIsFailureNotMissingRepository() throws Exception {
        // restic uz svaku grešku otvaranja configa ispiše isti savjet; 403 nije „repozitorij još ne postoji“
        edge.when(c -> c.contains("/spaas/alfa "), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: Access Denied.\n"
                        + "Is there a repository at the following location?\n"));
        edge.when(c -> c.contains("/spaas/beta "), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: <config/> does not exist: 401 Unauthorized\n"
                        + "Is there a repository at the following location?\n"));

        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.PRUNE, null));
        assertEquals(List.of("restic prune nije uspio: Fatal: unable to open config file: Stat: Access Denied."),
                maintenance.attention("alfa"));
        assertEquals(1, maintenance.attention("beta").size(), maintenance.attention("beta").toString());
    }

    @Test
    void skippedMissingRepositoryClearsStaleFailure() throws Exception {
        edge.when(c -> c.contains("/spaas/alfa "), () -> new ExecResult(1, "", "Fatal: wrong password\n"));
        maintenance.run(Kind.CHECK, null);
        maintenance.run(Kind.PRUNE, null);
        assertEquals(2, maintenance.attention("alfa").size(), maintenance.attention("alfa").toString());

        // repozitorij je u međuvremenu nestao (npr. novi cilj), a offsite snimke nikad nije bilo: staro upozorenje
        // provjere ne smije ostati, a prune (druga vrsta) ostaje dok se sam ne izvede
        edge = edgeExecutor().when(c -> c.contains("/spaas/alfa "), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: The specified key does not exist.\n"
                        + "Is there a repository at the following location?\n"));
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(7)));
        assertEquals(Map.of("beta", true), maintenance.run(Kind.CHECK, null));
        assertEquals(List.of("restic prune nije uspio: Fatal: wrong password"), maintenance.attention("alfa"));
        assertTrue(rows().stream().noneMatch(r -> r.service().equals("alfa") && r.kind().equals("check")),
                rows().toString());
    }

    /**
     * SFTP nema razdvojena prava admina i noda: održavanje ide ključem edge noda (montiran samo za čitanje), bez
     * administratorskih vjerodajnica, s istim {@code sftp.command} kao na nodeovima.
     */
    @Test
    void sftpMaintenanceUsesEdgeKeyWithoutAdminCredentials() throws Exception {
        String target = "sftp:u123456@u123456.your-storagebox.de:/spaas";
        try (Git g = Git.open(tmp.resolve("seed").toFile())) {
            write(tmp.resolve("seed"), "cluster.yml", """
                    name: test
                    baseDomain: test.local
                    acmeEmail: admin@test.local
                    tlsMode: internal
                    edgeNode: edge
                    backup:
                      url: %s
                      sftpHostKey: %s
                    """.formatted(target, BackupTargetServiceTest.HOST_KEY));
            g.add().addFilepattern("cluster.yml").call();
            g.rm().addFilepattern(RepoPaths.backupAdmin()).call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("sftp").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();

        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.CHECK, null));
        for (String svc : List.of("alfa", "beta")) {
            String c = commandFor(svc);
            assertTrue(c.contains(" -v /etc/spaas/ssh:/etc/spaas/ssh:ro "), c);
            assertTrue(c.contains(" restic" + SftpTarget.resticOption(target + "/spaas/" + svc) + " -r " + target
                    + "/spaas/" + svc + " "), c);
        }
        assertTrue(worker.events().isEmpty(), "ključ edge noda, radni node se ne dira");
        // bez vjerodajnica u env datoteci; lozinke samo u 0600 datotekama
        assertEquals("", edge.writes().stream().filter(w -> w.path().equals(TMP + "/env"))
                .map(w -> new String(w.content(), StandardCharsets.UTF_8)).findFirst().orElseThrow());
        assertNoSecretsInCommands();
        assertTempDirRemovedLast();
    }

    @Test
    void tempDirCleanedUpEvenWhenCreationOutputIsUnexpected() throws Exception {
        edge = new RecordingExecutor().when("mkdir -m 700", new ExecResult(0, "/etc\n", ""));
        maintenance = maintenance(n -> edge, NOW);

        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.CHECK, null));
        assertTempDirRemovedLast();
        assertTrue(edge.writes().isEmpty(), edge.writes().toString());
        assertTrue(resticCommands().isEmpty(), edge.commands().toString());
    }
}
