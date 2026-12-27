package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class BackupResourceTest {

    static final String S3 = "s3:https://fsn1.your-objectstorage.com/bucket";

    @Inject
    GitStore git;

    @io.quarkus.test.InjectMock
    net.slavus.spaas.change.NodeExecutors executors;

    String token;

    @BeforeEach
    void login() {
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    @Inject
    net.slavus.spaas.jobs.JobService jobs;

    /** Čeka da završe svi poslovi (npr. instalacija backupa na sve nodeove iz prethodnog testa). */
    private void awaitJobs() {
        for (net.slavus.spaas.jobs.Job j : jobs.runningJobs()) {
            assertTrue(j.await(java.time.Duration.ofSeconds(60)), "posao " + j.title() + " nije završio");
        }
    }

    /**
     * PUT cilja commita {@code cluster.yml} i pokreće instalaciju backupa na sve nodeove kao posao, koji smije
     * commitati odmah iza (restic lozinke, ključevi backupa). Zato se ne uspoređuje HEAD u trenutku odgovora (utrka s
     * tim poslom), nego se nakon posla traži da je vraćeni commit u povijesti s porukom „backup: cilj“ i da nakon
     * njega nitko nije mijenjao {@code cluster.yml}.
     */
    @Test
    void targetRoundTrip() {
        awaitJobs();
        String before = git.head();
        Map<String, Object> body = Map.of("type", "s3", "url", S3, "offsiteInCluster", true,
                "defaults", Map.of("local", 2, "daily", 5, "weekly", 3, "monthly", 1));
        var put = api().body(body).put("/api/backup/target").then().statusCode(200).extract();
        String commit = put.path("commit");
        String jobId = put.path("jobId");
        assertTrue(jobs.get(jobId).orElseThrow().await(java.time.Duration.ofSeconds(60)), "instalacija backupa");

        java.util.List<net.slavus.spaas.repo.CommitInfo> log = git.log(50, null);
        int at = -1;
        for (int i = 0; i < log.size(); i++) {
            if (log.get(i).id().equals(commit)) at = i;
        }
        assertTrue(at >= 0, "commit " + commit + " nije u povijesti");
        assertEquals("backup: cilj", log.get(at).message());
        assertNotEquals(before, commit);
        assertEquals(java.util.List.of("cluster.yml"), log.get(at).paths(), "commit cilja mijenja samo cluster.yml");
        for (int i = 0; i < at; i++) {
            assertFalse(log.get(i).paths().contains("cluster.yml"), "nakon cilja: " + log.get(i));
        }
        api().get("/api/backup/target").then().statusCode(200)
                .body("type", equalTo("s3"))
                .body("url", equalTo(S3))
                .body("offsiteInCluster", equalTo(true))
                .body("defaults.local", equalTo(2))
                .body("defaults.monthly", equalTo(1));
        // ostali ključevi cluster.yml ostaju
        ClusterConfig c = ClusterState.load(git).cluster();
        assertEquals("test", c.name());
        assertEquals("edge", c.edgeNode());
        assertEquals(S3, c.backup().url());

        // tip se izvodi iz prefiksa, zadana pravila čuvanja se dopunjuju
        api().body(Map.of("url", "rest:https://backup.example.hr:8000/")).put("/api/backup/target")
                .then().statusCode(200);
        api().get("/api/backup/target").then().statusCode(200)
                .body("type", equalTo("rest"))
                .body("offsiteInCluster", equalTo(false))
                .body("defaults.local", equalTo(3))
                .body("defaults.daily", equalTo(7))
                .body("defaults.weekly", equalTo(4))
                .body("defaults.monthly", equalTo(6));
        api().body(Map.of("type", "rest", "url", "rest:https://backup.example.hr/")).put("/api/backup/target")
                .then().statusCode(200);
    }

    /**
     * PUT cilja odgovara odmah s {@code {commit, jobId}}: instalacija {@code spaas-node} na nodeovima (povlačenje ili
     * build imagea, minute) je posao, ne dio HTTP zahtjeva.
     */
    @Test
    void targetPutReturnsJob() throws Exception {
        awaitJobs();
        var started = new java.util.concurrent.CountDownLatch(1);
        var gate = new java.util.concurrent.CountDownLatch(1);
        net.slavus.spaas.testsupport.RecordingExecutor node = new net.slavus.spaas.testsupport.RecordingExecutor()
                .when(c -> c.startsWith("docker image inspect"), () -> new net.slavus.spaas.node.ExecResult(1, "",
                        "No such image"))
                .when(c -> c.contains("docker pull"), () -> new net.slavus.spaas.node.ExecResult(1, "", "denied"))
                .when(c -> c.startsWith("docker build"), () -> {
                    started.countDown();
                    try {
                        gate.await(30, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new net.slavus.spaas.node.ExecResult(0, "", "");
                });
        org.mockito.Mockito.when(executors.forNode(org.mockito.Mockito.anyString())).thenReturn(node);
        try {
            var put = api().body(Map.of("url", "rest:https://job.example.hr:8000/")).put("/api/backup/target")
                    .then().statusCode(200).body("commit", not(nullValue())).extract();
            String jobId = put.path("jobId");
            assertTrue(started.await(20, java.util.concurrent.TimeUnit.SECONDS), "build počinje u poslu");
            assertEquals("running", jobs.get(jobId).orElseThrow().status());
            gate.countDown();
            assertTrue(jobs.get(jobId).orElseThrow().await(java.time.Duration.ofSeconds(60)));
        } finally {
            gate.countDown();
            awaitJobs();
        }
    }

    /**
     * Cilj „isključeno“ miče {@code backup} iz {@code cluster.yml} (ostalo ostaje); skripte se ponovno instaliraju bez
     * offsitea, a lokalni backupi i dalje rade ({@code BackupScriptTest.modeOverrideAndNoTargetSkipsOffsite}).
     * Ponovljeno micanje bez cilja ne radi ništa (204, bez commita).
     */
    @Test
    void targetOffKeepsLocalBackups() {
        api().body(Map.of("type", "s3", "url", S3)).put("/api/backup/target").then().statusCode(200);
        String head;
        try {
            var res = api().delete("/api/backup/target").then().statusCode(200)
                    .body("jobId", not(nullValue())).extract();
            String commit = res.path("commit");
            // the delete also starts the backup removal job on the nodes; it may commit after the response, so wait
            // for it and look for the commit in the history instead of expecting it to be HEAD
            assertTrue(jobs.get(res.path("jobId")).orElseThrow().await(java.time.Duration.ofSeconds(60)), "uklanjanje backupa");

            head = git.head();
            var target = git.log(20, null).stream().filter(ci -> ci.id().equals(commit)).findFirst();
            assertTrue(target.isPresent(), "commit " + commit + " nije u povijesti");
            assertEquals("backup: cilj isključen", target.get().message());
            api().get("/api/backup/target").then().statusCode(204);
            ClusterConfig c = ClusterState.load(git).cluster();
            assertEquals(null, c.backup());
            assertEquals("test", c.name());
            assertEquals("edge", c.edgeNode());

            api().delete("/api/backup/target").then().statusCode(204);
            assertEquals(head, git.head());
        } finally {
            api().body(Map.of("type", "s3", "url", S3)).put("/api/backup/target").then().statusCode(200);
        }
    }

    static final String SFTP_HOST_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";

    @Test
    void invalidTargetIs422AndNothingCommitted() {
        String head = git.head();
        api().body(Map.of("url", "https://example.com/bucket")).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_INVALID"));
        api().body(Map.of("type", "rest", "url", S3)).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_INVALID"));
        api().body(Map.of("url", "")).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_INVALID"));
        // SFTP bez potvrđenog host ključa (nema auto-prihvaćanja), lozinka u adresi se odbija i za SFTP
        api().body(Map.of("url", "sftp:u123@u123.your-storagebox.de:/spaas")).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_HOST_KEY_MISSING"));
        api().body(Map.of("type", "sftp", "url", "sftp:u@h:/x")).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_HOST_KEY_MISSING"));
        api().body(Map.of("url", "sftp:u123:pw@host:/spaas")).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_CREDENTIALS_IN_URL"));
        api().body(Map.of("url", "sftp:-oProxyCommand=x@host:/spaas", "sftpHostKey",
                        SFTP_HOST_KEY)).put("/api/backup/target")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_INVALID"));
        // proba odbija adresu koja nije SFTP prije ikakvog povezivanja
        api().body(Map.of("url", S3)).post("/api/backup/target/probe")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_TARGET_INVALID"));
        for (String url : new String[] {"rest:https://user:pw@backup.example.hr/",
                "s3:https://AKIA:secret@host/bucket"}) {
            api().body(Map.of("url", url)).put("/api/backup/target")
                    .then().statusCode(422)
                    .body("violations[0].code", equalTo("BACKUP_TARGET_CREDENTIALS_IN_URL"));
        }
        assertEquals(head, git.head());
        // korisnik bez lozinke je dopušten
        api().body(Map.of("url", "rest:https://user@backup.example.hr/")).put("/api/backup/target")
                .then().statusCode(200);
        assertNotEquals(head, git.head());
        // SFTP s potvrđenim host ključem (bez komentara u gitu)
        try {
            api().body(Map.of("url", "sftp:u123@u123.your-storagebox.de:/spaas", "sftpHostKey",
                    SFTP_HOST_KEY + " gh")).put("/api/backup/target").then().statusCode(200);
            api().get("/api/backup/target").then().statusCode(200).body("type", equalTo("sftp"))
                    .body("sftpHostKey", equalTo(SFTP_HOST_KEY));
        } finally {
            // drugi testovi dijele repo: cilj ostaje rest (SFTP traži ključ backupa na svakom nodeu), i kad
            // provjera iznad pukne
            api().body(Map.of("url", "rest:https://user@backup.example.hr/")).put("/api/backup/target");
        }
    }

    @Test
    void credentialsNeverReturned() {
        String nodeSecret = "tajna-vrijednost-node-123";
        String adminSecret = "tajna-vrijednost-admin-456";

        String nodeBody = api().body(Map.of("env", Map.of("AWS_ACCESS_KEY_ID", "AKIAEXAMPLE",
                        "AWS_SECRET_ACCESS_KEY", nodeSecret)))
                .put("/api/nodes/edge/backup-credentials")
                .then().statusCode(200)
                .body("keys", containsInAnyOrder("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"))
                .extract().asString();
        String adminBody = api().body(Map.of("env", Map.of("RESTIC_ADMIN_TOKEN", adminSecret)))
                .put("/api/backup/admin-credentials")
                .then().statusCode(200).body("keys", containsInAnyOrder("RESTIC_ADMIN_TOKEN"))
                .extract().asString();
        String nodeGet = api().get("/api/nodes/edge/backup-credentials").then().statusCode(200)
                .body("keys", containsInAnyOrder("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"))
                .extract().asString();
        String adminGet = api().get("/api/backup/admin-credentials").then().statusCode(200)
                .extract().asString();

        for (String s : new String[] {nodeBody, adminBody, nodeGet, adminGet}) {
            assertFalse(s.contains(nodeSecret) || s.contains(adminSecret) || s.contains("AKIAEXAMPLE"), s);
        }
        // u gitu su samo šifrirane datoteke
        for (String path : new String[] {"secrets/backup/edge.age", "secrets/backup-admin.age"}) {
            String raw = new String(git.read(path).orElseThrow(), StandardCharsets.ISO_8859_1);
            assertTrue(raw.startsWith("age-encryption.org"), path);
            assertFalse(raw.contains(nodeSecret) || raw.contains(adminSecret) || raw.contains("AKIAEXAMPLE"), path);
        }
        assertEquals("backup: administratorske vjerodajnice", git.log(1, null).get(0).message());
        // svi nodeovi jednim zahtjevom (popis za GUI), opet samo imena ključeva
        String all = api().get("/api/backup/node-credentials").then().statusCode(200)
                .body("edge", containsInAnyOrder("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY"))
                .extract().asString();
        assertFalse(all.contains(nodeSecret) || all.contains("AKIAEXAMPLE"), all);
        // admin vjerodajnice nisu zapisane u datoteku noda
        assertTrue(git.read("secrets/backup/admin.age").isEmpty());
    }

    @Test
    void invalidCredentialsAre422AndUnknownNodeIs404() {
        api().body(Map.of("env", Map.of("lower_case", "x"))).put("/api/nodes/edge/backup-credentials")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_CREDENTIALS_INVALID"))
                .body("violations[0].message", not(containsString("x\n")));
        api().body(Map.of("env", Map.of("KEY_A", "a\nb"))).put("/api/backup/admin-credentials")
                .then().statusCode(422).body("violations[0].code", equalTo("BACKUP_CREDENTIALS_INVALID"));
        api().body(Map.of("env", Map.of("KEY_A", "x"))).put("/api/nodes/nema/backup-credentials")
                .then().statusCode(404);
    }

    private void createService(String name) throws Exception {
        createService(name, null);
    }

    private void createService(String name, Map<String, Object> backup) throws Exception {
        String head = api().get("/api/head").then().statusCode(200).extract().path("head");
        Map<String, Object> spec = new java.util.HashMap<>(Map.of("name", name, "node", "edge", "domain",
                name + ".test.local", "expose", Map.of("container", "web", "port", 5678)));
        if (backup != null) {
            spec.put("backup", backup);
        }
        Map<String, Object> req = Map.of(
                "spec", spec,
                "compose", ServiceResourceTest.COMPOSE,
                "env", java.util.List.of(Map.of("key", "N8N_HOST", "value", "x", "secret", false)),
                "message", name + ": test", "apply", false, "expectedHead", head);
        // PUT na nepostojeći servis se odbija (stvaranje je POST /api/services)
        TestServices.create(req);
    }

    @Test
    void summaryCarriesBackupSettingsForGui() throws Exception {
        createService("bk-set", Map.of("mode", "online", "verify", "off", "schedule", "0 3 * * *",
                "keep", Map.of("local", 5, "daily", 10, "weekly", 2, "monthly", 12)));
        api().get("/api/backups").then().statusCode(200)
                .body("find { it.service == 'bk-set' }.backup.mode", equalTo("online"))
                .body("find { it.service == 'bk-set' }.backup.schedule", equalTo("0 3 * * *"))
                .body("find { it.service == 'bk-set' }.backup.keep.daily", equalTo(10))
                .body("find { it.service == 'bk-set' }.verify", equalTo(false));
    }

    @Test
    void planEndpointReturnsSteps() throws Exception {
        createService("bk-plan");
        api().get("/api/services/bk-plan/backup-plan").then().statusCode(200)
                .body("service", equalTo("bk-plan"))
                .body("commit", equalTo(git.head()))
                .body("steps.kind", org.hamcrest.Matchers.hasItems("config", "copy", "manifest", "prune"))
                .body("steps.find { it.kind == 'copy' }.description", org.hamcrest.Matchers.notNullValue())
                .body("steps.find { it.kind == 'manifest' }.shell", containsString("manifest.json"))
                .body("snapshotTree", org.hamcrest.Matchers.hasItem("manifest.json"));
        api().get("/api/services/nema-ga/backup-plan").then().statusCode(404);
    }

    @Test
    void statusEndpointsAndRun() throws Exception {
        createService("bk-stat");
        api().get("/api/services/bk-stat/backups").then().statusCode(200).body("size()", equalTo(0));
        api().get("/api/backups").then().statusCode(200)
                .body("find { it.service == 'bk-stat' }.snapshots", equalTo(0))
                .body("find { it.service == 'bk-stat' }.attention.size()", equalTo(0))
                // bez backup sekcije u app.yml: provjera je uključena jer servis ima postgres
                .body("find { it.service == 'bk-stat' }.backup", nullValue())
                .body("find { it.service == 'bk-stat' }.verify", equalTo(true))
                .body("find { it.service == 'bk-stat' }.issues.size()", equalTo(0));
        api().post("/api/services/nema-ga/backups/run").then().statusCode(404);
        // POST bez tijela vraća id posla; skripta na (lažnom) nodeu zapiše noviji last.json
        var edge = new net.slavus.spaas.testsupport.RecordingExecutor();
        edge.when(c -> c.equals("docker exec -e SPAAS_REASON=manual spaas-node /etc/spaas/backup/bk-stat.sh"), () -> {
            edge.seed("/backups/bk-stat/last.json", ("{\"ts\":\"2026-11-10T11:59:00Z\",\"status\":\"ok\","
                    + "\"durationSec\":3,\"sizeBytes\":7}").getBytes(StandardCharsets.UTF_8));
            return new net.slavus.spaas.node.ExecResult(0, "", "");
        });
        org.mockito.Mockito.when(executors.forNode(org.mockito.Mockito.anyString())).thenReturn(edge);
        String jobId = api().post("/api/services/bk-stat/backups/run").then().statusCode(200)
                .body("jobId", org.hamcrest.Matchers.notNullValue()).extract().path("jobId");
        String jobStatus = "running";
        for (int i = 0; i < 200 && jobStatus.equals("running"); i++) {
            jobStatus = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().path("status");
            Thread.sleep(50);
        }
        assertEquals("ok", jobStatus);
        api().get("/api/services").then().statusCode(200)
                .body("find { it.name == 'bk-stat' }.attention.size()", equalTo(0));
    }

    @Test
    void maintenanceStartsJobForCheckAndPruneOnly() throws Exception {
        org.mockito.Mockito.when(executors.forNode(org.mockito.Mockito.anyString()))
                .thenReturn(new net.slavus.spaas.testsupport.RecordingExecutor());
        for (String kind : new String[] {"check", "prune"}) {
            String jobId = api().post("/api/backup/maintenance/" + kind).then().statusCode(200)
                    .body("jobId", org.hamcrest.Matchers.notNullValue()).extract().path("jobId");
            String jobStatus = "running";
            for (int i = 0; i < 200 && jobStatus.equals("running"); i++) {
                jobStatus = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().path("status");
                Thread.sleep(50);
            }
            assertNotEquals("running", jobStatus);
            api().get("/api/jobs/" + jobId).then().statusCode(200).body("title", equalTo("restic " + kind));
        }
        for (String kind : new String[] {"forget", "CHECK", "check-all", ""}) {
            api().post("/api/backup/maintenance/" + kind).then().statusCode(404);
        }
    }

    @Test
    void restorePlanAndStart() throws Exception {
        createService("bk-rest");
        var edge = new net.slavus.spaas.testsupport.RecordingExecutor();
        org.mockito.Mockito.when(executors.forNode(org.mockito.Mockito.anyString())).thenReturn(edge);
        Map<String, Object> body = Map.of("ts", "2026-11-09T01:02:03Z", "scope", "all", "target", "inplace");

        api().body(body).post("/api/services/bk-rest/restore/plan").then().statusCode(200)
                .body("steps.size()", org.hamcrest.Matchers.greaterThan(3))
                .body("steps[1]", containsString("sha256"))
                .body("warnings", org.hamcrest.Matchers.hasItem(containsString("Sigurnosna snimka ostaje")));
        assertTrue(edge.commands().contains("test -f /backups/bk-rest/20261109T010203Z/manifest.json"),
                edge.commands().toString());

        // inplace bez ispravne potvrde: 422 CONFIRM_MISMATCH i ništa se ne pokreće
        int before = edge.commands().size();
        api().body(Map.of("ts", "20261109T010203Z", "scope", "db", "target", "inplace", "confirmName", "bk"))
                .post("/api/services/bk-rest/restore").then().statusCode(422)
                .body("violations[0].code", equalTo("CONFIRM_MISMATCH"));
        api().body(Map.of("ts", "20261109T010203Z", "scope", "db", "target", "inplace"))
                .post("/api/services/bk-rest/restore").then().statusCode(422)
                .body("violations[0].code", equalTo("CONFIRM_MISMATCH"));
        assertEquals(before, edge.commands().size());

        api().body(Map.of("ts", "20261109T010203Z", "scope", "sve", "target", "copy"))
                .post("/api/services/bk-rest/restore/plan").then().statusCode(422);
        api().body(Map.of("ts", "../x", "scope", "all", "target", "copy"))
                .post("/api/services/bk-rest/restore/plan").then().statusCode(422);
        api().body(body).post("/api/services/nema-ga/restore/plan").then().statusCode(404);

        // s ispravnom potvrdom posao kreće (lažni node nema snimku, pa posao ne uspije prije ikakve promjene)
        String jobId = api().body(Map.of("ts", "20261109T010203Z", "scope", "db", "target", "inplace",
                        "confirmName", "bk-rest"))
                .post("/api/services/bk-rest/restore").then().statusCode(200)
                .body("jobId", org.hamcrest.Matchers.notNullValue()).extract().path("jobId");
        String jobStatus = "running";
        for (int i = 0; i < 200 && jobStatus.equals("running"); i++) {
            jobStatus = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().path("status");
            Thread.sleep(50);
        }
        assertEquals("failed", jobStatus);
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains("SPAAS_MODE") || c.endsWith(" stop")),
                edge.commands().toString());
    }

    @Test
    void verifyStartsJob() throws Exception {
        createService("bk-ver");
        var edge = new net.slavus.spaas.testsupport.RecordingExecutor();
        org.mockito.Mockito.when(executors.forNode(org.mockito.Mockito.anyString())).thenReturn(edge);

        api().post("/api/services/nema-ga/backups/verify").then().statusCode(404);
        api().post("/api/services/Krivo_Ime/backups/verify").then().statusCode(422);
        // POST bez tijela vraća id posla; lažni node nema snimku, pa se provjera preskače bez kopije
        String jobId = api().post("/api/services/bk-ver/backups/verify").then().statusCode(200)
                .body("jobId", org.hamcrest.Matchers.notNullValue()).extract().path("jobId");
        String jobStatus = "running";
        for (int i = 0; i < 200 && jobStatus.equals("running"); i++) {
            jobStatus = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().path("status");
            Thread.sleep(50);
        }
        assertEquals("ok", jobStatus, "preskočena provjera (nema snimke) nije neuspjeli posao");
        api().get("/api/jobs/" + jobId).then().statusCode(200)
                .body("title", equalTo("Provjera vraćanja servisa bk-ver"))
                .body("log", containsString("nema potpunu lokalnu snimku"));
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains(" up -d")), edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("rm -rf -- /services/.verify/bk-ver")),
                edge.commands().toString());
        // bez lokalne snimke provjera prvo pokrene snimku s povodom verify (lažni node je ne može napraviti);
        // preskakanje nije neuspjeh provjere, a neuspjela snimka se vidi kao neuspjeli backup
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("SPAAS_REASON=verify")), edge.commands().toString());        api().get("/api/backups").then().statusCode(200)
                .body("find { it.service == 'bk-ver' }.issues.kind", not(org.hamcrest.Matchers.hasItem("verify-failed")));
    }

    @Test
    void requiresLogin() {
        given().contentType(ContentType.JSON).body("{}").post("/api/services/x/restore/plan").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").post("/api/services/x/restore").then().statusCode(401);
        given().post("/api/backup/maintenance/check").then().statusCode(401);
        given().get("/api/backups").then().statusCode(401);
        given().get("/api/services/x/backups").then().statusCode(401);
        given().post("/api/services/x/backups/run").then().statusCode(401);
        given().post("/api/services/x/backups/verify").then().statusCode(401);
        given().get("/api/services/x/backup-plan").then().statusCode(401);
        given().get("/api/backup/target").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").put("/api/backup/target").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").put("/api/nodes/edge/backup-credentials").then()
                .statusCode(401);
        given().contentType(ContentType.JSON).body("{}").put("/api/backup/admin-credentials").then().statusCode(401);
    }
}
