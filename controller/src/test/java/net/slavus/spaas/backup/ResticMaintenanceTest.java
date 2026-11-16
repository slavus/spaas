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
import net.slavus.spaas.testsupport.RecordingRestic;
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
    static final String S3 = "s3:https://s3.example/bucket/spaas/";
    static final String SFTP = "sftp:u123456@u123456.your-storagebox.de:/spaas";
    static final Instant NOW = Instant.parse("2026-11-15T04:00:00Z");

    @TempDir Path tmp;
    JGitStore store;
    SQLiteDataSource ds;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    RecordingExecutor edge;
    RecordingExecutor worker;
    RecordingRestic restic;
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
        writeBytes(dir, RepoPaths.resticPassword("alfa"), crypto.encrypt(utf8(ALFA_PASSWORD + "\n"), rcpt));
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
        restic = new RecordingRestic();
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
        maintenance = maintenance(n -> n.equals("edge") ? edge : worker, NOW);
    }

    private static RecordingExecutor edgeExecutor() {
        return new RecordingExecutor().when("mkdir -m 700", new ExecResult(0, TMP + "\n", ""));
    }

    /** Ime privremenog direktorija (samo SFTP) je inače nasumično; u testu fiksno. */
    private ResticMaintenance maintenance(net.slavus.spaas.change.NodeExecutors executors, Instant now) {
        ResticMaintenance m = new ResticMaintenance(store, executors, ds, jobs, crypto, age::identity, () -> now,
                restic);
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

    private void commitSeed(String message, String clusterYml, String adminEnv, boolean removeAdmin) throws Exception {
        Path dir = tmp.resolve("seed");
        try (Git g = Git.open(dir.toFile())) {
            if (clusterYml != null) {
                write(dir, "cluster.yml", clusterYml);
                g.add().addFilepattern("cluster.yml").call();
            }
            if (adminEnv != null) {
                writeBytes(dir, RepoPaths.backupAdmin(), crypto.encrypt(utf8(adminEnv), List.of(age.recipient())));
                g.add().addFilepattern(RepoPaths.backupAdmin()).call();
            }
            if (removeAdmin) {
                g.rm().addFilepattern(RepoPaths.backupAdmin()).call();
            }
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage(message).setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();
    }

    private static String cluster(String url) {
        return """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                backup:
                  url: %s
                  sftpHostKey: %s
                """.formatted(url, BackupTargetServiceTest.HOST_KEY);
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

    /** Pozivi restica u procesu kontrolera za repozitorij servisa. */
    private List<RecordingRestic.Call> callsFor(String svc) {
        return restic.calls().stream().filter(c -> c.repository().equals(S3 + svc)).toList();
    }

    /** Glavni poziv održavanja servisa (check ili forget; prije forgeta idu popis i skidanje oznake završne snimke). */
    private RecordingRestic.Call callFor(String svc) {
        List<RecordingRestic.Call> calls = callsFor(svc);
        if (calls.isEmpty()) {
            throw new AssertionError("nema poziva za " + svc + ": " + restic.calls());
        }
        return calls.get(calls.size() - 1);
    }

    /** Argumenti bez {@code --retry-lock 30m} (koji ide uz svaki poziv). */
    private static List<String> resticArgs(RecordingRestic.Call c) {
        // stari direktoriji cachea se čiste, a na zaključan repozitorij (backup noda) se čeka
        assertEquals(List.of("--cleanup-cache", "--retry-lock", "30m"), c.args().subList(0, 3), c.args().toString());
        return c.args().subList(3, c.args().size());
    }

    private List<String> edgeResticCommands() {
        return edge.commands().stream().filter(c -> c.contains(" restic ")).toList();
    }

    private String edgeCommandFor(String svc) {
        return edgeResticCommands().stream().filter(c -> c.contains("/spaas/" + svc + " ")).reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError("nema naredbe za " + svc + ": " + edge.commands()));
    }

    /**
     * Nijedna administratorska vjerodajnica ni lozinka repozitorija nije ni u jednoj naredbi ni zapisu na bilo kojem
     * nodeu; administratorske vjerodajnice ni u argumentima restica.
     */
    private void assertNoAdminCredsOnNodes(boolean passwordsAllowedInFiles) {
        List<RecordingExecutor.Event> all = new ArrayList<>(edge.events());
        all.addAll(worker.events());
        List<String> admin = List.of(ADMIN_KEY, ADMIN_SECRET);
        List<String> passwords = List.of(ALFA_PASSWORD, BETA_PASSWORD, STARI_PASSWORD);
        for (RecordingExecutor.Event e : all) {
            if (e.isWrite()) {
                String content = new String(e.content(), StandardCharsets.UTF_8);
                for (String s : admin) {
                    assertFalse(content.contains(s), "administratorska vjerodajnica na nodeu: " + e.path());
                }
                if (!passwordsAllowedInFiles) {
                    for (String s : passwords) {
                        assertFalse(content.contains(s), "lozinka repozitorija na nodeu: " + e.path());
                    }
                }
            } else {
                for (String s : concat(admin, passwords)) {
                    assertFalse(e.command().contains(s), "tajna u naredbi: " + e.command());
                }
            }
        }
        for (RecordingRestic.Call c : restic.calls()) {
            for (String s : concat(admin, passwords)) {
                assertTrue(c.args().stream().noneMatch(a -> a.contains(s)), "tajna u argumentima: " + c.args());
            }
        }
    }

    private static List<String> concat(List<String> a, List<String> b) {
        List<String> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }

    private void assertTempDirRemovedLast() {
        List<String> cmds = edge.commands();
        assertEquals("rm -rf -- " + TMP + " /tmp/" + TMP_NAME, cmds.get(cmds.size() - 1), cmds.toString());
    }

    @Test
    void checkUsesSubsetAndAdminCredsOnlyInControllerProcess() throws Exception {
        Map<String, Boolean> result = maintenance.run(Kind.CHECK, null);

        assertEquals(Map.of("alfa", true, "beta", true), result);
        assertEquals(2, restic.calls().size(), restic.calls().toString());
        for (String svc : List.of("alfa", "beta")) {
            RecordingRestic.Call c = callFor(svc);
            assertEquals(List.of("check", "--read-data-subset=5%"), resticArgs(c));
            // repozitorij, lozinka i vjerodajnice samo u okolini podprocesa
            assertEquals(Map.of("RESTIC_REPOSITORY", S3 + svc,
                    "RESTIC_PASSWORD", svc.equals("alfa") ? ALFA_PASSWORD : BETA_PASSWORD,
                    "AWS_ACCESS_KEY_ID", ADMIN_KEY, "AWS_SECRET_ACCESS_KEY", ADMIN_SECRET), c.env());
        }
        assertEquals(List.of(new Row("alfa", "check", "2026-11-15T04:00:00Z", true, ""),
                new Row("beta", "check", "2026-11-15T04:00:00Z", true, "")), rows());
        assertEquals(List.of(), maintenance.attention("alfa"));
    }

    /** Pravilo plana 7: administratorske vjerodajnice backupa nikad na nodeu (ni na edgeu); za S3 nema SSH-a. */
    @Test
    void maintenanceNeverWritesAdminCredsToNode() throws Exception {
        restic.when(c -> c.repository().equals(S3 + "stari") && c.args().contains("snapshots"),
                () -> new ExecResult(0, "[{\"id\":\"aaa111\"}]", ""));

        maintenance.run(Kind.CHECK, null);
        maintenance.run(Kind.PRUNE, null);
        assertEquals(1, maintenance.forgetAll("stari", S3 + "stari", null));

        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertTrue(worker.events().isEmpty(), worker.events().toString());
        assertFalse(restic.calls().isEmpty());
        assertNoAdminCredsOnNodes(false);
    }

    @Test
    void pruneUsesRetention() {
        Map<String, Boolean> result = maintenance.run(Kind.PRUNE, null);

        assertEquals(Map.of("alfa", true, "beta", true), result);
        // repozitorij je po servisu, a snimke imaju različite putanje (/backups/<svc>/<ts>) i oznake: jedna grupa
        assertEquals(List.of("forget", "--group-by", "", "--keep-daily", "10", "--keep-weekly", "5",
                "--keep-monthly", "12", "--keep-tag", "spaas-final", "--prune"), resticArgs(callFor("alfa")));
        // bez pravila u app.yml vrijede zadana pravila cilja
        assertEquals(List.of("forget", "--group-by", "", "--keep-daily", "9", "--keep-weekly", "3",
                "--keep-monthly", "2", "--keep-tag", "spaas-final", "--prune"), resticArgs(callFor("beta")));
        // prije forgeta: unlock (samo zastarjeli lockovi, npr. ubijenog restica), pa popis završnih snimki
        assertEquals(List.of("unlock"), resticArgs(callsFor("alfa").get(0)));
        assertEquals(List.of("snapshots", "--tag", "spaas-final", "--json"), resticArgs(callsFor("alfa").get(1)));
        assertTrue(edge.events().isEmpty() && worker.events().isEmpty());
        assertNoAdminCredsOnNodes(false);
    }

    @Test
    void controllerRepositoryIsMaintainedWithItsOwnRetention() throws Exception {
        Path dir = tmp.resolve("seed");
        try (Git g = Git.open(dir.toFile())) {
            writeBytes(dir, RepoPaths.controllerResticPassword(),
                    crypto.encrypt(utf8("kontroler-lozinka-42"), List.of(age.recipient())));
            g.add().addFilepattern(RepoPaths.controllerResticPassword()).call();
            PersonIdent who = new PersonIdent("seed", "seed@x");
            g.commit().setMessage("kontroler").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store.fetchAndFastForward();

        Map<String, Boolean> result = maintenance.run(Kind.PRUNE, null);

        assertEquals(Map.of("alfa", true, "beta", true, ResticMaintenance.CONTROLLER, true), result);
        List<RecordingRestic.Call> calls = restic.calls().stream()
                .filter(c -> c.repository().equals("s3:https://s3.example/bucket/spaas-controller")).toList();
        assertFalse(calls.isEmpty(), restic.calls().toString());
        assertEquals(List.of("forget", "--group-by", "", "--keep-daily", "7", "--keep-weekly", "4",
                "--keep-monthly", "6", "--keep-tag", "spaas-final", "--prune"), resticArgs(calls.get(calls.size() - 1)));
        assertEquals("kontroler-lozinka-42", calls.get(0).env().get("RESTIC_PASSWORD"));
        assertTrue(edge.events().isEmpty() && worker.events().isEmpty());
    }

    /**
     * Završna snimka ima oznake {@code spaas-final} i {@code keep-until-<datum>}: forget čuva {@code spaas-final}, a
     * prije forgeta se oznaka {@code spaas-final} skida sa snimki čiji je datum prošao, pa one idu pod uobičajena
     * pravila.
     */
    @Test
    void finalSnapshotKeptByResticUntilKeepUntil() {
        restic.when(c -> c.repository().equals(S3 + "alfa") && c.line().endsWith(" snapshots --tag spaas-final --json"),
                () -> new ExecResult(0, """
                        [{"id":"aaa","tags":["alfa","spaas-final","keep-until-20261114"]},
                         {"id":"bbb","tags":["alfa","spaas-final","keep-until-20261115"]},
                         {"id":"ccc","tags":["alfa","spaas-final","keep-until-20261130"]}]
                        """, ""));

        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.PRUNE, null)); // sada je 2026-11-15

        List<List<String>> alfa = callsFor("alfa").stream().map(ResticMaintenanceTest::resticArgs).toList();
        List<List<String>> tagged = alfa.stream().filter(a -> a.get(0).equals("tag")).toList();
        assertEquals(List.of(List.of("tag", "--tag", "spaas-final,keep-until-20261114", "--remove", "spaas-final")),
                tagged, alfa.toString());
        List<String> forget = resticArgs(callFor("alfa"));
        assertEquals("forget", forget.get(0));
        assertTrue(alfa.indexOf(tagged.get(0)) < alfa.indexOf(forget), alfa.toString());
        assertTrue(forget.stream().noneMatch(a -> a.contains("keep-until")), forget.toString());
    }

    /** Repozitorij obrisanog servisa održava se do isteka čuvanja završne snimke, a zatim čeka trajno brisanje. */
    @Test
    void deletedServiceRepositoryMaintainedUntilKeepUntil() throws Exception {
        DeletedServices deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", S3 + "stari",
                "2026-11-01T10:00:00Z", java.time.LocalDate.of(2026, 11, 15), "2026-11-01T10:05:00Z"));

        assertEquals(Map.of("alfa", true, "beta", true, "stari", true), maintenance.run(Kind.CHECK, null));
        assertEquals(STARI_PASSWORD, callFor("stari").env().get("RESTIC_PASSWORD"));

        restic = new RecordingRestic();
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(1)));
        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.CHECK, null));
        assertTrue(callsFor("stari").isEmpty(), restic.calls().toString());
    }

    @Test
    void forgetAllUsesProcess() {
        restic.when(c -> c.repository().equals(S3 + "stari") && c.line().endsWith(" snapshots --json"),
                () -> new ExecResult(0, "[{\"id\":\"aaa111\",\"tags\":[\"stari\"]},{\"id\":\"bbb222\",\"tags\":"
                        + "[\"stari\",\"spaas-final\"]}]", ""));

        int n = maintenance.forgetAll("stari", S3 + "stari", null);

        assertEquals(2, n);
        assertEquals(List.of("snapshots", "--json"), resticArgs(callsFor("stari").get(0)));
        assertEquals(List.of("unlock"), resticArgs(callsFor("stari").get(1)));
        assertEquals(List.of("forget", "--prune", "aaa111", "bbb222"), resticArgs(callFor("stari")));
        assertEquals(Map.of("RESTIC_REPOSITORY", S3 + "stari", "RESTIC_PASSWORD", STARI_PASSWORD,
                "AWS_ACCESS_KEY_ID", ADMIN_KEY, "AWS_SECRET_ACCESS_KEY", ADMIN_SECRET), callFor("stari").env());
        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertNoAdminCredsOnNodes(false);

        // greška restica: poruka bez tajni, ništa na nodeu
        restic = new RecordingRestic().when("snapshots", () -> new ExecResult(1, "",
                "Fatal: unable to open repository with key " + ADMIN_SECRET + "\n"));
        maintenance = maintenance(n2 -> edge, NOW);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> maintenance.forgetAll("stari", S3 + "stari", null));
        assertFalse(e.getMessage().contains(ADMIN_SECRET), e.getMessage());
        assertTrue(edge.events().isEmpty(), edge.events().toString());

        // iznimka iz procesa (npr. tekst s tajnom) također bez tajni
        restic = new RecordingRestic().when("snapshots", () -> {
            throw new IllegalStateException("pad s " + ADMIN_SECRET + " i " + STARI_PASSWORD);
        });
        maintenance = maintenance(n2 -> edge, NOW);
        e = assertThrows(IllegalStateException.class, () -> maintenance.forgetAll("stari", S3 + "stari", null));
        assertFalse(e.getMessage().contains(ADMIN_SECRET) || e.getMessage().contains(STARI_PASSWORD),
                e.getMessage());
        assertNull(e.getCause(), "uzrok može nositi tajnu");
    }

    /** Repozitorij nepodržanog tipa (npr. rclone:, local:) nikad ne ide u proces kontrolera ni na node. */
    @Test
    void unsupportedRepositoryNeverRuns() throws Exception {
        DeletedServices deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", "rclone:remote:spaas/stari",
                "2026-11-01T10:00:00Z", java.time.LocalDate.of(2026, 11, 30), "2026-11-01T10:05:00Z"));

        assertEquals(Map.of("alfa", true, "beta", true, "stari", false), maintenance.run(Kind.PRUNE, null));
        assertTrue(restic.calls().stream().noneMatch(c -> c.repository().startsWith("rclone:")));
        assertTrue(maintenance.attention("stari").get(0).contains("nepodržan"), maintenance.attention("stari")
                .toString());
        assertThrows(IllegalStateException.class,
                () -> maintenance.forgetAll("stari", "local:/data/state", null));
        assertTrue(restic.calls().stream().noneMatch(c -> c.repository().startsWith("local:")));
        assertTrue(edge.events().isEmpty(), edge.events().toString());
    }

    /**
     * Cilj promijenjen s SFTP-a na S3: repozitorij obrisanog servisa ostaje na starom SFTP cilju i održava se na edgeu
     * (bez administratorskih vjerodajnica), a ostali u procesu kontrolera.
     */
    @Test
    void targetSwitchSftpToS3DispatchesPerRepository() throws Exception {
        DeletedServices deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", SFTP + "/spaas/stari",
                "2026-11-01T10:00:00Z", java.time.LocalDate.of(2026, 11, 30), "2026-11-01T10:05:00Z"));

        assertEquals(Map.of("alfa", true, "beta", true, "stari", true), maintenance.run(Kind.CHECK, null));

        assertEquals(java.util.Set.of(S3 + "alfa", S3 + "beta"), restic.calls().stream()
                .map(RecordingRestic.Call::repository).collect(java.util.stream.Collectors.toSet()));
        assertEquals(1, edgeResticCommands().size(), edge.commands().toString());
        assertTrue(edgeCommandFor("stari").contains(" -r " + SFTP + "/spaas/stari "), edgeCommandFor("stari"));
        assertNoAdminCredsOnNodes(true);
        assertTempDirRemovedLast();
    }

    /**
     * Obrnuto (S3 → SFTP): repozitorij obrisanog servisa na starom S3 cilju ide kroz proces kontrolera s
     * administratorskim vjerodajnicama, nikad na edge; bez njih samo on dobiva upozorenje.
     */
    @Test
    void targetSwitchS3ToSftpDispatchesPerRepository() throws Exception {
        commitSeed("sftp", cluster(SFTP), null, false);
        DeletedServices deleted = new DeletedServices(ds);
        deleted.record(new DeletedServices.Entry("stari", "n2", S3 + "stari",
                "2026-11-01T10:00:00Z", java.time.LocalDate.of(2026, 11, 30), "2026-11-01T10:05:00Z"));

        assertEquals(Map.of("alfa", true, "beta", true, "stari", true), maintenance.run(Kind.CHECK, null));
        assertEquals(List.of(S3 + "stari"), restic.calls().stream().map(RecordingRestic.Call::repository).toList());
        assertEquals(ADMIN_SECRET, callFor("stari").env().get("AWS_SECRET_ACCESS_KEY"));
        assertEquals(2, edgeResticCommands().size(), edge.commands().toString());
        assertTrue(edgeResticCommands().stream().noneMatch(c -> c.contains("/spaas/stari")));
        assertNoAdminCredsOnNodes(true);

        commitSeed("bez admina", null, null, true);
        restic = new RecordingRestic();
        edge = edgeExecutor();
        maintenance = maintenance(n -> n.equals("edge") ? edge : worker, NOW.plusSeconds(60));
        assertEquals(Map.of("alfa", true, "beta", true, "stari", false), maintenance.run(Kind.CHECK, null));
        assertEquals(List.of("restic check nije uspio: " + ResticMaintenance.NO_ADMIN), maintenance.attention("stari"));
        assertTrue(restic.calls().isEmpty());
    }

    /**
     * Rest cilj: repozitorij (i eventualni {@code korisnik:lozinka@} u adresi, npr. ručno upisan u cluster.yml) ide
     * samo u {@code RESTIC_REPOSITORY}, nikad u argv.
     */
    @Test
    void restRepositoryUrlWithCredsNotInArgv() throws Exception {
        String url = "rest:https://spaas:url-lozinka-55@backup.example:8000/";
        commitSeed("rest", cluster(url), "RESTIC_REST_USERNAME=spaas-admin\nRESTIC_REST_PASSWORD=" + ADMIN_SECRET
                + "\n", false);

        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.PRUNE, null));

        assertFalse(restic.calls().isEmpty());
        for (RecordingRestic.Call c : restic.calls()) {
            assertTrue(c.args().stream().noneMatch(a -> a.contains("url-lozinka-55") || a.contains("backup.example")
                    || a.equals("-r") || a.startsWith("--repo")), c.args().toString());
            assertTrue(c.repository().startsWith("rest:https://spaas:url-lozinka-55@backup.example:8000/spaas/"),
                    c.repository());
            assertEquals("spaas-admin", c.env().get("RESTIC_REST_USERNAME"));
            assertEquals(ADMIN_SECRET, c.env().get("RESTIC_REST_PASSWORD"));
        }
        assertTrue(edge.events().isEmpty(), edge.events().toString());
    }

    /**
     * U okolinu restica idu samo vjerodajnice cilja ({@code AWS_*} osim putanja do datoteka i profila,
     * {@code RESTIC_REST_USERNAME}, {@code RESTIC_REST_PASSWORD}); ostalo (npr. {@code RESTIC_PASSWORD_COMMAND}, koji
     * bi pokrenuo naredbu u kontroleru) se ne prosljeđuje, a imena ključeva idu u log posla.
     */
    @Test
    void onlyTargetCredentialKeysReachProcess() throws Exception {
        commitSeed("dodatni ključevi", null, "AWS_ACCESS_KEY_ID=" + ADMIN_KEY + "\nAWS_SECRET_ACCESS_KEY="
                + ADMIN_SECRET + "\nAWS_DEFAULT_REGION=eu-central-1\nRESTIC_PASSWORD_COMMAND=cat /data/keys/age.key\n"
                + "AWS_SHARED_CREDENTIALS_FILE=/data/keys/age.key\nLD_PRELOAD=/tmp/x.so\n"
                + "AWS_CONTAINER_CREDENTIALS_FULL_URI=http://169.254.170.2/x\nAWS_PROFILE=x\n", false);

        String id = maintenance.start(Kind.CHECK, "admin");
        var job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(10)));

        assertEquals("ok", job.status(), job.snapshot().toString());
        for (RecordingRestic.Call c : restic.calls()) {
            assertEquals(java.util.Set.of("RESTIC_REPOSITORY", "RESTIC_PASSWORD", "AWS_ACCESS_KEY_ID",
                    "AWS_SECRET_ACCESS_KEY", "AWS_DEFAULT_REGION"), c.env().keySet());
        }
        String log = job.snapshot().toString();
        assertTrue(log.contains("RESTIC_PASSWORD_COMMAND"), log);
        assertTrue(log.contains("AWS_CONTAINER_CREDENTIALS_FULL_URI"), log);
        assertFalse(log.contains("cat /data/keys"), log);
    }

    @Test
    void unreachableTargetSaysSo() throws Exception {
        restic.when(c -> c.repository().equals(S3 + "alfa"), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: Get \"https://s3.example/bucket/\": dial tcp 10.9.0.5:443:"
                        + " connect: no route to host\n"));

        assertEquals(Map.of("alfa", false, "beta", true), maintenance.run(Kind.CHECK, null));

        String attention = maintenance.attention("alfa").get(0);
        assertTrue(attention.contains("nije dostupan s kontrolera"), attention);
    }

    @Test
    void failuresAreRedactedAndRecorded() throws Exception {
        // alfa: restic padne (i ispiše tajnu), beta: restic se ne može pokrenuti
        restic.when(c -> c.repository().equals(S3 + "alfa"), () -> new ExecResult(1, "",
                "Fatal: unable to open repository with key " + ADMIN_SECRET + " " + ALFA_PASSWORD + "\n"));
        restic.when(c -> c.repository().equals(S3 + "beta"), () -> {
            throw new IllegalStateException("restic se ne može pokrenuti na kontroleru (/usr/local/bin/restic)");
        });

        Map<String, Boolean> result = maintenance.run(Kind.CHECK, null);

        assertEquals(Map.of("alfa", false, "beta", false), result);
        List<Row> rows = rows();
        assertEquals(2, rows.size(), rows.toString());
        for (Row r : rows) {
            assertFalse(r.ok(), r.toString());
            assertFalse(r.output().contains(ADMIN_SECRET) || r.output().contains(ALFA_PASSWORD), r.output());
        }
        assertTrue(rows.get(0).output().contains("Fatal: unable to open repository"), rows.get(0).output());
        assertTrue(rows.get(1).output().contains("restic se ne može pokrenuti"), rows.get(1).output());
        assertTrue(edge.events().isEmpty());
    }

    @Test
    void failureRaisesAttention() throws Exception {
        restic.when(c -> c.repository().equals(S3 + "alfa"),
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
        restic = new RecordingRestic();
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(7)));
        maintenance.run(Kind.CHECK, null);
        assertEquals(List.of(), maintenance.attention("alfa"));
    }

    @Test
    void missingRepositoryIsSkippedAndMissingAdminCredentialsRaiseAttention() throws Exception {
        // servis koji još nema offsite snimku nema ni repozitorij: nije greška
        restic.when(c -> c.repository().equals(S3 + "beta"), () -> new ExecResult(1, "",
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

        // bez administratorskih vjerodajnica se ništa ne pokreće, a servisi dobivaju upozorenje
        commitSeed("bez admina", null, null, true);
        edge = new RecordingExecutor();
        restic = new RecordingRestic();
        maintenance = maintenance(n -> edge, NOW.plusSeconds(60));
        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.PRUNE, null));
        assertTrue(edge.events().isEmpty(), edge.events().toString());
        assertTrue(restic.calls().isEmpty(), restic.calls().toString());
        assertEquals(List.of("restic prune nije uspio: administratorske vjerodajnice backupa nisu postavljene"),
                maintenance.attention("alfa"));
    }

    @Test
    void accessDeniedIsFailureNotMissingRepository() throws Exception {
        // restic uz svaku grešku otvaranja configa ispiše isti savjet; 403 nije „repozitorij još ne postoji“
        restic.when(c -> c.repository().equals(S3 + "alfa"), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: Access Denied.\n"
                        + "Is there a repository at the following location?\n"));
        restic.when(c -> c.repository().equals(S3 + "beta"), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: <config/> does not exist: 401 Unauthorized\n"
                        + "Is there a repository at the following location?\n"));

        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.PRUNE, null));
        assertEquals(List.of("restic prune nije uspio: Fatal: unable to open config file: Stat: Access Denied."),
                maintenance.attention("alfa"));
        assertEquals(1, maintenance.attention("beta").size(), maintenance.attention("beta").toString());
    }

    @Test
    void skippedMissingRepositoryClearsStaleFailure() throws Exception {
        restic.when(c -> c.repository().equals(S3 + "alfa"), () -> new ExecResult(1, "", "Fatal: wrong password\n"));
        maintenance.run(Kind.CHECK, null);
        maintenance.run(Kind.PRUNE, null);
        assertEquals(2, maintenance.attention("alfa").size(), maintenance.attention("alfa").toString());

        // repozitorij je u međuvremenu nestao (npr. novi cilj), a offsite snimke nikad nije bilo: staro upozorenje
        // provjere ne smije ostati, a prune (druga vrsta) ostaje dok se sam ne izvede
        restic = new RecordingRestic().when(c -> c.repository().equals(S3 + "alfa"), () -> new ExecResult(1, "",
                "Fatal: unable to open config file: Stat: The specified key does not exist.\n"
                        + "Is there a repository at the following location?\n"));
        maintenance = maintenance(n -> edge, NOW.plus(Duration.ofDays(7)));
        assertEquals(Map.of("beta", true), maintenance.run(Kind.CHECK, null));
        assertEquals(List.of("restic prune nije uspio: Fatal: wrong password"), maintenance.attention("alfa"));
        assertTrue(rows().stream().noneMatch(r -> r.service().equals("alfa") && r.kind().equals("check")),
                rows().toString());
    }

    /**
     * SFTP nema razdvojena prava admina i noda: održavanje ostaje na edgeu s ključem edge noda (montiran samo za
     * čitanje), s istim {@code sftp.command} kao na nodeovima. Administratorske vjerodajnice (i kad postoje u gitu)
     * ne idu na node; na node idu samo lozinke repozitorija u 0600 datotekama.
     */
    @Test
    void sftpStillRunsOnEdgeWithoutAdminCreds() throws Exception {
        commitSeed("sftp", cluster(SFTP), null, false);

        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.CHECK, null));

        assertTrue(restic.calls().isEmpty(), "SFTP ne ide kroz proces kontrolera");
        assertTrue(edge.commands().get(0).contains("umask 077")
                && edge.commands().get(0).contains("mkdir -m 700 \"$b\"/" + TMP_NAME), edge.commands().get(0));
        assertEquals(2, edgeResticCommands().size(), edge.commands().toString());
        for (String svc : List.of("alfa", "beta")) {
            String c = edgeCommandFor(svc);
            assertTrue(c.startsWith(BackupInstaller.nodeImageSelect() + "docker run --rm --pull never "), c);
            assertFalse(c.contains("--env-file"), c);
            assertTrue(c.contains("-v " + TMP + "/pass:/p:ro "), c);
            assertTrue(c.contains("-e RESTIC_PASSWORD_FILE=/p "), c);
            assertTrue(c.contains(" -v /etc/spaas/ssh:/etc/spaas/ssh:ro "), c);
            assertTrue(c.contains(" " + BackupInstaller.nodeImageRef() + " restic"
                    + SftpTarget.resticOption(SFTP + "/spaas/" + svc) + " -r " + SFTP + "/spaas/" + svc + " --retry-lock 30m "), c);
            assertTrue(c.endsWith(" check --read-data-subset=5%"), c);
        }
        assertTrue(worker.events().isEmpty(), "ključ edge noda, radni node se ne dira");
        for (RecordingExecutor.Event w : edge.writes()) {
            assertEquals("600", w.mode(), w.path());
            assertEquals(TMP + "/pass", w.path());
        }
        assertNoAdminCredsOnNodes(true);
        assertTempDirRemovedLast();

        // prune (uz popis i skidanje oznake završne snimke) i trajno brisanje isto na edgeu
        edge.when(c -> c.contains("/spaas/alfa ") && c.endsWith(" snapshots --json"),
                () -> new ExecResult(0, "[{\"id\":\"aaa111\"}]", ""));
        assertEquals(Map.of("alfa", true, "beta", true), maintenance.run(Kind.PRUNE, null));
        assertTrue(edgeCommandFor("beta").endsWith(" forget --group-by '' --keep-daily 7 --keep-weekly 4"
                + " --keep-monthly 6 --keep-tag spaas-final --prune"), edgeCommandFor("beta"));
        assertTrue(edgeResticCommands().stream().anyMatch(c -> c.contains("/spaas/beta ") && c.endsWith(" unlock")),
                edge.commands().toString());
        assertEquals(1, maintenance.forgetAll("alfa", SFTP + "/spaas/alfa", null));
        assertTrue(edgeCommandFor("alfa").endsWith(" forget --prune aaa111"), edgeCommandFor("alfa"));
        assertTrue(restic.calls().isEmpty());
        assertNoAdminCredsOnNodes(true);
        assertTempDirRemovedLast();
    }

    @Test
    void sftpTempFilesRemovedEvenOnFailure() throws Exception {
        commitSeed("sftp", cluster(SFTP), null, true);
        // alfa: restic padne (i ispiše lozinku), beta: izvršitelj baci iznimku (prekinuta veza)
        edge.when(c -> c.contains("/spaas/alfa "), () -> new ExecResult(1, "",
                "Fatal: unable to open repository with password " + ALFA_PASSWORD + "\n"));
        edge.when(c -> c.contains("/spaas/beta "), () -> {
            throw new IllegalStateException("SSH veza prekinuta");
        });

        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.CHECK, null));
        assertTempDirRemovedLast();
        List<Row> rows = rows();
        assertEquals(2, rows.size(), rows.toString());
        assertFalse(rows.get(0).output().contains(ALFA_PASSWORD), rows.get(0).output());
        assertTrue(rows.get(0).output().contains("Fatal: unable to open repository"), rows.get(0).output());
        assertTrue(rows.get(1).output().contains("SSH veza prekinuta"), rows.get(1).output());

        // zapis datoteke ne uspije: privremeni direktorij se svejedno briše, restic se ne pokreće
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
        assertTrue(edgeResticCommands().isEmpty(), edge.commands().toString());
    }

    @Test
    void sftpTempDirCleanedUpEvenWhenCreationOutputIsUnexpected() throws Exception {
        commitSeed("sftp", cluster(SFTP), null, true);
        edge = new RecordingExecutor().when("mkdir -m 700", new ExecResult(0, "/etc\n", ""));
        maintenance = maintenance(n -> edge, NOW);

        assertEquals(Map.of("alfa", false, "beta", false), maintenance.run(Kind.CHECK, null));
        assertTempDirRemovedLast();
        assertTrue(edge.writes().isEmpty(), edge.writes().toString());
        assertTrue(edgeResticCommands().isEmpty(), edge.commands().toString());
    }
}
