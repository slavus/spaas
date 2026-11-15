package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class ServiceDeployerTest {

    private static final String COMPOSE = """
            services:
              app:
                image: example/app:1
                volumes:
                  - ./_data/app:/var/lib/app
              db:
                image: postgres:16
                labels:
                  spaas.backup: postgres
                volumes:
                  - ./_data/pg:/var/lib/postgresql/data
            networks:
              edge:
                external: true
            """;
    private static final String PREFIX = "docker compose -f /srv/spaas/shop/compose.yml --project-name shop";

    private static ServiceSpec spec(String domain) {
        return new ServiceSpec("shop", "n1", Map.of(), domain, null, null, null, List.of());
    }

    private final List<Duration> sleeps = new ArrayList<>();
    private final ServiceDeployer deployer =
            new ServiceDeployer(sleeps::add, Duration.ofSeconds(2), Duration.ofSeconds(120));

    private DeployResult run(RecordingExecutor ex, ServiceSpec spec) {
        return deployer.deploy(ex, "/srv/spaas", spec, COMPOSE.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()).with("A", "b"));
    }

    private static RecordingExecutor allRunning() {
        return new RecordingExecutor().when("ps --format json", new ExecResult(0, """
                {"Service":"app","State":"running","Health":""}
                {"Service":"db","State":"running","Health":"healthy"}
                """, ""));
    }

    @Test
    void deployRunsCommandsInOrder() {
        var ex = allRunning();
        DeployResult r = run(ex, spec("shop.example.com"));

        assertTrue(r.ok(), r.error());
        assertEquals(List.of(
                "mkdir -p /srv/spaas/shop /srv/spaas/shop/_data/app /srv/spaas/shop/_data/pg",
                "docker network inspect edge >/dev/null 2>&1 || docker network create edge",
                PREFIX + " pull",
                PREFIX + " up -d db",
                PREFIX + " ps --format json",
                PREFIX + " up -d --remove-orphans",
                PREFIX + " ps --format json"), ex.commands());
        // zapisi dolaze nakon mkdira i prije prve docker naredbe
        assertEquals(1, ex.events().indexOf(ex.writes().get(0)));
        assertEquals(List.of("/srv/spaas/shop/compose.yml", "/srv/spaas/shop/app.yml", "/srv/spaas/shop/.env"),
                ex.writes().stream().map(RecordingExecutor.Event::path).toList());
        assertEquals(4, ex.events().indexOf(ex.events().stream()
                .filter(e -> !e.isWrite() && e.command().startsWith("docker network")).findFirst().get()));
    }

    /** Kontejner bez certifikata (kuka isporuke) se ne pokreće ni ne čeka; ostali da, nakon zapisa datoteka. */
    @Test
    void deployDefersContainersWithoutCert() {
        var ex = allRunning();
        List<Integer> calledAt = new ArrayList<>();
        ServiceDeployer.useCertGate((e, base, spec, compose, env, log) -> {
            calledAt.add(ex.events().size());
            return java.util.Set.of("app");
        });
        try {
            DeployResult r = run(ex, spec("shop.example.com"));
            assertTrue(r.ok(), r.error());
        } finally {
            ServiceDeployer.useCertGate(null);
        }
        assertEquals(List.of(4), calledAt, "nakon mkdira i triju zapisa, prije docker naredbi");
        assertTrue(ex.commands().contains(PREFIX + " up -d --remove-orphans db"), ex.commands().toString());
        assertTrue(ex.commands().stream().noneMatch(c -> c.endsWith(" up -d --remove-orphans")));
    }

    @Test
    void failedDeployCancelsCertWait() {
        var ex = allRunning().when(" pull", new ExecResult(1, "", "pull access denied"));
        List<String> cancelled = new ArrayList<>();
        ServiceDeployer.useCertGate(new ServiceDeployer.CertGate() {
            @Override
            public java.util.Set<String> beforeStart(net.slavus.spaas.node.NodeExecutor e, String base,
                    ServiceSpec spec, byte[] compose, EnvFile env, StringBuilder log) {
                return java.util.Set.of("app");
            }

            @Override
            public void deployFailed(String service) {
                cancelled.add(service);
            }
        });
        try {
            assertFalse(run(ex, spec("shop.example.com")).ok());
        } finally {
            ServiceDeployer.useCertGate(null);
        }
        assertEquals(List.of("shop"), cancelled);
    }

    /**
     * Bind datoteka ({@code ./_data/<dir>/<datoteka>}, kako je piše uvoz i usklađivanje) već postoji na nodeu;
     * {@code mkdir -p} na njoj pada ("File exists"), pa se stvara samo njezin roditelj.
     */
    @Test
    void fileBindCreatesOnlyParentDirectory() {
        var ex = new RecordingExecutor().when("ps --format json",
                new ExecResult(0, "{\"Service\":\"web\",\"State\":\"running\",\"Health\":\"\"}\n", ""));
        String compose = """
                services:
                  web:
                    image: traefik/whoami
                    volumes:
                      - ./_data/web:/data
                      - ./_data/web-2/whoami.conf:/etc/whoami.conf:ro
                      - ./_data/web-3/Caddyfile:/etc/caddy/Caddyfile
                """;
        DeployResult r = deployer.deploy(ex, "/srv/spaas", spec(null), compose.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()));

        assertTrue(r.ok(), r.error());
        assertEquals("mkdir -p /srv/spaas/shop /srv/spaas/shop/_data/web /srv/spaas/shop/_data/web-2"
                + " /srv/spaas/shop/_data/web-3", ex.commands().get(0));
    }

    @Test
    void notExposedSkipsEdgeNetwork() {
        var ex = allRunning();
        assertTrue(run(ex, spec(null)).ok());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("network")));
    }

    @Test
    void stopsOnPullFailure() {
        var ex = allRunning().when(" pull", new ExecResult(1, "", "pull access denied"));
        DeployResult r = run(ex, spec(null));

        assertFalse(r.ok());
        assertTrue(r.error().contains("pull access denied"));
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains(" up ")));
    }

    @Test
    void envWrittenWith0600() {
        var ex = allRunning();
        run(ex, spec(null));

        var writes = ex.writes();
        assertEquals("0644", writes.get(0).mode());
        assertEquals("0644", writes.get(1).mode());
        assertEquals("/srv/spaas/shop/.env", writes.get(2).path());
        assertEquals("0600", writes.get(2).mode());
        assertEquals("A=b\n", new String(writes.get(2).content(), StandardCharsets.UTF_8));
    }

    @Test
    void waitsUntilHealthyThenSucceeds() {
        int[] calls = {0};
        var ex = new RecordingExecutor().when(c -> c.endsWith("ps --format json"), () -> {
            String health = ++calls[0] < 3 ? "starting" : "healthy";
            return new ExecResult(0, "[{\"Service\":\"app\",\"State\":\"running\",\"Health\":\"\"},"
                    + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"" + health + "\"}]", "");
        });
        DeployResult r = run(ex, spec(null));

        assertTrue(r.ok(), r.error());
        assertEquals(List.of(Duration.ofSeconds(2), Duration.ofSeconds(2)), sleeps);
    }

    @Test
    void timeoutNamesNotReadyContainers() {
        var ex = new RecordingExecutor().when("ps --format json", new ExecResult(0,
                "{\"Service\":\"app\",\"State\":\"restarting\",\"Health\":\"\"}\n"
                        + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"healthy\"}\n", ""));
        DeployResult r = run(ex, spec(null));

        assertFalse(r.ok());
        assertTrue(r.error().contains("app"));
        assertFalse(r.error().contains("db,"));
        assertEquals(60, sleeps.size());
    }

    @Test
    void volumeWithDotDotIsRefusedBeforeAnyCommand() {
        var ex = allRunning();
        String evil = COMPOSE.replace("./_data/app:", "./_data/../../x:");
        DeployResult r = deployer.deploy(ex, "/srv/spaas", spec(null), evil.getBytes(StandardCharsets.UTF_8),
                new byte[0], new EnvFile(List.of()));

        assertFalse(r.ok());
        assertTrue(r.error().contains("./_data/../../x"), r.error());
        assertTrue(ex.events().isEmpty(), ex.events().toString());
    }

    @Test
    void shellArgumentsAreQuoted() {
        var ex = allRunning();
        var odd = new ServiceSpec("shop", "n1", Map.of(), null, null, null, null, List.of());
        deployer.deploy(ex, "/srv/my apps", odd, COMPOSE.getBytes(StandardCharsets.UTF_8), new byte[0],
                new EnvFile(List.of()));
        assertTrue(ex.commands().get(0).contains("'/srv/my apps/shop'"));
        assertTrue(ex.commands().get(1).contains("-f '/srv/my apps/shop/compose.yml'"));
    }

    /**
     * Spec 7: kontejneri baza prvi, i aplikacija se ne pokreće dok baza nije healthy; baza smije čekati do 180 s,
     * dulje od ostalih kontejnera (120 s).
     */
    @Test
    void databasesStartFirstAndMustBeHealthy() {
        ServiceDeployer slowDb = new ServiceDeployer(sleeps::add, Duration.ofSeconds(2), Duration.ofSeconds(120),
                Duration.ofSeconds(180));
        int[] polls = {0};
        // baza postaje healthy tek nakon 150 s (75 provjera): dulje od 120 s, kraće od 180 s
        var ex = new RecordingExecutor().when(c -> c.endsWith("ps --format json"), () -> {
            String health = ++polls[0] <= 75 ? "starting" : "healthy";
            return new ExecResult(0, "{\"Service\":\"app\",\"State\":\"running\",\"Health\":\"\"}\n"
                    + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"" + health + "\"}\n", "");
        });
        DeployResult r = slowDb.deploy(ex, "/srv/spaas", spec(null), COMPOSE.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()));

        assertTrue(r.ok(), r.error());
        List<String> cmds = ex.commands();
        int dbUp = cmds.indexOf(PREFIX + " up -d db");
        int appUp = cmds.indexOf(PREFIX + " up -d --remove-orphans");
        assertTrue(dbUp >= 0 && appUp > dbUp, cmds.toString());
        // sve provjere zdravlja baze prije pokretanja ostalih
        assertEquals(76, cmds.subList(dbUp, appUp).stream().filter(c -> c.endsWith("ps --format json")).count());

        // baza koja ni nakon 180 s nije healthy: ostali kontejneri se ne pokreću
        sleeps.clear();
        var never = new RecordingExecutor().when("ps --format json", new ExecResult(0,
                "{\"Service\":\"app\",\"State\":\"running\",\"Health\":\"\"}\n"
                        + "{\"Service\":\"db\",\"State\":\"running\",\"Health\":\"unhealthy\"}\n", ""));
        DeployResult failed = slowDb.deploy(never, "/srv/spaas", spec(null), COMPOSE.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()));
        assertFalse(failed.ok());
        assertTrue(failed.error().contains("180 s") && failed.error().contains("db (unhealthy)"), failed.error());
        assertEquals(90, sleeps.size());
        assertTrue(never.commands().stream().noneMatch(c -> c.contains("--remove-orphans")), never.commands().toString());
    }

    /** Labela {@code spaas.owner}: novi {@code _data/<dir>} dobiva vlasnika prije prvog starta; postojeći se ne dira. */
    @Test
    void ownerLabelChownsNewDataDirBeforeFirstStart() {
        var ex = allRunning();
        String owned = COMPOSE.replace("spaas.backup: postgres\n",
                "spaas.backup: postgres\n      spaas.owner: \"999:999\"\n");
        DeployResult r = deployer.deploy(ex, "/srv/spaas", spec(null), owned.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()));

        assertTrue(r.ok(), r.error());
        assertEquals("mkdir -p /srv/spaas/shop /srv/spaas/shop/_data/app", ex.commands().get(0));
        assertEquals("test -e /srv/spaas/shop/_data/pg || { mkdir -p /srv/spaas/shop/_data/pg"
                + " && chown 999:999 /srv/spaas/shop/_data/pg; }", ex.commands().get(1));
        assertTrue(ex.commands().indexOf(PREFIX + " pull") > 1);

        // vlasnik mora biti uid ili uid:gid (ide u shell)
        var bad = allRunning();
        String evil = COMPOSE.replace("spaas.backup: postgres\n",
                "spaas.backup: postgres\n      spaas.owner: \"0; rm -rf /\"\n");
        DeployResult refused = deployer.deploy(bad, "/srv/spaas", spec(null), evil.getBytes(StandardCharsets.UTF_8),
                new byte[0], new EnvFile(List.of()));
        assertFalse(refused.ok());
        assertTrue(refused.error().contains("spaas.owner"), refused.error());
        assertTrue(bad.events().isEmpty(), bad.events().toString());
    }

    /** postInstall: tajne nikad u naredbenom retku (ps na nodeu) ni u logu; skripta ih čita iz okoline kontejnera. */
    @Test
    void postInstallKeepsSecretsOffTheCommandLineAndLog() {
        String secret = "Tajna1234567890abcdefghijklmnopq";
        var ex = new RecordingExecutor().when(" exec ", new ExecResult(0, "created admin with " + secret + "\n", ""));
        DeployResult r = deployer.postInstall(ex, "/srv/spaas", "shop", List.of(new ServiceDeployer.ExecStep("app",
                "git", "exec 'gitea' 'admin' '--password' \"$GITEA_ADMIN_PASSWORD\"")), List.of(secret));

        assertTrue(r.ok(), r.error());
        assertEquals(List.of(PREFIX + " exec -T -u git app sh -c "
                + "'exec '\\''gitea'\\'' '\\''admin'\\'' '\\''--password'\\'' \"$GITEA_ADMIN_PASSWORD\"'"), ex.commands());
        assertFalse(r.log().contains(secret), r.log());
        assertTrue(r.log().contains("created admin with ***"), r.log());

        var failing = new RecordingExecutor().when(" exec ", new ExecResult(1, "", "bad password " + secret));
        DeployResult f = deployer.postInstall(failing, "/srv/spaas", "shop",
                List.of(new ServiceDeployer.ExecStep("app", null, "true")), List.of(secret));
        assertFalse(f.ok());
        assertFalse(f.error().contains(secret) || f.log().contains(secret), f.error());
        assertEquals(PREFIX + " exec -T app sh -c true", failing.commands().get(0));
    }

    /** Koraci instalacije za pregled u čarobnjaku, istim redom kojim ih {@link ServiceDeployer#deploy} izvodi. */
    @Test
    void installStepsFollowDeployOrder() {
        String owned = COMPOSE.replace("spaas.backup: postgres\n",
                "spaas.backup: postgres\n      spaas.owner: \"999:999\"\n");
        List<String> steps = ServiceDeployer.installSteps("/srv/spaas", spec("shop.example.com"),
                owned.getBytes(StandardCharsets.UTF_8));

        assertEquals(List.of(
                "mkdir -p /srv/spaas/shop /srv/spaas/shop/_data/app",
                "mkdir -p /srv/spaas/shop/_data/pg && chown 999:999 /srv/spaas/shop/_data/pg",
                "compose.yml, app.yml i .env (0600) u /srv/spaas/shop",
                "docker network create edge (ako ne postoji)",
                "docker compose pull",
                "docker compose up -d db, čekaj healthy (do 180 s)",
                "docker compose up -d, čekaj da su svi kontejneri spremni (health check)"), steps);
    }

    @Test
    void composeWithoutEdgeNetworkDoesNotCreateIt() {
        // ne-edge node u WireGuard načinu: izloženi kontejner objavljuje port na wg IP-u, mreže edge nema
        var ex = allRunning();
        String wg = COMPOSE.replace("networks:\n  edge:\n    external: true\n", "")
                .replace("  app:\n", "  app:\n    ports: [\"10.10.0.2:18000:80\"]\n");
        DeployResult r = deployer.deploy(ex, "/srv/spaas", spec("shop.example.com"), wg.getBytes(StandardCharsets.UTF_8),
                "name: shop\n".getBytes(StandardCharsets.UTF_8), new EnvFile(List.of()).with("A", "b"));

        assertTrue(r.ok(), r.error());
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("network")), ex.commands().toString());
    }
}
