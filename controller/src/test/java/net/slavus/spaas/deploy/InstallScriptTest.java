package net.slavus.spaas.deploy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code deploy/install/install.sh} sa zamjenskim {@code docker}, {@code sshd}, {@code ss}, {@code systemctl} i ostalim
 * naredbama na {@code PATH}-u i {@code SPAAS_ROOT} u privremenom direktoriju (host se ne dira). Skripta se izvodi s
 * {@code dash} kad postoji (POSIX), inače s {@code sh}.
 */
class InstallScriptTest {

    static final Path SCRIPT = Path.of("..", "deploy", "install", "install.sh").toAbsolutePath().normalize();
    static final String PUBKEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFakeSpaasControllerKey0123456789abcdefgh";

    /**
     * Lažni docker: bilježi pozive; {@code cp} iz imagea piše compose datoteke; keygen ispisuje ključ. {@code run} čita
     * stdin kao pravi {@code docker compose run} (zadano {@code --interactive}): kod {@code curl … | sh} bi pojeo ostatak
     * skripte.
     */
    static final String DOCKER = """
            #!/usr/bin/env bash
            echo "docker $*" >> "$SHIM_LOG"
            case "$*" in *" run "*) cat > /dev/null ;; esac
            case "$*" in
              *"caddy/compose.yml up"*) [ -z "${CADDY_UP_FAIL:-}" ] || { echo "port 443 zauzet" >&2; exit 1; } ;;
              "pull -q "*"spaas-controller"*) [ -z "${PULL_FAIL:-}" ] || { echo "manifest unknown" >&2; exit 1; } ;;
              "compose version"*) echo "Docker Compose version v2.40.0" ;;
              "network inspect spaas-network"*) [ -n "${NET_EXISTS:-}" ] || exit 1 ;;
              "image inspect"*"Config.Env"*) echo "PATH=/usr/bin"; [ -n "${IMAGE_PREFIX:-}" ] && echo "SPAAS_IMAGES_PREFIX=$IMAGE_PREFIX" ;;
              "image inspect"*) echo "${IMAGE_VERSION-0.9.0}" ;;
              "create "*) echo cid123 ;;
              "cp cid123:/work/deploy/gateway/"*) [ -z "${OLD_LAYOUT:-}" ] || exit 1 ;;&
              "cp cid123:/work/deploy/edge/"*) [ -n "${OLD_LAYOUT:-}" ] || exit 1 ;;&
              "cp cid123:/work/deploy/"*"/spaas/compose.yml "*)
                printf 'name: spaas\\nservices:\\n  controller:\\n    image: ${SPAAS_CONTROLLER_IMAGE}\\n' > "${!#}" ;;
              "cp cid123:/work/deploy/"*"/caddy/compose.yml "*)
                printf 'name: caddy\\nservices:\\n  caddy:\\n    image: ${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}/spaas-caddy:0.6.0\\n' > "${!#}" ;;
              *" run "*" keygen"*) echo "$FAKE_PUBKEY" ;;
              *" run "*" init "*)
                if [ "${INIT_EXIT:-0}" = 0 ]; then
                  echo "Caddyfile" > "$SPAAS_ROOT/apps/spaas/_data/state/Caddyfile.init"
                fi
                exit "${INIT_EXIT:-0}" ;;
              *" ps "*) [ -n "${RUNNING:-}" ] && echo controller ;;
            esac
            exit 0
            """;

    static final String SSHD = """
            #!/usr/bin/env bash
            echo "sshd $*" >> "$SHIM_LOG"
            printf 'port %s\\npermitrootlogin %s\\npubkeyauthentication yes\\n' "${SSHD_PORT:-22}" "${PERMIT:-without-password}"
            for k in ${SSHD_HOSTKEYS:-}; do echo "hostkey $k"; done
            """;

    /** {@code ss -Hln<t|u> "sport = :<port>"}: zauzeti su portovi iz {@code $BUSY} (npr. {@code "t:443 u:443"}). */
    static final String SS = """
            #!/usr/bin/env bash
            proto="${1: -1}"; port="${2##*:}"
            for b in ${BUSY:-}; do
              if [ "$b" = "$proto:$port" ]; then echo "LISTEN 0 4096 0.0.0.0:$port 0.0.0.0:*"; fi
            done
            """;

    static final String LOGGER = """
            #!/usr/bin/env bash
            echo "$(basename "$0") $*" >> "$SHIM_LOG"
            """;

    @TempDir Path tmp;
    Path root;
    Path bin;
    Path log;
    Map<String, String> env;

    @BeforeEach
    void setUp() throws IOException {
        root = tmp.resolve("root");
        bin = tmp.resolve("bin");
        log = tmp.resolve("shim.log");
        Files.createDirectories(root.resolve("etc"));
        Files.createDirectories(bin);
        osRelease("ubuntu", "24.04", "noble");
        shim("docker", DOCKER);
        shim("sshd", SSHD);
        shim("ss", SS);
        shim("id", "#!/usr/bin/env bash\necho \"${FAKE_UID:-0}\"\n");
        shim("hostname", "#!/usr/bin/env bash\necho '203.0.113.10 10.10.0.1'\n");
        shim("curl", LOGGER);
        // izvor zadane rute (javna adresa edgea); ROUTE_SRC="" glumi server bez prepoznatljive adrese
        shim("ip", "#!/usr/bin/env bash\nsrc=\"${ROUTE_SRC-203.0.113.10}\"; [ -n \"$src\" ] || exit 2\n"
                + "echo \"1.1.1.1 via 203.0.113.1 dev eth0 src $src uid 0\"\n");
        // otisci host ključeva sshd-a (ssh-keygen -lf <datoteka>): idu u .env (bez TOFU-a za edge)
        shim("ssh-keygen", "#!/usr/bin/env bash\nf=\"${!#}\"; n=$(basename \"$f\" .pub)\n"
                + "echo \"256 SHA256:otisak-$n root@host (ED25519)\"\n");
        Files.createDirectories(root.resolve("etc/ssh"));
        Files.writeString(root.resolve("etc/ssh/ssh_host_ed25519_key.pub"), "ssh-ed25519 AAAAedge root@host\n");
        Files.writeString(root.resolve("etc/ssh/ssh_host_rsa_key.pub"), "ssh-rsa AAAArsa root@host\n");
        for (String s : List.of("systemctl", "chown", "sleep", "apt-get", "dnf", "restorecon")) shim(s, LOGGER);
        env = new HashMap<>();
        env.put("FAKE_PUBKEY", PUBKEY);
    }

