package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ClusterSettingsService;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** Postavke → Klaster: bazna domena, jezik, DNS provider (tajne samo na edgeu), git remote i runtime. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class ClusterSettingsResourceTest {

    static final String SECRET = "tajna-dns-vrijednost-8c1f2";
    static final String CADDY_ENV = "/services/caddy/.env";

    @Inject
    GitStore git;

    @InjectMock
    NodeExecutors executors;

    @Inject
    JobService jobs;

    @Inject
    UserStore users;

    @Inject
    Audit audit;

    @Inject
    ClusterSettingsService settingsService;

    @ConfigProperty(name = "spaas.state-dir")
    String stateDir;

    RecordingExecutor edge;
    String token;
    String originalCluster;

    @BeforeEach
    void setUp() {
        // promjena remotea ne smije zaustaviti testnu aplikaciju: zadnji korak restarta (push, izlaz) ne radi ništa
        settingsService.replaceRestartStepForTests(() -> {});
        edge = new RecordingExecutor().spaasCaddy("/services/caddy");
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(edge);
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
        awaitJobs();
        originalCluster = new String(git.read(RepoPaths.clusterYml()).orElseThrow(), StandardCharsets.UTF_8);
    }

    /** cluster.yml se vraća na početni (ostali testovi očekuju test.local i interni CA). */
    @AfterEach
    void restore() throws Exception {
        settingsService.clearPendingRestart();
        awaitJobs();
        String now = new String(git.read(RepoPaths.clusterYml()).orElseThrow(), StandardCharsets.UTF_8);
        if (!now.equals(originalCluster)) {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    Map.of(RepoPaths.clusterYml(), originalCluster.getBytes(StandardCharsets.UTF_8)),
                    java.util.Set.of(), "test: vraćen cluster.yml", "test"));
        }
        Files.deleteIfExists(Path.of(stateDir, GitStoreProducer.REPO_URL_FILE));
    }

    private void awaitJobs() {
        for (var j : jobs.runningJobs()) {
            assertTrue(j.await(Duration.ofSeconds(60)), "posao " + j.title() + " nije završio");
        }
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token).contentType(ContentType.JSON);
    }

    private Map<String, Object> settings(String baseDomain, String acmeEmail, String lang) {
        Map<String, Object> b = new HashMap<>();
        b.put("expectedHead", git.head());
        b.put("baseDomain", baseDomain);
        b.put("acmeEmail", acmeEmail);
        b.put("defaultLanguage", lang);
        return b;
    }

    @Test
    void putBaseDomainRewritesCaddyfileInOneCommit() {
        api().get("/api/cluster/settings").then().statusCode(200)
                .body("head", equalTo(git.head()))
                .body("baseDomain", equalTo("test.local"))
                .body("runtime", equalTo("docker"))
                .body("network", equalTo("wireguard"))
                .body("defaultLanguage", equalTo("hr"))
                .body("nodes.node", hasItem("edge"))
                .body("git.head", equalTo(git.head()));

        var r = api().body(settings("novi.local", "ops@novi.local", "en")).put("/api/cluster/settings")
                .then().statusCode(200).extract();
        String commit = r.path("commit");
        var info = git.log(20, null).stream().filter(c -> c.id().equals(commit)).findFirst().orElseThrow();
        assertEquals(List.of(RepoPaths.caddyfile(), RepoPaths.clusterYml()),
                info.paths().stream().sorted().toList(), "jedan commit: cluster.yml i Caddyfile");
        String caddyfile = new String(git.read(RepoPaths.caddyfile()).orElseThrow(), StandardCharsets.UTF_8);
        assertTrue(caddyfile.contains("*.novi.local {"), caddyfile);
        assertTrue(caddyfile.contains("email ops@novi.local"), caddyfile);
        var c = ClusterState.load(git).cluster();
        assertEquals("novi.local", c.baseDomain());
        assertEquals("en", c.defaultLanguage());
        assertEquals("edge", c.edgeNode(), "ostali ključevi cluster.yml ostaju");

        // samo jezik: Caddyfile se ne dira
        var r2 = api().body(settings("novi.local", "ops@novi.local", "de")).put("/api/cluster/settings")
                .then().statusCode(200).extract();
        String commit2 = r2.path("commit");
        var info2 = git.log(20, null).stream().filter(x -> x.id().equals(commit2)).findFirst().orElseThrow();
        assertEquals(List.of(RepoPaths.clusterYml()), info2.paths());
    }

    @Test
    void staleHead409() {
        String head = git.head();
        Map<String, Object> b = settings("drugi.local", "admin@test.local", "hr");
        b.put("expectedHead", "0000000000000000000000000000000000000000");
        api().body(b).put("/api/cluster/settings").then().statusCode(409).body("currentHead", equalTo(head));
        Map<String, Object> d = Map.of("expectedHead", "0000000000000000000000000000000000000000",
                "provider", "hetzner", "values", Map.of("DNS_API_TOKEN", SECRET));
        api().body(d).put("/api/cluster/settings/dns").then().statusCode(409);
        assertEquals(head, git.head());
        assertTrue(edge.writes().isEmpty(), "ništa zapisano na edgeu: " + edge.writes());
    }

    @Test
    void unknownLang422() {
        String head = git.head();
        api().body(settings("test.local", "admin@test.local", "xx")).put("/api/cluster/settings")
                .then().statusCode(422).body("violations[0].code", equalTo("LANG_UNKNOWN"));
        api().body(settings("ne valja", "admin@test.local", "hr")).put("/api/cluster/settings")
                .then().statusCode(422).body("violations[0].code", equalTo("BASE_DOMAIN_INVALID"));
        // e-mail ide u Caddyfile: novi redak ili razmak bi ubacio direktivu
        api().body(settings("test.local", "a@b.hr\n\tadmin 0.0.0.0:2019", "hr")).put("/api/cluster/settings")
                .then().statusCode(422).body("violations[0].code", equalTo("ACME_EMAIL_INVALID"));
        assertEquals(head, git.head());
    }

    @Test
    void viewAs403() {
        RbacFixture.ensure(users, git);
        try {
            String admin = RbacFixture.login("admin", RbacFixture.ADMIN_PASSWORD);
            RbacFixture.as(admin).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
            Map<String, Object> b = settings("test.local", "admin@test.local", "en");
            RbacFixture.as(admin).body(b).put("/api/cluster/settings").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).body(Map.of("expectedHead", git.head(), "provider", "hetzner", "values",
                    Map.of("DNS_API_TOKEN", SECRET))).put("/api/cluster/settings/dns").then().statusCode(403)
                    .body("code", equalTo("VIEW_AS_READ_ONLY"));
            RbacFixture.as(admin).body(Map.of("url", "ssh://git@127.0.0.1:1/x.git"))
                    .post("/api/cluster/git-remote/probe").then().statusCode(403);
            RbacFixture.as(admin).body(Map.of("url", "file:///tmp/x.git", "expectedHead", git.head()))
                    .post("/api/cluster/git-remote").then().statusCode(403);
            RbacFixture.as(admin).delete("/api/auth/view-as").then().statusCode(204);
            // čitanje traži cluster.settings
            String viewer = RbacFixture.login("viewer");
            RbacFixture.as(viewer).get("/api/cluster/settings").then().statusCode(403);
        } finally {
            RbacFixture.resetRbac(git);
        }
    }

    @Test
    void dnsValuesNeverReturnedOrLogged() {
        edge.when("grep -Eq", new ExecResult(0, "DNS_API_TOKEN\n", ""));
        edge.seed(CADDY_ENV, "# DNS\nDNS_API_TOKEN=stari\nDRUGO=ostaje\n".getBytes(StandardCharsets.UTF_8));
        edge.seed("/services/caddy/conf/Caddyfile", "# stari\n".getBytes(StandardCharsets.UTF_8));
        var r = api().body(Map.of("expectedHead", git.head(), "provider", "hetzner",
                "values", Map.of("DNS_API_TOKEN", SECRET))).put("/api/cluster/settings/dns")
                .then().statusCode(200).extract();
        assertFalse(r.asString().contains(SECRET), r.asString());
        String jobId = r.path("jobId");
        assertTrue(jobs.get(jobId).orElseThrow().await(Duration.ofSeconds(60)));
        String job = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().asString();
        assertFalse(job.contains(SECRET), job);
        assertTrue(job.contains("\"status\":\"ok\""), job);

        // .env Caddyja: 0600, nova vrijednost, ostali retci ostaju; vrijednost nikad u naredbi
        var env = edge.writes().stream().filter(w -> w.path().equals(CADDY_ENV)).toList();
        assertEquals(1, env.size(), "jedan zapis .env: " + edge.writes());
        assertEquals("0600", env.get(0).mode());
        String text = new String(env.get(0).content(), StandardCharsets.UTF_8);
        assertTrue(text.contains("DNS_API_TOKEN='" + SECRET + "'\n"), text);
        assertTrue(text.contains("DRUGO=ostaje\n"), text);
        assertFalse(text.contains("stari"), text);
        for (String cmd : edge.commands()) assertFalse(cmd.contains(SECRET), cmd);
        // Caddy rekreiran (nova okolina)
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("up -d") && c.contains("--force-recreate")),
                edge.commands().toString());

        String commit = r.path("commit");
        assertFalse(git.diff(commit).contains(SECRET));
        assertEquals("hetzner", ClusterState.load(git).cluster().dnsProvider());
        String auditText = api().get("/api/audit?limit=50").then().statusCode(200).extract().asString();
        assertFalse(auditText.contains(SECRET), auditText);
        assertTrue(auditText.contains("hetzner"), auditText);

        String view = api().get("/api/cluster/settings").then().statusCode(200)
                .body("dnsProvider", equalTo("hetzner"))
                .body("dnsTokenSet", equalTo(true)).extract().asString();
        assertFalse(view.contains(SECRET), view);
    }

    private String dnsJob() {
        var r = api().body(Map.of("expectedHead", git.head(), "provider", "hetzner",
                "values", Map.of("DNS_API_TOKEN", SECRET))).put("/api/cluster/settings/dns")
                .then().statusCode(200).extract();
        String jobId = r.path("jobId");
        assertTrue(jobs.get(jobId).orElseThrow().await(Duration.ofSeconds(60)));
        return api().get("/api/jobs/" + jobId).then().statusCode(200).extract().asString();
    }

    /** caddy-dns/cloudflare ispisuje neispravan token u grešci provjere: ni log ni poruka posla ga ne smiju sadržati. */
    @Test
    void dnsTokenRedactedFromJobLog() {
        edge.seed(CADDY_ENV, "DNS_API_TOKEN=stari\n".getBytes(StandardCharsets.UTF_8));
        edge.seed("/services/caddy/conf/Caddyfile", "# stari\n".getBytes(StandardCharsets.UTF_8));
        edge.when(" run --rm ", new ExecResult(1, "API token '" + SECRET + "' appears invalid",
                "Error: provision dns.providers.cloudflare: API token '" + SECRET + "' appears invalid"));
        String before = ClusterState.load(git).cluster().dnsProvider();

        String job = dnsJob();
        assertFalse(job.contains(SECRET), job);
        assertTrue(job.contains("***"), job);
        assertTrue(job.contains("\"status\":\"failed\""), job);
        String auditText = api().get("/api/audit?limit=50").then().statusCode(200).extract().asString();
        assertFalse(auditText.contains(SECRET), auditText);
        // promjena vraćena: stari .env, provider u gitu kao prije
        var env = edge.writes().stream().filter(w -> w.path().equals(CADDY_ENV)).toList();
        assertEquals("DNS_API_TOKEN=stari\n", new String(env.getLast().content(), StandardCharsets.UTF_8));
        assertEquals(before, ClusterState.load(git).cluster().dnsProvider());
    }

    /** Neuspjela rekreacija: stari .env se vraća prije ponovnog pokretanja starog Caddyja, a provider u gitu se vraća. */
    @Test
    void dnsRecreateFailureRestoresEnvBeforeRollback() {
        edge.seed(CADDY_ENV, "DNS_API_TOKEN=stari\n".getBytes(StandardCharsets.UTF_8));
        edge.seed("/services/caddy/conf/Caddyfile", "# stari\n".getBytes(StandardCharsets.UTF_8));
        java.util.concurrent.atomic.AtomicInteger ups = new java.util.concurrent.atomic.AtomicInteger();
        edge.when(c -> c.contains(" up -d --force-recreate "),
                () -> ups.getAndIncrement() == 0 ? new ExecResult(1, "", "container caddy is unhealthy")
                        : new ExecResult(0, "", ""));
        String before = ClusterState.load(git).cluster().dnsProvider();

        String job = dnsJob();
        assertTrue(job.contains("\"status\":\"failed\""), job);
        assertTrue(job.contains("Caddy s novom okolinom (.env) nije postao zdrav"), job);
        assertFalse(job.contains("L4 portovima"), job);

        // redoslijed na edgeu: novi .env, neuspio up, stari .env, up starog Caddyja
        var events = edge.events();
        int newEnv = -1, failedUp = -1, oldEnv = -1, secondUp = -1;
        for (int i = 0; i < events.size(); i++) {
            var ev = events.get(i);
            if (ev.isWrite() && ev.path().equals(CADDY_ENV)) {
                String text = new String(ev.content(), StandardCharsets.UTF_8);
                if (text.contains(SECRET) && newEnv < 0) newEnv = i;
                else if (text.equals("DNS_API_TOKEN=stari\n") && failedUp >= 0 && oldEnv < 0) oldEnv = i;
            } else if (!ev.isWrite() && ev.command().contains(" up -d --force-recreate ")) {
                if (failedUp < 0) failedUp = i;
                else if (secondUp < 0) secondUp = i;
            }
        }
        assertTrue(newEnv >= 0 && newEnv < failedUp, "novi .env prije rekreacije: " + edge.commands());
        assertTrue(oldEnv > failedUp, "stari .env nakon neuspjeha");
        assertTrue(secondUp > oldEnv, "stari Caddy kreće tek sa starim .env");
        assertEquals(before, ClusterState.load(git).cluster().dnsProvider(), "provider u gitu vraćen");
        assertTrue(git.log(5, null).stream().anyMatch(c -> c.message().startsWith("klaster: DNS provider vraćen")));
    }

    /** Spor edge: postavke se prikazuju bez stanja tokena (null), ne čeka se do isteka SSH-a. */
    @Test
    void settingsGetDoesNotWaitForSlowEdge() {
        // provider postavljen, pa GET provjerava .env na edgeu
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                Map.of(RepoPaths.clusterYml(), (originalCluster + "dnsProvider: hetzner\n")
                        .getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "test: provider", "test"));
        edge.when(c -> c.contains("grep -Eq"), () -> {
            try {
                Thread.sleep(15_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "DNS_API_TOKEN\n", "");
        });
        long t0 = System.nanoTime();
        api().get("/api/cluster/settings").then().statusCode(200).body("dnsTokenSet", org.hamcrest.Matchers.nullValue());
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toSeconds() < 10, "GET je čekao spori edge");
    }

    /** Promjena remotea ponovno pokreće kontroler: ne dok radi posao. */
    @Test
    void gitRemoteRefusedWhileJobsRun() throws Exception {
        Path bare = Files.createTempDirectory("spaas-busy-remote").resolve("r.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        jobs.start("test: dugi posao", "test", j -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        try {
            api().body(Map.of("url", bare.toUri().toString(), "expectedHead", git.head()))
                    .post("/api/cluster/git-remote").then().statusCode(409).body("code", equalTo("JOBS_RUNNING"));
            assertFalse(Files.exists(Path.of(stateDir, GitStoreProducer.REPO_URL_FILE)));
        } finally {
            release.countDown();
        }
    }

    @Test
    void dnsUnsupportedProvider422() {
        String head = git.head();
        api().body(Map.of("expectedHead", head, "provider", "godaddy", "values", Map.of("DNS_API_TOKEN", SECRET)))
                .put("/api/cluster/settings/dns").then().statusCode(422)
                .body("violations[0].code", equalTo("DNS_PROVIDER_UNSUPPORTED"));
        // varijabla koju provider ne zna, ili nedostaje obavezna
        api().body(Map.of("expectedHead", head, "provider", "route53", "values", Map.of("AWS_ACCESS_KEY_ID", "A")))
                .put("/api/cluster/settings/dns").then().statusCode(422)
                .body("violations[0].code", equalTo("DNS_VALUES_INVALID"));
        api().body(Map.of("expectedHead", head, "provider", "hetzner", "values", Map.of("DNS_API_TOKEN", "a'b")))
                .put("/api/cluster/settings/dns").then().statusCode(422)
                .body("violations[0].code", equalTo("DNS_VALUES_INVALID"));
        assertEquals(head, git.head());
        assertTrue(edge.writes().isEmpty());
    }

    @Test
    void dnsOldCaddyImage422() {
        edge.seed("/services/caddy/compose.yml",
                "name: caddy\nservices:\n  caddy:\n    image: spaas/caddy:0.5.0\n".getBytes(StandardCharsets.UTF_8));
        String head = git.head();
        api().body(Map.of("expectedHead", head, "provider", "cloudflare", "values", Map.of("DNS_API_TOKEN", SECRET)))
                .put("/api/cluster/settings/dns").then().statusCode(422)
                .body("violations[0].code", equalTo("CADDY_IMAGE_OUTDATED"));
        assertEquals(head, git.head());
        assertTrue(edge.writes().isEmpty());
        // novi image ima plugin
        edge.seed("/services/caddy/compose.yml",
                "name: caddy\nservices:\n  caddy:\n    image: spaas/caddy:0.6.0\n".getBytes(StandardCharsets.UTF_8));
        api().body(Map.of("expectedHead", head, "provider", "cloudflare", "values", Map.of("DNS_API_TOKEN", SECRET)))
                .put("/api/cluster/settings/dns").then().statusCode(200);
    }

    @Test
    void gitProbeRejectsUnsupportedUrl() {
        // otisak SSH host ključa: ClusterSettingsServiceTest.gitProbeReturnsFingerprint (bez Quarkusa: MINA ključevi
        // u Quarkus classloaderu globalno registriraju EdDSA provider i ruše obične SSH testove u istom JVM-u)
        api().body(Map.of("url", "https://example.com/x.git")).post("/api/cluster/git-remote/probe")
                .then().statusCode(422).body("violations[0].code", equalTo("REMOTE_URL_INVALID"));
    }

    @Test
    void gitRemoteDivergedRefused() throws Exception {
        Path other = Files.createTempDirectory("spaas-diverged");
        Path bare = other.resolve("r.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path work = other.resolve("w");
        try (Git g = Git.init().setInitialBranch("main").setDirectory(work.toFile()).call()) {
            Files.writeString(work.resolve("x"), "tuđe");
            g.add().addFilepattern("x").call();
            PersonIdent p = new PersonIdent("x", "x@x");
            g.commit().setMessage("tuđe").setAuthor(p).setCommitter(p).call();
            g.remoteAdd().setName("origin").setUri(new URIish(bare.toUri().toString())).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        String url = bare.toUri().toString();
        api().body(Map.of("url", url)).post("/api/cluster/git-remote/probe").then().statusCode(200)
                .body("reachable", equalTo(true)).body("empty", equalTo(false)).body("containsHead", equalTo(false));
        api().body(Map.of("url", url, "expectedHead", git.head())).post("/api/cluster/git-remote")
                .then().statusCode(422).body("violations[0].code", equalTo("REMOTE_DIVERGED"));
        assertFalse(Files.exists(Path.of(stateDir, GitStoreProducer.REPO_URL_FILE)));
    }

    @Test
    void gitRemoteWritesStateUrl() throws Exception {
        Path bare = Files.createTempDirectory("spaas-new-remote").resolve("r.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String url = bare.toUri().toString();
        api().body(Map.of("url", url)).post("/api/cluster/git-remote/probe").then().statusCode(200)
                .body("reachable", equalTo(true)).body("empty", equalTo(true));
        api().body(Map.of("url", url, "expectedHead", "0000000000000000000000000000000000000000"))
                .post("/api/cluster/git-remote").then().statusCode(409);

        String head = git.head();
        api().body(Map.of("url", url, "expectedHead", head)).post("/api/cluster/git-remote")
                .then().statusCode(202).body("restart", equalTo(true));

        Path file = Path.of(stateDir, GitStoreProducer.REPO_URL_FILE);
        assertEquals(url, Files.readString(file).strip());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        // prazan remote dobiva main s trenutnim HEAD-om
        try (Git g = Git.open(bare.toFile())) {
            assertEquals(head, g.getRepository().resolve("refs/heads/main").name());
        }
        assertTrue(settingsService.restartPending(), "restart zatražen (u testu bez izlaza)");
        String auditText = api().get("/api/audit?limit=20").then().statusCode(200).extract().asString();
        assertTrue(auditText.contains(url), auditText);
        // trenutni remote se ne mijenja do restarta
        assertNotEquals(url, api().get("/api/cluster/settings").then().statusCode(200).extract().path("git.url"));
    }

    /**
     * Dok restart čeka: izmjene kroz API se odbijaju (409 RESTART_PENDING), a commit posla koji još radi ide na novi
     * remote prije izlaza ({@code pushToNewRemote}).
     */
    @Test
    void commitsDuringPendingRestartReachNewRemote() throws Exception {
        Path bare = Files.createTempDirectory("spaas-pending-remote").resolve("r.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String url = bare.toUri().toString();
        api().body(Map.of("url", url, "expectedHead", git.head())).post("/api/cluster/git-remote")
                .then().statusCode(202);

        api().body(settings("drugi.local", "admin@test.local", "hr")).put("/api/cluster/settings")
                .then().statusCode(409).body("code", equalTo("RESTART_PENDING"));
        api().get("/api/cluster/settings").then().statusCode(200);
        // prijava i ono što ne mijenja git prolazi (po metodi resursa)
        given().contentType(ContentType.JSON).body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204);
        int totp = given().contentType(ContentType.JSON).body("{\"ticket\":\"x\",\"code\":\"123456\"}")
                .post("/api/auth/totp").then().extract().statusCode();
        assertNotEquals(409, totp);
        api().body(Map.of("lang", "en")).put("/api/auth/lang").then().statusCode(204);
        api().body(Map.of("lang", "hr")).put("/api/auth/lang").then().statusCode(204);
        assertNotEquals(409, api().delete("/api/auth/view-as").then().extract().statusCode());

        // posao koji je radio dok je restart čekao commita (na stari remote)
        String jobCommit = net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git,
                git.head(), Map.of("test/posao.txt", "x".getBytes(StandardCharsets.UTF_8)), java.util.Set.of(),
                "test: posao za vrijeme čekanja restarta", "test"));
        assertEquals(null, settingsService.pushToNewRemote());
        try (Git g = Git.open(bare.toFile())) {
            assertEquals(jobCommit, g.getRepository().resolve("refs/heads/main").name());
        }
        // nakon zadnjeg pusha do izlaza nijedan commit (ni posla) ne prolazi
        org.junit.jupiter.api.Assertions.assertThrows(net.slavus.spaas.change.RestartPendingException.class,
                () -> net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git,
                        git.head(), Map.of("test/kasno.txt", "x".getBytes(StandardCharsets.UTF_8)),
                        java.util.Set.of(), "test: kasno", "test")));
        // vraćanje testnog commita (ostali testovi ne očekuju datoteku)
        settingsService.clearPendingRestart();
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(), Map.of(),
                java.util.Set.of("test/posao.txt"), "test: vraćeno", "test"));
    }

    /** Iznimke filtra su metode resursa koje postoje (preimenovanje bi tiho blokiralo prijavu). */
    @Test
    void restartPendingAllowedMethodsExist() {
        for (String k : RestartPendingFilter.ALLOWED) {
            String cls = k.substring(0, k.indexOf('#'));
            String method = k.substring(k.indexOf('#') + 1);
            try {
                assertTrue(java.util.Arrays.stream(Class.forName(cls).getMethods())
                        .anyMatch(m -> m.getName().equals(method)), k);
            } catch (ClassNotFoundException e) {
                throw new AssertionError(k, e);
            }
        }
    }

    /** Neuspjelo vraćanje .env: posao to kaže, a provider u gitu se ne vraća (git i edge i dalje kažu isto). */
    @Test
    void dnsRollbackReportsEnvRestoreFailure() {
        // .env prije nije postojao: vraćanje je rm -f, koje ovdje ne uspije
        edge.seed("/services/caddy/conf/Caddyfile", "# stari\n".getBytes(StandardCharsets.UTF_8));
        edge.when(" run --rm ", new ExecResult(1, "", "Caddyfile nije valjan"));
        edge.when(c -> c.startsWith("rm -f") && c.contains(".env"),
                () -> new ExecResult(1, "", "Permission denied"));
        String start = git.head();
        String job = dnsJob();
        assertTrue(job.contains("prijašnji .env nije vraćen"), job);
        assertTrue(job.contains("\"name\":\"Vraćanje prijašnjeg DNS providera\",\"status\":\"failed\""), job);
        assertEquals("hetzner", ClusterState.load(git).cluster().dnsProvider(), "provider u gitu ostaje novi");
        // samo commitovi ovog testa (povijest dijele svi testovi)
        for (var c : git.log(20, null)) {
            if (c.id().equals(start)) break;
            assertFalse(c.message().startsWith("klaster: DNS provider vraćen"), c.message());
        }
    }
}
