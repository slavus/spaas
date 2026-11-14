package net.slavus.spaas.change;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.templates.TemplateStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Čarobnjak novog servisa: pregled bez commita, upozorenja smještaja i instalacija iz predloška (spec 7). */
class ServiceCreationTest {

    static final String TEMPLATE = """
            name: Demo
            description: Demo s bazom
            expose: {container: app, port: 3000}
            backup: {mode: online}
            secrets: [DB_PASSWORD, ADMIN_PASSWORD]
            env:
              POSTGRES_PASSWORD: ${secret:DB_PASSWORD}
              DEMO_ADMIN_PASSWORD: ${secret:ADMIN_PASSWORD}
              DEMO_URL: https://${domain}/
            credentials: [DEMO_ADMIN_PASSWORD]
            minMemoryMb: 1024
            firstRunWarning: true
            notes: Administrator je admin.
            postInstall:
              - container: app
                user: git
                command: [demo, admin, create, --password, '${secret:ADMIN_PASSWORD}', --email, 'admin@${domain}']
            """;

    static final String TEMPLATE_COMPOSE = """
            services:
              app:
                image: example/demo:1.0
                env_file: .env
                restart: unless-stopped
                volumes: ["./_data/app:/data"]
                networks: [internal, edge]
                labels:
                  spaas.backup: files
                  spaas.owner: "1000:1000"
                deploy:
                  resources:
                    limits: {cpus: "1.0", memory: 768M}
              db:
                image: postgres:17.11
                env_file: .env
                restart: unless-stopped
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                networks: [internal]
                labels:
                  spaas.backup: postgres
                  spaas.owner: "999:999"
                healthcheck:
                  test: ["CMD-SHELL", "pg_isready"]
                deploy:
                  resources:
                    limits: {cpus: "1.0", memory: 512M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    static final String PS = """
            {"Service":"app","State":"running","Health":""}
            {"Service":"db","State":"running","Health":"healthy"}
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    RecordingExecutor n2;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final AtomicInteger clones = new AtomicInteger();
    final Map<String, ServiceCreation.NodeMemory> memory = new HashMap<>();
    final Set<String> deleted = new HashSet<>();
    final List<String> backups = new ArrayList<>();
    final List<String> audits = new ArrayList<>();

    PostInstallPending pending;
    javax.sql.DataSource ds;
    ChangeService lastChanges;

