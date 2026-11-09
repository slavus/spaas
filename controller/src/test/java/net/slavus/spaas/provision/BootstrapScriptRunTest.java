package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.slavus.spaas.provision.Distro.Family;
import net.slavus.spaas.provision.Profile.FileSpec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Generirana skripta pripreme pokrenuta pravim bashom nad lažnim sistemskim alatima u PATH-u. Putanje na disku su
 * preusmjerene u privremeni direktorij preko {@code SPAAS_ROOT}; lažni alati glume stanje noda (instalirani paketi,
 * stanje usluga, firewalld, SELinux) u {@code $FAKE_STATE} i bilježe svaki poziv u {@code $SHIM_LOG}.
 */
class BootstrapScriptRunTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final List<String> TOOLS = List.of("rpm", "dnf", "dpkg-query", "dpkg", "apt-get", "curl",
            "systemctl", "sshd", "fail2ban-client", "nft", "firewall-cmd", "firewall-offline-cmd", "sysctl",
            "systemd-tmpfiles", "timedatectl", "getent", "usermod", "semanage", "restorecon", "getenforce",
            "setenforce", "findmnt", "mount", "fish", "wg", "subscription-manager");

    private static final String SHIM = """
            #!/usr/bin/env bash
            # lažni sistemski alat: bilježi poziv i glumi stanje noda u $FAKE_STATE
            me="${0##*/}"
            S="$FAKE_STATE"
            R="$SPAAS_ROOT"
            printf '%s\\n' "$me $*" >> "$SHIM_LOG"
            last="${!#}"
            add_after_dashes() {
              local on=0 a
              for a in "$@"; do
                if [ "$on" = 1 ]; then printf '%s\\n' "$a" >> "$S/pkgs"; elif [ "$a" = -- ]; then on=1; fi
              done
            }
            case "$me" in
              rpm) grep -qxF -- "$last" "$S/pkgs" 2>/dev/null; exit ;;
              dpkg-query)
                if grep -qxF -- "$last" "$S/pkgs" 2>/dev/null; then printf installed; else printf not-installed; exit 1; fi ;;
              dpkg) echo amd64 ;;
              dnf)
                case "$*" in
                  *" install "*) add_after_dashes "$@" ;;
                  "config-manager --set-enabled crb")
                    sed -i '/^\\[crb\\]/,/^\\[/ s/^enabled=0/enabled=1/' "$R/etc/yum.repos.d/rocky.repo" ;;
                  "config-manager --add-repo "*) printf '[docker-ce-stable]\\nenabled=1\\n' > "$R/etc/yum.repos.d/docker-ce.repo" ;;
                esac ;;
              apt-get) case " $* " in *" install "*) add_after_dashes "$@" ;; esac ;;
              curl)
                out=""; prev=""
                for a in "$@"; do if [ "$prev" = -o ]; then out="$a"; fi; prev="$a"; done
                echo KEY > "$out" ;;
              systemctl)
                verb=""; unit=""; now=0; quiet=0
                for a in "$@"; do
                  case "$a" in
                    --now) now=1 ;;
                    --quiet) quiet=1 ;;
                    *) if [ -z "$verb" ]; then verb="$a"; elif [ -z "$unit" ]; then unit="$a"; fi ;;
                  esac
                done
                case "$verb" in
                  is-enabled) st=disabled; rc=1; if [ -f "$S/enabled.$unit" ]; then st=enabled; rc=0; fi
                    if [ "$quiet" = 0 ]; then echo "$st"; fi; exit "$rc" ;;
                  is-active) st=inactive; rc=3; if [ -f "$S/active.$unit" ]; then st=active; rc=0; fi
                    if [ "$quiet" = 0 ]; then echo "$st"; fi; exit "$rc" ;;
                  enable) touch "$S/enabled.$unit"; if [ "$now" = 1 ]; then touch "$S/active.$unit"; fi ;;
                  start|restart|reload|reload-or-restart) touch "$S/active.$unit" ;;
                esac ;;
              sshd)
                case "$1" in
                  -t) exit "${SSHD_T_EXIT:-0}" ;;
                  -T) cat "$R"/etc/ssh/sshd_config.d/*.conf 2>/dev/null | grep -v '^#' \\
                        | awk 'NF { k = tolower($1); $1 = ""; sub(/^ /, ""); print k, tolower($0) }' ;;
                esac ;;
              nft)
                case "$*" in
                  "list table inet spaas") [ -f "$S/nft" ]; exit ;;
                  "-c -f "*) exit 0 ;;
                  "-f "*) touch "$S/nft" ;;
                esac ;;
              firewall-cmd|firewall-offline-cmd)
                case "$*" in
                  *--set-default-zone=*)
                    printf 'DefaultZone=%s\\n' "${last#--set-default-zone=}" > "$R/etc/firewalld/firewalld.conf" ;;
                  *"--zone=trusted --add-interface=wg0"*)
                    mkdir -p "$R/etc/firewalld/zones"
                    printf '<zone target="ACCEPT">\\n  <interface name="wg0"/>\\n</zone>\\n' > "$R/etc/firewalld/zones/trusted.xml" ;;
                esac ;;
              timedatectl)
                case "$1" in
                  show) cat "$S/tz" 2>/dev/null || echo Europe/Berlin ;;
                  set-timezone) echo "$2" > "$S/tz" ;;
                esac ;;
              getent) echo "root:x:0:0:root:/root:$(cat "$S/shell" 2>/dev/null || echo /bin/bash)" ;;
              usermod) echo "$2" > "$S/shell" ;;
              semanage)
                case "$*" in
                  "fcontext -l -C") cat "$S/fcontext" 2>/dev/null ;;
                  "fcontext -a -t "*) printf '%s    all files    system_u:object_r:%s:s0\\n' "$last" "$4" >> "$S/fcontext" ;;
                esac ;;
              getenforce) echo Enforcing ;;
              findmnt) exit 1 ;;
            esac
            exit 0
            """;

    /** Pozivi koji mijenjaju stanje noda; drugo pokretanje ih ne smije imati. */
    private static final Pattern MUTATING = Pattern.compile("(?m)^(dnf (-y (install|upgrade)|config-manager)"
            + "|apt-get .*\\b(install|update|full-upgrade)\\b|curl |systemctl (enable|start|restart|reload|daemon-reload)"
            + "|nft -f|firewall-cmd (--reload|--set-default-zone|--permanent)|firewall-offline-cmd|sysctl -p"
            + "|systemd-tmpfiles --create|timedatectl set-timezone|usermod|semanage fcontext -[am]|restorecon"
            + "|setenforce|mount |subscription-manager)");

    static final String FOREIGN = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQC7 admin@laptop";

    @TempDir Path tmp;
    Path root;
    Path state;
    Path log;
    Path out;
    Path err;

    @BeforeAll
    static void tools() {
        for (String t : List.of("bash", "base64", "sha256sum", "install", "awk", "sed", "stat", "mktemp")) {
            assumeTrue(onPath(t), t + " nije dostupan");
        }
    }

    private static boolean onPath(String tool) {
        return Stream.of(System.getenv("PATH").split(":")).anyMatch(d -> Files.isExecutable(Path.of(d, tool)));
    }

    private Path prepare(Family f) throws IOException {
        return prepare(f, BootstrapRendererTest.all(), 22, Map.of());
    }

    private Path prepare(Family f, Profile p, int sshPort, Map<String, byte[]> hooks) throws IOException {
        root = Files.createDirectories(tmp.resolve("root"));
        state = Files.createDirectories(tmp.resolve("state"));
        log = tmp.resolve("shim.log");
        out = tmp.resolve("out.log");
        err = tmp.resolve("err.log");
        Path bin = Files.createDirectories(tmp.resolve("bin"));
        for (String t : TOOLS) {
            Path shim = bin.resolve(t);
            Files.writeString(shim, SHIM);
            Files.setPosixFilePermissions(shim, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        if (f == Family.RHEL) {
            write("etc/os-release", "NAME=\"Rocky Linux\"\nID=\"rocky\"\nVERSION_ID=\"9.4\"\n");
            write("etc/yum.repos.d/rocky.repo", "[baseos]\nname=BaseOS\nenabled=1\n\n[crb]\nname=CRB\nenabled=0\n");
            write("etc/selinux/config", "SELINUX=enforcing\nSELINUXTYPE=targeted\n");
            write("etc/firewalld/firewalld.conf", "DefaultZone=public\n");
        } else {
            write("etc/os-release", "NAME=\"Debian GNU/Linux\"\nID=debian\nVERSION_ID=\"12\"\n"
                    + "VERSION_CODENAME=bookworm\n");
        }
        write("root/.ssh/authorized_keys", FOREIGN + "\n");
        Path script = tmp.resolve("bootstrap.sh");
        Files.writeString(script, BootstrapRenderer.render(p, f, BootstrapRendererTest.node("n1", sshPort,
                "/services"), BootstrapRendererTest.cluster(List.of()), BootstrapRendererTest.KEYS, hooks));
        return script;
    }

    private void write(String rel, String content) throws IOException {
        Path file = root.resolve(rel);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private String read(String rel) throws IOException {
        return Files.readString(root.resolve(rel));
    }

    private int run(Path script, String... args) throws Exception {
        return run(script, Map.of(), args);
    }

    private int run(Path script, Map<String, String> extraEnv, String... args) throws Exception {
        Files.deleteIfExists(log);
        Files.createFile(log);
        List<String> cmd = new ArrayList<>(List.of("bash", script.toString()));
        cmd.addAll(List.of(args));
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectOutput(out.toFile()).redirectError(err.toFile());
        Map<String, String> env = pb.environment();
        env.put("PATH", tmp.resolve("bin") + ":" + System.getenv("PATH"));
        env.put("SPAAS_ROOT", root.toString());
        env.put("FAKE_STATE", state.toString());
        env.put("SHIM_LOG", log.toString());
        env.remove("SPAAS_IN_CONTAINER");
        env.putAll(extraEnv);
        Process proc = pb.start();
        assertTrue(proc.waitFor(120, TimeUnit.SECONDS));
        return proc.exitValue();
    }

    private String calls() throws IOException {
        return Files.readString(log);
    }

    private String output() throws IOException {
        return Files.readString(out) + Files.readString(err);
    }

    private List<String> mutating() throws IOException {
        String c = calls();
        return c.lines().filter(l -> MUTATING.matcher(l).find()).distinct().toList();
    }

    /** Sve datoteke ispod SPAAS_ROOT: putanja -> sadržaj (sha256), mode i vrijeme izmjene. */
    private Map<String, String> snapshot() throws Exception {
        Map<String, String> snap = new TreeMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.toList()) {
                String meta = PosixFilePermissions.toString(Files.getPosixFilePermissions(p)) + " "
                        + Files.getLastModifiedTime(p).toMillis();
                if (Files.isRegularFile(p)) {
                    meta += " " + HexFormat.of().formatHex(
                            MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
                }
                snap.put(root.relativize(p).toString(), meta);
            }
        }
        return snap;
    }

    private List<JsonNode> jsonLines() throws IOException {
        List<JsonNode> lines = new ArrayList<>();
        for (String l : Files.readAllLines(out)) {
            if (!l.isBlank()) lines.add(JSON.readTree(l));
        }
        return lines;
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void secondRunIsNoop(Family f) throws Exception {
        Path script = prepare(f);
        assertEquals(0, run(script), output());
        String first = calls();
        assertTrue(first.contains(f == Family.RHEL ? "dnf -y upgrade --refresh" : "full-upgrade"), first);
        assertTrue(first.contains("systemctl enable docker"), first);
        assertTrue(first.contains("nft -f " + root + "/etc/nftables.d/spaas.nft"), first);
        assertTrue(Files.exists(root.resolve("etc/spaas/bootstrap.sha256")));
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(script)));
        assertEquals(sha + "\n", read("etc/spaas/bootstrap.sha256"));

        Map<String, String> before = snapshot();
        Thread.sleep(20);
        assertEquals(0, run(script), output());
        assertEquals(List.of(), mutating(), "drugo pokretanje mijenja stanje:\n" + calls());
        assertEquals(before, snapshot(), "drugo pokretanje mijenja datoteke");
        assertFalse(calls().contains("restart docker"));
        assertFalse(calls().matches("(?s).*systemctl \\S+ sshd?\\b.*"), calls());
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void checkModeReportsDiffAndExits3(Family f) throws Exception {
        Path script = prepare(f);
        Map<String, String> before = snapshot();
        assertEquals(3, run(script, "--check"), output());
        assertEquals(List.of(), mutating(), "--check mijenja stanje:\n" + calls());
        assertEquals(before, snapshot(), "--check mijenja datoteke");

        List<JsonNode> diffs = jsonLines();
        assertFalse(diffs.isEmpty());
        for (JsonNode d : diffs) {
            for (String field : List.of("step", "item", "want", "have")) {
                assertTrue(d.hasNonNull(field), field + " u " + d);
            }
            assertNotEquals(d.get("want").asText(), d.get("have").asText(), d.toString());
        }
        List<String> items = diffs.stream().map(d -> d.get("step").asText() + " " + d.get("item").asText()).toList();
        for (String expected : List.of("keys /root/.ssh/authorized_keys", "docker /etc/docker/daemon.json",
                "sshd /etc/ssh/sshd_config.d/50-spaas.conf", "fail2ban /etc/fail2ban/jail.d/spaas.local",
                "firewall /etc/nftables.d/spaas.nft", "system /etc/sysctl.d/90-spaas.conf", "packages paket curl",
                "spaas_dirs /services", "spaas_dirs /etc/spaas")) {
            assertTrue(items.contains(expected), expected + " nije u " + items);
        }
        if (f == Family.RHEL) {
            assertTrue(items.contains("firewall /etc/firewalld/zones/spaas.xml"), items.toString());
            assertTrue(items.contains("selinux fcontext /services(/.*)?"), items.toString());
        } else {
            assertTrue(items.contains("system /etc/needrestart/conf.d/50-spaas.conf"), items.toString());
        }
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void checkModeExits0WhenInSync(Family f) throws Exception {
        Path script = prepare(f);
        assertEquals(0, run(script), output());
        assertEquals(0, run(script, "--check"), output());
        assertEquals(List.of(), jsonLines());
        assertEquals(List.of(), mutating());

        // ručna promjena drop-ina je odstupanje
        write("etc/ssh/sshd_config.d/50-spaas.conf", "PasswordAuthentication yes\n");
        assertEquals(3, run(script, "--check"), output());
        List<String> items = jsonLines().stream().map(d -> d.get("item").asText()).toList();
        assertTrue(items.contains("/etc/ssh/sshd_config.d/50-spaas.conf"), items.toString());
        assertTrue(items.contains("sshd -T passwordauthentication"), items.toString());
        assertEquals("PasswordAuthentication yes\n", read("etc/ssh/sshd_config.d/50-spaas.conf"));
    }

    @Test
    void authorizedKeysForeignLinesKept() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("root/.ssh/authorized_keys", "ssh-ed25519 AAAAfirst first@x\n# >>> spaas\nssh-ed25519 AAAAold old\n"
                + "# <<< spaas\nssh-ed25519 AAAAlast last@x");
        assertEquals(0, run(script, "--step", "keys"), output());
        String keys = read("root/.ssh/authorized_keys");
        assertEquals("ssh-ed25519 AAAAfirst first@x\n" + BootstrapRendererTest.b64var(
                Files.readString(script), "AUTHORIZED_KEYS_B64") + "ssh-ed25519 AAAAlast last@x\n", keys);
        assertFalse(keys.contains("AAAAold"));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(root.resolve("root/.ssh/authorized_keys"))));
        assertEquals("rwx------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(root.resolve("root/.ssh"))));

        // bez bloka: tuđe linije ostaju, blok se dodaje na kraj
        write("root/.ssh/authorized_keys", FOREIGN);
        assertEquals(0, run(script, "--step", "keys"), output());
        assertTrue(read("root/.ssh/authorized_keys").startsWith(FOREIGN + "\n# >>> spaas\n"));
        assertEquals(0, run(script, "--step", "keys"), output());
        assertTrue(read("root/.ssh/authorized_keys").startsWith(FOREIGN + "\n# >>> spaas\n"));

        // nezatvoren blok: skripta staje i ne briše ništa
        String broken = "ssh-ed25519 AAAAfirst first@x\n# >>> spaas\nssh-ed25519 AAAAmine mine@x\n";
        write("root/.ssh/authorized_keys", broken);
        assertNotEquals(0, run(script, "--step", "keys"));
        assertTrue(output().contains("authorized_keys"), output());
        assertEquals(broken, read("root/.ssh/authorized_keys"));
    }

    @Test
    void dockerRestartedOnlyOnDaemonJsonChange() throws Exception {
        Path script = prepare(Family.DEBIAN);
        assertEquals(0, run(script), output());
        assertFalse(calls().contains("systemctl restart docker"), "docker nije radio dok se pisao daemon.json");
        assertEquals(0, run(script), output());
        assertFalse(calls().contains("systemctl restart docker"));

        write("etc/docker/daemon.json", "{}\n");
        assertEquals(0, run(script, "--step", "docker"), output());
        assertEquals(1, calls().lines().filter(l -> l.equals("systemctl restart docker")).count(), calls());
        assertEquals(BootstrapRendererTest.b64var(Files.readString(script), "DAEMON_JSON_B64"),
                read("etc/docker/daemon.json"));
        assertEquals(0, run(script, "--step", "docker"), output());
        assertFalse(calls().contains("systemctl restart docker"));
    }

    @Test
    void sshdStepValidatesButDoesNotReload() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(0, run(script, "--step", "SSHD"), output());
        assertTrue(calls().lines().anyMatch(l -> l.equals("sshd -t")), calls());
        assertFalse(calls().contains("systemctl"), "sshd se ne reloada u skripti:\n" + calls());
        assertEquals("""
                # spaas: ojačavanje sshd-a iz profila (generirano; ne mijenjaj ručno)
                PasswordAuthentication no
                KbdInteractiveAuthentication no
                PermitRootLogin prohibit-password
                MaxAuthTries 3
                """, read("etc/ssh/sshd_config.d/50-spaas.conf"));

        // sshd -t ne prolazi: vraća se prethodna datoteka i korak puca
        write("etc/ssh/sshd_config.d/50-spaas.conf", "MaxAuthTries 6\n");
        assertNotEquals(0, run(script, Map.of("SSHD_T_EXIT", "1"), "--step", "sshd"));
        assertEquals("MaxAuthTries 6\n", read("etc/ssh/sshd_config.d/50-spaas.conf"));
        assertTrue(output().contains("sshd -t"), output());

        // bez prethodne datoteke: nova se briše
        Files.delete(root.resolve("etc/ssh/sshd_config.d/50-spaas.conf"));
        assertNotEquals(0, run(script, Map.of("SSHD_T_EXIT", "1"), "--step", "sshd"));
        assertFalse(Files.exists(root.resolve("etc/ssh/sshd_config.d/50-spaas.conf")));
    }

    @Test
    void skipUpgradeFlag() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(0, run(script, "--skip-upgrade"), output());
        assertFalse(calls().contains("upgrade"), calls());
        assertFalse(Files.exists(root.resolve("etc/spaas/first-upgrade.done")));
        assertTrue(output().contains("--skip-upgrade"), output());

        assertEquals(0, run(script, "--step", "upgrade"), output());
        assertEquals(1, calls().lines().filter(l -> l.equals("dnf -y upgrade --refresh")).count(), calls());
        // prvo ažuriranje je jednom; dalje ažuriranja idu kroz ažuriranja OS-a
        assertEquals(0, run(script), output());
        assertFalse(calls().contains("upgrade"), calls());
    }

    @Test
    void stepFlagRunsOnlyThatStep() throws Exception {
        Path script = prepare(Family.DEBIAN);
        Map<String, String> before = snapshot();
        assertEquals(0, run(script, "--step", "FAIL2BAN"), output());
        Map<String, String> after = snapshot();
        List<String> changed = after.keySet().stream().filter(k -> !after.get(k).equals(before.get(k))).toList();
        assertEquals(List.of("etc", "etc/fail2ban", "etc/fail2ban/jail.d", "etc/fail2ban/jail.d/spaas.local",
                "etc/spaas", "etc/spaas/bootstrap.sha256"), changed);
        assertEquals(FOREIGN + "\n", read("root/.ssh/authorized_keys"));
        assertTrue(calls().lines().allMatch(l -> l.startsWith("systemctl") && l.endsWith("fail2ban")
                || l.equals("fail2ban-client -t")), calls());

        assertEquals(0, run(script, "--step", "spaas-dirs"), output());
        assertTrue(Files.isDirectory(root.resolve("services")));

        assertNotEquals(0, run(script, "--step", "nepostojeci"));
        assertTrue(output().contains("nepostojeci"), output());
        assertNotEquals(0, run(script, "--bogus"));
    }

    @Test
    void checkWithStepReportsOnlyThatStep() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(3, run(script, "--check", "--step", "docker"), output());
        assertTrue(jsonLines().stream().allMatch(d -> d.get("step").asText().equals("docker")), jsonLines()
                .toString());
    }

    @Test
    void containerSkipsZramTimedatectlAndSelinux() throws Exception {
        Path script = prepare(Family.RHEL);
        Map<String, String> env = Map.of("SPAAS_IN_CONTAINER", "1");
        assertEquals(0, run(script, env), output());
        assertFalse(calls().contains("timedatectl"), calls());
        assertFalse(calls().contains("semanage") || calls().contains("restorecon"), calls());
        assertFalse(Files.exists(root.resolve("etc/systemd/zram-generator.conf")));
        assertTrue(output().contains("zram") && output().contains("SPAAS_IN_CONTAINER"), output());

        assertEquals(0, run(script, env, "--check"), output());
        List<JsonNode> lines = jsonLines();
        assertFalse(lines.isEmpty());
        assertTrue(lines.stream().allMatch(d -> d.path("skipped").asBoolean()), lines.toString());
        List<String> steps = lines.stream().map(d -> d.get("step").asText()).distinct().sorted().toList();
        assertEquals(List.of("selinux", "system"), steps);
    }

    @Test
    void firewallKeepsSshPortAndTrustsWg0() throws Exception {
        Path script = prepare(Family.RHEL, BootstrapRendererTest.all(), 2222, Map.of());
        assertEquals(0, run(script), output());
        String zone = read("etc/firewalld/zones/spaas.xml");
        assertTrue(zone.contains("<port port=\"2222\" protocol=\"tcp\"/>"), zone);
        assertEquals("DefaultZone=spaas\n", read("etc/firewalld/firewalld.conf"));
        assertTrue(read("etc/firewalld/zones/trusted.xml").contains("<interface name=\"wg0\"/>"));
        assertTrue(read("etc/fail2ban/jail.d/spaas.local").contains("port = 2222\n"));
        // firewalld se prvi put pokreće dok Docker radi: Docker se restarta da dobije svoju firewalld zonu
        List<String> c = calls().lines().toList();
        int start = c.indexOf("systemctl start firewalld");
        assertTrue(start >= 0, calls());
        assertTrue(c.subList(start, c.size()).contains("systemctl restart docker"), calls());
        assertTrue(c.indexOf("firewall-offline-cmd --set-default-zone=spaas") < start, "zona prije pokretanja");
        assertTrue(read("etc/systemd/system/spaas-firewall.service")
                .contains("ExecStart=/usr/sbin/nft -f /etc/nftables.d/spaas.nft"));
    }

    @Test
    void hooksRunWithBashNotSourced() throws Exception {
        String hook = "#!/bin/bash\nset +e\nFAMILY=pokvareno\necho \"$SPAAS_NODE $SPAAS_BASE_PATH\" > "
                + "\"$SPAAS_ROOT/hook-ran\"\n";
        Profile p = BootstrapRendererTest.with(BootstrapRendererTest.builtins("base"),
                List.of(new FileSpec("/etc/spaas-test.conf", null, "node={{node}}\n")),
                List.of("profiles/hooks/h.sh"), null);
        Path script = prepare(Family.DEBIAN, p, 22, Map.of("profiles/hooks/h.sh",
                hook.getBytes(StandardCharsets.UTF_8)));
        assertEquals(0, run(script, "--step", "system"), output());
        assertEquals("n1 /services\n", read("hook-ran"));
        assertEquals("node=n1\n", read("etc/spaas-test.conf"));
        Files.delete(root.resolve("hook-ran"));
        assertEquals(0, run(script, "--check", "--step", "system"), output());
        assertFalse(Files.exists(root.resolve("hook-ran")), "--check ne pokreće hookove");
    }

    @Test
    void refusesWithoutRootUnlessTestRoot() throws Exception {
        assumeTrue(!"root".equals(System.getProperty("user.name")));
        Path script = prepare(Family.DEBIAN);
        assertNotEquals(0, run(script, Map.of("SPAAS_ROOT", ""), "--check"));
        assertTrue(output().contains("root"), output());
        assertNotEquals(0, run(script, Map.of("SPAAS_ROOT", "relativna/putanja"), "--check"));
    }

    @Test
    void scriptPassesShellcheck() throws Exception {
        assumeTrue(dockerAvailable(), "Docker nije dostupan");
        for (Family f : Family.values()) {
            Path script = prepare(f);
            Process proc = new ProcessBuilder("docker", "run", "--rm", "-i", "koalaman/shellcheck-alpine:v0.10.0",
                    "shellcheck", "-S", "warning", "-").redirectInput(script.toFile()).redirectErrorStream(true)
                    .start();
            String o = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(300, TimeUnit.SECONDS));
            assertEquals(0, proc.exitValue(), f + ":\n" + o);
        }
    }

    private static boolean dockerAvailable() {
        try {
            Process p = new ProcessBuilder("docker", "info").redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(30, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
