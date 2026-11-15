package net.slavus.spaas.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.AdoptService;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.adopt.ComposeProjectInfo;
import net.slavus.spaas.adopt.ContainerInfo;
import net.slavus.spaas.adopt.ConversionPlan;
import net.slavus.spaas.adopt.ConversionService;
import net.slavus.spaas.adopt.DiscoveryReport;
import net.slavus.spaas.adopt.NodeDiscovery;
import net.slavus.spaas.adopt.ProxyInfo;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.SshNodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.TestDb;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.images.builder.Transferable;

/**
 * Preuzimanje postojećeg servera na pravom Dockeru. Na dind nodeu se prije testa složi stanje kakvo korisnik ima
 * ({@code /apps/caddy} s vlastitim Caddyjem, {@code /apps/demo} s dvije compose datoteke, .env-om s tajnom, bind
 * datotekama i imenovanim volumenom, samostalni kontejner), pa kontroler u ovom JVM-u otkriva, uvozi, preuzima
 * Caddy i usklađuje servise.
 */
class AdoptE2EIT {

    private static final String BASE = "/apps";
    private static final String TOKEN = "e2e-tajna-5f3a9c71";
    /** {@code /apps/demo} preuzet kao {@code demo}: usklađuje se na mjestu, imena kontejnera ostaju. */
    private static final String DEMO_SVC = "demo";
    /** {@code /apps/shop} preuzet kao {@code shop-app}: novi direktorij, kontejner mijenja ime. */
    private static final String SHOP_SVC = "shop-app";
    private static final String BROKEN_SVC = "broken-app";
    /** {@code /apps/rolly} (projekt rolly == servis rolly): usklađivanje na mjestu koje se vraća. */
    private static final String ROLLY_SVC = "rolly";
    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);

    private static final String CADDY_COMPOSE = """
            services:
              caddy:
                image: caddy:2.10
                restart: unless-stopped
                ports:
                  - "80:80"
                  - "443:443"
                volumes:
                  - ./Caddyfile:/etc/caddy/Caddyfile
                  - data:/data
                networks: [proxy]
            volumes:
              data: {}
            networks:
              proxy:
                external: true
            """;

    private static final String CADDYFILE = """
            {
            \temail admin@test.local
            }

            old.test.local {
            \ttls internal
            \treverse_proxy demo-web-1:80
            }

            demo.test.local {
            \ttls internal
            \trespond "staro"
            }

            shop.test.local {
            \ttls internal
            \treverse_proxy shop-web-1:80
            }
            """;

    private static final String DEMO_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                command: --name ${DEMO_TOKEN}
                env_file: [app.env]
                ports:
                  - "8080:80"
                volumes:
                  - demo_data:/data
                  - ./_data/files:/srv/files:ro
                networks: [proxy]
            volumes:
              demo_data: {}
            networks:
              proxy:
                external: true
            """;

    /** Bind datoteke: s nastavkom ({@code whoami.conf}) i bez njega ({@code motd}, kao {@code ./Caddyfile}). */
    private static final String DEMO_OVERRIDE = """
            services:
              web:
                volumes:
                  - ./whoami.conf:/etc/whoami.conf:ro
                  - ./motd:/etc/motd:ro
            """;

    private static final String SHOP_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                command: --name shop
                ports:
                  - "8082:80"
                networks: [proxy]
            networks:
              proxy:
                external: true
            """;

    private static final String BROKEN_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                ports:
                  - "8081:80"
            """;

    /** Anonimni volumen (/anon) i imenovani volumen (named) koji se kopira; port 81 nitko ne sluša. */
    private static final String ROLLY_COMPOSE = """
            services:
              web:
                image: traefik/whoami
                restart: unless-stopped
                ports:
                  - "8083:80"
                volumes:
                  - /anon
                  - named:/named
            volumes:
              named: {}
            """;

    @TempDir static Path tmp;
    private static GenericContainer<?> node;
    private static JGitStore git;
    private static SshNodeExecutors executors;
    private static JobService jobs;
    private static AdoptService adopt;
    private static CaddyTakeover takeover;
    private static ConversionService conversion;
    private static final JaggedAgeCrypto crypto = new JaggedAgeCrypto();

    @BeforeAll
    static void start() throws Exception {
        Path keys = tmp.resolve("keys");
        Path state = tmp.resolve("state");
        Files.createDirectories(keys);
        var sshKey = SshKeys.generateEd25519();
        SshKeys.save(keys.resolve("id_ed25519"), sshKey);

        node = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", SshKeys.publicOpenSsh(sshKey))
                .withExposedPorts(22)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                        .withStartupTimeout(Duration.ofMinutes(3)));
        node.start();
        existingServer();

        // 1. init --tls internal s --edge-port
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        String repo = bare.toUri().toString();
        var out = new ByteArrayOutputStream();
        int code = InitCommand.init(List.of("init",
                        "--base-domain", "test.local",
                        "--acme-email", "admin@test.local",
                        "--repo", repo,
                        "--tls", "internal",
                        "--base-path", BASE,
                        "--edge-address", node.getHost(),
                        "--edge-port", String.valueOf(node.getMappedPort(22)),
                        // bez TOFU-a: otisak testnog noda (kontejner ovog testa)
                        "--edge-host-keys", SshNodeExecutor.probeHostKey(node.getHost(), node.getMappedPort(22))),
                keys, state, SshNodeExecutor::probeHostPublicKey, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));

        git = new JGitStore(state.resolve("repo"), repo, keys.resolve("id_ed25519"));
        executors = new SshNodeExecutors(git, keys.toString());
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {}
        };
        jobs = new JobService(audit);
        adopt = new AdoptService(git, executors, audit, crypto);
        takeover = new CaddyTakeover(git, executors, jobs, 12, Duration.ofSeconds(5));
        conversion = new ConversionService(git, executors, jobs, new ApplyState(TestDb.create(tmp.resolve("spaas.db"))),
                crypto, () -> AgeKeys.load(keys.resolve("age.key")), new ServiceDeployer(), new CaddyApplier(), 12,
                Duration.ofSeconds(5));
    }

    @AfterAll
    static void stop() {
        if (node != null) {
            node.stop();
        }
    }

    /** Postojeće stanje na nodeu, složeno ručno kao kod korisnika (bez spaasa). */
    private static void existingServer() throws Exception {
        onNode("mkdir -p " + BASE + "/caddy " + BASE + "/demo/_data/files " + BASE + "/shop " + BASE + "/broken " + BASE + "/rolly");
        put(BASE + "/caddy/compose.yml", CADDY_COMPOSE);
        put(BASE + "/caddy/Caddyfile", CADDYFILE);
        put(BASE + "/demo/compose.yml", DEMO_COMPOSE);
        put(BASE + "/demo/compose.override.yml", DEMO_OVERRIDE);
        put(BASE + "/demo/.env", "DEMO_TOKEN=" + TOKEN + "\n");
        put(BASE + "/demo/app.env", "APP_GREETING=bok\n");
        put(BASE + "/demo/whoami.conf", "greeting = zdravo\n");
        put(BASE + "/demo/motd", "dobrodošli\n");
        put(BASE + "/demo/_data/files/index.txt", "podaci\n");
        put(BASE + "/shop/compose.yml", SHOP_COMPOSE);
        put(BASE + "/broken/compose.yml", BROKEN_COMPOSE);
        put(BASE + "/rolly/compose.yml", ROLLY_COMPOSE);
        onNode("docker network create proxy");
        onNode("cd " + BASE + "/demo && docker compose -f compose.yml -f compose.override.yml up -d --wait");
        onNode("cd " + BASE + "/shop && docker compose up -d --wait");
        onNode("cd " + BASE + "/broken && docker compose up -d --wait");
        onNode("cd " + BASE + "/rolly && docker compose up -d --wait");
        onNode("cd " + BASE + "/caddy && docker compose up -d --wait");
        onNode("docker run -d --name standalone --restart unless-stopped traefik/whoami");
        // spaas Caddy koristi image spaas/caddy; za tls internal je dovoljan obični caddy
        onNode("docker tag caddy:2.10 " + net.slavus.spaas.SpaasImages.caddy());
        assertTrue(httpsOnNode("old.test.local", "/").contains("Name: " + TOKEN), "stari Caddy ne radi");
        assertTrue(httpsOnNode("shop.test.local", "/").contains("Name: shop"), "stari Caddy ne radi");
        assertEquals("200", httpOnNode(8080));
        assertEquals("200", httpOnNode(8081));
        assertEquals("200", httpOnNode(8082));
    }

    @Test
    void adoptsExistingServer() throws Exception {
        // 1. (nastavak) init --base-path /apps je edge nodeu dao osnovnu putanju korisnikovih servisa
        git.fetchAndFastForward();
        assertEquals(BASE, ClusterState.load(git).nodes().get("gateway").basePath());

        // 2. otkrivanje
        DiscoveryReport report;
        try (NodeExecutor ex = executors.forNode("gateway")) {
            report = NodeDiscovery.discover(ex);
        }
        List<String> projects = report.projects().stream().map(ComposeProjectInfo::name).toList();
        assertTrue(projects.containsAll(List.of("caddy", "demo", "shop")), projects.toString());
        List<ProxyInfo> caddies = report.proxies().stream().filter(p -> p.image().startsWith("caddy")).toList();
        assertEquals(1, caddies.size(), report.proxies().toString());
        assertEquals("caddy", caddies.get(0).project());
        assertEquals(BASE + "/caddy/Caddyfile", caddies.get(0).configHostPath());
        assertTrue(report.standalone().stream().map(ContainerInfo::name).anyMatch("standalone"::equals),
                report.standalone().toString());

        // 3. uvoz: na nodeu se ništa ne mijenja
        String before = nodeFingerprint();
        // bez imena: zadano ime servisa je ime projekta (demo)
        AdoptService.ImportResult imported = adopt.importProject("gateway", "demo", null, "e2e");
        adopt.importProject("gateway", "shop", SHOP_SVC, "e2e");
        adopt.importProject("gateway", "broken", BROKEN_SVC, "e2e");
        adopt.importProject("gateway", ROLLY_SVC, null, "e2e");
        assertEquals(before, nodeFingerprint(), "uvoz je promijenio nešto na nodeu");
        git.fetchAndFastForward();
        assertFalse(imported.commit().isBlank());
        ServiceSpec demo = ClusterState.load(git).services().get(DEMO_SVC);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, demo.adoption().state());
        assertEquals(List.of("compose.yml", "compose.override.yml"), demo.adoption().composeFiles());

        // 4. preuzimanje Caddyja
        String userCaddy = onNode("sha256sum " + BASE + "/caddy/compose.yml " + BASE + "/caddy/Caddyfile");
        CaddyTakeover.TakeoverPlan tp = takeover.plan("gateway");
        assertEquals("spaas-caddy", tp.dir());
        Job.Snapshot taken = awaitJob(takeover.start("gateway", "e2e"));
        assertEquals(Job.OK, taken.status(), taken.log());
        assertTrue(httpsOnNode("old.test.local", "/").contains("Name: " + TOKEN));
        assertTrue(httpsOnNode("shop.test.local", "/").contains("Name: shop"));
        assertEquals("false", onNode("docker inspect -f '{{.State.Running}}' caddy-caddy-1").strip());
        // zaustavljeni stari Caddy se ne vraća nakon restarta dockera
        assertEquals("no", onNode("docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' caddy-caddy-1").strip());
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' spaas-caddy-caddy-1").strip());
        assertEquals(userCaddy, onNode("sha256sum " + BASE + "/caddy/compose.yml " + BASE + "/caddy/Caddyfile"),
                "korisnikove datoteke Caddyja su promijenjene");
        git.fetchAndFastForward();
        ClusterConfig.CaddyState caddyState = ClusterState.load(git).cluster().caddy();
        assertTrue(caddyState.takenOver());
        assertEquals("spaas-caddy", caddyState.dir());

        // 5. usklađivanje demo na mjestu (/apps/demo je i direktorij servisa) s domenom demo.test.local
        String demoSources = onNode("cd " + BASE + "/demo && sha256sum compose.override.yml whoami.conf motd app.env"
                + " _data/files/index.txt");
        ConversionPlan cp = conversion.plan(DEMO_SVC, "demo.test.local", null, null);
        assertTrue(cp.inPlace(), cp.notes().toString());
        assertEquals(List.of("8080:80"), cp.originalPorts());
        assertTrue(cp.volumeMoves().contains("vol:demo_demo_data -> _data/web"), cp.volumeMoves().toString());
        assertTrue(cp.volumeMoves().stream().noneMatch(m -> m.contains("/_data/files")),
                "podaci pod _data/ se ne kopiraju: " + cp.volumeMoves());
        String confMove = move(cp, "bind:" + BASE + "/demo/whoami.conf");
        String motdMove = move(cp, "bind:" + BASE + "/demo/motd");
        assertTrue(confMove.endsWith("/whoami.conf"), "whoami.conf mora biti bind datoteka: " + confMove);
        assertTrue(motdMove.endsWith("/motd"), "motd mora biti bind datoteka: " + motdMove);

        Job.Snapshot converted = awaitJob(conversion.start(DEMO_SVC, "demo.test.local", null, null, "e2e"));
        assertEquals(Job.OK, converted.status(), converted.log());
        String demoPage = httpsOnNode("demo.test.local", "/");
        assertTrue(demoPage.contains("Name: " + TOKEN), "ručna stranica demo.test.local nije zamijenjena: " + demoPage);
        // stara ručna ruta (demo-web-1) i dalje radi: ime kontejnera je ostalo isto
        assertTrue(httpsOnNode("old.test.local", "/").contains("Name: " + TOKEN));
        assertNotEquals("200", httpOnNode(8080), "port 8080 i dalje odgovara");
        git.fetchAndFastForward();
        ClusterState afterConversion = ClusterState.load(git);
        assertEquals(ServiceSpec.Adoption.State.MANAGED,
                afterConversion.services().get(DEMO_SVC).adoption().state());
        String committed = new String(afterConversion.compose(DEMO_SVC), StandardCharsets.UTF_8);
        assertTrue(committed.contains("${DEMO_TOKEN}"), committed);
        assertFalse(committed.contains(TOKEN), "tajna je u gitu: " + committed);
        String manual = new String(git.read(RepoPaths.caddyfile()).orElseThrow(), StandardCharsets.UTF_8);
        manual = manual.substring(manual.lastIndexOf("# --- ručno ---"));
        assertFalse(manual.contains("respond \"staro\""), manual);
        // bind datoteke su kopirane kao datoteke, a _data/files je montiran na mjestu, bez kopije
        String mounts = onNode("docker inspect -f '{{range .Mounts}}{{.Source}}={{.Destination}} {{end}}' demo-web-1");
        String confFile = BASE + "/demo/_data/" + confMove.substring(confMove.indexOf("_data/") + 6);
        String motdFile = BASE + "/demo/_data/" + motdMove.substring(motdMove.indexOf("_data/") + 6);
        assertTrue(mounts.contains(confFile + "=/etc/whoami.conf"), mounts);
        assertTrue(mounts.contains(motdFile + "=/etc/motd"), mounts);
        assertTrue(mounts.contains(BASE + "/demo/_data/files=/srv/files"), mounts);
        assertEquals("greeting = zdravo\n", onNode("cat " + confFile));
        assertEquals("dobrodošli\n", onNode("cat " + motdFile));
        // env_file: compose config --no-interpolate ne ubacuje sadržaj, pa je spojen u upravljani .env
        String env = onNode("docker inspect -f '{{range .Config.Env}}{{println .}}{{end}}' demo-web-1");
        assertTrue(env.contains("APP_GREETING=bok"), env);
        assertTrue(onNode("cat " + BASE + "/demo/compose.yml").contains("spaas.backup"),
                "compose.yml upravljanog servisa je zapisan na mjestu");
        assertEquals(demoSources, onNode("cd " + BASE + "/demo && sha256sum compose.override.yml whoami.conf motd"
                + " app.env _data/files/index.txt"), "izvorne datoteke koje spaas ne piše su promijenjene");
        assertTrue(onNode("ls /backups/adopt/demo/*/source.tgz").contains("source.tgz"));
        assertFalse(onNode("tar -tzf $(ls /backups/adopt/demo/*/source.tgz | tail -n 1)").contains("index.txt"),
                "_data nije dio arhive izvornog direktorija");

        // 5b. shop bez domene u novi direktorij: kontejner shop-web-1 postaje shop-app-web-1, ručna ruta se prepisuje
        ConversionPlan sp = conversion.plan(SHOP_SVC, null, null, null);
        assertFalse(sp.inPlace());
        assertEquals(Map.of("shop-web-1", "shop-app-web-1"), sp.upstreamRenames());
        Job.Snapshot shop = awaitJob(conversion.start(SHOP_SVC, null, null, null, "e2e"));
        assertEquals(Job.OK, shop.status(), shop.log());
        assertTrue(httpsOnNode("shop.test.local", "/").contains("Name: shop"));
        assertNotEquals("200", httpOnNode(8082), "port 8082 i dalje odgovara");
        assertEquals("true", onNode("docker inspect -f '{{.State.Running}}' shop-app-web-1").strip());

        // 6. pokvarena provjera domene (pogrešan port) → povratak, izvorni projekt radi
        Job.Snapshot broken = awaitJob(conversion.start(BROKEN_SVC, "broken.test.local", "web", 81, "e2e"));
        assertEquals(Job.ROLLED_BACK, broken.status(), broken.log());
        assertEquals("200", httpOnNode(8081));
        assertEquals("unless-stopped",
                onNode("docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' broken-web-1").strip(),
                "povratak vraća restart politiku");
        git.fetchAndFastForward();
        ServiceSpec brokenSpec = ClusterState.load(git).services().get(BROKEN_SVC);
        assertEquals(ServiceSpec.Adoption.State.UNMANAGED, brokenSpec.adoption().state());
        assertEquals("broken", brokenSpec.adoption().project());
        // usklađeni servis i dalje radi nakon povratka drugog
        assertTrue(httpsOnNode("demo.test.local", "/").contains("Name: " + TOKEN));

        // 7. povratak usklađivanja na mjestu (projekt == servis): anonimni volumen je očuvan, mreže rolly_internal
        // nema, a kopija imenovanog volumena ne ostaje u _data (ponovni pokušaj zadržava imena)
        String anonVolume = onNode("docker inspect -f '{{range .Mounts}}{{if eq .Destination \"/anon\"}}{{.Name}}"
                + "{{end}}{{end}}' rolly-web-1").strip();
        assertFalse(anonVolume.isEmpty(), "rolly-web-1 nema anonimni volumen");
        onNode("docker run --rm -v " + anonVolume + ":/v alpine:3.20 sh -c 'echo sacuvano > /v/keep'");
        ConversionPlan rp = conversion.plan(ROLLY_SVC, "rolly.test.local", "web", 81);
        assertTrue(rp.inPlace(), rp.notes().toString());
        Job.Snapshot rolly = awaitJob(conversion.start(ROLLY_SVC, "rolly.test.local", "web", 81, "e2e"));
        assertEquals(Job.ROLLED_BACK, rolly.status(), rolly.log());
        assertEquals("200", httpOnNode(8083));
        // vraćeni izvorni kontejner stvarno montira izvorni anonimni volumen i vidi njegove podatke (kroz sam
        // kontejner, ne preko imena volumena)
        assertRollyKeepsAnonymousVolume(anonVolume);
        // ručni compose up -d nakon povratka (učitava compose.override.yml) i dalje ga vidi
        onNode("cd " + BASE + "/rolly && docker compose up -d --force-recreate --wait");
        assertRollyKeepsAnonymousVolume(anonVolume);
        assertEquals("200", httpOnNode(8083));
        assertFalse(onNode("docker network ls --format '{{.Name}}'").lines().anyMatch("rolly_internal"::equals),
                "mreža rolly_internal nije uklonjena: " + rolly.log());
        // kopija koju je napravio ovaj pokušaj premještena je u <bkp>/stale-<dir> (a ne obrisana)
        String copyDir = move(rp, "vol:rolly_named").substring(move(rp, "vol:rolly_named").indexOf("_data/") + 6);
        assertTrue(onNode("ls -d /backups/adopt/rolly/*/stale-" + copyDir).contains("/stale-" + copyDir), rolly.log());
        assertEquals(ROLLY_COMPOSE, onNode("cat " + BASE + "/rolly/compose.yml"), "izvorni compose nije vraćen");
        // nikakvih zaostalih direktorija u _data: ponovni pokušaj zadržava imena (nema web-2)
        assertEquals("", onNode("ls -A " + BASE + "/rolly/_data 2>/dev/null; true").strip(), rolly.log());
    }

    private static void assertRollyKeepsAnonymousVolume(String anonVolume) throws Exception {
        assertEquals(anonVolume, onNode("docker inspect -f '{{range .Mounts}}{{if eq .Destination \"/anon\"}}{{.Name}}"
                + "{{end}}{{end}}' rolly-web-1").strip(), "kontejner ne montira izvorni anonimni volumen");
        assertEquals("sacuvano\n", onNode("docker run --rm --volumes-from rolly-web-1 alpine:3.20 cat /anon/keep"),
                "kontejner ne vidi podatke anonimnog volumena");
    }

    private static String move(ConversionPlan p, String prefix) {
        return p.volumeMoves().stream().filter(m -> m.startsWith(prefix + " -> ")).findFirst()
                .orElseThrow(() -> new AssertionError("nema premještanja " + prefix + ": " + p.volumeMoves()));
    }

    private static Job.Snapshot awaitJob(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(JOB_TIMEOUT), "posao nije završio: " + job.snapshot().log());
        return job.snapshot();
    }

    /** Hashevi datoteka ispod /apps i stanje kontejnera. */
    private static String nodeFingerprint() throws Exception {
        return onNode("find " + BASE + " -type f -exec sha256sum {} + | sort")
                + onNode("docker ps -a --format '{{.Names}} {{.State}} {{.Ports}}' | sort");
    }

    /** HTTP kod s noda za {@code http://127.0.0.1:<port>/} ({@code 000} kad nitko ne odgovara). */
    private static String httpOnNode(int port) throws Exception {
        Container.ExecResult r = node.execInContainer("sh", "-c",
                "curl -s -o /dev/null --max-time 5 -w '%{http_code}' http://127.0.0.1:" + port + "/");
        return r.getStdout().strip();
    }

    /** Tijelo HTTPS odgovora s noda (kroz Caddy na 127.0.0.1:443); čeka dok odgovor nije 200. */
    private static String httpsOnNode(String host, String path) throws Exception {
        String cmd = "curl -sk --max-time 10 -w '\\n%{http_code}' --resolve " + host + ":443:127.0.0.1 https://"
                + host + path;
        String last = "";
        for (int i = 0; i < 30; i++) {
            Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
            last = r.getStdout() + r.getStderr();
            int nl = r.getStdout().lastIndexOf('\n');
            if (nl >= 0 && r.getStdout().substring(nl + 1).equals("200")) {
                return r.getStdout().substring(0, nl);
            }
            Thread.sleep(2000);
        }
        throw new AssertionError("https://" + host + path + " nije vratio 200: " + last);
    }

    private static void put(String path, String content) {
        node.copyFileToContainer(Transferable.of(content.getBytes(StandardCharsets.UTF_8), 0644), path);
    }

    private static String onNode(String cmd) throws IOException, InterruptedException {
        Container.ExecResult r = node.execInContainer("sh", "-c", cmd);
        assertEquals(0, r.getExitCode(), cmd + ": " + r.getStdout() + r.getStderr());
        return r.getStdout();
    }
}