    void osRelease(String id, String version, String codename) throws IOException {
        Files.writeString(root.resolve("etc/os-release"), "ID=" + id + "\nVERSION_ID=\"" + version
                + "\"\nVERSION_CODENAME=" + codename + "\n");
    }

    void shim(String name, String content) throws IOException {
        Path p = bin.resolve(name);
        Files.writeString(p, content);
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    record Run(int code, String out, String log) {}

    static String shell() {
        for (String s : List.of("/usr/bin/dash", "/bin/dash")) {
            if (Files.isExecutable(Path.of(s))) return s;
        }
        return "sh";
    }

    Run install(String... args) throws Exception {
        List<String> cmd = new ArrayList<>(List.of(shell(), SCRIPT.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        pb.environment().put("SPAAS_ROOT", root.toString());
        pb.environment().put("SHIM_LOG", log.toString());
        pb.environment().putAll(env);
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        long before = Files.exists(log) ? Files.readAllLines(log).size() : 0;
        Map.Entry<Integer, String> res = runBounded(pb);
        List<String> lines = Files.exists(log) ? Files.readAllLines(log) : List.of();
        return new Run(res.getKey(), res.getValue(), String.join("\n", lines.subList((int) before, lines.size())));
    }

    /** Izlaz u datoteku i najviše 60 s: skripta koja visi (npr. naredba čeka stdin) ruši test umjesto da ga zaglavi. */
    Map.Entry<Integer, String> runBounded(ProcessBuilder pb) throws Exception {
        Path out = Files.createTempFile(tmp, "out", ".txt");
        pb.redirectErrorStream(true).redirectOutput(out.toFile());
        Process p = pb.start();
        boolean done = p.waitFor(60, TimeUnit.SECONDS);
        if (!done) p.destroyForcibly().waitFor();
        String text = Files.readString(out);
        assertTrue(done, "install.sh nije završio u 60 s:\n" + text);
        return Map.entry(p.exitValue(), text);
    }

    Path spaas(String file) {
        return root.resolve("apps/spaas").resolve(file);
    }

    String read(Path p) throws IOException {
        return Files.readString(p);
    }

    /** Sadržaj i prava svih datoteka pod {@code root} (za usporedbu prije i poslije). */
    Map<String, String> snapshot() throws Exception {
        Map<String, String> out = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) {
                String perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
                String hash = Files.isRegularFile(p) ? HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p))) : "dir";
                out.put(root.relativize(p).toString(), perms + " " + hash);
            }
        }
        return out;
    }

    static String token(String out) {
        Matcher m = Pattern.compile("http://localhost:8080/setup#([A-Za-z0-9_-]+)").matcher(out);
        assertTrue(m.find(), out);
        return m.group(1);
    }

    @Test
    void syntaxIsPosix() throws Exception {
        Process p = new ProcessBuilder(shell(), "-n", SCRIPT.toString()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        String text = read(SCRIPT);
        assertTrue(text.startsWith("#!/bin/sh\n"), "POSIX sh");
        for (String bashism : List.of("[[ ", "local ", "function ", " $'", "<<<", "pipefail", "${!")) {
            assertFalse(text.contains(bashism), "bashizam: " + bashism);
        }
    }

    /** Neobjavljena skripta s main grane (:latest) bez objavljenog imagea: jasan savjet umjesto gole greške pulla. */
    @Test
    void latestPullFailureExplains() throws Exception {
        env.put("PULL_FAIL", "1");
        Run r = install("--yes");
        assertNotEquals(0, r.code(), r.out());
        assertTrue(r.out().contains("--controller-image"), r.out());
        assertTrue(r.out().contains("releases"), r.out());
        assertFalse(Files.exists(spaas(".env")), "ništa nije zapisano");
    }

    @Test
    void freshServerPlan() throws Exception {
        Run r = install("--yes");

        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        // redoslijed: image, mreža, datoteke iz imagea, ključ, pa tek onda kontroler
        List<String> order = List.of("docker pull -q ghcr.io/slavus/spaas-controller:latest",
                "docker tag ghcr.io/slavus/spaas-controller:latest ghcr.io/slavus/spaas-controller:0.9.0",
                "docker network create spaas-network", "docker create ghcr.io/slavus/spaas-controller:0.9.0",
                "docker pull -q ghcr.io/slavus/spaas-caddy:0.6.0", "controller keygen", " up -d");
        int at = -1;
        for (String step : order) {
            int i = r.log().indexOf(step, Math.max(at, 0));
            assertTrue(i > at, "korak " + step + " nije nakon prethodnog:\n" + r.log());
            at = i;
        }
        assertTrue(r.log().contains("sshd -T"), r.log());
        assertTrue(r.log().contains("chown -R 1001 " + root.resolve("apps/spaas/_data")), r.log());

        String env = read(spaas(".env"));
        assertTrue(env.contains("SPAAS_CONTROLLER_IMAGE=ghcr.io/slavus/spaas-controller:0.9.0\n"), env);
        assertTrue(env.contains("SPAAS_SETUP_BASE_PATH=/apps\n"), env);
        // nova instalacija: mreža gatewaya i direktorij kontrolera za nadogradnju spaasa
        assertTrue(env.contains("SPAAS_NETWORK=spaas-network\n"), env);
        assertTrue(env.contains("SPAAS_SELF_COMPOSE_DIR=/apps/spaas\n"), env);
        // javna adresa edgea (izvor zadane rute): čarobnjak je nudi kao WireGuard endpoint
        assertTrue(env.contains("SPAAS_SETUP_PUBLIC_ADDRESS=203.0.113.10\n"), env);
        assertFalse(env.contains("SPAAS_REPO_URL"), env);
        String token = token(r.out());
        assertEquals(43, token.length(), token);
        assertTrue(env.contains("SPAAS_SETUP_TOKEN=" + token + "\n"), env);
        // token nikad u argumentima naredbi
        assertFalse(r.log().contains(token), r.log());

        assertTrue(Files.isRegularFile(spaas("compose.yml")));
        assertFalse(Files.exists(spaas("compose.yml.install")));
        assertTrue(env.contains("SPAAS_IMAGES_PREFIX=ghcr.io/slavus\n"), env);
        assertEquals("name: caddy\nservices:\n  caddy:\n    image: ${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}/spaas-caddy:0.6.0\n",
                read(root.resolve("apps/caddy/compose.yml")));
        assertTrue(Files.isDirectory(root.resolve("apps/caddy/conf")));
        // compose Caddyja ima env_file .env: bez nje `docker compose ps` ne uspije, pa čarobnjak Caddy ne bi
        // prepoznao kao pripremljen i preskočio bi ga (E2E)
        Path caddyEnv = root.resolve("apps/caddy/.env");
        assertTrue(Files.isRegularFile(caddyEnv), "nema services/caddy/.env");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(caddyEnv)));
        assertEquals("SPAAS_IMAGES_PREFIX=ghcr.io/slavus\n", read(caddyEnv));
        // Caddy podiže čarobnjak (s DNS tokenom); instalacija ga samo priprema
        assertFalse(r.log().contains("apps/caddy/compose.yml up"), r.log());
        assertTrue(r.log().contains("docker rm cid123"), r.log());

        assertTrue(r.out().contains("ssh -L 8080:127.0.0.1:8080 root@203.0.113.10"), r.out());
        assertTrue(r.out().contains(PUBKEY), r.out());
        // otisci host ključeva hosta (bez TOFU-a: čarobnjak odbija drugi ključ edgea)
        assertTrue(env.contains("SPAAS_SETUP_EDGE_HOSTKEYS=SHA256:otisak-ssh_host_ed25519_key,"
                + "SHA256:otisak-ssh_host_rsa_key\n"), env);
        // port agenta je javan dok spaas ne primijeni vatrozid
        assertTrue(r.out().contains("7080/tcp"), r.out());
    }

    static final List<String> FLAGS = List.of("--yes", "--base-domain", "apps.example.hr", "--acme-email",
            "ops@example.hr", "--tls", "internal", "--repo", "git@git.example.hr:infra/klaster.git", "--repo-host-key",
            "ssh-ed25519 AAAAC3NzaGitPosluzitelj");

    /**
     * {@code curl … | sh}: ljuska čita skriptu sa stdina, a {@code docker compose run} (zadano {@code -i}) bi pojeo
     * ostatak skripte. bash čita bajt po bajt, dash u blokovima.
     */
    @Test
    void pipedIntoShAndBash() throws Exception {
        for (String sh : List.of(shell(), "bash")) {
            Files.deleteIfExists(spaas("compose.yml"));
            ProcessBuilder pb = new ProcessBuilder(sh, "-s", "--", "--yes").redirectInput(SCRIPT.toFile());
            pb.environment().put("PATH", bin + ":/usr/bin:/bin");
            pb.environment().put("SPAAS_ROOT", root.toString());
            pb.environment().put("SHIM_LOG", log.toString());
            pb.environment().putAll(env);
            Map.Entry<Integer, String> res = runBounded(pb);
            String out = res.getValue();
            assertEquals(0, res.getKey(), sh + ": " + out);
            assertTrue(Files.exists(spaas("compose.yml")), sh + ": instalacija nije dovršena:\n" + out);
            assertTrue(out.contains("http://localhost:8080/setup#"), sh + ": " + out);
            assertTrue(read(root.resolve("root/.ssh/authorized_keys")).contains(PUBKEY), sh);
        }
        // cijeli tok je u funkciji: prekinut download ne izvodi pola skripte
        assertTrue(read(SCRIPT).strip().endsWith("main \"$@\""), "zadnji redak mora biti main \"$@\"");
    }

    @Test
    void guiPortOption() throws Exception {
        env.put("BUSY", "t:8080");

        Run r = install("--yes", "--gui-port", "8081");

        assertEquals(0, r.code(), r.out());
        assertTrue(read(spaas(".env")).contains("SPAAS_GUI_PORT=8081\n"));
        assertTrue(r.out().contains("ssh -L 8080:127.0.0.1:8081 root@"), r.out());
        assertTrue(r.log().contains("curl -fsS -o /dev/null http://127.0.0.1:8081/q/health/ready"), r.log());

        Files.delete(spaas("compose.yml"));
        assertEquals(2, install("--yes", "--gui-port", "0").code());
    }

    @Test
    void leftoverFlagsEnvRemovedInSetupMode() throws Exception {
        Files.createDirectories(spaas(""));
        Files.writeString(spaas(".env"), "SPAAS_REPO_URL=git@h:r.git\nSPAAS_ADMIN_PASSWORD=x\nMOJE=ostaje\n");

        assertEquals(0, install("--yes").code());

        String env = read(spaas(".env"));
        assertFalse(env.contains("SPAAS_REPO_URL") || env.contains("SPAAS_ADMIN_PASSWORD"), env);
        assertTrue(env.contains("MOJE=ostaje\n"), env);
    }

    @Test
    void existingBasePathModeUnchanged() throws Exception {
        Path base = root.resolve("apps");
        Files.createDirectories(base);
        Files.setPosixFilePermissions(base, PosixFilePermissions.fromString("rwx--x---"));

        assertEquals(0, install("--yes").code());

        assertEquals("rwx--x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(base)));
        assertTrue(Files.exists(base.resolve("caddy/compose.yml")));
    }

    @Test
    void imagesArchiveNeedsChecksum() throws Exception {
        Path archive = tmp.resolve("spaas-images.tar");
        Files.writeString(archive, "slike");
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("slike".getBytes()));

        Run r = install("--yes", "--images-archive", archive.toString());
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("--images-archive-sha256"), r.out());

        r = install("--yes", "--images-archive", archive.toString(), "--images-archive-sha256", "0".repeat(64));
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("checksum"), r.out());
        assertFalse(Files.exists(root.resolve("opt")));

        // SHA256SUMS uz arhivu (kao u releaseu)
        Files.writeString(tmp.resolve("SHA256SUMS"), sha + "  spaas-images.tar\n");
        r = install("--yes", "--images-archive", archive.toString());
        assertEquals(0, r.code(), r.out());
        assertTrue(r.log().contains("docker load -i " + archive), r.log());
    }

    @Test
    void flagsNeedRepoHostKey() throws Exception {
        List<String> noKey = FLAGS.subList(0, FLAGS.size() - 2);
        Run r = install(noKey.toArray(String[]::new));
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("--repo-host-key") && r.out().contains("ssh-keyscan"), r.out());
        assertFalse(Files.exists(root.resolve("opt")));

        List<String> bad = new ArrayList<>(noKey);
        bad.addAll(List.of("--repo-host-key", "nije kljuc"));
        assertEquals(2, install(bad.toArray(String[]::new)).code());
    }

    /** Nakon pusha Caddy koji ne krene ne ruši instalaciju; compose kontrolera je već na mjestu. */
    @Test
    void caddyFailureAfterInitIsNotFatal() throws Exception {
        env.put("CADDY_UP_FAIL", "1");

        Run r = install(FLAGS.toArray(String[]::new));

        assertEquals(0, r.code(), r.out());
        assertTrue(Files.exists(spaas("compose.yml")));
        assertTrue(r.out().contains("Caddy did not start"), r.out());
        assertTrue(r.out().contains("cd /apps/caddy && docker compose up -d"), r.out());
        assertTrue(r.log().contains(spaas("compose.yml") + " up -d"), r.log());
    }

    /**
     * Prekid nakon pusha: init javlja vlastiti klaster (izlaz 6, dokaz je oznaka pusha i primatelj u repou), pa
     * ponovno pokretanje nastavlja.
     */
    @Test
    void rerunAfterPushContinues() throws Exception {
        env.put("INIT_EXIT", "6");
        Run r = install(FLAGS.toArray(String[]::new));
        assertEquals(0, r.code(), r.out());
        assertTrue(r.out().contains("continuing"), r.out());
        assertTrue(Files.exists(spaas("compose.yml")));
    }

    /**
     * R-I1: prvo pokretanje stane na deploy ključu (izlaz 3, SPAAS_REPO_URL je već u .env), a u repou je zatim tuđi
     * klaster (izlaz 5): instalacija se odbija, ne nastavlja na tuđem klasteru.
     */
    @Test
    void foreignClusterAfterFailedRunRefused() throws Exception {
        env.put("INIT_EXIT", "3");
        assertEquals(3, install(FLAGS.toArray(String[]::new)).code());
        assertTrue(read(spaas(".env")).contains("SPAAS_REPO_URL=git@git.example.hr:infra/klaster.git\n"));

        env.put("INIT_EXIT", "5");
        Run r = install(FLAGS.toArray(String[]::new));

        assertEquals(5, r.code(), r.out());
        assertTrue(r.out().contains("already contains a cluster"), r.out());
        assertFalse(r.out().contains("continuing"), r.out());
        assertFalse(Files.exists(spaas("compose.yml")));
        assertFalse(r.log().contains(spaas("compose.yml") + " up"), r.log());
    }

    /** R-m3: putanje host ključeva iz {@code sshd -T} ({@code hostkey}), ne samo zadani glob. */
    @Test
    void hostKeysFromSshdConfig() throws Exception {
        Files.writeString(root.resolve("etc/ssh/vlastiti_rsa_key.pub"), "ssh-rsa AAAAvlastiti root@host\n");
        env.put("SSHD_HOSTKEYS", "/etc/ssh/vlastiti_rsa_key /etc/ssh/ssh_host_ed25519_key");

        assertEquals(0, install("--yes").code());

        assertTrue(read(spaas(".env")).contains("SPAAS_SETUP_EDGE_HOSTKEYS=SHA256:otisak-vlastiti_rsa_key,"
                + "SHA256:otisak-ssh_host_ed25519_key\n"), read(spaas(".env")));
    }

    /** Bez curla i wgeta čekanje spremnosti ne može raditi: odbija se odmah, prije izmjena. */
    @Test
    void noCurlNorWgetRefusedUpFront() throws Exception {
        Files.delete(bin.resolve("curl"));
        Path sysbin = tmp.resolve("sysbin-nocurl");
        Files.createDirectories(sysbin);
        for (String tool : List.of("awk", "grep", "sed", "tail", "head", "base64", "tr", "mkdir", "chmod", "mv", "rm",
                "cat", "basename", "env", "bash", "od", "sha256sum", "dirname")) {
            for (String dir : List.of("/usr/bin", "/bin")) {
                Path t = Path.of(dir, tool);
                if (Files.isExecutable(t) && !Files.exists(sysbin.resolve(tool))) Files.createSymbolicLink(sysbin.resolve(tool), t);
            }
        }
        ProcessBuilder pb = new ProcessBuilder(shell(), SCRIPT.toString(), "--yes").redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + sysbin);
        pb.environment().put("SPAAS_ROOT", root.toString());
        pb.environment().put("SHIM_LOG", log.toString());
        pb.environment().putAll(env);
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        Map.Entry<Integer, String> res = runBounded(pb);
        String out = res.getValue();
        assertEquals(2, res.getKey(), out);
        assertTrue(out.contains("curl or wget"), out);
        assertFalse(Files.exists(root.resolve("opt")));
    }

    /** Verzija izdanja umjesto :latest: release.yml upisuje tag u install.sh. */
    @Test
    void releaseStampsVersion() throws Exception {
        assertTrue(read(SCRIPT).contains("\nDEFAULT_IMAGE=\"ghcr.io/slavus/spaas-controller:latest\"\n"));
        String release = read(SCRIPT.getParent().getParent().getParent().resolve(".github/workflows/release.yml"));
        assertTrue(release.contains("s|^DEFAULT_IMAGE=.*|DEFAULT_IMAGE=\\\"$PREFIX/spaas-controller:$VERSION\\\"|"),
                "release.yml mora upisati verziju u install.sh");
    }

    /** Fork ili mirror: prefiks iz imagea kontrolera vrijedi i za Caddy (i node, kroz SPAAS_IMAGES_PREFIX u .env). */
    /** Images older than the deploy/edge -> deploy/gateway rename only have /work/deploy/edge. */
    @Test
    void olderImageWithEdgeLayout() throws Exception {
        env.put("OLD_LAYOUT", "1");
        Run r = install("--yes");
        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        assertTrue(r.log().contains("cp cid123:/work/deploy/edge/caddy/compose.yml"), r.log());
        assertTrue(read(spaas("compose.yml")).contains("name: spaas"));
    }

    @Test
    void imagesPrefixFollowsControllerImage() throws Exception {
        env.put("IMAGE_PREFIX", "registry.local:5000/spaas");

        Run r = install("--yes", "--controller-image", "registry.local:5000/spaas/spaas-controller:0.9.1");

        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        assertTrue(read(spaas(".env")).contains("SPAAS_IMAGES_PREFIX=registry.local:5000/spaas\n"));
        assertTrue(read(spaas(".env")).contains("SPAAS_CONTROLLER_IMAGE=registry.local:5000/spaas/spaas-controller:0.9.1\n"));
        assertTrue(r.log().contains("docker pull -q registry.local:5000/spaas/spaas-caddy:0.6.0"), r.log());
        assertFalse(r.log().contains("ghcr.io"), r.log());

        // image bez ENV prefiksa: iz imena imagea kontrolera
        env.remove("IMAGE_PREFIX");
        Files.delete(spaas("compose.yml"));
        r = install("--yes", "--controller-image", "mirror.example.hr/x/spaas-controller:0.9.1");
        assertEquals(0, r.code(), r.out());
        assertTrue(read(spaas(".env")).contains("SPAAS_IMAGES_PREFIX=mirror.example.hr/x\n"));
    }

    /** GUI i čarobnjak samo na localhostu hosta (SSH tunel); 2019 (Caddy admin) se nikad ne objavljuje. */
    @Test
    void controllerComposePublishesGuiOnlyOnLocalhost() throws Exception {
        String compose = read(SCRIPT.getParent().getParent().resolve("gateway/spaas/compose.yml"));
        List<String> published = compose.lines().map(String::strip).filter(l -> l.startsWith("- \"") && l.contains(":"))
                .toList();
        // R-m1: adresa je uvijek loopback (nema varijable kojom bi se GUI i čarobnjak objavili javno), port je promjenjiv
        assertTrue(published.contains("- \"127.0.0.1:${SPAAS_GUI_PORT:-8080}:8080\""), compose);
        assertTrue(published.stream().filter(l -> l.contains(":8080\"")).allMatch(l -> l.startsWith("- \"127.0.0.1:")),
                compose);
        assertFalse(compose.contains("SPAAS_GUI_BIND"), compose);
        assertFalse(compose.contains("2019:"), compose);
        assertTrue(compose.contains("Ovu datoteku održava spaas"), compose);
        assertTrue(compose.contains("env_file: .env"), compose);
    }

    @Test
    void envFileMode0600() throws Exception {
        assertEquals(0, install("--yes").code());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(spaas(".env"))));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(spaas("_data/keys"))));
    }

    @Test
    void rerunIsNoop() throws Exception {
        Run first = install("--yes");
        assertEquals(0, first.code(), first.out());
        Map<String, String> before = snapshot();

        env.put("RUNNING", "1");
        Run again = install("--yes");

        assertEquals(0, again.code(), again.out());
        assertEquals(before, snapshot());
        assertTrue(again.out().contains("already installed"), again.out());
        assertTrue(again.out().contains("Controller: running"), again.out());
        // ponovno ispisuje poveznicu postavljanja (isti token), ništa ne pokreće ni ne zaustavlja
        assertEquals(token(first.out()), token(again.out()));
        for (String line : again.log().lines().toList()) {
            assertTrue(line.startsWith("docker compose -f ") && line.contains(" ps "), "izmjena pri ponovnom pokretanju: " + line);
        }
    }

    /** Instalacija prije plana 13 (/opt/spaas): ponovno pokretanje je samo ispiše, ništa ne seli ni ne stvara u /apps. */
    @Test
    void legacyInstallInOptIsDetected() throws Exception {
        Path legacy = root.resolve("opt/spaas");
        Files.createDirectories(legacy);
        Files.writeString(legacy.resolve("compose.yml"), "name: spaas\n");
        Files.writeString(legacy.resolve(".env"), "SPAAS_CONTROLLER_IMAGE=ghcr.io/slavus/spaas-controller:0.8.0\n");
        env.put("RUNNING", "1");
        Run r = install("--yes");

        assertEquals(0, r.code(), r.out());
        assertTrue(r.out().contains("already installed in /opt/spaas"), r.out());
        assertFalse(Files.exists(root.resolve("apps/spaas")), "nova putanja se ne stvara");
        for (String line : r.log().lines().toList()) {
            assertTrue(line.startsWith("docker compose -f ") && line.contains(" ps "), "izmjena: " + line);
        }
    }

    /**
     * M5 (Task 12): instalacija koristi isti skup compose datoteka kao nadogradnja spaasa ({@code spaas-self-upgrade}):
     * {@code compose.yml} i {@code compose.override.yml} kad postoji, u svakom pozivu {@code docker compose} kontrolera.
     */
    @Test
    void composeOverrideUsedLikeSelfUpgrade() throws Exception {
        Files.createDirectories(spaas("."));
        Files.writeString(spaas("compose.override.yml"), "services:\n  controller:\n    environment: {X: 1}\n");
        Run r = install("--yes");
        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        String override = " -f " + spaas("compose.override.yml");
        List<String> compose = r.log().lines().filter(l -> l.startsWith("docker compose -f " + root.resolve("apps/spaas")))
                .toList();
        assertTrue(compose.stream().anyMatch(l -> l.contains("keygen")), r.log());
        assertTrue(compose.stream().anyMatch(l -> l.endsWith(" up -d")), r.log());
        for (String l : compose) assertTrue(l.contains(override), "bez compose.override.yml: " + l);

        env.put("RUNNING", "1");
        Run again = install("--yes");
        assertEquals(0, again.code(), again.out());
        assertTrue(again.log().lines().filter(l -> l.contains(" ps ")).allMatch(l -> l.contains(override)),
                again.log());
    }

    @Test
    void existingCaddyNotTouched() throws Exception {
        Path caddy = root.resolve("apps/caddy");
        Files.createDirectories(caddy.resolve("conf"));
        Files.writeString(caddy.resolve("compose.yml"), "services:\n  caddy:\n    image: caddy:2.8\n");
        Files.writeString(caddy.resolve("conf/Caddyfile"), "example.com {\n  respond hi\n}\n");
        Map<String, String> before = snapshot();

        Run r = install("--yes");

        assertEquals(0, r.code(), r.out());
        Map<String, String> after = snapshot();
        for (Map.Entry<String, String> e : before.entrySet()) {
            if (e.getKey().startsWith("apps/caddy")) assertEquals(e.getValue(), after.get(e.getKey()), e.getKey());
        }
        assertFalse(r.log().contains("deploy/gateway/caddy/compose.yml"), r.log());
        assertFalse(r.log().contains("spaas-caddy"), r.log());
        assertTrue(r.out().contains("Existing server"), r.out());
        assertTrue(r.out().contains("docs/guide/install.md"), r.out());
        assertTrue(Files.exists(spaas("compose.yml")));
    }

    @Test
    void foreignPort443SkipsCaddy() throws Exception {
        env.put("BUSY", "t:443");

        Run r = install("--yes");

        assertEquals(0, r.code(), r.out());
        assertFalse(Files.exists(root.resolve("apps/caddy")));
        assertTrue(r.out().contains("port 443/tcp is in use"), r.out());
        assertTrue(r.out().contains("Existing server"), r.out());
        assertFalse(r.log().contains("spaas-caddy"), r.log());
    }

    @Test
    void busy8080OrAgentPortRefusedBeforeAnyChange() throws Exception {
        env.put("BUSY", "t:8080");
        Run r = install("--yes");
        assertEquals(5, r.code(), r.out());
        assertTrue(r.out().contains("port 8080 is in use"), r.out());

        env.put("BUSY", "t:7080");
        r = install("--yes");
        assertEquals(5, r.code(), r.out());
        assertTrue(r.out().contains("--agent-port"), r.out());
        assertFalse(Files.exists(root.resolve("opt")), "ništa se ne smije zapisati");
        assertFalse(r.log().contains("docker"), r.log());

        r = install("--yes", "--agent-port", "7081");
        assertEquals(0, r.code(), r.out());
        assertTrue(read(spaas(".env")).contains("SPAAS_AGENT_PORT=7081\n"));
    }

    /**
     * Port agenta (objavljen na svim sučeljima) prima nove veze samo s wg0 (i lokalno, iz kontejnera) dok spaas ne
     * primijeni vlastiti vatrozid: nft tablica u forward hooku (Dockerov DNAT zaobilazi ulazni lanac, pa ufw i
     * firewalld ulazna pravila tu ne vrijede), trajna kroz systemd jedinicu.
     */
    @Test
    void agentPortLimitedToWg0WithNft() throws Exception {
        shim("nft", LOGGER);
        Run r = install("--yes", "--agent-port", "7081");
        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        Path rules = root.resolve("etc/spaas/agent-firewall.nft");
        String nft = read(rules);
        assertTrue(nft.contains("table inet spaas_agent"), nft);
        assertTrue(nft.contains("ct original proto-dst 7081"), nft);
        assertTrue(nft.contains("iifname \"wg0\" return"), nft);
        assertTrue(nft.contains("drop"), nft);
        assertTrue(r.log().contains("nft -f " + rules), r.log());
        String unit = read(root.resolve("etc/systemd/system/spaas-agent-firewall.service"));
        assertTrue(unit.contains("nft -f /etc/spaas/agent-firewall.nft"), unit);
        assertTrue(r.log().contains("systemctl enable spaas-agent-firewall.service"), r.log());
        // pravilo stoji prije pokretanja kontrolera (port nikad nije otvoren)
        assertTrue(r.log().indexOf("nft -f") < r.log().indexOf(" up -d"), r.log());
        assertTrue(r.out().contains("only from wg0"), r.out());
        assertFalse(r.out().contains("published on all interfaces"), r.out());
    }

    @Test
    void agentPortWithIptablesFallback() throws Exception {
        shim("iptables", "#!/usr/bin/env bash\necho \"iptables $*\" >> \"$SHIM_LOG\"\n"
                + "case \"$1\" in -C) exit 1 ;; esac\n");
        Run r = install("--yes");
        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        assertTrue(r.log().contains("iptables -I DOCKER-USER -p tcp -m conntrack --ctstate NEW --ctorigdstport 7080"
                + " ! -i wg0 -j DROP"), r.log());
        assertTrue(r.out().contains("only from wg0"), r.out());
    }

    @Test
    void agentPortWithoutFirewallToolWarns() throws Exception {
        Run r = install("--yes");
        assertEquals(0, r.code(), r.out());
        assertFalse(Files.exists(root.resolve("etc/spaas/agent-firewall.nft")));
        assertTrue(r.out().contains("published on all interfaces"), r.out());
    }

    @Test
    void authorizedKeyAddedOnce() throws Exception {
        Path ak = root.resolve("root/.ssh/authorized_keys");
        Files.createDirectories(ak.getParent());
        Files.writeString(ak, "ssh-ed25519 AAAAOtherKey admin@laptop"); // bez završnog novog retka

        assertEquals(0, install("--yes").code());
        // prekinuta instalacija (nema compose.yml) se ponavlja: isti ključ (keygen ga ponovno koristi), bez duplikata
        Files.delete(spaas("compose.yml"));
        assertEquals(0, install("--yes").code());

        List<String> lines = Files.readAllLines(ak);
        assertEquals(List.of("ssh-ed25519 AAAAOtherKey admin@laptop", PUBKEY + " spaas-controller"), lines);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(ak)));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(ak.getParent())));
    }

    @Test
    void sshdWithoutRootKeyStops() throws Exception {
        env.put("PERMIT", "no");

        Run r = install("--yes");

        assertEquals(4, r.code(), r.out());
        assertTrue(r.out().contains("PermitRootLogin"), r.out());
        assertFalse(Files.exists(root.resolve("opt")));
        assertFalse(r.log().contains("docker"), r.log());
    }

    @Test
    void unsupportedOsRefused() throws Exception {
        osRelease("centos", "7", "core");
        Run r = install("--yes");
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("unsupported OS"), r.out());

        osRelease("debian", "12", "bookworm");
        env.put("FAKE_UID", "1000");
        r = install("--yes");
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("root"), r.out());
        assertFalse(Files.exists(root.resolve("opt")));
    }

    @Test
    void sshdPortGoesToSetup() throws Exception {
        env.put("SSHD_PORT", "2222");
        assertEquals(0, install("--yes", "--base-path", "/apps/").code());
        String env = read(spaas(".env"));
        assertTrue(env.contains("SPAAS_SETUP_EDGE_PORT=2222\n"), env);
        assertTrue(env.contains("SPAAS_SETUP_BASE_PATH=/apps\n"), env);
        assertTrue(Files.exists(root.resolve("apps/caddy/compose.yml")));
    }

    @Test
    void invalidArgumentsRefused() throws Exception {
        for (List<String> args : List.of(List.of("--base-path", "/apps/../etc"), List.of("--base-path", "apps"),
                List.of("--agent-port", "70000"), List.of("--nepoznato"), List.of("--base-domain", "a.hr"),
                List.of("--base-domain", "a.hr", "--acme-email", "x@a.hr", "--repo", "git@h:r.git",
                        "--dns-provider", "godaddy"))) {
            List<String> all = new ArrayList<>(List.of("--yes"));
            all.addAll(args);
            Run r = install(all.toArray(String[]::new));
            assertEquals(2, r.code(), args + ": " + r.out());
        }
        assertFalse(Files.exists(root.resolve("opt")));
    }

    @Test
    void initFlagsRunInitAndStartCaddy() throws Exception {
        env.put("DNS_API_TOKEN", "tajni-dns-token-123");

        Run r = install("--yes", "--base-domain", "apps.example.hr", "--acme-email", "ops@example.hr",
                "--dns-provider", "hetzner", "--repo", "git@git.example.hr:infra/klaster.git",
                "--repo-host-key", "ssh-ed25519 AAAAC3NzaGitPosluzitelj komentar");

        assertEquals(0, r.code(), r.out() + "\n" + r.log());
        assertTrue(r.log().contains("controller init --base-domain apps.example.hr --acme-email ops@example.hr"
                + " --repo git@git.example.hr:infra/klaster.git --base-path /apps"
                + " --write-caddyfile /data/state/Caddyfile.init"), r.log());
        // bez TOFU-a: potvrđeni ključ git poslužitelja i dopušteni otisci edgea
        assertTrue(r.log().contains("--repo-host-key ssh-ed25519 AAAAC3NzaGitPosluzitelj"), r.log());
        assertTrue(r.log().contains("--edge-host-keys SHA256:otisak-ssh_host_ed25519_key,"
                + "SHA256:otisak-ssh_host_rsa_key"), r.log());
        assertTrue(r.log().contains("--dns-provider hetzner"), r.log());
        assertTrue(r.log().contains("--public-address 203.0.113.10"), r.log());
        String env = read(spaas(".env"));
        assertTrue(env.contains("SPAAS_REPO_URL=git@git.example.hr:infra/klaster.git\n"), env);
        assertTrue(env.contains("SPAAS_ADMIN_PASSWORD="), env);
        assertFalse(env.contains("SPAAS_SETUP_TOKEN"), env);
        Path caddyEnv = root.resolve("apps/caddy/.env");
        assertEquals("SPAAS_IMAGES_PREFIX=ghcr.io/slavus\nDNS_API_TOKEN='tajni-dns-token-123'\n", read(caddyEnv));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(caddyEnv)));
        assertEquals("Caddyfile\n", read(root.resolve("apps/caddy/conf/Caddyfile")));
        assertTrue(r.log().contains("docker compose -f " + root.resolve("apps/caddy/compose.yml") + " up -d"),
                r.log());
        assertFalse(r.log().contains("tajni-dns-token-123"), r.log());
        assertTrue(r.out().contains("https://spaas.apps.example.hr"), r.out());
    }

    @Test
    void initWithoutDeployKeyCanBeRerun() throws Exception {
        env.put("INIT_EXIT", "3");
        Run r = install(FLAGS.toArray(String[]::new));

        assertEquals(3, r.code(), r.out());
        assertTrue(r.out().contains("deploy key"), r.out());
        assertTrue(r.out().contains(PUBKEY), r.out());
        assertFalse(Files.exists(spaas("compose.yml")), "instalacija nije gotova, ponovno pokretanje mora raditi");
        assertFalse(Files.exists(root.resolve("apps/caddy")));

        env.put("INIT_EXIT", "0");
        r = install(FLAGS.toArray(String[]::new));
        assertEquals(0, r.code(), r.out());
        assertTrue(Files.exists(spaas("compose.yml")));
        assertTrue(r.log().contains("--tls internal"), r.log());
    }

    @Test
    void dnsFlagsWithoutCredentialsRefused() throws Exception {
        Run r = install("--yes", "--base-domain", "apps.example.hr", "--acme-email", "ops@example.hr",
                "--dns-provider", "route53", "--repo", "git@git.example.hr:infra/klaster.git", "--repo-host-key",
                "ssh-ed25519 AAAAC3NzaGitPosluzitelj");
        assertEquals(2, r.code(), r.out());
        assertTrue(r.out().contains("AWS_ACCESS_KEY_ID"), r.out());
        assertFalse(Files.exists(root.resolve("opt")));
    }

    @Test
    void dockerMissingInstallsFromOfficialRepo() throws Exception {
        Files.delete(bin.resolve("docker"));
        env.put("SPAAS_INSTALL_DRY_RUN", "1");
        // bez /usr/bin na PATH-u: pravi docker hosta (ako postoji) se ne smije naći
        Path sysbin = tmp.resolve("sysbin");
        Files.createDirectories(sysbin);
        for (String tool : List.of("awk", "grep", "sed", "tail", "head", "base64", "tr", "mkdir", "chmod", "mv", "rm",
                "cat", "basename", "dpkg", "env", "bash", "od")) {
            for (String dir : List.of("/usr/bin", "/bin")) {
                Path t = Path.of(dir, tool);
                if (Files.isExecutable(t) && !Files.exists(sysbin.resolve(tool))) {
                    Files.createSymbolicLink(sysbin.resolve(tool), t);
                }
            }
        }
        List<String> cmd = new ArrayList<>(List.of(shell(), SCRIPT.toString(), "--yes"));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + sysbin);
        pb.environment().put("SPAAS_ROOT", root.toString());
        pb.environment().put("SHIM_LOG", log.toString());
        pb.environment().putAll(env);
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
        String out = runBounded(pb).getValue();

        assertTrue(out.contains("[dry-run] curl -fsSL https://download.docker.com/linux/ubuntu/gpg"), out);
        assertTrue(out.contains("URIs: https://download.docker.com/linux/ubuntu"), out);
        assertTrue(out.contains("Suites: noble"), out);
        assertTrue(out.contains("docker-compose-plugin"), out);
        assertTrue(out.contains("[dry-run] systemctl enable --now docker"), out);
        assertTrue(out.contains("docker is still not available"), out);
        assertFalse(Files.exists(log) && read(log).contains("apt-get"), "dry-run ne izvodi apt-get");
    }

    /**
     * Svaka varijabla načina postavljanja koju install.sh piše u {@code .env} ({@code SPAAS_SETUP_*}) je ime iz okoline
     * za neko {@code spaas.setup.*} svojstvo {@code SetupState} (MicroProfile Config: velika slova, ne-alfanumerički
     * znakovi u {@code _}). Inače je kontroler ne vidi (E2E: {@code SPAAS_SETUP_EDGE_HOSTKEYS} uz svojstvo
     * {@code spaas.setup.edge-host-keys} → čarobnjak odbija edge s {@code NODE_HOST_KEY_MISMATCH}).
     */
    @Test
    void setupEnvNamesMatchControllerConfig() throws IOException {
        java.util.Set<String> envNames = new java.util.TreeSet<>();
        for (var ctor : net.slavus.spaas.setup.SetupState.class.getConstructors()) {
            for (var param : ctor.getParameters()) {
                var cp = param.getAnnotation(org.eclipse.microprofile.config.inject.ConfigProperty.class);
                if (cp != null) envNames.add(cp.name().toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z0-9]", "_"));
            }
        }
        Matcher m = Pattern.compile("set_env \"\\$ENV\" (SPAAS_SETUP_[A-Z0-9_]+)").matcher(read(SCRIPT));
        List<String> written = new ArrayList<>();
        while (m.find()) written.add(m.group(1));
        assertFalse(written.isEmpty(), "install.sh ne piše SPAAS_SETUP_* u .env?");
        for (String name : written) {
            assertTrue(envNames.contains(name), name + " nije svojstvo SetupState (" + envNames + ")");
        }
    }

    /**
     * Javna adresa edgea: {@code --public-address} ima prednost pred izvorom zadane rute; neispravna se odbija; bez
     * prepoznatljive adrese i uz {@code --yes} (ili zastavice inita) instalacija ništa ne mijenja.
     */
    @Test
    void publicAddressFlagDetectionAndRefusal() throws Exception {
        Run r = install("--yes", "--public-address", "edge.example.hr");
        assertEquals(0, r.code(), r.out());
        assertTrue(read(spaas(".env")).contains("SPAAS_SETUP_PUBLIC_ADDRESS=edge.example.hr\n"));
        assertTrue(r.out().contains("edge.example.hr"), r.out());

        for (String bad : List.of("host.docker.internal", "127.0.0.1", "a;b")) {
            Run b = install("--yes", "--public-address", bad);
            assertEquals(2, b.code(), bad + ": " + b.out());
        }

        Files.delete(spaas("compose.yml"));
        env.put("ROUTE_SRC", "");
        Map<String, String> before = snapshot();
        Run none = install("--yes");
        assertEquals(2, none.code(), none.out());
        assertTrue(none.out().contains("--public-address"), none.out());
        assertEquals(before, snapshot());
        List<String> flags = new ArrayList<>(FLAGS);
        Run init = install(flags.toArray(String[]::new));
        assertEquals(2, init.code(), init.out());
        assertTrue(init.out().contains("--public-address"), init.out());
    }
}
