package net.slavus.spaas.e2e;

import static net.slavus.spaas.e2e.ControllerContainerSupport.ADMIN;
import static net.slavus.spaas.e2e.ControllerContainerSupport.LABEL_KEY;
import static net.slavus.spaas.e2e.ControllerContainerSupport.LABEL_VALUE;
import static net.slavus.spaas.e2e.ControllerContainerSupport.V_A;
import static net.slavus.spaas.e2e.ControllerContainerSupport.V_B;
import static net.slavus.spaas.e2e.ControllerContainerSupport.V_BAD;
import static net.slavus.spaas.e2e.ControllerContainerSupport.WHOAMI;
import static net.slavus.spaas.e2e.ControllerContainerSupport.await;
import static net.slavus.spaas.e2e.ControllerContainerSupport.controller;
import static net.slavus.spaas.e2e.ControllerContainerSupport.on;
import static net.slavus.spaas.e2e.ControllerContainerSupport.run;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.restassured.path.json.JsonPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.e2e.ControllerContainerSupport.Api;
import net.slavus.spaas.e2e.ControllerContainerSupport.Out;
import net.slavus.spaas.e2e.ControllerContainerSupport.Resp;
import net.slavus.spaas.node.SshKeys;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.utility.MountableFile;

/**
 * Instalacija jednom naredbom, čarobnjak postavljanja, jezik i nadogradnja samog spaasa s povratkom, s kontrolerom kao
 * kontejnerom (JVM image iz {@code Dockerfile.jvm}, {@code -Xmx256m}) na jednom dind „serveru“
 * ({@code Dockerfile.wg}: dind, sshd, {@code ss}). Uz njega su {@code registry:2.8.3} (http, {@code insecure} u dindu i u
 * {@code cluster.yml}) s imageovima kontrolera {@value ControllerContainerSupport#V_A}, {@value
 * ControllerContainerSupport#V_B} i {@value ControllerContainerSupport#V_BAD} ({@code ENTRYPOINT false}),
 * {@code spaas-node} i {@code spaas-caddy}, te drugi dind kontejner s bare repoom klastera preko {@code ssh://}.
 *
 * <p>Server je alpine; {@code /etc/os-release} se zamjenjuje Ubuntu 24.04 (Docker je već tu, pa install.sh ne
 * instalira pakete; instalacija Dockera nije pokrivena). install.sh se izvodi kao {@code cat install.sh | sh} (stdin je
 * skripta). API ide kroz {@code curl} na {@code 127.0.0.1:8080} servera, kao kroz SSH tunel. Testovi idu redom i dijele
 * stanje.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class InstallUpgradeE2EIT {

    static final String SUBNET = "10.213.91.0/24";
    static final String REGISTRY_IP = "10.213.91.3";
    static final String REPO_IP = "10.213.91.4";
    static final String SERVER_IP = "10.213.91.10";
    static final String REGISTRY = REGISTRY_IP + ":5000";
    static final String PREFIX = REGISTRY + "/spaas";
    static final String REPO = "ssh://root@" + REPO_IP + "/srv/spaas.git";
    static final String BASE = "test.local";
    static final String GUI_HOST = "spaas." + BASE;
    static final String ADMIN_PASSWORD = "Admin-Lozinka-e2e-instalacija-2026";
    static final String SVC = "web";
    static final String DIR = "/apps/spaas";
    static final String STATE = DIR + "/_data/state";
    static final Duration T = Duration.ofMinutes(10);

    static Path tmp;
    static Network network;
    static final List<GenericContainer<?>> containers = new ArrayList<>();
    static GenericContainer<?> registry;
    static GenericContainer<?> repo;
    static GenericContainer<?> server;
    static List<String> images = List.of();
    static String archiveSha;
    static Api api;
    static String webContainer;
    static String formatBefore;

    @BeforeAll
    static void start() throws Exception {
        Assumptions.assumeTrue(ControllerContainerSupport.freeGb("/home") >= 3, "manje od 3 GB slobodno na /home");
        Assumptions.assumeTrue(ControllerContainerSupport.freeGb("/var") >= 3, "manje od 3 GB slobodno na /var");
        tmp = Files.createTempDirectory("spaas-e2e-install");
        images = ControllerContainerSupport.buildImages(PREFIX);

        network = Network.builder().createNetworkCmdModifier(cmd -> cmd.withLabels(Map.of(LABEL_KEY, LABEL_VALUE))
                .withIpam(new com.github.dockerjava.api.model.Network.Ipam().withConfig(
                        new com.github.dockerjava.api.model.Network.Ipam.Config().withSubnet(SUBNET))))
                .build();
        String bootKey = SshKeys.publicOpenSsh(SshKeys.generateEd25519());
        registry = new GenericContainer<>("registry:2.8.3")
                .withNetwork(network)
                .withLabel(LABEL_KEY, LABEL_VALUE)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(REGISTRY_IP))
                .waitingFor(Wait.forLogMessage(".*listening on.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
        repo = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node")))
                .withNetwork(network)
                .withLabel(LABEL_KEY, LABEL_VALUE)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(REPO_IP))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", bootKey)
                .withEnv("DOCKERD_ARGS", "--insecure-registry=" + REGISTRY)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        server = new GenericContainer<>(new ImageFromDockerfile("spaas-e2e-wg-node", false)
                        .withFileFromPath(".", Path.of("src/test/docker/node"))
                        .withDockerfilePath("Dockerfile.wg"))
                .withNetwork(network)
                .withLabel(LABEL_KEY, LABEL_VALUE)
                .withCreateContainerCmdModifier(c -> c.withIpv4Address(SERVER_IP))
                .withPrivilegedMode(true)
                .withEnv("AUTHORIZED_KEY", bootKey)
                .withEnv("DOCKERD_ARGS", "--insecure-registry=" + REGISTRY)
                .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
        containers.addAll(List.of(registry, repo, server));
        Startables.deepStart(registry, repo, server).join();

        // registry: svi imageovi spaasa (guraju se iz repo dinda, koji registry vidi kao insecure)
        ControllerContainerSupport.load(tmp, repo, images);
        StringBuilder push = new StringBuilder();
        for (String i : images) push.append("docker push -q ").append(i).append(" >/dev/null && ");
        on(repo, push + "true");
        on(repo, "docker image rm " + String.join(" ", images) + " >/dev/null");
        on(repo, "git init -q --bare -b main /srv/spaas.git");

        // server: arhiva imageova za install.sh (samo kontroler a, sa sažetkom), whoami za servis, Ubuntu os-release
        Path archive = tmp.resolve("spaas-images.tar");
        ControllerContainerSupport.check(ControllerContainerSupport.host(600, "docker", "save", "-o",
                archive.toString(), controller(PREFIX, V_A)), "docker save");
        archiveSha = ControllerContainerSupport.check(ControllerContainerSupport.host(120, "sha256sum",
                archive.toString()), "sha256sum").out().split("\\s+")[0];
        server.copyFileToContainer(MountableFile.forHostPath(archive), "/root/spaas-images.tar");
        Files.delete(archive);
        ControllerContainerSupport.load(tmp, server, List.of(WHOAMI));
        on(server, "rm -f /etc/os-release && printf 'ID=ubuntu\\nVERSION_ID=\"24.04\"\\nUBUNTU_CODENAME=noble\\n'"
                + " > /etc/os-release");
        server.copyFileToContainer(MountableFile.forHostPath(Path.of("../deploy/install/install.sh"), 0755),
                "/root/install.sh");
        api = new Api(server, 8080);
    }

    @AfterAll
    static void stop() throws Exception {
        if (server != null && server.isRunning()) {
            System.out.println("== log kontrolera\n" + run(server, "docker logs --tail 200 spaas-controller-1 2>&1").out());
            System.out.println("== helper.log\n" + run(server, "cat " + STATE + "/upgrade/*/helper.log").out());
        }
        for (GenericContainer<?> c : containers.reversed()) {
            try {
                c.stop();
            } catch (RuntimeException e) {
                // ryuk čisti ostatke
            }
        }
        if (network != null) network.close();
        ControllerContainerSupport.removeImages(images);
        if (tmp != null) {
            try (var walk = Files.walk(tmp)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /**
     * {@code cat install.sh | sh} s arhivom imageova: kontroler a u načinu postavljanja, GUI samo na
     * {@code 127.0.0.1:8080}, {@code GET /api/public} daje {@code setupRequired: true}; token je samo u {@code .env}
     * (0600).
     */
    @Test
    @Order(1)
    void installFromScratch() throws Exception {
        Out out = install();
        assertEquals(0, out.code(), out.out());
        assertTrue(out.out().contains("setup mode"), out.out());
        String token = env("SPAAS_SETUP_TOKEN");
        assertTrue(token.length() >= 32, token);
        assertTrue(out.out().contains("/setup#" + token), out.out());
        assertEquals("600", on(server, "stat -c %a " + DIR + "/.env").strip());
        assertEquals(controller(PREFIX, V_A), env("SPAAS_CONTROLLER_IMAGE"));
        assertEquals(PREFIX, env("SPAAS_IMAGES_PREFIX"));
        assertEquals(SERVER_IP, env("SPAAS_SETUP_PUBLIC_ADDRESS"));
        // otisci host ključeva servera iz /etc/ssh (bez TOFU-a)
        assertTrue(env("SPAAS_SETUP_EDGE_HOSTKEYS").contains(edgeEd25519()), env("SPAAS_SETUP_EDGE_HOSTKEYS"));
        String ports = on(server, "docker port spaas-controller-1 8080").strip();
        assertEquals("127.0.0.1:8080", ports);
        JsonPath pub = api.get("/api/public").ok();
        assertTrue(pub.getBoolean("setupRequired"), pub.prettify());
        // ključ kontrolera je u authorized_keys roota (kontroler ulazi SSH-om na vlastiti host)
        assertTrue(on(server, "cat /root/.ssh/authorized_keys").contains("spaas-controller"));
        assertTrue(on(server, "test -f /apps/caddy/compose.yml && echo da").contains("da"));
    }

    /**
     * Čarobnjak: otisak git poslužitelja, pristup deploy ključem, {@code POST /api/setup} ({@code tls internal}) →
     * Caddy pokrenut, kontroler se ponovno pokrene u normalnom načinu, token je obrisan, admin se prijavljuje (TOTP),
     * otisak edgea u {@code nodes/edge.yml} je ključ hosta, a GUI se kroz Caddy poslužuje na {@code https://spaas.<baza>}.
     */
    @Test
    @Order(2)
    void setupWizard() throws Exception {
        Map<String, String> h = Map.of("X-Spaas-Setup-Token", env("SPAAS_SETUP_TOKEN"));
        Resp wrong = api.call("GET", "/api/setup", null, Map.of("X-Spaas-Setup-Token", "krivi-token"));
        assertEquals(401, wrong.status(), wrong.body());
        JsonPath info = api.call("GET", "/api/setup", null, h).ok();
        String pub = info.getString("sshPublicKey");
        assertTrue(pub.startsWith("ssh-ed25519 "), pub);
        on(repo, "printf '%s\\n' '" + pub + "' >> /root/.ssh/authorized_keys");
        String bootBefore = api.get("/api/public").ok().getString("bootId");

        JsonPath probe = api.call("POST", "/api/setup/repo-probe", Map.of("repo", REPO), h).ok();
        String hostKey = probe.getString("hostKey");
        String type = hostKey.split(" ")[0];
        String file = switch (type) {
            case "ssh-ed25519" -> "ed25519";
            case "ssh-rsa" -> "rsa";
            default -> "ecdsa";
        };
        assertEquals(on(repo, "ssh-keygen -lf /etc/ssh/ssh_host_" + file + "_key.pub | awk '{print $2}'").strip(),
                probe.getString("fingerprint"));
        JsonPath access = api.call("POST", "/api/setup/repo-probe", Map.of("repo", REPO, "hostKey", hostKey), h).ok();
        assertTrue(access.getBoolean("reachable"), access.prettify());

        Map<String, Object> req = new LinkedHashMap<>();
        req.put("baseDomain", BASE);
        req.put("acmeEmail", "admin@" + BASE);
        req.put("tls", "internal");
        req.put("repo", REPO);
        req.put("repoHostKey", hostKey);
        req.put("adminPassword", ADMIN_PASSWORD);
        req.put("language", "hr");
        // javna adresa servera koju je install.sh prepoznao (izvor zadane rute) i koju čarobnjak nudi
        assertEquals(SERVER_IP, info.getString("publicAddress"), info.prettify());
        req.put("publicAddress", info.getString("publicAddress"));
        Resp done = api.call("POST", "/api/setup", req, h);
        assertEquals(202, done.status(), done.body());
        assertEquals("started", done.json().getString("caddy"), done.body());

        JsonPath after = await("kontroler u normalnom načinu", Duration.ofMinutes(4), () -> api.get("/api/public"),
                r -> r.status() == 200 && !r.json().getBoolean("setupRequired")
                        && !bootBefore.equals(r.json().getString("bootId"))).json();
        assertEquals("hr", after.getString("defaultLanguage"));
        assertEquals("", env("SPAAS_SETUP_TOKEN"));
        api.login(ADMIN, ADMIN_PASSWORD);
        assertEquals(ADMIN, api.get("/api/auth/me").ok().getString("username"));

        // host ključ edgea: kontroler je prihvatio upravo ključ hosta (/etc/ssh), nikad ponuđeni bez provjere
        String edgeYml = on(repo, "git --git-dir=/srv/spaas.git show main:nodes/gateway.yml");
        String accepted = edgeYml.lines().filter(l -> l.startsWith("hostKey: ")).findFirst().orElseThrow()
                .substring("hostKey: ".length()).strip();
        String hostKeys = on(server, "for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf $f; done");
        assertTrue(hostKeys.lines().anyMatch(l -> l.split(" ")[1].equals(accepted)), accepted + " / " + hostKeys);
        assertTrue(edgeYml.contains("address: host.docker.internal"), edgeYml);
        assertTrue(edgeYml.contains("publicAddress: " + SERVER_IP), edgeYml);
        assertTrue(on(repo, "git --git-dir=/srv/spaas.git log --format=%s main").contains("init klastera"));

        String gui = await("GUI kroz Caddy", Duration.ofMinutes(2), () -> run(server, "curl -sk --max-time 10 "
                + "--resolve " + GUI_HOST + ":443:127.0.0.1 https://" + GUI_HOST + "/").out(),
                s -> s.toLowerCase(java.util.Locale.ROOT).contains("<!doctype html"));
        assertTrue(gui.contains("_app/immutable"), gui);
    }

    /** Jezik korisnika ({@code ar}), zadani jezik klastera ({@code de}) i chunk kataloga {@code ar} kroz Caddy. */
    @Test
    @Order(3)
    void languageSwitch() throws Exception {
        Resp lang = api.put("/api/auth/lang", Map.of("lang", "ar"));
        assertEquals(204, lang.status(), lang.body());
        assertEquals("ar", api.get("/api/auth/me").ok().getString("lang"));
        assertEquals(422, api.put("/api/auth/lang", Map.of("lang", "xx")).status());

        JsonPath settings = api.get("/api/cluster/settings").ok();
        Map<String, Object> put = new LinkedHashMap<>();
        put.put("expectedHead", settings.getString("head"));
        put.put("baseDomain", settings.getString("baseDomain"));
        put.put("acmeEmail", settings.getString("acmeEmail"));
        put.put("defaultLanguage", "de");
        Resp saved = api.put("/api/cluster/settings", put);
        assertEquals(200, saved.status(), saved.body());
        assertEquals("de", api.get("/api/public").ok().getString("defaultLanguage"));

        String chunk = ControllerContainerSupport.catalogChunk("ar");
        String headers = run(server, "curl -sk -o /dev/null -D - --max-time 10 --resolve " + GUI_HOST
                + ":443:127.0.0.1 https://" + GUI_HOST + chunk).out();
        assertTrue(headers.startsWith("HTTP/2 200") || headers.startsWith("HTTP/1.1 200"), chunk + ": " + headers);
        assertTrue(headers.toLowerCase(java.util.Locale.ROOT).contains("javascript"), headers);
    }

    /**
     * Nadogradnja na b: servis stvoren prije nadogradnje ostaje (isti kontejner), izmjene za vrijeme nadogradnje daju
     * 409 {@code RESTART_PENDING}, nakon restarta {@code current} je b, zapis {@code done}, pažnja
     * {@code self-upgrade-done}, u {@code .env} je promijenjen samo image, nema zaostalih pomoćnih kontejnera.
     */
    @Test
    @Order(4)
    void selfUpgradeSucceeds() throws Exception {
        Resp reg = api.put("/api/registries/" + REGISTRY, Map.of("insecure", true));
        assertEquals(200, reg.status(), reg.body());
        JsonPath created = api.post("/api/services", service()).ok();
        api.awaitJobOk(created.getString("jobId"), T);
        webContainer = on(server, "docker ps -q --no-trunc --filter name=^" + SVC + "-app-1$").strip();
        assertFalse(webContainer.isEmpty());
        formatBefore = clusterFormat();

        JsonPath options = refreshedOptions();
        assertEquals(List.of(V_B, V_BAD), options.getList("options.tags"), options.prettify());
        assertEquals(V_A, options.getString("current"));
        JsonPath plan = api.get("/api/system/upgrade/plan?tag=" + V_B).ok();
        assertEquals(List.of(), plan.getList("blockers"), plan.prettify());

        Resp started = api.post("/api/system/upgrade", Map.of("tag", V_B, "expectedHead", api.head()));
        assertEquals(200, started.status(), started.body());
        String jobId = started.json().getString("jobId");
        // dok pomoćni kontejner ne zamijeni kontroler, izmjene se odbijaju (zamrzavanje prije backupa)
        List<String> seen = new ArrayList<>();
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (System.nanoTime() < until) {
            Resp r = api.post("/api/services", Map.of());
            seen.add(r.status() + (r.code() == null ? "" : " " + r.code()));
            if (r.status() == 409 || r.status() == 0) break;
            Thread.sleep(100);
        }
        assertTrue(seen.stream().anyMatch(s -> s.equals("409 RESTART_PENDING")), "nema 409 tijekom nadogradnje: "
                + seen);
        awaitUpgradeJob(jobId);

        JsonPath overview = awaitMarker(Duration.ofMinutes(6), "done");
        // kontroler označi done prije nego pomoćni kontejner izađe (3 × UP): nova nadogradnja tada čeka (409)
        if (!run(server, "docker ps -aq --filter name=^spaas-self-upgrade$").out().isBlank()) {
            Resp early = api.post("/api/system/upgrade", Map.of("tag", V_BAD, "expectedHead", api.head()));
            assertEquals(409, early.status(), early.body());
            assertEquals("SELF_UPGRADE_RUNNING", early.code(), early.body());
        } else {
            System.out.println("== pomoćni kontejner je izašao prije provjere 409 (SELF_UPGRADE_RUNNING nije viđen)");
        }
        assertEquals(V_B, overview.getString("current"), overview.prettify());
        assertEquals(controller(PREFIX, V_B), env("SPAAS_CONTROLLER_IMAGE"));
        String id = overview.getString("marker.id");
        String diff = run(server, "diff " + STATE + "/upgrade/" + id + "/env.old " + DIR + "/.env").out();
        List<String> changed = diff.lines().filter(l -> (l.startsWith("-") || l.startsWith("+"))
                && !l.startsWith("---") && !l.startsWith("+++")).toList();
        assertEquals(List.of("-SPAAS_CONTROLLER_IMAGE=" + controller(PREFIX, V_A),
                "+SPAAS_CONTROLLER_IMAGE=" + controller(PREFIX, V_B)), changed, diff);
        // pomoćni kontejner završava (3 × UP) malo nakon što kontroler sam označi done
        await("pomoćni kontejner je završio", Duration.ofMinutes(1),
                () -> run(server, "docker ps -aq --filter name=spaas-self-upgrade").out().strip(), String::isEmpty);
        assertTrue(on(server, "cat " + STATE + "/upgrade/" + id + "/helper.log").contains("novi kontroler je spreman"));
        assertTrue(attentionKinds().contains("self-upgrade-done"), attentionKinds().toString());
        assertEquals(webContainer, on(server, "docker ps -q --no-trunc --filter name=^" + SVC + "-app-1$").strip());
        assertEquals("", on(server, "docker ps -aq --filter name=spaas-self-upgrade").strip());
        assertEquals(formatBefore, clusterFormat());
    }

    /**
     * Povratak:
     * <ol>
     *   <li>{@code compose.override.yml} zakucava image b: nadogradnja na bad nikad ne završi kao {@code done}
     *       (spreman je kontejner s krivim imageom), nego {@code rolled-back} s razlogom;</li>
     *   <li>nadogradnja na bad (ENTRYPOINT false), pomoćni kontejner ubijen usred čekanja spremnosti pa ručno
     *       ponovno pokrenut s istim argumentima (nastavak, s kraćim rokom): stari image, compose, {@code .env} i
     *       baza se vraćaju, radi b, zapis {@code rolled-back}, {@code rollbackReady}, pažnja
     *       {@code self-upgrade-rolled-back}, {@code failed.log}; servis i format repoa nepromijenjeni, vlasnik baze
     *       1001.</li>
     * </ol>
     */
    @Test
    @Order(5)
    void selfUpgradeRollsBack() throws Exception {
        String headBefore = api.head();
        on(server, "printf 'services:\\n  controller:\\n    image: " + controller(PREFIX, V_B) + "\\n' > " + DIR
                + "/compose.override.yml");
        String jobId = startUpgrade(V_BAD);
        awaitUpgradeJob(jobId);
        JsonPath pinned = awaitMarker(Duration.ofMinutes(6), "rolled-back");
        assertTrue(pinned.getString("marker.reason").contains("compose.override.yml"), pinned.prettify());
        assertEquals(V_B, pinned.getString("current"));
        on(server, "rm -f " + DIR + "/compose.override.yml");
        await("pomoćni kontejner je završio", Duration.ofMinutes(6),
                () -> run(server, "docker ps -aq --filter name=spaas-self-upgrade").out().strip(), String::isEmpty);

        jobId = startUpgrade(V_BAD);
        awaitUpgradeJob(jobId);
        String id = JsonPath.from(on(server, "cat " + STATE + "/self-upgrade.json")).getString("id");
        await("pomoćni kontejner je zamijenio image", Duration.ofMinutes(2), () -> env("SPAAS_CONTROLLER_IMAGE"),
                controller(PREFIX, V_BAD)::equals);
        Thread.sleep(5000);
        on(server, "docker kill spaas-self-upgrade >/dev/null");
        await("pomoćni kontejner je nestao", Duration.ofMinutes(1),
                () -> run(server, "docker ps -aq --filter name=^spaas-self-upgrade$").out().strip(), String::isEmpty);
        assertTrue(on(server, "cat " + STATE + "/self-upgrade.json").contains("\"pending\""));
        String imageId = on(server, "docker image inspect -f '{{.Id}}' " + controller(PREFIX, V_BAD)).strip();
        // ručni nastavak (docs/guide/upgrade.md): isti argumenti, uz kraći rok čekanja spremnosti
        on(server, "docker run -d --rm --name spaas-self-upgrade --network spaas-network -e SPAAS_UPGRADE_TIMEOUT=60"
                + " -v /var/run/docker.sock:/var/run/docker.sock -v " + DIR + ":" + DIR + " "
                + ControllerContainerSupport.node(PREFIX) + " spaas-self-upgrade " + DIR + " " + id + " "
                + controller(PREFIX, V_BAD) + " " + imageId);

        await("povratak je gotov", Duration.ofMinutes(6),
                () -> run(server, "docker ps -aq --filter name=spaas-self-upgrade").out().strip(), String::isEmpty);
        JsonPath back = awaitMarker(Duration.ofMinutes(3), "rolled-back");
        assertEquals(id, back.getString("marker.id"));
        assertEquals(V_B, back.getString("current"), back.prettify());
        assertTrue(back.getBoolean("marker.rollbackReady"), back.prettify());
        assertEquals(controller(PREFIX, V_B), env("SPAAS_CONTROLLER_IMAGE"));
        String log = on(server, "cat " + STATE + "/upgrade/" + id + "/helper.log");
        assertTrue(log.contains("nastavak prekinutog pokretanja"), log);
        assertTrue(log.contains("stari kontroler radi"), log);
        assertTrue(on(server, "test -f " + STATE + "/upgrade/" + id + "/failed.log && echo da").contains("da"));
        assertEquals("1001", on(server, "stat -c %u " + STATE + "/spaas.db").strip());
        assertTrue(attentionKinds().contains("self-upgrade-rolled-back"), attentionKinds().toString());
        assertEquals(webContainer, on(server, "docker ps -q --no-trunc --filter name=^" + SVC + "-app-1$").strip());
        assertEquals(formatBefore, clusterFormat());
        assertEquals(headBefore, api.head());
        assertEquals("", on(server, "docker ps -aq --filter name=spaas-self-upgrade").strip());
        // izmjene opet rade (zamrzavanje je skinuto)
        Resp lang = api.put("/api/auth/lang", Map.of("lang", "hr"));
        assertEquals(204, lang.status(), lang.body());
    }

    /**
     * Zapis {@code pending} stariji od 15 min (pomoćni kontejner je nestao bez traga): nakon restarta kontroler ga
     * označi {@code failed} uz pažnju {@code self-upgrade-failed}, a izmjene nisu zamrznute.
     */
    @Test
    @Order(6)
    void stalePendingMarkerFails() throws Exception {
        String old = Instant.now().minus(20, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS).toString();
        String newId = "20260101-000000-abcdef";
        on(server, "docker run --rm -v " + DIR + ":" + DIR + " --entrypoint sh " + ControllerContainerSupport.node(PREFIX)
                + " -c \"m=" + STATE + "/self-upgrade.json; jq --arg t '" + old + "' --arg id '" + newId + "'"
                + " '.id = \\$id | .status = \\\"pending\\\" | .startedAt = \\$t | .to = \\\"" + V_BAD + "\\\""
                + " | del(.reason, .finishedAt, .rollbackReady, .handled, .formatReverted)' \\$m > \\$m.tmp"
                + " && chown --reference=\\$m \\$m.tmp && chmod --reference=\\$m \\$m.tmp && mv \\$m.tmp \\$m\"");
        String boot = api.get("/api/public").ok().getString("bootId");
        on(server, "docker restart spaas-controller-1 >/dev/null");
        await("kontroler ponovno pokrenut", Duration.ofMinutes(3), () -> api.get("/api/public"),
                r -> r.status() == 200 && !boot.equals(r.json().getString("bootId")));
        JsonPath failed = awaitMarker(Duration.ofMinutes(2), "failed");
        assertEquals(newId, failed.getString("marker.id"));
        assertTrue(attentionKinds().contains("self-upgrade-failed"), attentionKinds().toString());
        JsonPath settings = api.get("/api/cluster/settings").ok();
        Map<String, Object> put = new LinkedHashMap<>();
        put.put("expectedHead", settings.getString("head"));
        put.put("baseDomain", settings.getString("baseDomain"));
        put.put("acmeEmail", settings.getString("acmeEmail"));
        put.put("defaultLanguage", "en");
        Resp saved = api.put("/api/cluster/settings", put);
        assertEquals(200, saved.status(), saved.body());
    }

    /** Drugo pokretanje install.sh na instaliranom serveru: ništa se ne mijenja (ID-evi kontejnera, /opt/spaas). */
    @Test
    @Order(7)
    void installRerunIsNoop() throws Exception {
        String containersBefore = containerIds();
        String filesBefore = optSpaas();
        Out out = install();
        assertEquals(0, out.code(), out.out());
        assertTrue(out.out().contains("already installed"), out.out());
        assertTrue(out.out().contains("Controller: running"), out.out());
        assertEquals(containersBefore, containerIds());
        assertEquals(filesBefore, optSpaas());
    }

    // ---------------------------------------------------------------- pomoćno

    private static Out install() {
        return run(server, "cat /root/install.sh | sh -s -- --yes --images-archive /root/spaas-images.tar"
                + " --images-archive-sha256 " + archiveSha + " --controller-image " + controller(PREFIX, V_A) + " 2>&1");
    }

    private static String env(String key) {
        return run(server, "sed -n 's/^" + key + "=//p' " + DIR + "/.env | tail -n 1").out().strip();
    }

    private static String edgeEd25519() throws Exception {
        return on(server, "ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub | awk '{print $2}'").strip();
    }

    private static String containerIds() throws Exception {
        return on(server, "docker ps -a --no-trunc --format '{{.ID}} {{.Names}} {{.Status}}' | sed 's/ (healthy)//;"
                + " s/Up [^(]*/Up/' | sort");
    }

    /** Datoteke u /opt/spaas izvan _data (sadržaj, prava, vlasnik) i prava direktorija _data. */
    private static String optSpaas() throws Exception {
        return on(server, "cd " + DIR + " && find . -path ./_data -prune -o -type f -print | sort | while read -r f;"
                + " do printf '%s %s ' \"$f\" \"$(stat -c '%a %u' \"$f\")\"; sha256sum < \"$f\"; done;"
                + " stat -c '%n %a %u' . _data _data/state _data/keys");
    }

    private static String clusterFormat() throws Exception {
        return run(repo, "git --git-dir=/srv/spaas.git show main:cluster.yml | grep -i formatVersion || true").out()
                .strip();
    }

    private static List<String> attentionKinds() {
        return api.get("/api/attention").ok().getList("kind");
    }

    private static String startUpgrade(String tag) throws Exception {
        refreshedOptions();
        Resp r = api.post("/api/system/upgrade", Map.of("tag", tag, "expectedHead", api.head()));
        assertEquals(200, r.status(), r.body());
        return r.json().getString("jobId");
    }

    /**
     * Posao nadogradnje završava kad pomoćni kontejner krene; nakon toga se kontroler ponovno pokreće i novi proces
     * posao (u memoriji) više ne zna (404). Završen posao mora biti {@code ok}; ishod nadogradnje je u zapisu.
     */
    private static void awaitUpgradeJob(String jobId) throws Exception {
        Resp last = await("posao nadogradnje", Duration.ofMinutes(5), () -> api.get("/api/jobs/" + jobId),
                r -> r.status() == 404 || r.status() == 0
                        || (r.status() == 200 && !"running".equals(r.json().getString("status"))));
        if (last.status() == 200) assertEquals("ok", last.json().getString("status"), last.body());
    }

    /** Osvježeni tagovi (ručno osvježavanje smije biti odbijeno s 429 ako je nedavno bilo). */
    private static JsonPath refreshedOptions() throws Exception {
        Resp refresh = api.post("/api/system/upgrade/refresh", null);
        assertTrue(refresh.status() == 202 || refresh.status() == 429, refresh.body());
        return await("tagovi spaasa iz registryja", Duration.ofMinutes(2), () -> api.get("/api/system/upgrade").ok(),
                j -> j.getString("options.checkedAt") != null && !j.getBoolean("options.refreshing"));
    }

    /** Čeka zapis nadogradnje sa statusom {@code status} (kroz API; kontroler se u međuvremenu ponovno pokreće). */
    private static JsonPath awaitMarker(Duration timeout, String status) throws Exception {
        return await("zapis nadogradnje " + status, timeout, () -> {
            Resp r = api.get("/api/system/upgrade");
            if (r.status() == 401) {
                api.login(ADMIN, ADMIN_PASSWORD);
                r = api.get("/api/system/upgrade");
            }
            return r.ok();
        }, j -> status.equals(j.getString("marker.status")));
    }

    private static Map<String, Object> service() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("compose", """
                services:
                  app:
                    image: %s
                    restart: unless-stopped
                    env_file: [.env]
                    networks: [internal]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.25", memory: 64M}
                networks:
                  internal: {}
                """.formatted(WHOAMI));
        m.put("env", List.of());
        m.put("name", SVC);
        m.put("node", "gateway");
        m.put("domain", null);
        m.put("expose", null);
        m.put("allowDraft", false);
        m.put("apply", true);
        m.put("expectedHead", api.head());
        m.put("team", null);
        return m;
    }
}