    @BeforeEach
    void setUp() throws Exception {
        ds = net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db"));
        applyState = new ApplyState(ds);
        pending = new PostInstallPending(ds);
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        """,
                "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n",
                "nodes/n3.yml", "name: n3\naddress: 127.0.0.3\nhostKey: SHA256:z\nwgIp: 10.10.0.3\n"
                        + "schedulable: false\n",
                "nodes/n4.yml", "name: n4\naddress: 127.0.0.4\nhostKey: SHA256:w\nwgIp: 10.10.0.4\n"
                        + "provisioning: running\nprovisioningStep: docker\n",
                "templates/demo/template.yml", TEMPLATE,
                "templates/demo/compose.yml", TEMPLATE_COMPOSE,
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n"));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        edge = new RecordingExecutor().spaasCaddy("/services/caddy").when("curl -sk", new ExecResult(0, "200", ""));
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""))
                .when("test -e /backups/", new ExecResult(1, "", ""));
    }

    private ServiceCreation creation() {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        NodeExecutors executors = node -> node.equals("edge") ? edge : n2;
        ChangeService changes = new ChangeService(store, executors, audit, crypto, age::identity, deployer,
                new CaddyApplier(), applyState);
        lastChanges = changes;
        return new ServiceCreation(store, changes, new TemplateStore(store), executors, applyState, deployer, audit,
                n -> memory.getOrDefault(n, new ServiceCreation.NodeMemory(null, null)), deleted::contains,
                jobService, (job, svc) -> {
                    // prvi backup tek kad je servis primijenjen na nodeu, u istom poslu kao HTTPS i postInstall
                    assertTrue(n2.commands().stream().anyMatch(c -> c.contains("up -d --remove-orphans")));
                    try {
                        if (!backupGate.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                            throw new IllegalStateException("backupGate");
                        }
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                    backups.add(svc + "|" + job.user());
                    job.step("Backup").ok("snimka");
                }, initialCredentials, 2, Duration.ZERO, new ServiceSettings(store, changes), pending);
    }

    /** prvi backup čeka dok test ne otvori vrata (zadano otvorena) */
    volatile java.util.concurrent.CountDownLatch backupGate = new java.util.concurrent.CountDownLatch(0);
    final InitialCredentials initialCredentials = new InitialCredentials(java.time.Clock.systemUTC());
    final JobService jobService = new JobService(new Audit() {
        @Override
        public void record(String user, String action, String object) {
            audits.add(user + "|" + action + "|" + object);
        }
    });

    private Job finished(String id) {
        Job job = jobService.get(id).orElseThrow(() -> new AssertionError("nema posla " + id));
        assertTrue(job.await(Duration.ofSeconds(10)), "posao nije završio");
        return job;
    }

    private static ServiceCreation.Request template(String name, String node, String domain, boolean expose) {
        return new ServiceCreation.Request("demo", null, null, name, node, domain,
                expose ? new ServiceSpec.Expose("app", 3000) : null, false, name + ": novi servis", true, null);
    }

    private static ServiceCreation.Request withHead(ServiceCreation.Request r, String head, boolean apply,
            boolean allowDraft) {
        return new ServiceCreation.Request(r.template(), r.compose(), r.env(), r.name(), r.node(), r.domain(),
                r.expose(), allowDraft, r.message(), apply, head);
    }

    private static List<String> codes(ServiceCreation.Preview p) {
        return p.warnings().stream().map(ServiceCreation.Warning::code).toList();
    }

    @Test
    void previewDoesNotCommit() {
        String head = store.head();
        String remoteHead = remote().head();

        ServiceCreation.Preview p = creation().preview(template("demo", "n2", "demo.test.local", true));

        assertEquals(head, store.head());
        assertEquals(remoteHead, remote().head());
        assertTrue(remote().read("services/demo/app.yml").isEmpty());
        // ništa se ne zapisuje ni ne pokreće na nodeovima (samo provjera starih backupa)
        assertTrue(n2.writes().isEmpty() && edge.writes().isEmpty());
        assertTrue(n2.commands().stream().allMatch(c -> c.startsWith("test -e /backups/")
                || c.startsWith("ls -A /services/demo/_data")), n2.commands().toString());

        // predložak s postInstallom: commit je bez rute (ni objave na wg IP-u ni mreže edge)
        assertFalse(p.compose().contains("10.10.0.2:18000:3000"), p.compose());
        assertFalse(p.compose().contains("external: true"), p.compose());
        // ključevi .env bez vrijednosti
        assertTrue(p.envKeys().contains(new ServiceCreation.EnvKey("DEMO_ADMIN_PASSWORD", true)), p.envKeys().toString());
        assertTrue(p.envKeys().contains(new ServiceCreation.EnvKey("DEMO_URL", false)));
        assertFalse(p.caddyDiff().contains("demo.test.local"), p.caddyDiff());
        assertFalse(p.backupSteps().isEmpty());
        assertTrue(p.backupSteps().stream().anyMatch(s -> s.startsWith("dump")), p.backupSteps().toString());

        // redoslijed instalacije: kao posao, ruta i HTTPS tek nakon postInstalla
        List<String> steps = p.installSteps();
        int commit = indexOf(steps, "commit");
        int chown = indexOf(steps, "chown 999:999");
        int pull = indexOf(steps, "docker compose pull");
        int db = indexOf(steps, "up -d db, čekaj healthy");
        int rest = indexOf(steps, "docker compose up -d, ");
        int caddy = indexOf(steps, "caddy reload");
        int https = indexOf(steps, "https://demo.test.local");
        int post = indexOf(steps, "exec -T -u git app sh -c");
        int backup = indexOf(steps, "prvi backup");
        assertTrue(commit < chown && chown < pull && pull < db && db < rest && rest < post && post < caddy
                && caddy < https && https < backup, steps.toString());
        // naredba nakon instalacije čita tajnu iz okoline kontejnera
        assertTrue(steps.get(post).contains("\"$DEMO_ADMIN_PASSWORD\""), steps.get(post));
        assertTrue(codes(p).contains("FIRST_RUN_INSTALLER"), codes(p).toString());
        assertTrue(codes(p).contains("ROUTE_AFTER_POST_INSTALL"), codes(p).toString());
        assertTrue(p.warnings().stream().noneMatch(ServiceCreation.Warning::blocking), p.warnings().toString());
    }

    private static int indexOf(List<String> steps, String part) {
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).contains(part)) return i;
        }
        fail("Nema koraka '" + part + "' u " + steps);
        return -1;
    }

    /** Review focus 4: premalo RAM-a, edge bez allowServicesOnEdge, node u pripremi ili isključen iz smještaja. */
    @Test
    void lowRamWarning() {
        memory.put("n2", new ServiceCreation.NodeMemory(4096L, 900L));
        ServiceCreation.Preview p = creation().preview(template("demo", "n2", "demo.test.local", true));
        ServiceCreation.Warning ram = p.warnings().stream().filter(w -> w.code().equals("LOW_RAM")).findFirst()
                .orElseThrow(() -> new AssertionError(p.warnings().toString()));
        assertFalse(ram.blocking());
        assertTrue(ram.message().contains("1024") && ram.message().contains("1280") && ram.message().contains("900"),
                ram.message());

        // dovoljno slobodnog RAM-a: bez upozorenja
        memory.put("n2", new ServiceCreation.NodeMemory(8192L, 6000L));
        assertFalse(codes(creation().preview(template("demo", "n2", "demo.test.local", true))).contains("LOW_RAM"));
        // samo zbroj limita (1280 MB) premašuje slobodno
        memory.put("n2", new ServiceCreation.NodeMemory(8192L, 1100L));
        assertTrue(codes(creation().preview(template("demo", "n2", "demo.test.local", true))).contains("LOW_RAM"));

        ServiceCreation.Preview onEdge = creation().preview(template("demo", "edge", "demo.test.local", true));
        assertTrue(onEdge.warnings().stream().anyMatch(w -> w.code().equals("EDGE_SERVICES_DISABLED") && w.blocking()),
                onEdge.warnings().toString());
        assertTrue(codes(creation().preview(template("demo", "n3", "demo.test.local", true))).contains("NODE_CORDONED"));
        ServiceCreation.Preview provisioning = creation().preview(template("demo", "n4", "demo.test.local", true));
        assertTrue(provisioning.warnings().stream()
                .anyMatch(w -> w.code().equals("NODE_PROVISIONING") && w.blocking()), provisioning.warnings().toString());
    }

    /** Ime obrisanog servisa: stari backupi i restic lozinka ostaju, pa novi servis vidi stare snimke. */
    @Test
    void previouslyUsedNameWarns() throws Exception {
        assertFalse(codes(creation().preview(template("demo", "n2", "demo.test.local", true)))
                .contains("NAME_PREVIOUSLY_USED"));
        deleted.add("demo");
        assertTrue(codes(creation().preview(template("demo", "n2", "demo.test.local", true)))
                .contains("NAME_PREVIOUSLY_USED"));
        deleted.clear();
        n2 = new RecordingExecutor().when("test -e /backups/demo", new ExecResult(0, "", ""));
        assertTrue(codes(creation().preview(template("demo", "n2", "demo.test.local", true)))
                .contains("NAME_PREVIOUSLY_USED"));
        n2 = new RecordingExecutor().when("test -e /backups/", new ExecResult(1, "", ""));
        remoteCommit(Map.of("secrets/restic/demo.age", "x"));
        store.fetchAndFastForward();
        assertTrue(codes(creation().preview(template("demo", "n2", "demo.test.local", true)))
                .contains("NAME_PREVIOUSLY_USED"));
    }

    @Test
    void existingNameAndDomainAreBlockingInPreview() {
        ServiceCreation c = creation();
        c.create(withHead(template("demo", "n2", "demo.test.local", true), store.head(), false, false), "ana");

        ServiceCreation.Preview p = c.preview(template("demo", "n2", "other.test.local", true));
        assertTrue(p.warnings().stream().anyMatch(w -> w.code().equals("SERVICE_EXISTS") && w.blocking()),
                p.warnings().toString());
        ServiceCreation.Preview dup = c.preview(template("demo2", "n2", "demo.test.local", true));
        assertTrue(dup.warnings().stream().anyMatch(w -> w.code().equals("DOMAIN_DUPLICATE") && w.blocking()),
                dup.warnings().toString());
    }

    /**
     * Lozinke ne ovise o dugom zahtjevu: odgovor stiže odmah nakon commita i primjene, a HTTPS, postInstall i prvi
     * backup su jedan posao koji čarobnjak prati.
     */
    @Test
    void firstBackupStartedAfterInstall() {
        backupGate = new java.util.concurrent.CountDownLatch(1);
        ServiceCreation.Created r = creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");

        // odgovor je tu dok prvi backup još čeka
        assertTrue(r.applied(), r.applyError());
        assertNotNull(r.jobId());
        assertEquals(1, r.credentials().size());
        assertTrue(backups.isEmpty());
        assertEquals(Job.RUNNING, jobService.get(r.jobId()).orElseThrow().status());

        backupGate.countDown();
        Job job = finished(r.jobId());
        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertEquals(List.of("demo|ana"), backups);
        assertEquals(List.of("postInstall", "Ruta", "HTTPS", "Backup"),
                job.snapshot().steps().stream().map(Job.StepView::name).toList());
        // redoslijed: chown novih direktorija prije pulla, baza prije ostalih; postInstall, ruta, pa HTTPS s edgea
        List<String> cmds = n2.commands();
        assertTrue(cmds.indexOf(cmds.stream().filter(c -> c.contains("chown 999:999")).findFirst().orElseThrow())
                < cmds.indexOf(cmds.stream().filter(c -> c.endsWith(" pull")).findFirst().orElseThrow()), cmds.toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("--resolve demo.test.local:443:127.0.0.1")),
                edge.commands().toString());

        // bez primjene: nema posla, a koraci kažu zašto
        backups.clear();
        ServiceCreation.Created plain = creation().create(
                withHead(template("demo2", "n2", "demo2.test.local", true), store.head(), false, false), "ana");
        assertFalse(plain.applied());
        assertTrue(backups.isEmpty());
        assertNull(plain.jobId());
        assertEquals(List.of("HTTPS", "postInstall", "prvi backup"),
                plain.steps().stream().map(ServiceCreation.Step::name).toList());
        assertTrue(plain.steps().stream().noneMatch(ServiceCreation.Step::ok), plain.steps().toString());
    }

    /** Izgubljen odgovor nije koban: lozinke se mogu preuzeti jednom (isti korisnik, 15 min). */
    @Test
    void credentialsCanBeRetrievedOnceAfterCreate() {
        ServiceCreation.Created r = creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), false, false), "ana");

        assertEquals(r.credentials(), initialCredentials.take("demo", "ana").orElseThrow());
        assertTrue(initialCredentials.take("demo", "ana").isEmpty());
    }

    /** Generirana lozinka admina samo jednom u odgovoru; nikad u naredbenom retku na nodeu ni u auditu. */
    @Test
    void createFromTemplateShowsAdminCredentialsOnceAndKeepsThemOffTheNodeCommandLine() {
        ServiceCreation.Created r = creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        Job job = finished(r.jobId());

        assertEquals(1, r.credentials().size(), r.credentials().toString());
        EnvEntry admin = r.credentials().get(0);
        assertEquals("DEMO_ADMIN_PASSWORD", admin.key());
        assertEquals(32, admin.value().length());
        assertTrue(r.firstRunWarning());
        assertEquals("Administrator je admin.", r.notes());
        assertEquals("demo.test.local", r.domain());

        EnvFile env = ClusterState.load(remote()).env("demo", crypto, age.identity());
        assertEquals(admin.value(), env.entries().stream().filter(e -> e.key().equals("DEMO_ADMIN_PASSWORD"))
                .findFirst().orElseThrow().value());
        String post = n2.commands().stream().filter(c -> c.contains(" exec -T ")).findFirst().orElseThrow();
        assertTrue(post.contains("-u git app sh -c") && post.contains("\"$DEMO_ADMIN_PASSWORD\""), post);
        for (EnvEntry e : env.entries()) {
            if (e.secret()) {
                assertTrue(n2.commands().stream().noneMatch(c -> c.contains(e.value())), e.key());
                assertTrue(edge.commands().stream().noneMatch(c -> c.contains(e.value())), e.key());
                assertTrue(audits.stream().noneMatch(a -> a.contains(e.value())), e.key());
                assertFalse(job.snapshot().toString().contains(e.value()), e.key());
            }
        }
    }

    /** Prikazuju se samo lozinke koje predložak navodi u {@code credentials}, ne svaka tajna s ADMIN u imenu. */
    @Test
    void onlyDeclaredCredentialsAreShown() throws Exception {
        remoteCommit(Map.of("templates/nocred/template.yml", TEMPLATE.replace("credentials: [DEMO_ADMIN_PASSWORD]\n", ""),
                "templates/nocred/compose.yml", TEMPLATE_COMPOSE));
        store.fetchAndFastForward();
        ServiceCreation.Request r = new ServiceCreation.Request("nocred", null, null, "nocred", "n2",
                "nocred.test.local", new ServiceSpec.Expose("app", 3000), false, "m", false, store.head());

        assertTrue(creation().create(r, "ana").credentials().isEmpty());
    }

    /**
     * Neprazan {@code _data} na ciljnom nodeu (npr. ostatak obrisanog servisa): novi servis bi preuzeo stare podatke s
     * novim tajnama, pa pregled to blokira, a stvaranje se odbija bez commita.
     */
    @Test
    void leftoverDataDirOnTargetNodeBlocksCreation() {
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""))
                .when("test -e /backups/", new ExecResult(1, "", ""))
                .when("ls -A /services/demo/_data", new ExecResult(0, "db\n", ""));
        String head = store.head();

        ServiceCreation.Preview p = creation().preview(template("demo", "n2", "demo.test.local", true));
        assertTrue(p.warnings().stream().anyMatch(w -> w.code().equals("DATA_DIR_NOT_EMPTY") && w.blocking()),
                p.warnings().toString());
        ValidationException e = assertThrows(ValidationException.class, () -> creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), head, false, false), "ana"));
        assertEquals("DATA_DIR_NOT_EMPTY", e.violations().get(0).code());
        assertTrue(e.violations().get(0).message().contains("/services/demo/_data"), e.violations().get(0).message());
        assertEquals(head, remote().head());

        // prazan ili nepostojeći direktorij: bez upozorenja
        n2 = new RecordingExecutor().when("ps --format json", new ExecResult(0, PS, ""))
                .when("test -e /backups/", new ExecResult(1, "", ""));
        assertFalse(codes(creation().preview(template("demo", "n2", "demo.test.local", true)))
                .contains("DATA_DIR_NOT_EMPTY"));
    }

    /**
     * Predložak iz kataloga ({@code .source.yml}), i kad je poslije izmijenjen u repou, ne smije dobiti pristup hostu
     * ni hook izvan {@code docker compose exec -T}: stvaranje se odbija bez commita.
     */
    @Test
    void catalogTemplateWithHostAccessIsRefusedAtCreation() throws Exception {
        remoteCommit(Map.of("templates/demo/.source.yml", """
                catalog: main
                url: https://example.com/catalog.git
                ref: v1
                commit: 0123456789012345678901234567890123456789
                version: "1"
                status: stable
                sha256: {template.yml: a, compose.yml: b}
                """, "templates/demo/compose.yml", TEMPLATE_COMPOSE.replace("    restart: unless-stopped\n    volumes: [\"./_data/app:/data\"]",
                "    restart: unless-stopped\n    privileged: true\n    volumes: [\"./_data/app:/data\"]")));
        store.fetchAndFastForward();
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), head, false, false), "ana"));
        assertEquals("TEMPLATE_CATALOG_POLICY", e.violations().get(0).code());
        assertTrue(e.violations().get(0).message().contains("privileged"), e.violations().get(0).message());
        assertEquals(head, remote().head());

        // isti compose kao vlastiti predložak (bez .source.yml) admin je sam napisao: pravila kataloga ne vrijede
        remoteCommit(Map.of("templates/vlastiti/template.yml", TEMPLATE, "templates/vlastiti/compose.yml",
                TEMPLATE_COMPOSE.replace("    restart: unless-stopped\n    volumes: [\"./_data/app:/data\"]",
                        "    restart: unless-stopped\n    cap_add: [NET_ADMIN]\n    volumes: [\"./_data/app:/data\"]")));
        store.fetchAndFastForward();
        ServiceCreation.Request own = new ServiceCreation.Request("vlastiti", null, null, "vlastiti", "n2",
                "vlastiti.test.local", new ServiceSpec.Expose("app", 3000), false, "m", false, store.head());
        assertNotNull(creation().create(own, "ana").commit());
    }

    /** Nacrt iz kataloga: stvaranje traži izričito „koristi nacrt“, inače se ništa ne commita. */
    @Test
    void draftTemplateNeedsExplicitConsent() throws Exception {
        remoteCommit(Map.of("templates/demo/.source.yml", """
                catalog: main
                url: https://example.com/catalog.git
                ref: v1
                commit: 0123456789012345678901234567890123456789
                version: "1"
                status: draft
                sha256: {template.yml: a, compose.yml: b}
                """));
        store.fetchAndFastForward();
        String head = store.head();

        assertTrue(codes(creation().preview(template("demo", "n2", "demo.test.local", true))).contains("TEMPLATE_DRAFT"));
        ValidationException e = assertThrows(ValidationException.class, () -> creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), head, false, false), "ana"));
        assertEquals("TEMPLATE_DRAFT", e.violations().get(0).code());
        assertEquals(head, remote().head());

        ServiceCreation.Created ok = creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), head, false, true), "ana");
        assertNotNull(ok.commit());
    }

    /** Bez „Izloži“: servis bez domene i bez mreže edge, a predložak s ${domain} to odbija razumljivo. */
    @Test
    void notExposedTemplateHasNoRouteOrEdgeNetwork() throws Exception {
        remoteCommit(Map.of("templates/plain/template.yml", "name: P\ndescription: d\nexpose: {container: app, port: 3000}\n",
                "templates/plain/compose.yml", TEMPLATE_COMPOSE));
        store.fetchAndFastForward();
        ServiceCreation.Request r = new ServiceCreation.Request("plain", null, null, "plain", "n2", null, null, false,
                "m", false, null);
        ServiceCreation.Preview p = creation().preview(r);
        assertFalse(p.compose().contains("edge"), p.compose());
        assertEquals("", p.caddyDiff());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> creation().preview(template("demo", "n2", null, false)));
        assertTrue(e.getMessage().contains("domain"), e.getMessage());
    }

    @Test
    void ownComposeIsPreviewedForTheChosenNode() {
        String compose = TEMPLATE_COMPOSE;
        ServiceCreation.Request r = new ServiceCreation.Request(null, compose,
                List.of(new EnvEntry("POSTGRES_PASSWORD", "x", true)), "own", "n2", "own.test.local",
                new ServiceSpec.Expose("app", 3000), false, "m", false, null);
        ServiceCreation.Preview p = creation().preview(r);
        assertTrue(p.compose().contains("10.10.0.2:18000:3000"), p.compose());
        assertEquals(List.of(new ServiceCreation.EnvKey("POSTGRES_PASSWORD", true)), p.envKeys());

        ServiceCreation.Created c = creation().create(withHead(r, store.head(), false, false), "ana");
        assertTrue(c.credentials().isEmpty());
        assertTrue(remote().read("services/own/compose.yml").isPresent());
    }

    /** Caddyfile u remoteu sadrži rutu domene (ruta je javna tek kad je u Caddyfileu). */
    private boolean routed(String domain) {
        return remote().read(net.slavus.spaas.repo.RepoPaths.caddyfile())
                .map(b -> new String(b, java.nio.charset.StandardCharsets.UTF_8).contains(domain)).orElse(false);
    }

    /** postInstall ne uspije: ruta ostaje isključena, posao je neuspio, pažnja kaže da servis nije izložen. */
    @Test
    void routeNotEnabledWhenPostInstallFails() {
        List<Boolean> routedDuringPost = new ArrayList<>();
        n2.when(c -> c.contains(" exec -T "), () -> {
            routedDuringPost.add(routed("demo.test.local"));
            return new ExecResult(1, "", "boom");
        });
        ServiceCreation c = creation();
        ServiceCreation.Created r = c.create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        Job job = finished(r.jobId());

        assertEquals(Job.FAILED, job.status(), job.snapshot().toString());
        assertEquals(List.of(false), routedDuringPost);
        assertFalse(routed("demo.test.local"));
        assertNull(ClusterState.load(remote()).services().get("demo").domain());
        List<Attention> a = pending.issues("demo");
        assertEquals(1, a.size(), a.toString());
        assertEquals(PostInstallPending.KIND, a.get(0).kind());
        assertTrue(a.get(0).message().contains("demo.test.local"), a.get(0).message());
        // prvi backup ipak ide: podaci su na nodeu
        assertEquals(List.of("demo|ana"), backups);
    }

    /** postInstall uspije: tek tada ruta (domena u gitu i Caddyfileu), pa HTTPS i prvi backup. */
    @Test
    void routeEnabledAfterPostInstallSucceeds() {
        List<Boolean> routedDuringPost = new ArrayList<>();
        n2.when(c -> c.contains(" exec -T "), () -> {
            routedDuringPost.add(routed("demo.test.local"));
            return new ExecResult(0, "", "");
        });
        ServiceCreation.Created r = creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        Job job = finished(r.jobId());

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertEquals(List.of(false), routedDuringPost);
        assertTrue(routed("demo.test.local"));
        ServiceSpec spec = ClusterState.load(remote()).services().get("demo");
        assertEquals("demo.test.local", spec.domain());
        assertEquals(new ServiceSpec.Expose("app", 3000), spec.expose());
        assertEquals(List.of("postInstall", "Ruta", "HTTPS", "Backup"),
                job.snapshot().steps().stream().map(Job.StepView::name).toList());
        assertTrue(pending.issues("demo").isEmpty());
    }

    /** Ponovljeni postInstall nakon neuspjeha: uspjeh uključuje rutu i skida pažnju. */
    @Test
    void rerunPostInstallEnablesRoute() {
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        n2.when(c -> c.contains(" exec -T "), () -> fail.get() ? new ExecResult(1, "", "boom")
                : new ExecResult(0, "", ""));
        ServiceCreation c = creation();
        ServiceCreation.Created r = c.create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        assertEquals(Job.FAILED, finished(r.jobId()).status());

        fail.set(false);
        Job job = finished(c.rerunPostInstall("demo", "ana"));
        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertTrue(routed("demo.test.local"));
        assertTrue(pending.issues("demo").isEmpty());
        assertThrows(ValidationException.class, () -> c.rerunPostInstall("demo", "ana"));
    }

    /** Stvaranje bez zadržane rute briše stari red istog imena. */
    @Test
    void createWithoutHoldClearsStalePendingRow() {
        pending.put("plain", "demo", "stari.test.local", new ServiceSpec.Expose("app", 3000));
        creation().create(own("plain"), "ana");
        assertTrue(pending.get("plain").isEmpty());
    }

    /** Domena postavljena u Postavkama: ponovni postInstall se odbija i red nestaje. */
    @Test
    void rerunRefusedWhenDomainAlreadySet() {
        n2.when(c -> c.contains(" exec -T "), () -> new ExecResult(1, "", "boom"));
        ServiceCreation c = creation();
        ServiceCreation.Created r = c.create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        finished(r.jobId());
        changes().save("demo", new ServiceSettings.Request("rucno.test.local", new ServiceSpec.Expose("app", 3000),
                null, store.head()), "ana");

        ValidationException e = assertThrows(ValidationException.class, () -> c.rerunPostInstall("demo", "ana"));
        assertEquals("POST_INSTALL_NOT_PENDING", e.violations().get(0).code());
        assertTrue(pending.get("demo").isEmpty());
    }

    /** Dva ponovna pokretanja istog servisa ne idu istodobno (postInstall često nije idempotentan). */
    @Test
    void concurrentRerunRefused() throws Exception {
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        n2.when(c -> c.contains(" exec -T "), () -> {
            if (fail.get()) return new ExecResult(1, "", "boom");
            try {
                gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ie) {
                throw new IllegalStateException(ie);
            }
            return new ExecResult(0, "", "");
        });
        ServiceCreation c = creation();
        ServiceCreation.Created r = c.create(
                withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false), "ana");
        finished(r.jobId());
        fail.set(false);
        String first = c.rerunPostInstall("demo", "ana");
        ValidationException e = assertThrows(ValidationException.class, () -> c.rerunPostInstall("demo", "ana"));
        assertEquals("POST_INSTALL_RUNNING", e.violations().get(0).code());
        gate.countDown();
        assertEquals(Job.OK, finished(first).status());
    }

    /** Domena koja čeka postInstall rezervirana je i za Postavke drugog servisa; greška imenuje servis. */
    @Test
    void waitingDomainReservedForSettings() {
        n2.when(c -> c.contains(" exec -T "), () -> new ExecResult(1, "", "boom"));
        ServiceCreation c = creation();
        finished(c.create(withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false),
                "ana").jobId());
        c.create(own("other"), "ana");

        ValidationException e = assertThrows(ValidationException.class, () -> changes().save("other",
                new ServiceSettings.Request("demo.test.local", new ServiceSpec.Expose("app", 3000), null,
                        store.head()), "ana"));
        assertEquals("DOMAIN_DUPLICATE", e.violations().get(0).code());
        assertTrue(e.violations().get(0).message().contains("demo"), e.violations().get(0).message());
    }

    /** Pregled sa zadržanom rutom: Caddy diff bez rute, upozorenje i koraci redom posla. */
    @Test
    void previewWithHeldRouteShowsNoRouteAndWarns() {
        ServiceCreation.Preview p = creation().preview(template("demo", "n2", "demo.test.local", true));
        assertFalse(p.caddyDiff().contains("demo.test.local"), p.caddyDiff());
        assertTrue(p.warnings().stream().anyMatch(w -> w.code().equals("ROUTE_AFTER_POST_INSTALL") && !w.blocking()),
                p.warnings().toString());
        List<String> steps = p.installSteps();
        int post = indexOfContaining(steps, "postInstall");
        int https = indexOfContaining(steps, "https://demo.test.local");
        assertTrue(post >= 0 && https > post, steps.toString());
    }

    /** Neuspio zapis reda: stvaranje se odbija prije commita, servis ne ostaje tiho neizložen. */
    @Test
    void pendingWriteFailureRefusesCreate() throws Exception {
        try (var conn = ds.getConnection(); var st = conn.createStatement()) {
            st.execute("CREATE TRIGGER no_pending BEFORE INSERT ON post_install_pending BEGIN"
                    + " SELECT RAISE(ABORT, 'zapis odbijen'); END");
        }
        String head = store.head();
        assertThrows(RuntimeException.class, () -> creation().create(
                withHead(template("demo", "n2", "demo.test.local", true), head, true, false), "ana"));
        assertNull(ClusterState.load(remote()).services().get("demo"));
    }

    /** Dva predloška s istom domenom bez pregleda: drugi se odbija prije commita (domena čeka postInstall). */
    @Test
    void heldCreateRefusesDomainWaitingForOtherService() {
        n2.when(c -> c.contains(" exec -T "), () -> new ExecResult(1, "", "boom"));
        ServiceCreation c = creation();
        finished(c.create(withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false),
                "ana").jobId());
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> c.create(
                withHead(template("demo2", "n2", "demo.test.local", true), head, true, false), "ana"));
        assertEquals("DOMAIN_DUPLICATE", e.violations().get(0).code());
        assertTrue(e.violations().get(0).message().contains("demo"), e.violations().get(0).message());
        assertNull(ClusterState.load(remote()).services().get("demo2"));
        assertTrue(pending.get("demo2").isEmpty());
    }

    /** Predložak sa zadržanom rutom na domeni koju u gitu već ima drugi servis: odbija se prije commita. */
    @Test
    void heldCreateRefusesDomainOwnedInGit() {
        ServiceCreation c = creation();
        c.create(new ServiceCreation.Request(null, TEMPLATE_COMPOSE, List.of(new EnvEntry("POSTGRES_PASSWORD", "x",
                true)), "own", "n2", "demo.test.local", new ServiceSpec.Expose("app", 3000), false, "m", true,
                store.head()), "ana");
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class, () -> c.create(
                withHead(template("demo", "n2", "demo.test.local", true), head, true, false), "ana"));
        assertEquals("DOMAIN_DUPLICATE", e.violations().get(0).code());
        assertNull(ClusterState.load(remote()).services().get("demo"));
        assertTrue(pending.get("demo").isEmpty());
    }

    /** Predložak uklonjen iz kataloga nakon stvaranja: ponovni postInstall daje jasan 422. */
    @Test
    void rerunRefusedWhenTemplateGone() throws Exception {
        n2.when(c -> c.contains(" exec -T "), () -> new ExecResult(1, "", "boom"));
        ServiceCreation c = creation();
        finished(c.create(withHead(template("demo", "n2", "demo.test.local", true), store.head(), true, false),
                "ana").jobId());
        pending.put("demo", "nestao", "demo.test.local", new ServiceSpec.Expose("app", 3000));

        ValidationException e = assertThrows(ValidationException.class, () -> c.rerunPostInstall("demo", "ana"));
        assertEquals("POST_INSTALL_TEMPLATE_GONE", e.violations().get(0).code());
    }

    /** Vlastiti compose bez izlaganja, s primjenom. */
    private ServiceCreation.Request own(String name) {
        return new ServiceCreation.Request(null, TEMPLATE_COMPOSE, List.of(new EnvEntry("POSTGRES_PASSWORD", "x",
                true)), name, "n2", null, null, false, "m", true, store.head());
    }

    private static int indexOfContaining(List<String> l, String s) {
        for (int i = 0; i < l.size(); i++) if (l.get(i).contains(s)) return i;
        return -1;
    }

    private ServiceSettings changes() {
        return new ServiceSettings(store, lastChanges);
    }

    /** Commits and pushes files through an independent clone. */
    private String remoteCommit(Map<String, String> files) throws Exception {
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
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            String id = g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call().name();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return id;
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check-" + clones.incrementAndGet()), remoteUrl, null);
    }
}
