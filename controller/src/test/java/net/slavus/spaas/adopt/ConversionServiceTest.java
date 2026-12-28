package net.slavus.spaas.adopt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.revwalk.RevCommit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConversionServiceTest {

    static final String ORIGINAL = "docker compose --project-directory /opt/app -p myapp"
            + " -f /opt/app/compose.yml -f /opt/app/compose.override.yml";

    /**
     * Izlaz {@code docker compose config --no-interpolate} (Docker 29): duga sintaksa volumena, portovi bez
     * varijabli u dugoj, a s varijablama u kratkoj sintaksi; reference {@code ${VAR}} ostaju.
     */
    static final String MERGED = """
            name: myapp
            services:
              db:
                environment:
                  POSTGRES_PASSWORD: ${PG_PASS}
                image: postgres:16.6
                networks:
                  default: null
                ports:
                  - ${DB_PORT:-5432}:5432
                volumes:
                  - type: volume
                    source: pg
                    target: /var/lib/postgresql/data
                    volume: {}
              web:
                command: redis-server --requirepass ${REDIS_PASSWORD}
                container_name: myapp-web
                image: nginx:1.27
                networks:
                  default: null
                ports:
                  - mode: ingress
                    target: 80
                    published: "8080"
                    protocol: tcp
                volumes:
                  - type: volume
                    source: data
                    target: /var/lib/web
                    volume: {}
                  - type: bind
                    source: /opt/app/html
                    target: /usr/share/nginx/html
                    read_only: true
                    bind: {}
            networks:
              default:
                name: myapp_default
            volumes:
              data:
                name: myapp_data
              pg:
                name: realpg
            """;

    static final String PS = """
            {"Service":"web","State":"running","Health":""}
            {"Service":"db","State":"running","Health":""}
            """;

    static final String BASE = "/services";
    static final String ADOPTED_ENV = "APP_KEY=abcdefgh\nPG_PASS=tajna123\nREDIS_PASSWORD=r3dispass\n";

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor node;
    JobService jobs;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    String curlCode = "200";
    String merged = MERGED;

    @BeforeEach
    void setUp() throws Exception {
        applyState = new ApplyState(TestDb.create(tmp.resolve("t.db")));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        ServiceSpec app = new ServiceSpec("app", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/app", "myapp",
                        List.of("compose.yml", "compose.override.yml"), List.of()));
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("cluster.yml", bytes(cluster(true)));
        files.put("nodes/edge.yml", bytes("""
                name: edge
                address: 127.0.0.1
                hostKey: SHA256:x
                """));
        files.put("cluster/recipients.txt", bytes(age.recipient() + "\n"));
        files.put("caddy/Caddyfile", bytes("# spaas\n# --- ručno ---\nold.example.com {\n\trespond ok\n}\n"));
        files.put("services/app/app.yml", RepoYaml.write(app));
        files.put("services/app/source/compose.yml", bytes("services:\n  web:\n    image: nginx:1.27\n"));
        files.put("services/app/source/compose.override.yml", bytes("services: {}\n"));
        files.put("services/app/source/.env.age",
                crypto.encrypt(bytes(ADOPTED_ENV), List.of(age.recipient())));
        remoteCommit(files);
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        node = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> c.startsWith(ORIGINAL) && c.endsWith(" config --no-interpolate"),
                        () -> new ExecResult(0, merged, ""))
                .when(c -> c.contains("ps --format json"), () -> new ExecResult(0, PS, ""))
                .when(c -> c.startsWith("stat -c %s"), () -> new ExecResult(0, "1234\n", ""))
                .when(c -> c.startsWith("curl "), () -> new ExecResult(0, curlCode, ""));
        jobs = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        });
    }

    static String cluster(boolean takenOver) {
        return """
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                tlsMode: internal
                edgeNode: edge
                allowServicesOnEdge: true
                """ + (takenOver ? "caddy:\n  takenOver: true\n  dir: caddy\n" : "");
    }

    private ConversionService service() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ConversionService(store, n -> node, jobs, applyState, crypto, age::identity, deployer,
                new CaddyApplier(), 2, Duration.ZERO);
    }

    private ConversionPlan plan() {
        return service().plan("app", "app.test.local", "web", 80);
    }

    private Job.Snapshot runJob(ConversionPlan p) {
        ConversionService s = service();
        String id = jobs.start("Usklađivanje", "ana", job -> s.run(p, "ana", job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        return job.snapshot();
    }

    private void remoteCommit(Map<String, byte[]> files) throws Exception {
        Path dir = tmp.resolve("other");
        boolean fresh = !Files.exists(dir);
        if (fresh) {
            Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        }
        try (Git g = Git.open(dir.toFile())) {
            if (fresh) {
                g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent());
                Files.write(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
    }

    private JGitStore remote() {
        return new JGitStore(tmp.resolve("check" + System.nanoTime()), remoteUrl, null);
    }

    private List<String> remoteMessages() throws Exception {
        Path dir = tmp.resolve("log" + System.nanoTime());
        List<String> out = new ArrayList<>();
        try (Git g = Git.cloneRepository().setURI(remoteUrl).setDirectory(dir.toFile()).call()) {
            for (RevCommit c : g.log().call()) {
                out.add(c.getShortMessage());
            }
        }
        return out;
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static int indexOf(List<String> cmds, String fragment) {
        for (int i = 0; i < cmds.size(); i++) {
            if (cmds.get(i).contains(fragment)) return i;
        }
        return -1;
    }

    private static int lastIndexOf(List<String> cmds, String fragment) {
        for (int i = cmds.size() - 1; i >= 0; i--) {
            if (cmds.get(i).contains(fragment)) return i;
        }
        return -1;
    }

    private List<RecordingExecutor.Event> composeWrites() {
        return node.writes().stream().filter(w -> w.path().equals(BASE + "/app/compose.yml")).toList();
    }

    @Test
    void planUsesMergedConfigAndListsVolumeMoves() {
        ConversionPlan p = plan();

        assertEquals(List.of(ORIGINAL + " config --no-interpolate",
                "for p in /opt/app/html; do [ -f \"$p\" ] && echo \"$p\"; done; true"), node.commands(),
                "plan samo čita spojeni compose i vrstu bind izvora");
        assertTrue(node.writes().isEmpty());
        assertEquals("app", p.service());
        assertEquals("app.test.local", p.domain());
        assertEquals(List.of("vol:realpg -> _data/db", "vol:myapp_data -> _data/web",
                "bind:/opt/app/html -> _data/web-2"), p.volumeMoves());
        assertEquals(List.of("8080:80"), p.originalPorts());
        assertEquals(new ServiceSpec.Expose("web", 80), p.expose());

        ComposeFile f = ComposeFile.parse(p.newCompose());
        assertEquals(List.of(), f.ports("web"));
        assertEquals(List.of("./_data/web:/var/lib/web", "./_data/web-2:/usr/share/nginx/html:ro"), f.volumes("web"));
        assertEquals(List.of("./_data/db:/var/lib/postgresql/data"), f.volumes("db"));
        assertEquals(List.of("internal", "edge"), f.networks("web"));
        assertEquals(List.of("internal"), f.networks("db"));
        String text = str(p.newCompose());
        assertFalse(text.contains("tajna123") || text.contains("r3dispass"), "tajne idu samo u .env: " + text);
        assertTrue(text.contains("--requirepass ${REDIS_PASSWORD}"), "referenca ostaje: " + text);
        assertFalse(text.contains("name: myapp"), text);
        // .env: izvorni .env uz varijable iz environment blokova (reference razriješene iz izvornog .env)
        assertEquals("abcdefgh", value(p.env(), "APP_KEY"));
        assertEquals("r3dispass", value(p.env(), "REDIS_PASSWORD"));
        assertEquals("tajna123", value(p.env(), "POSTGRES_PASSWORD"));
        // portovi neizloženih kontejnera nestaju u koraku 5
        assertTrue(p.notes().stream().anyMatch(n -> n.contains("db") && n.contains("${DB_PORT:-5432}:5432")),
                p.notes().toString());
    }

    private static String value(EnvFile env, String key) {
        return env.entries().stream().filter(e -> key.equals(e.key())).map(e -> e.value()).findFirst().orElse(null);
    }

    /**
     * Stvarni izlaz {@code docker compose config} za {@code ./Caddyfile:/etc/caddy/Caddyfile:ro} i direktorij s
     * točkom u imenu: izvor je apsolutan, a datoteka bez nastavka ili direktorij s "nastavkom" ne može se
     * prepoznati po imenu, pa plan pita node koji su izvori datoteke.
     */
    @Test
    void bindSourceKindComesFromNodeNotFromName() {
        merged = MERGED.replace("        bind: {}\nnetworks:", """
                        bind: {}
                      - bind:
                          create_host_path: true
                        read_only: true
                        source: /opt/app/Caddyfile
                        target: /etc/caddy/Caddyfile
                        type: bind
                      - bind:
                          create_host_path: true
                        source: /opt/app/conf.v2
                        target: /etc/app
                        type: bind
                networks:""");
        node.when(c -> c.contains("[ -f "), () -> new ExecResult(0, "/opt/app/Caddyfile\n", ""));

        ConversionPlan p = plan();

        assertTrue(p.volumeMoves().contains("bind:/opt/app/Caddyfile -> _data/web-3/Caddyfile"),
                p.volumeMoves().toString());
        assertTrue(p.volumeMoves().contains("bind:/opt/app/conf.v2 -> _data/web-4"), p.volumeMoves().toString());
        assertTrue(p.volumeMoves().contains("bind:/opt/app/html -> _data/web-2"), p.volumeMoves().toString());
        assertEquals(List.of("./_data/web:/var/lib/web", "./_data/web-2:/usr/share/nginx/html:ro",
                "./_data/web-3/Caddyfile:/etc/caddy/Caddyfile:ro", "./_data/web-4:/etc/app"),
                ComposeFile.parse(p.newCompose()).volumes("web"));
        assertTrue(node.writes().isEmpty(), "plan samo čita");
    }

    @Test
    void requiresCaddyTakenOver() throws Exception {
        remoteCommit(Map.of("cluster.yml", bytes(cluster(false))));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class, this::plan);
        assertEquals("CADDY_NOT_TAKEN_OVER", e.violations().get(0).code());
        assertTrue(node.commands().isEmpty(), "bez preuzetog Caddyja ništa se ne izvodi na nodeu");
    }

    @Test
    void unparsableManualPartRefusesPlanInsteadOfKeepingManualSite() throws Exception {
        // ručna stranica domene ostala bi uz generiranu rutu: plan se odbija, ništa se ne preskače tiho
        remoteCommit(Map.of("caddy/Caddyfile", bytes("# spaas\n# --- ručno ---\napp.test.local {\n\trespond ok\n")));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class, this::plan);
        assertEquals("CADDYFILE_MANUAL_INVALID", e.violations().get(0).code());
        assertTrue(e.getMessage().contains("nije zatvoren"), e.getMessage());
    }

    @Test
    void reservedNameIsNotConverted() throws Exception {
        ServiceSpec spaas = new ServiceSpec("spaas", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/app", "myapp",
                        List.of("compose.yml"), List.of()));
        remoteCommit(Map.of("services/spaas/app.yml", RepoYaml.write(spaas)));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class,
                () -> service().plan("spaas", "app.test.local", "web", 80));
        assertEquals("SERVICE_NAME_RESERVED", e.violations().get(0).code());
    }

    @Test
    void requiresUnmanagedService() throws Exception {
        ServiceSpec managed = new ServiceSpec("app", "edge", null, null, null, null, null, null);
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(managed)));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class, this::plan);
        assertEquals("SERVICE_NOT_UNMANAGED", e.violations().get(0).code());
    }

    @Test
    void conversionFinishGeneratesResticPasswordOnlyIfMissing() throws Exception {
        Job.Snapshot snap = runJob(plan());

        assertEquals(Job.OK, snap.status(), snap.log());
        JGitStore r = remote();
        byte[] cipher = r.read("secrets/restic/app.age").orElseThrow();
        assertEquals(43, crypto.decrypt(cipher, age.identity()).length);
        assertTrue(r.log(1, null).get(0).paths().contains("secrets/restic/app.age"));
        assertEquals("app: usklađen", r.log(1, null).get(0).message());
        assertFalse(r.log(2, null).get(1).paths().contains("secrets/restic/app.age"));
    }

    @Test
    void successEndsManagedWithoutPorts() throws Exception {
        ConversionPlan p = plan();
        node.events().clear();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.OK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int backup = indexOf(cmds, "tar -C /v -czf /b/realpg.tgz");
        int bindBackup = indexOf(cmds, "tar -C /opt/app/html -czf /backups/adopt/app/");
        int stop = indexOf(cmds, ORIGINAL + " stop");
        int copy = indexOf(cmds, "-v realpg:/from:ro -v /services/app/_data/db:/to alpine:3.20 cp -a /from/. /to/");
        int bindCopy = indexOf(cmds, "-v /opt/app/html:/from:ro -v /services/app/_data/web-2:/to alpine:3.20 cp -a");
        int up = indexOf(cmds, "--project-name app up -d --remove-orphans");
        int reload = indexOf(cmds, "caddy reload");
        int curl = indexOf(cmds, "curl ");
        int up2 = lastIndexOf(cmds, "--project-name app up -d --remove-orphans");
        int validate = indexOf(cmds, "exec -T caddy caddy validate --config /etc/caddy/Caddyfile --adapter");
        int curl2 = lastIndexOf(cmds, "curl ");
        assertTrue(backup >= 0 && bindBackup >= 0, cmds.toString());
        // kopija nakon zaustavljanja (dosljedni podaci), prije kopiranja
        assertTrue(stop < backup && stop < bindBackup, cmds.toString());
        assertTrue(backup < copy && bindBackup < bindCopy, cmds.toString());
        assertTrue(copy < up && up < reload && reload < curl, cmds.toString());
        assertTrue(curl < up2 && up2 < validate && validate < curl2, cmds.toString());
        assertTrue(cmds.get(curl).contains("--resolve app.test.local:443:127.0.0.1"), cmds.get(curl));
        assertTrue(lastIndexOf(cmds, "caddy reload") > curl2, "korak 9 primjenjuje Caddy: " + cmds);

        // manifest sigurnosne kopije
        RecordingExecutor.Event manifest = node.writes().stream()
                .filter(w -> w.path().startsWith("/backups/adopt/app/") && w.path().endsWith("/manifest.txt"))
                .findFirst().orElseThrow();
        assertTrue(str(manifest.content()).contains("realpg.tgz vol:realpg 1234"), str(manifest.content()));

        // prvi compose ima izvorne portove, zadnji nema
        List<RecordingExecutor.Event> composes = composeWrites();
        assertEquals(2, composes.size());
        assertEquals(List.of("8080:80"), ComposeFile.parse(composes.get(0).content()).ports("web"));
        assertEquals(List.of(), ComposeFile.parse(composes.get(1).content()).ports("web"));
        assertFalse(str(composes.get(1).content()).contains("ports"));

        JGitStore r = remote();
        ServiceSpec spec = RepoYaml.read(r.read("services/app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(ServiceSpec.Adoption.State.MANAGED, spec.adoption().state());
        assertEquals("/opt/app", spec.adoption().sourceDir());
        assertEquals(List.of("8080:80"), spec.adoption().originalPorts());
        assertEquals("app.test.local", spec.domain());
        assertEquals(new ServiceSpec.Expose("web", 80), spec.expose());
        assertFalse(str(r.read("services/app/compose.yml").orElseThrow()).contains("ports"));
        String caddyfile = str(r.read("caddy/Caddyfile").orElseThrow());
        assertTrue(caddyfile.contains("@app host app.test.local"), caddyfile);
        assertTrue(caddyfile.contains("reverse_proxy app-web-1:80"), caddyfile);
        assertTrue(caddyfile.contains("old.example.com {"), "ručni dio ostaje");
        EnvFile env = EnvFile.parse(crypto.decrypt(r.read("services/app/.env.age").orElseThrow(), age.identity()));
        assertEquals("abcdefgh", value(env, "APP_KEY"));
        String committed = str(r.read("services/app/compose.yml").orElseThrow());
        assertTrue(committed.contains("--requirepass ${REDIS_PASSWORD}"), committed);
        assertFalse(committed.contains("r3dispass"), committed);
        assertEquals(Map.of("app.test.local", "app"), applyState.domainOwners());
        List<String> messages = remoteMessages();
        assertEquals("app: usklađen", messages.get(0));
        assertEquals("app: usklađivanje u tijeku", messages.get(1));
    }

    @Test
    void failureAfterMoveRollsBackToOriginalProject() throws Exception {
        ConversionPlan p = plan();
        node.events().clear();
        curlCode = "000";
        node.when(c -> c.equals("test -e /services/app/.env"), () -> new ExecResult(1, "", ""));

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int curl = indexOf(cmds, "curl ");
        int down = indexOf(cmds, "docker compose -p app down");
        int up = indexOf(cmds, ORIGINAL + " up -d");
        assertTrue(curl >= 0 && curl < down && down < up, cmds.toString());
        assertFalse(cmds.get(down).contains("-v"), "povratak ne briše volumene");
        assertEquals(-1, indexOf(cmds, "docker network rm"), "projekt myapp != servis app: mreža app_internal ne postoji");
        // .env s tajnama koji je zapisao ovaj posao ne ostaje na nodeu
        assertTrue(indexOf(cmds, "rm -f /services/app/.env") > down, cmds.toString());
        // nakon povratka Caddy dobiva Caddyfile bez rute
        int lastReload = lastIndexOf(cmds, "caddy reload");
        assertTrue(lastReload > down, cmds.toString());
        RecordingExecutor.Event lastCaddyfile = node.writes().stream()
                .filter(w -> w.path().equals(BASE + "/caddy/conf/Caddyfile.new")).reduce((a, b) -> b).orElseThrow();
        assertFalse(str(lastCaddyfile.content()).contains("app.test.local"), str(lastCaddyfile.content()));

        JGitStore r = remote();
        ServiceSpec spec = RepoYaml.read(r.read("services/app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, spec.adoption().state());
        assertEquals("myapp", spec.adoption().project());
        assertTrue(r.read("services/app/compose.yml").isEmpty(), "compose.yml upravljanog servisa uklonjen");
        assertFalse(str(r.read("caddy/Caddyfile").orElseThrow()).contains("app.test.local"));
        assertEquals("app: usklađivanje vraćeno", remoteMessages().get(0));
        assertTrue(applyState.domainOwners().isEmpty(), applyState.domainOwners().toString());
    }

    private void originalContainers() {
        node.when(c -> c.startsWith(ORIGINAL + " ps -a -q"), () -> new ExecResult(0, "aaa\nbbb\n", ""));
        node.when(c -> c.startsWith("docker inspect -f") && c.contains("RestartPolicy"),
                () -> new ExecResult(0, "/myapp-web always\n/myapp-db-1 unless-stopped\n", ""));
    }

    @Test
    void stoppedOriginalDoesNotRestartAfterRebootAndRollbackRestoresPolicy() throws Exception {
        originalContainers();
        ConversionPlan p = plan();
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int inspect = indexOf(cmds, "docker inspect -f '{{.Name}} {{.HostConfig.RestartPolicy.Name}}' aaa bbb");
        int stop = indexOf(cmds, ORIGINAL + " stop");
        int disable = indexOf(cmds, "docker update --restart=no myapp-web myapp-db-1");
        int up = indexOf(cmds, ORIGINAL + " up -d");
        int always = indexOf(cmds, "docker update --restart=always myapp-web");
        int unless = indexOf(cmds, "docker update --restart=unless-stopped myapp-db-1");
        assertTrue(inspect >= 0 && inspect < stop && stop < disable, cmds.toString());
        assertTrue(up > disable && always > up && unless > up, cmds.toString());
        // zapis za prekid nakon pada kontrolera
        RecordingExecutor.Event saved = node.writes().stream()
                .filter(w -> w.path().endsWith("/restart-policies")).findFirst().orElseThrow();
        assertTrue(saved.path().startsWith("/backups/adopt/app/"), saved.path());
        assertEquals("myapp-web always\nmyapp-db-1 unless-stopped\n", str(saved.content()));
    }

    @Test
    void successKeepsOriginalRestartDisabled() {
        originalContainers();
        ConversionPlan p = plan();
        node.events().clear();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.OK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        assertTrue(indexOf(cmds, "docker update --restart=no myapp-web myapp-db-1") > indexOf(cmds, " stop"),
                cmds.toString());
        assertEquals(-1, indexOf(cmds, "--restart=always"), cmds.toString());
    }

    @Test
    void failureBeforeCommitRestartsOriginalWithoutGitChanges() throws Exception {
        ConversionPlan p = plan();
        node.events().clear();
        node.when(c -> c.contains("cp -a /from/. /to/"), () -> new ExecResult(1, "", "disk pun"));
        String head = remote().head();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        assertTrue(indexOf(cmds, ORIGINAL + " up -d") > indexOf(cmds, "cp -a"), cmds.toString());
        assertEquals(-1, indexOf(cmds, "caddy reload"), "Caddy se ne dira prije koraka 6");
        assertEquals(-1, indexOf(cmds, "docker compose -p app down"), "ovaj posao nije pokrenuo projekt app");
        assertEquals(head, remote().head(), "git nepromijenjen");
    }

    @Test
    void backupFailureRestartsOriginalAndChangesNothingElse() throws Exception {
        ConversionPlan p = plan();
        node.events().clear();
        node.when(c -> c.contains("tar -C"), () -> new ExecResult(1, "", "nema mjesta"));
        String head = remote().head();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int stop = indexOf(cmds, ORIGINAL + " stop");
        int tar = indexOf(cmds, "tar -C");
        assertTrue(stop >= 0 && tar > stop && indexOf(cmds, ORIGINAL + " up -d") > tar, cmds.toString());
        assertEquals(-1, indexOf(cmds, "cp -a"), "bez kopije nema kopiranja: " + cmds);
        assertEquals(-1, indexOf(cmds, "docker compose -p app down"), cmds.toString());
        assertEquals(-1, indexOf(cmds, "caddy reload"), cmds.toString());
        assertEquals(head, remote().head());
    }

    @Test
    void literalSecretInComposeIsRefused() {
        merged = MERGED.replace("--requirepass ${REDIS_PASSWORD}", "--requirepass r3dispass");

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals("SECRET_IN_COMPOSE", e.violations().get(0).code());
        assertTrue(e.getMessage().contains("REDIS_PASSWORD"), e.getMessage());
        assertFalse(e.getMessage().contains("r3dispass"), "poruka ne smije sadržavati vrijednost");
    }

    @Test
    void nonSecretValueInComposeIsNotRefused() {
        merged = MERGED.replace("      POSTGRES_PASSWORD: ${PG_PASS}\n",
                "      POSTGRES_PASSWORD: ${PG_PASS}\n      POSTGRES_USER: postgres\n")
                .replace("image: postgres:16.6", "image: postgres:16");

        ConversionPlan p = plan();

        assertEquals("postgres", value(p.env(), "POSTGRES_USER"));
        assertTrue(str(p.newCompose()).contains("image: postgres:16"), str(p.newCompose()));
    }

    /**
     * Stvarni {@code docker compose config --no-interpolate} (Compose 5.6) ne ubacuje sadržaj {@code env_file} u
     * {@code environment}, nego ostavlja putanje; uvoz ih uklanja, pa se varijable spajaju u upravljani .env.
     */
    @Test
    void envFileContentsAreMergedIntoManagedEnv() {
        merged = MERGED.replace("    command: redis-server --requirepass ${REDIS_PASSWORD}\n", """
                    command: redis-server --requirepass ${REDIS_PASSWORD}
                    env_file:
                      - path: /opt/app/app.env
                        required: true
                      - path: /opt/app/optional.env
                        required: false
                """);
        node.seed("/opt/app/app.env", bytes("# app\nFOO=bar\nexport API_TOKEN=tok123456\nPG_PASS=iz-env-filea\n"));

        ConversionPlan p = plan();

        assertEquals("bar", value(p.env(), "FOO"));
        assertEquals("tok123456", value(p.env(), "API_TOKEN"));
        // environment blok ima prednost pred env_file (kao u composeu)
        assertEquals("tajna123", value(p.env(), "POSTGRES_PASSWORD"));
        String notes = String.join("\n", p.notes());
        assertTrue(notes.contains("/opt/app/app.env") && notes.contains("FOO") && notes.contains("API_TOKEN"), notes);
        assertFalse(notes.contains("tok123456"), notes);
        assertEquals(List.of(".env"), ComposeFile.parse(p.newCompose()).envFiles("web"));
    }

    @Test
    void hostSystemPathMountsAreRefused() {
        merged = MERGED.replace("        bind: {}\nnetworks:", """
                        bind: {}
                      - type: bind
                        source: /var/run/docker.sock
                        target: /var/run/docker.sock
                      - type: bind
                        source: /etc/ssl/certs
                        target: /certs
                        read_only: true
                networks:""");

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals(List.of("HOST_PATH_MOUNT", "HOST_PATH_MOUNT"),
                e.violations().stream().map(v -> v.code()).toList());
        assertTrue(e.getMessage().contains("/var/run/docker.sock") && e.getMessage().contains("/etc/ssl/certs"),
                e.getMessage());
        assertTrue(node.writes().isEmpty());
    }

    @Test
    void readOnlyTimezoneBindsStayUnchangedWithoutCopy() {
        merged = MERGED.replace("        bind: {}\nnetworks:", """
                        bind: {}
                      - type: bind
                        source: /etc/localtime
                        target: /etc/localtime
                        read_only: true
                      - type: bind
                        source: /etc/timezone
                        target: /etc/timezone
                        read_only: true
                networks:""");

        ConversionPlan p = plan();

        List<String> vols = ComposeFile.parse(p.newCompose()).volumes("web");
        assertTrue(vols.contains("/etc/localtime:/etc/localtime:ro") && vols.contains("/etc/timezone:/etc/timezone:ro"),
                vols.toString());
        assertTrue(p.volumeMoves().stream().noneMatch(m -> m.contains("/etc/")), p.volumeMoves().toString());
        node.events().clear();

        assertEquals(Job.OK, runJob(p).status());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("/etc/localtime") || c.contains("/etc/timezone")),
                "bez kopije i sigurnosne kopije: " + node.commands());
    }

    @Test
    void writableTimezoneBindIsStillRefused() {
        merged = MERGED.replace("        bind: {}\nnetworks:", """
                        bind: {}
                      - type: bind
                        source: /etc/localtime
                        target: /etc/localtime
                networks:""");

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals("HOST_PATH_MOUNT", e.violations().get(0).code());
        assertTrue(e.getMessage().contains("/etc/localtime"), e.getMessage());
    }

    @Test
    void ordinaryBindsAreNotHostSystemPaths() {
        for (String ok : List.of("/opt/etc/x", "/srv/proc", "/etcetera", "/home/u/sys")) {
            assertFalse(ConversionService.isHostSystemPath(ok), ok);
        }
        for (String bad : List.of("/", "/etc", "/etc/localtime", "/proc/1", "/sys", "/var/run/docker.sock",
                "/run/docker.sock", "/etc/")) {
            assertTrue(ConversionService.isHostSystemPath(bad), bad);
        }
    }

    @Test
    void interpolationFollowsComposeRules() {
        EnvFile src = new EnvFile(List.of()).with("SET", "v").with("EMPTY", "");
        List<String> notes = new ArrayList<>();

        assertEquals("alt", ConversionService.interpolate("${SET:+alt}", src, "K", notes));
        assertEquals("", ConversionService.interpolate("${EMPTY:+alt}", src, "K", notes));
        assertEquals("alt", ConversionService.interpolate("${EMPTY+alt}", src, "K", notes));
        assertEquals("", ConversionService.interpolate("${NONE+alt}", src, "K", notes));
        assertEquals("v", ConversionService.interpolate("${SET:?mora}", src, "K", notes));
        assertEquals("", ConversionService.interpolate("${EMPTY?mora}", src, "K", notes));
        assertEquals("x-v-y", ConversionService.interpolate("x-${NONE:-${SET}}-y", src, "K", notes));
        assertEquals("$SET", ConversionService.interpolate("$$SET", src, "K", notes));
        assertTrue(notes.isEmpty(), notes.toString());

        ValidationException e = assertThrows(ValidationException.class,
                () -> ConversionService.interpolate("${EMPTY:?treba lozinka}", src, "DB_PASS", notes));
        assertEquals("ENV_REQUIRED_MISSING", e.violations().get(0).code());
        assertTrue(e.getMessage().contains("EMPTY") && e.getMessage().contains("DB_PASS"), e.getMessage());
        assertThrows(ValidationException.class, () -> ConversionService.interpolate("${NONE?x}", src, "K", notes));
    }

    @Test
    void projectNamedLikeServiceIsAllowed() throws Exception {
        ServiceSpec same = new ServiceSpec("app", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/app", "app",
                        List.of("compose.yml"), List.of()));
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(same)));
        store.fetchAndFastForward();
        node.when(c -> c.equals("docker compose --project-directory /opt/app -p app -f /opt/app/compose.yml"
                + " config --no-interpolate"), () -> new ExecResult(0, MERGED, ""));

        ConversionPlan p = plan();

        // imena kontejnera <projekt>-<servis>-1 ostaju ista, pa stare ručne rute i dalje rade
        assertEquals("app", p.service());
    }

    // ---- usklađivanje na mjestu: /services/demo je izvorni direktorij i direktorij servisa ----

    static final String DEMO_ORIGINAL = "docker compose --project-directory /services/demo -p demo"
            + " -f /services/demo/docker-compose.yml";

    static final String DEMO_MERGED = """
            name: demo
            services:
              db:
                environment:
                  POSTGRES_PASSWORD: ${PG_PASS}
                image: postgres:16.6
                volumes:
                  - type: bind
                    source: /services/demo/_data/db
                    target: /var/lib/postgresql/data
                    bind: {}
              web:
                image: nginx:1.27
                ports:
                  - mode: ingress
                    target: 80
                    published: "8080"
                    protocol: tcp
                volumes:
                  - type: bind
                    source: /services/demo/_data/html
                    target: /usr/share/nginx/html
                    read_only: true
                    bind: {}
                  - type: volume
                    source: cache
                    target: /cache
                    volume: {}
                  - type: bind
                    source: /services/demo/nginx.conf
                    target: /etc/nginx/nginx.conf
                    bind: {}
            volumes:
              cache:
                name: demo_cache
            """;

    /** Izlaz {@code compose config} izvornog projekta; test ga može promijeniti nakon plana. */
    private String demoMerged = DEMO_MERGED;

    private void inPlaceDemo() throws Exception {
        ServiceSpec demo = new ServiceSpec("demo", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/services/demo", "demo",
                        List.of("docker-compose.yml"), List.of()));
        remoteCommit(Map.of("services/demo/app.yml", RepoYaml.write(demo),
                "services/demo/source/docker-compose.yml", bytes("services: {}\n"),
                "services/demo/source/.env.age", crypto.encrypt(bytes("PG_PASS=tajna123\n"),
                        List.of(age.recipient()))));
        store.fetchAndFastForward();
        node.when(c -> c.equals(DEMO_ORIGINAL + " config --no-interpolate"), () -> new ExecResult(0, demoMerged, ""));
        // postojeći sadržaj _data: web-2 je zauzet korisnikovim direktorijem
        node.when(c -> c.startsWith("cd /services/demo/_data 2>/dev/null && for f in"),
                () -> new ExecResult(0, "db\nhtml\nweb-2\n", ""));
        node.when(c -> c.contains("[ -f "), () -> new ExecResult(0, "/services/demo/nginx.conf\n", ""));
        node.when(c -> c.startsWith("tar -tzf "), () -> new ExecResult(0, "./\n./docker-compose.yml\n./.env\n"
                + "./nginx.conf\n", ""));
    }

    @Test
    void inPlaceConversionKeepsDataDirAndWritesManagedFilesIntoSourceDir() throws Exception {
        inPlaceDemo();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);

        assertTrue(p.inPlace());
        // binds pod <izvor>/_data/X ostaju ./_data/X bez kopiranja; kopiraju se volumeni i ostali binds
        // novi direktoriji ne smiju pogoditi postojeće (web-2 je korisnikov)
        assertEquals(List.of("./_data/html:/usr/share/nginx/html:ro", "./_data/web:/cache",
                "./_data/web-3/nginx.conf:/etc/nginx/nginx.conf"), ComposeFile.parse(p.newCompose()).volumes("web"));
        assertEquals(List.of("./_data/db:/var/lib/postgresql/data"), ComposeFile.parse(p.newCompose()).volumes("db"));
        assertEquals(List.of("vol:demo_cache -> _data/web", "bind:/services/demo/nginx.conf -> _data/web-3/nginx.conf"),
                p.volumeMoves());
        assertTrue(p.notes().stream().anyMatch(n -> n.contains("docker-compose.yml") && n.contains("ostaje")),
                p.notes().toString());
        node.events().clear();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.OK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int stop = indexOf(cmds, DEMO_ORIGINAL + " stop");
        int source = indexOf(cmds, "tar -C /services/demo --exclude=./_data -czf /backups/adopt/demo/");
        int copy = indexOf(cmds, "-v demo_cache:/from:ro -v /services/demo/_data/web:/to");
        int up = indexOf(cmds, "--project-name demo up -d --remove-orphans");
        assertTrue(stop >= 0 && source > stop && copy > source && up > copy, cmds.toString());
        assertTrue(cmds.get(source).endsWith("/source.tgz ."), cmds.get(source));
        assertEquals(-1, indexOf(cmds, "/services/demo/_data/db:/from"), "podaci na mjestu se ne kopiraju: " + cmds);
        assertEquals(-1, indexOf(cmds, "/services/demo/_data/html:/from"), cmds.toString());
        assertTrue(node.writes().stream().anyMatch(w -> w.path().equals("/services/demo/compose.yml")));
        JGitStore r = remote();
        ServiceSpec spec = RepoYaml.read(r.read("services/demo/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(ServiceSpec.Adoption.State.MANAGED, spec.adoption().state());
        assertTrue(str(r.read("caddy/Caddyfile").orElseThrow()).contains("reverse_proxy demo-web-1:80"));
    }

    @Test
    void inPlaceRollbackRestoresSourceDirAndOriginalProject() throws Exception {
        inPlaceDemo();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int curl = indexOf(cmds, "curl ");
        int list = indexOf(cmds, "tar -tzf /backups/adopt/demo/");
        int rmCompose = indexOf(cmds, "rm -f /services/demo/compose.yml");
        int rmApp = indexOf(cmds, "rm -f /services/demo/app.yml");
        int extract = indexOf(cmds, "tar -xzf /backups/adopt/demo/");
        int up = indexOf(cmds, DEMO_ORIGINAL + " up -d");
        assertTrue(curl >= 0 && list > curl && rmCompose > list && rmApp > list, cmds.toString());
        assertTrue(extract > rmCompose && extract > rmApp && up > extract, cmds.toString());
        assertTrue(cmds.get(extract).endsWith("/source.tgz -C /services/demo"), cmds.get(extract));
        // projekt demo == servis demo: down bi obrisao kontejnere (i njihove anonimne volumene); izvorni up -d ih
        // ponovno stvara iz izvornih datoteka
        assertEquals(-1, indexOf(cmds, "docker compose -p demo down"), cmds.toString());
        assertTrue(snap.log().contains("bez down"), snap.log());
        // .env je postojao prije (u arhivi), pa se vraća iz arhive, a ne briše
        assertEquals(-1, indexOf(cmds, "rm -f /services/demo/.env"), cmds.toString());
        for (String c : cmds) {
            assertFalse(c.startsWith("rm ") && c.contains("_data"), "podaci se nikad ne brišu: " + c);
        }
        // mreža demo_internal koju je stvorilo upravljano pokretanje uklanja se tek nakon izvornog up -d
        int netRm = indexOf(cmds, "docker network rm demo_internal");
        assertTrue(netRm > up, cmds.toString());
    }

    @Test
    void inPlaceRollbackMovesCopiedDataToStaleSoRetryKeepsNames() throws Exception {
        inPlaceDemo();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int extract = indexOf(cmds, "tar -xzf /backups/adopt/demo/");
        int up = indexOf(cmds, DEMO_ORIGINAL + " up -d");
        // kopije ove pokušaja (web, web-3) odlaze u <bkp>/stale-<dir> prije izvornog up -d; korisnikovi i izvorni
        // direktoriji (db, html, web-2) se ne dira
        int web = indexOf(cmds, "[ -e /services/demo/_data/web ]");
        int web3 = indexOf(cmds, "[ -e /services/demo/_data/web-3 ]");
        assertTrue(web > extract && web3 > extract && web < up && web3 < up, cmds.toString());
        assertTrue(cmds.get(web).contains("mv /services/demo/_data/web /backups/adopt/demo/")
                && cmds.get(web).endsWith("/stale-web; fi"), cmds.get(web));
        assertTrue(cmds.get(web3).endsWith("/stale-web-3; fi"), cmds.get(web3));
        assertEquals(-1, indexOf(cmds, "mv /services/demo/_data/db"), cmds.toString());
        assertEquals(-1, indexOf(cmds, "mv /services/demo/_data/html"), cmds.toString());
        assertEquals(-1, indexOf(cmds, "mv /services/demo/_data/web-2"), cmds.toString());
    }

    static final String ANON = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    /** Original u /services/demo ima kontejner s anonimnim volumenom (i imenovanim, koji se ne bilježi). */
    private void demoWithAnonymousVolume() throws Exception {
        inPlaceDemo();
        node.when(c -> c.equals(DEMO_ORIGINAL + " ps -a -q"), () -> new ExecResult(0, "aaa\n", ""));
        node.when(c -> c.contains("com.docker.compose.service"),
                () -> new ExecResult(0, "db\t\t" + ANON + "=/var/lib/postgresql/data\tdemo_cache=/cache\n", ""));
    }

    @Test
    void inPlaceRollbackRebindsRecordedAnonymousVolumesThroughOverride() throws Exception {
        demoWithAnonymousVolume();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        RecordingExecutor.Event recorded = node.writes().stream()
                .filter(w -> w.path().matches("/backups/adopt/demo/.*/anonymous-volumes")).findFirst().orElseThrow();
        assertEquals("db\t/var/lib/postgresql/data\t" + ANON + "\n", str(recorded.content()));
        RecordingExecutor.Event override = node.writes().stream()
                .filter(w -> w.path().equals("/services/demo/docker-compose.override.yml")).findFirst().orElseThrow();
        String yaml = str(override.content());
        assertTrue(yaml.contains("\"spaas_anon_0:/var/lib/postgresql/data\""), yaml);
        assertTrue(yaml.contains("  spaas_anon_0:\n    external: true\n    name: " + ANON), yaml);
        assertFalse(yaml.contains("demo_cache"), yaml);
        int extract = indexOf(cmds, "tar -xzf /backups/adopt/demo/");
        int up = indexOf(cmds, DEMO_ORIGINAL + " -f /services/demo/docker-compose.override.yml up -d");
        assertTrue(extract >= 0 && up > extract, cmds.toString());
        assertTrue(snap.log().contains("napisan /services/demo/docker-compose.override.yml"), snap.log());
        for (String c : cmds) {
            assertFalse(c.contains("down") && c.contains(" -v"), "nikad down -v: " + c);
        }
    }

    @Test
    void existingForeignOverrideIsNotTouchedAndSeparateFileIsPassedExplicitly() throws Exception {
        demoWithAnonymousVolume();
        node.seed("/services/demo/docker-compose.override.yml", bytes("services: {}\n"));
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        assertTrue(node.writes().stream().noneMatch(w -> w.path().equals("/services/demo/docker-compose.override.yml")));
        assertTrue(node.writes().stream().anyMatch(w -> w.path().equals("/services/demo/compose.spaas-rollback.yml")));
        assertTrue(indexOf(node.commands(), DEMO_ORIGINAL + " -f /services/demo/compose.spaas-rollback.yml up -d") >= 0,
                node.commands().toString());
        assertTrue(snap.log().contains("već postoji") && snap.log().contains("-f"), snap.log());
    }

    @Test
    void abortRestoresRecordedAnonymousVolumesAndCopiesFromBackupFiles() throws Exception {
        inPlaceDemo();
        ServiceSpec converting = new ServiceSpec("demo", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/services/demo", "demo",
                        List.of("docker-compose.yml"), List.of()));
        remoteCommit(Map.of("services/demo/app.yml", RepoYaml.write(converting)));
        store.fetchAndFastForward();
        String dir = "/backups/adopt/demo/20261109T080000";
        newestBackupDir(dir);
        node.seed(dir + "/anonymous-volumes", bytes("db\t/var/lib/postgresql/data\t" + ANON + "\n"));
        node.seed(dir + "/copied-dirs", bytes("web\nweb-3\n"));

        ConversionService s = service();
        Job job = jobs.get(s.abort("demo", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        assertTrue(indexOf(cmds, DEMO_ORIGINAL + " -f /services/demo/docker-compose.override.yml up -d") > 0,
                cmds.toString());
        assertTrue(indexOf(cmds, "mv /services/demo/_data/web " + dir + "/stale-web") > 0, cmds.toString());
        assertTrue(indexOf(cmds, "mv /services/demo/_data/web-3 " + dir + "/stale-web-3") > 0, cmds.toString());
    }

    /** Najnoviji direktorij sigurnosnih kopija usklađivanja (izlaz {@code ls -1d .../*&#47;}, s kosom crtom). */
    private void newestBackupDir(String dir) {
        node.when(c -> c.startsWith("ls -1d ") && c.contains("/backups/adopt/"), () -> new ExecResult(0, dir + "/\n", ""));
    }

    private static final String ANON2 = "fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210";

    @Test
    void oneOffAndReplicaContainersNeverProduceDuplicateOrWrongEntries() {
        // one-off (compose run) kontejner se preskače; dva kontejnera s istim volumenom daju jedan zapis
        AnonVolumes.Parsed ok = AnonVolumes.parseInspect(
                "db\t\t" + ANON + "=/data\n" + "db\tTrue\t" + ANON2 + "=/data\n" + "db\tFalse\t" + ANON + "=/data\n");
        assertEquals(List.of(new AnonVolumes("db", "/data", ANON)), ok.volumes());
        // dva kontejnera istog servisa s različitim volumenima na istom putu: nijedan zapis za taj servis
        AnonVolumes.Parsed conflict = AnonVolumes.parseInspect("db\t\t" + ANON + "=/data\ndb\t\t" + ANON2
                + "=/data\nweb\t\t" + ANON2 + "=/cache\n");
        assertEquals(List.of(new AnonVolumes("web", "/cache", ANON2)), conflict.volumes());
        assertTrue(conflict.notes().stream().anyMatch(n -> n.contains("db")), conflict.notes().toString());
    }

    @Test
    void pathsWithSpacesAreParsedAndDollarIsEscapedInOverride() {
        AnonVolumes.Parsed r = AnonVolumes.parseInspect("web\t\t" + ANON + "=/my data/$HOME\n");
        assertEquals(List.of(new AnonVolumes("web", "/my data/$HOME", ANON)), r.volumes());
        String yaml = AnonVolumes.overrideYaml(r.volumes());
        assertTrue(yaml.contains("\"spaas_anon_0:/my data/$$HOME\""), yaml);
    }

    @Test
    void rollbackSkipsOverrideWhenManagedDeployNeverRan() throws Exception {
        demoWithAnonymousVolume();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        node.when(c -> c.contains(" cp -a "), () -> new ExecResult(1, "", "cp: greška"));

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        assertTrue(node.writes().stream().noneMatch(w -> w.path().endsWith("override.yml")
                || w.path().endsWith("compose.spaas-rollback.yml")), node.writes().toString());
        assertTrue(indexOf(node.commands(), DEMO_ORIGINAL + " up -d") >= 0, node.commands().toString());
    }

    @Test
    void anyExistingForeignOverrideNameForcesSeparateFile() throws Exception {
        demoWithAnonymousVolume();
        node.seed("/services/demo/compose.override.yaml", bytes("services: {}\n"));
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        assertTrue(node.writes().stream().anyMatch(w -> w.path().equals("/services/demo/compose.spaas-rollback.yml")));
        assertTrue(node.writes().stream().noneMatch(w -> w.path().endsWith(".override.yml")), node.writes().toString());
    }

    @Test
    void ownMarkedOverrideFromEarlierRollbackIsOverwrittenAndMovedAwayOnSuccess() throws Exception {
        demoWithAnonymousVolume();
        node.seed("/services/demo/docker-compose.override.yml", bytes(AnonVolumes.MARKER + "\nservices: {}\n"));
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.OK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int move = indexOf(cmds, "if [ -f /services/demo/docker-compose.override.yml ]");
        assertTrue(move >= 0 && cmds.get(move).contains("mv /services/demo/docker-compose.override.yml /backups/adopt/demo/"),
                cmds.toString());
    }

    @Test
    void networkIsKeptWhenOriginalComposeDefinesInternal() throws Exception {
        inPlaceDemo();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";
        // izvorni compose sam definira mrežu internal (provjera čita compose config, ne naredbu config --networks)
        demoMerged = DEMO_MERGED + "networks:\n  internal:\n    name: demo_internal\n";

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        assertEquals(-1, indexOf(node.commands(), "docker network rm"), node.commands().toString());
        assertTrue(snap.log().contains("internal"), snap.log());
    }

    @Test
    void multipleComposeFilesTellUserToPassOverrideExplicitly() {
        assertTrue(AnonVolumes.manualStartHint(List.of("a.yml", "b.yml"), "/d/compose.override.yml", true)
                .contains("-f /d/compose.override.yml"));
        assertTrue(AnonVolumes.manualStartHint(List.of("compose.yml"), "/d/compose.spaas-rollback.yml", false)
                .contains("-f /d/compose.spaas-rollback.yml"));
        assertEquals("", AnonVolumes.manualStartHint(List.of("compose.yml"), "/d/compose.override.yml", true));
    }

    @Test
    void anonVolumesParsingAndOverrideNames() {
        assertEquals(List.of(new AnonVolumes("db", "/data", ANON)),
                AnonVolumes.parseInspect("db\t\t" + ANON + "=/data\tnamed=/x\nweb\t\n\n").volumes());
        assertEquals(List.of(new AnonVolumes("db", "/data", ANON)),
                AnonVolumes.parse(AnonVolumes.serialize(List.of(new AnonVolumes("db", "/data", ANON)))));
        assertEquals("docker-compose.override.yml", AnonVolumes.autoOverrideName(List.of("docker-compose.yml")));
        assertEquals("compose.override.yaml", AnonVolumes.autoOverrideName(List.of("compose.yaml", "x.yml")));
        assertEquals(null, AnonVolumes.autoOverrideName(List.of("stack.yml")));
    }

    @Test
    void failedNetworkRemovalOnlyLogsAndRollbackStillSucceeds() throws Exception {
        inPlaceDemo();
        ConversionPlan p = service().plan("demo", "demo.test.local", "web", 80);
        node.events().clear();
        curlCode = "000";
        node.when("docker network rm", new ExecResult(1, "", "network demo_internal has active endpoints"));

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.ROLLED_BACK, snap.status(), snap.log());
        assertTrue(snap.log().contains("demo_internal"), snap.log());
    }

    @Test
    void inPlaceAbortRestoresSourceDirFromNewestBackup() throws Exception {
        inPlaceDemo();
        ServiceSpec converting = new ServiceSpec("demo", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/services/demo", "demo",
                        List.of("docker-compose.yml"), List.of()));
        remoteCommit(Map.of("services/demo/app.yml", RepoYaml.write(converting)));
        store.fetchAndFastForward();
        String archive = "/backups/adopt/demo/20261109T080000/source.tgz";
        newestBackupDir("/backups/adopt/demo/20261109T080000");

        ConversionService s = service();
        Job job = jobs.get(s.abort("demo", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int extract = indexOf(cmds, "tar -xzf " + archive + " -C /services/demo");
        assertTrue(extract >= 0 && indexOf(cmds, DEMO_ORIGINAL + " up -d") > extract, cmds.toString());
        assertTrue(indexOf(cmds, "rm -f /services/demo/compose.yml") < extract, cmds.toString());
    }

    @Test
    void sourceDirInsideServiceDirIsStillRefused() throws Exception {
        ServiceSpec nested = new ServiceSpec("app", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/services/app/legacy", "myapp",
                        List.of("compose.yml"), List.of()));
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(nested)));
        store.fetchAndFastForward();

        ValidationException e = assertThrows(ValidationException.class, this::plan);
        assertEquals("SOURCE_DIR_CONFLICT", e.violations().get(0).code());
    }

    @Test
    void retryMovesStaleTargetDataAsideInsteadOfMerging() {
        node.when(c -> c.startsWith("ls -A /services/app/_data/db"), () -> new ExecResult(0, "PG_VERSION\n", ""));
        ConversionPlan p = plan();
        node.events().clear();

        Job.Snapshot snap = runJob(p);

        assertEquals(Job.OK, snap.status(), snap.log());
        List<String> cmds = node.commands();
        int mv = indexOf(cmds, "mv /services/app/_data/db /backups/adopt/app/");
        int copy = indexOf(cmds, "-v realpg:/from:ro -v /services/app/_data/db:/to");
        assertTrue(mv >= 0 && mv < copy, cmds.toString());
        assertTrue(cmds.get(mv).endsWith("/stale-db"), cmds.get(mv));
        assertEquals(-1, indexOf(cmds, "mv /services/app/_data/web "), "prazni ciljevi ostaju: " + cmds);
    }

    private void manualCaddyfile(String manual) throws Exception {
        remoteCommit(Map.of("caddy/Caddyfile", bytes("# spaas\n# --- ručno ---\n" + manual)));
        store.fetchAndFastForward();
    }

    private List<String> appliedCaddyfiles() {
        return node.writes().stream().filter(w -> w.path().equals(BASE + "/caddy/conf/Caddyfile.new"))
                .map(w -> str(w.content())).toList();
    }

    @Test
    void manualSiteOfDomainIsReplacedByGeneratedRoute() throws Exception {
        manualCaddyfile("app.test.local {\n\treverse_proxy 127.0.0.1:8080\n}\n\nold.example.com {\n\trespond ok\n}\n");
        ConversionPlan p = plan();
        assertTrue(p.notes().stream().anyMatch(n -> n.contains("app.test.local") && n.contains("ručn")),
                p.notes().toString());
        node.events().clear();

        assertEquals(Job.OK, runJob(p).status());

        String first = appliedCaddyfiles().get(0);
        String manual = first.substring(first.lastIndexOf("# --- ručno ---"));
        assertTrue(first.contains("@app host app.test.local"), first);
        assertFalse(manual.contains("app.test.local {"), "ručna stranica uklonjena u istoj primjeni: " + first);
        assertTrue(manual.contains("old.example.com {"), first);
        String committed = str(remote().read("caddy/Caddyfile").orElseThrow());
        assertFalse(committed.substring(committed.lastIndexOf("# --- ručno ---")).contains("app.test.local"),
                committed);
    }

    @Test
    void rollbackRestoresManualSiteOfDomain() throws Exception {
        manualCaddyfile("app.test.local {\n\treverse_proxy 127.0.0.1:8080\n}\n");
        ConversionPlan p = plan();
        node.events().clear();
        curlCode = "000";

        assertEquals(Job.ROLLED_BACK, runJob(p).status());

        List<String> applied = appliedCaddyfiles();
        assertFalse(applied.get(0).contains("app.test.local {"), applied.get(0));
        String last = applied.get(applied.size() - 1);
        assertTrue(last.contains("app.test.local {\n\treverse_proxy 127.0.0.1:8080\n}"), last);
        assertFalse(last.contains("@app host"), last);
        assertTrue(str(remote().read("caddy/Caddyfile").orElseThrow()).contains("app.test.local {\n"));
    }

    @Test
    void manualRouteToRenamedContainerIsRewrittenAndRestoredOnRollback() throws Exception {
        // web ima container_name myapp-web, koji upravljani servis ne zadržava (postaje app-web-1)
        manualCaddyfile("old.example.com {\n\treverse_proxy myapp-web:80\n}\n");
        ConversionPlan p = plan();
        assertTrue(p.notes().stream().anyMatch(n -> n.contains("myapp-web") && n.contains("app-web-1")),
                p.notes().toString());
        node.events().clear();

        assertEquals(Job.OK, runJob(p).status());

        assertTrue(appliedCaddyfiles().get(0).contains("reverse_proxy app-web-1:80"), appliedCaddyfiles().get(0));
        assertTrue(str(remote().read("caddy/Caddyfile").orElseThrow()).contains("old.example.com {\n\treverse_proxy"
                + " app-web-1:80"));
    }

    @Test
    void rollbackRestoresOldUpstreamName() throws Exception {
        manualCaddyfile("old.example.com {\n\treverse_proxy myapp-web:80\n}\n");
        ConversionPlan p = plan();
        node.events().clear();
        curlCode = "000";

        assertEquals(Job.ROLLED_BACK, runJob(p).status());

        List<String> applied = appliedCaddyfiles();
        assertTrue(applied.get(0).contains("reverse_proxy app-web-1:80"), applied.get(0));
        assertTrue(applied.get(applied.size() - 1).contains("reverse_proxy myapp-web:80"),
                applied.get(applied.size() - 1));
    }

    @Test
    void planWithoutDomainExplainsThatManualRouteKeepsServing() throws Exception {
        manualCaddyfile("www.drugi.hr {\n\treverse_proxy myapp-web:80\n}\n");

        ConversionPlan p = service().plan("app", null, "web", 80);

        String notes = String.join("\n", p.notes());
        // vlastite domene su dopuštene (Task 1): bilješka više ne kaže da domena izvan bazne mora ostati bez rute
        assertFalse(notes.contains("DOMAIN_OUTSIDE_BASE"), notes);
        assertTrue(notes.contains("vlastita domena") && notes.contains("test.local"), notes);
        assertTrue(notes.contains("www.drugi.hr") && notes.contains("app-web-1") && notes.contains("poslužuje"), notes);
        assertEquals(Map.of("myapp-web", "app-web-1"), p.upstreamRenames());
    }

    @Test
    void manualRouteToInternalContainerIsRefused() throws Exception {
        manualCaddyfile("db.example.com {\n\treverse_proxy myapp-db-1:5432\n}\n");

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals("MANUAL_ROUTE_TO_INTERNAL", e.violations().get(0).code());
        assertTrue(e.getMessage().contains("db.example.com") && e.getMessage().contains("myapp-db-1"),
                e.getMessage());
    }

    @Test
    void secondConversionWhileRunningIsRefused() throws Exception {
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        node.when(c -> c.endsWith(" stop"), () -> {
            try {
                release.await(20, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ExecResult(0, "", "");
        });
        ConversionService s = service();
        String id = s.start("app", "app.test.local", "web", 80, "ana");
        try {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> s.start("app", "app.test.local", "web", 80, "ana"));
            assertEquals("CONVERSION_RUNNING", e.violations().get(0).code());
            ValidationException a = assertThrows(ValidationException.class, () -> s.abort("app", "ana"));
            assertEquals("CONVERSION_RUNNING", a.violations().get(0).code());
        } finally {
            release.countDown();
        }
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
    }

    @Test
    void conversionHoldsNodeAndIsRefusedWhileNodeBusy() throws Exception {
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(100);
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        ConversionService s = new ConversionService(store, n -> node, jobs, applyState, crypto, age::identity,
                deployer, new CaddyApplier(), 2, Duration.ZERO, null, ops);
        ops.claim("edge", "ažuriranje OS-a");
        net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> s.start("app", "app.test.local", "web", 80, "ana"));
        assertEquals("ažuriranje OS-a", e.holder());
        assertTrue(node.commands().stream().noneMatch(c -> c.endsWith(" stop")), node.commands().toString());
        ops.release("edge");

        java.util.List<String> seen = new java.util.ArrayList<>();
        node.when(c -> c.endsWith(" stop"), () -> {
            seen.add(ops.busy("edge").orElse("slobodan"));
            return new ExecResult(0, "", "");
        });
        Job job = jobs.get(s.start("app", "app.test.local", "web", 80, "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));
        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertFalse(seen.isEmpty());
        assertTrue(seen.stream().allMatch(h -> h.equals("usklađivanje servisa app")), seen.toString());
        assertTrue(ops.busy("edge").isEmpty());
    }

    @Test
    void abortRevertsServiceLeftConverting() throws Exception {
        String convertingCompose = """
                services:
                  web:
                    image: nginx:1.27
                    restart: unless-stopped
                    env_file: .env
                    networks: [internal, edge]
                    ports: ["8080:80"]
                    labels: {spaas.backup: none}
                    deploy: {resources: {limits: {cpus: "1", memory: 256M}}}
                networks:
                  internal: {}
                  edge: {external: true}
                """;
        ServiceSpec converting = new ServiceSpec("app", "edge", null, "app.test.local",
                new ServiceSpec.Expose("web", 80), null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/app", "myapp",
                        List.of("compose.yml", "compose.override.yml"), List.of("8080:80")));
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(converting),
                "services/app/compose.yml", bytes(convertingCompose),
                "services/app/.env.age", crypto.encrypt(bytes("A=1\n"), List.of(age.recipient()))));
        store.fetchAndFastForward();
        node.when(c -> c.startsWith("docker compose -p app ps"), () -> new ExecResult(0, "c0ffee\n", ""));
        String saved = "/backups/adopt/app/20261109T080000/restart-policies";
        node.write(saved, bytes("myapp-web always\n"), "0600");
        newestBackupDir("/backups/adopt/app/20261109T080000");

        ConversionService s = service();
        String id = s.abort("app", "ana");
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        List<String> cmds = node.commands();
        int down = indexOf(cmds, "docker compose -p app down");
        int up = indexOf(cmds, ORIGINAL + " up -d");
        assertTrue(down >= 0 && down < up, cmds.toString());
        assertTrue(indexOf(cmds, "docker update --restart=always myapp-web") > up, cmds.toString());
        assertTrue(indexOf(cmds, "caddy reload") > up, cmds.toString());
        JGitStore r = remote();
        ServiceSpec spec = RepoYaml.read(r.read("services/app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, spec.adoption().state());
        assertEquals("myapp", spec.adoption().project());
        assertEquals(List.of("compose.yml", "compose.override.yml"), spec.adoption().composeFiles());
        assertTrue(r.read("services/app/compose.yml").isEmpty());
        assertTrue(r.read("services/app/.env.age").isEmpty());
        assertFalse(str(r.read("caddy/Caddyfile").orElseThrow()).contains("app.test.local"));
        assertEquals("app: usklađivanje vraćeno", remoteMessages().get(0));

        // ponovni prekid: servis više nije u usklađivanju
        ValidationException e = assertThrows(ValidationException.class, () -> s.abort("app", "ana"));
        assertEquals("NOT_CONVERTING", e.violations().get(0).code());
    }

    @Test
    void abortWithoutNewContainersSkipsDown() throws Exception {
        ServiceSpec converting = new ServiceSpec("app", "edge", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.CONVERTING, "/opt/app", "myapp",
                        List.of("compose.yml", "compose.override.yml"), List.of()));
        remoteCommit(Map.of("services/app/app.yml", RepoYaml.write(converting)));
        store.fetchAndFastForward();

        ConversionService s = service();
        Job job = jobs.get(s.abort("app", "ana")).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)));

        assertEquals(Job.ROLLED_BACK, job.status(), job.snapshot().log());
        assertEquals(-1, indexOf(node.commands(), "docker compose -p app down"), node.commands().toString());
        assertTrue(indexOf(node.commands(), ORIGINAL + " up -d") >= 0);
    }

    @Test
    void sourceDataNeverDeleted() {
        // prvi pokušaj ne uspije i vraća se, drugi uspije
        curlCode = "000";
        assertEquals(Job.ROLLED_BACK, runJob(plan()).status());
        List<String> all = new ArrayList<>(node.commands());
        node.events().clear();
        curlCode = "200";
        assertEquals(Job.OK, runJob(plan()).status());
        all.addAll(node.commands());

        for (String c : all) {
            assertFalse(c.contains("docker volume rm"), c);
            assertFalse(c.matches(".*\\bdown\\b.*\\s-v\\b.*") || c.contains("--volumes"), c);
            for (String token : c.split("[\\s;&|]+")) {
                if (token.equals("rm")) {
                    assertFalse(c.contains("/opt/app") || c.contains("realpg") || c.contains("myapp_data"), c);
                }
            }
            if (c.contains("/from")) {
                assertTrue(c.matches(".*:/from(/[^: ]+)?:ro .*"), "izvor je samo za čitanje: " + c);
            }
        }
    }

    // ---- usklađivanje na ne-edge nodeu ----

    /** Preuzeti servis {@code app} na nodeu n2 (wg 10.10.0.2); {@code node} je executor n2, a Caddy je na edgeu. */
    private RecordingExecutor appOnN2() throws Exception {
        ServiceSpec app = new ServiceSpec("app", "n2", null, null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/app", "myapp",
                        List.of("compose.yml", "compose.override.yml"), List.of()));
        ServiceSpec other = new ServiceSpec("other", "n2", null, "other.test.local",
                new ServiceSpec.Expose("web", 80), 18000, null, null);
        remoteCommit(Map.of("nodes/n2.yml", bytes("""
                name: n2
                address: 127.0.0.2
                hostKey: SHA256:y
                wgIp: 10.10.0.2
                """), "services/app/app.yml", RepoYaml.write(app),
                "services/other/app.yml", RepoYaml.write(other)));
        store.fetchAndFastForward();
        return new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(c -> c.startsWith("curl "), () -> new ExecResult(0, curlCode, ""));
    }

    private ConversionService service(RecordingExecutor edgeEx) {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        return new ConversionService(store, n -> n.equals("edge") ? edgeEx : node, jobs, applyState, crypto,
                age::identity, deployer, new CaddyApplier(), 2, Duration.ZERO);
    }

    @Test
    void conversionOnNonEdgePublishesOnWgIp() throws Exception {
        RecordingExecutor edgeEx = appOnN2();
        ConversionService s = service(edgeEx);

        ConversionPlan p = s.plan("app", "app.test.local", "web", 80);

        // 18000 već koristi drugi servis na n2
        assertEquals(18001, p.hostPort());
        ComposeFile managed = ComposeFile.parse(p.newCompose());
        assertEquals(List.of("10.10.0.2:18001:80"), managed.ports("web"));
        assertEquals(List.of("internal"), managed.networks("web"));
        assertFalse(managed.definitions("networks").containsKey("edge"));
        assertTrue(edgeEx.commands().isEmpty(), "plan čita samo s noda servisa");

        node.events().clear();
        String id = jobs.start("Usklađivanje", "ana", job -> s.run(p, "ana", job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());

        // u usklađivanju izvorni portovi uz objavu na wg IP-u, na kraju samo wg objava
        List<RecordingExecutor.Event> composes = composeWrites();
        assertEquals(List.of("8080:80", "10.10.0.2:18001:80"),
                ComposeFile.parse(composes.get(0).content()).ports("web"));
        assertEquals(List.of("10.10.0.2:18001:80"),
                ComposeFile.parse(composes.get(composes.size() - 1).content()).ports("web"));
        // Caddy, provjera domene i validacija idu na edge, ne na n2
        assertTrue(indexOf(edgeEx.commands(), "caddy reload") >= 0, edgeEx.commands().toString());
        assertTrue(indexOf(edgeEx.commands(), "curl ") >= 0, edgeEx.commands().toString());
        assertTrue(indexOf(edgeEx.commands(), "caddy validate") >= 0, edgeEx.commands().toString());
        assertEquals(-1, indexOf(node.commands(), "caddy"), node.commands().toString());
        assertEquals(-1, indexOf(node.commands(), "curl "), node.commands().toString());

        JGitStore r = remote();
        ServiceSpec spec = RepoYaml.read(r.read("services/app/app.yml").orElseThrow(), ServiceSpec.class);
        assertEquals(ServiceSpec.Adoption.State.MANAGED, spec.adoption().state());
        assertEquals(18001, spec.hostPort());
        String caddyfile = str(r.read("caddy/Caddyfile").orElseThrow());
        assertTrue(caddyfile.contains("reverse_proxy 10.10.0.2:18001"), caddyfile);
    }

    /**
     * Swarm: usklađeni servis na ne-edge nodeu ima izloženi kontejner na overlayu (uz objavu na wg IP-u), a dok traje
     * usklađivanje ostaje u WireGuard obliku; node mora biti u swarmu.
     */
    @Test
    void conversionOnRemoteNodeInSwarmAddsOverlay() throws Exception {
        RecordingExecutor edgeEx = appOnN2();
        String swarm = cluster(true) + "network: swarm\nswarm:\n  clusterId: clu1\n";
        remoteCommit(Map.of("cluster.yml", bytes(swarm)));
        store.fetchAndFastForward();
        ConversionService s = service(edgeEx);

        ValidationException e = assertThrows(ValidationException.class,
                () -> s.plan("app", "app.test.local", "web", 80));
        assertEquals(List.of("NODE_NOT_IN_SWARM"), e.violations().stream()
                .map(net.slavus.spaas.compose.Violation::code).toList());

        remoteCommit(Map.of("cluster.yml", bytes(swarm + "  members: [n2]\n")));
        store.fetchAndFastForward();
        ConversionPlan p = s.plan("app", "app.test.local", "web", 80);

        ComposeFile managed = ComposeFile.parse(p.newCompose());
        assertEquals(List.of("internal", "spaas-overlay"), managed.networks("web"));
        assertEquals(List.of("10.10.0.2:18001:80"), managed.ports("web"));
        assertEquals(java.util.Map.of("external", true), managed.definitions("networks").get("spaas-overlay"));
        assertEquals(List.of("internal"), managed.networks("db"));
    }

    @Test
    void failedConversionOnNonEdgeRemovesRouteOnEdge() throws Exception {
        RecordingExecutor edgeEx = appOnN2();
        ConversionService s = service(edgeEx);
        ConversionPlan p = s.plan("app", "app.test.local", "web", 80);
        curlCode = "000";

        String id = jobs.start("Usklađivanje", "ana", job -> s.run(p, "ana", job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");

        assertEquals(Job.ROLLED_BACK, job.snapshot().status(), job.snapshot().log());
        // ruta je primijenjena pa uklonjena na edgeu
        assertTrue(edgeEx.commands().stream().filter(c -> c.contains("caddy reload")).count() >= 2,
                edgeEx.commands().toString());
        assertEquals(-1, indexOf(node.commands(), "caddy reload"), node.commands().toString());
        assertTrue(indexOf(node.commands(), ORIGINAL + " up -d") >= 0, node.commands().toString());
    }

    @Test
    void hostPortTakenBetweenPlanAndRunIsReallocated() throws Exception {
        RecordingExecutor edgeEx = appOnN2();
        ConversionService s = service(edgeEx);
        ConversionPlan p = s.plan("app", "app.test.local", "web", 80);
        assertEquals(18001, p.hostPort());
        // između plana i pokretanja drugi servis na n2 dobiva isti port
        ServiceSpec late = new ServiceSpec("late", "n2", null, "late.test.local", new ServiceSpec.Expose("web", 80),
                18001, null, null);
        remoteCommit(Map.of("services/late/app.yml", RepoYaml.write(late)));

        node.events().clear();
        String id = jobs.start("Usklađivanje", "ana", job -> s.run(p, "ana", job));
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(20)), "posao nije završio");
        assertEquals(Job.OK, job.snapshot().status(), job.snapshot().log());

        List<RecordingExecutor.Event> composes = composeWrites();
        assertEquals(List.of("8080:80", "10.10.0.2:18002:80"),
                ComposeFile.parse(composes.get(0).content()).ports("web"));
        assertEquals(List.of("10.10.0.2:18002:80"),
                ComposeFile.parse(composes.get(composes.size() - 1).content()).ports("web"));
        JGitStore r = remote();
        assertEquals(18002, RepoYaml.read(r.read("services/app/app.yml").orElseThrow(), ServiceSpec.class).hostPort());
        assertEquals(List.of("10.10.0.2:18002:80"),
                ComposeFile.parse(r.read("services/app/compose.yml").orElseThrow()).ports("web"));
        assertTrue(str(r.read("caddy/Caddyfile").orElseThrow()).contains("reverse_proxy 10.10.0.2:18002"));
        assertTrue(job.snapshot().log().contains("18002"), job.snapshot().log());
    }

    @Test
    void ownOriginalPortsAreNotAllocatedForWgPublish() throws Exception {
        merged = MERGED.replace("published: \"8080\"", "published: \"18001\"");
        RecordingExecutor edgeEx = appOnN2();

        ConversionPlan p = service(edgeEx).plan("app", "app.test.local", "web", 80);

        // 18000 ima drugi servis, 18001 je izvorni port samog servisa (objavljen dok traje usklađivanje)
        assertEquals(18002, p.hostPort());
    }

    // ---- korisnikov Caddy (caddy.mode: external) ----

    private net.slavus.spaas.testsupport.FakeUserCaddy userCaddy() throws Exception {
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
        remoteCommit(Map.of("cluster.yml", bytes(cluster(false) + "caddy:\n  takenOver: false\n  mode: external\n"
                + "  container: moj-caddy\n")));
        store.fetchAndFastForward();
        return new net.slavus.spaas.testsupport.FakeUserCaddy(node).enabled();
    }

    /** Ruta korisnikova Caddyfilea za {@code app.example.hr} s upstreamom {@code dial}. */
    private static String userRoute(String dial) {
        return ",\"x\":{\"match\":[{\"host\":[\"app.example.hr\"]}],\"handle\":[{\"handler\":\"subroute\",\"routes\":"
                + "[{\"handle\":[{\"handler\":\"reverse_proxy\",\"upstreams\":[{\"dial\":\"" + dial + "\"}]}]}]}]}";
    }

    @Test
    void convertRunsInExternalMode() throws Exception {
        var user = userCaddy();
        // druga aplikacija na istom Caddyju ne smeta
        user.extra = userRoute("druga-app:80");

        Job.Snapshot s = runJob(plan());

        assertEquals("ok", s.status(), s.log());
        assertTrue(user.spaasDomains().contains("app.test.local"), user.spaasDomains().toString());
        assertTrue(user.loaded.contains("app.test.local"));
        assertEquals(ServiceSpec.Adoption.State.MANAGED, net.slavus.spaas.change.ClusterState.load(remote()).services()
                .get("app").adoption().state());
        assertTrue(remote().read("caddy/external/sites.caddy").isPresent());
        assertTrue(appliedCaddyfiles().isEmpty(), "spaas Caddy ne postoji");
        assertEquals(-1, indexOf(node.commands(), "/services/caddy/compose.yml"), node.commands().toString());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    @Test
    void convertRefusedWhileUserRoutePointsAtProject() throws Exception {
        var user = userCaddy();
        // container_name, ime koje daje compose, adresa hosta s objavljenim portom
        for (String dial : List.of("myapp-web:80", "myapp-db-1:5432", "tcp/myapp_db_1:5432",
                "host.docker.internal:8080", "172.17.0.1:8080")) {
            user.extra = userRoute(dial);
            ValidationException e = assertThrows(ValidationException.class, this::plan, dial);
            assertEquals("USER_ROUTE_TO_SERVICE", e.violations().get(0).code(), dial);
            assertTrue(e.violations().get(0).message().contains("app.example.hr"), e.getMessage());
        }
        // ime compose servisa rješava se samo na zajedničkoj mreži
        user.extra = userRoute("web:80");
        assertEquals("app", plan().service());
        user.networks = List.of("edge", "myapp_default");
        assertEquals("USER_ROUTE_TO_SERVICE",
                assertThrows(ValidationException.class, this::plan).violations().get(0).code());
        assertTrue(composeWrites().isEmpty());
        assertEquals(-1, indexOf(node.commands(), " stop"), node.commands().toString());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Port drugog servera i tuđi port na hostu nisu ovaj servis. */
    @Test
    void unrelatedUserRoutesDoNotBlockConvert() throws Exception {
        var user = userCaddy();
        // localhost je sam kontejner Caddyja (mreža hosta nije podržana)
        for (String dial : List.of("10.1.2.3:8080", "localhost:8080", "myapp-website:80", "unix//run/app.sock")) {
            user.extra = userRoute(dial);
            assertEquals("app", plan().service(), dial);
        }
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Compose bez interpolacije ne zna stvarna imena, adrese ni portove: vrijedi ono što kaže Docker. */
    @Test
    void liveContainersDecideWhatIsAUserRoute() throws Exception {
        node.when("label=com.docker.compose.project=", new ExecResult(0, """
                {"name":"/iz-varijable","networks":{"edge":{"Aliases":["nadimak"],"IPAddress":"10.89.0.7",\
                "Gateway":"10.89.0.1"},"myapp_default":{"Aliases":["skriven"],"IPAddress":"192.168.32.2",\
                "Gateway":"192.168.32.1"}},"ports":{"80/tcp":[{"HostIp":"0.0.0.0","HostPort":"9000"}],"81/tcp":null},\
                "bindings":{"82/tcp":[{"HostIp":"","HostPort":"9002"}]}}
                """, ""));
        node.when("docker network ls -q", new ExecResult(0, "172.17.0.1 \n10.200.3.1 \n192.168.32.1 \n", ""));
        var user = userCaddy();
        for (String dial : List.of("iz-varijable:80", "nadimak:80", "10.89.0.7:80", "192.168.32.2:80",
                "192.168.32.1:9000", "10.200.3.1:9002")) {
            user.extra = userRoute(dial);
            assertEquals("USER_ROUTE_TO_SERVICE", assertThrows(ValidationException.class, this::plan, dial)
                    .violations().get(0).code(), dial);
        }
        for (String dial : List.of("skriven:80", "10.200.3.1:9999", "10.89.0.9:80")) {
            user.extra = userRoute(dial);
            assertEquals("app", plan().service(), dial);
        }
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    /** Domena koju korisnikov Caddyfile još ima: ruta bi se izostavila, a provjera bi prošla na njegovoj stranici. */
    @Test
    void domainStillInUserCaddyRefusesConvert() throws Exception {
        var user = userCaddy();
        user.sites.add("app.test.local");

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals("DOMAIN_IN_USER_CADDY", e.violations().get(0).code());
        assertTrue(composeWrites().isEmpty());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    @Test
    void unresolvedUserUpstreamIsNoted() throws Exception {
        var user = userCaddy();
        user.extra = userRoute("{env.CILJ}:80");

        assertTrue(plan().notes().stream().anyMatch(n -> n.contains("app.example.hr") && n.contains("varijabl")),
                plan().notes().toString());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }

    @Test
    void unknownUpstreamsRefuseConvert() throws Exception {
        var user = userCaddy();
        user.userError = "/etc/caddy/Caddyfile:7";

        ValidationException e = assertThrows(ValidationException.class, this::plan);

        assertEquals("CADDY_NOT_READY", e.violations().get(0).code());
        assertFalse(e.getMessage().contains(net.slavus.spaas.testsupport.FakeUserCaddy.SECRET));
        assertTrue(composeWrites().isEmpty());
        net.slavus.spaas.caddy.EdgeCaddyState.reset();
    }
}
