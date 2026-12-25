package net.slavus.spaas.provision;

import net.slavus.spaas.Mappers;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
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
import net.slavus.spaas.repo.NodeConfig;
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

    private static final ObjectMapper JSON = Mappers.json();

    private static final List<String> TOOLS = List.of("rpm", "dnf", "dpkg-query", "dpkg", "apt-get", "curl",
            "systemctl", "sshd", "fail2ban-client", "nft", "firewall-cmd", "firewall-offline-cmd", "sysctl",
            "systemd-tmpfiles", "timedatectl", "getent", "usermod", "semanage", "restorecon", "getenforce",
            "setenforce", "findmnt", "mount", "fish", "wg", "subscription-manager", "docker", "gpg", "ip",
            "journalctl");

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
            # live-restore Dockera nakon reloada ili restarta je ono što piše u daemon.json
            lr_from_file() {
              if grep -q '"live-restore" *: *true' "$R/etc/docker/daemon.json" 2>/dev/null; then echo true; else echo false; fi \\
                > "$S/live-restore"
            }
            case "$me" in
              rpm)
                if [ "$1" = --import ]; then exit 0; fi
                grep -qxF -- "$last" "$S/pkgs" 2>/dev/null; exit ;;
              docker)
                case "$1" in
                  ps)
                    if [ -n "${FAKE_DOCKER_PS_FAIL:-}" ]; then echo "Cannot connect to the Docker daemon" >&2; exit 1; fi
                    if [ -n "${FAKE_CONTAINERS:-}" ]; then echo "$FAKE_CONTAINERS"; fi ;;
                  info)
                    if [ -n "${FAKE_DOCKER_INFO_FAIL:-}" ]; then echo "Cannot connect to the Docker daemon" >&2; exit 1; fi
                    cat "$S/live-restore" 2>/dev/null || echo false ;;
                esac ;;
              gpg)
                fp=9DC858229FC7DD38854AE2D88D81803C0EBFCD88
                if [ -n "${FAKE_GPG_BAD:-}" ]; then fp=0000000000000000000000000000000000000000; fi
                printf 'pub:-:4096:1:8D81803C0EBFCD88:1487788586:::-:::scEA::::::23::0:\\nfpr:::::::::%s:\\n' "$fp" ;;
              ip) echo "default via 10.0.0.1 dev eth0 proto dhcp src 10.0.0.5 metric 100" ;;
              fail2ban-client)
                # kao pravi fail2ban: recidive (backend auto) bez /var/log/fail2ban.log ne prolazi provjeru
                if [ "$1" = -t ] && grep -qx '\\[recidive\\]' "$R/etc/fail2ban/jail.d/spaas.local" 2>/dev/null \\
                  && [ ! -e "$R/var/log/fail2ban.log" ]; then
                  echo "ERROR   Failed during configuration: Have not found any log file for recidive jail" >&2
                  exit 255
                fi ;;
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
                  enable)
                    touch "$S/enabled.$unit"
                    if [ "$now" = 1 ]; then touch "$S/active.$unit"; if [ "$unit" = docker ]; then lr_from_file; fi; fi ;;
                  start) touch "$S/active.$unit"; if [ "$unit" = docker ]; then lr_from_file; fi ;;
                  restart)
                    if [ "$unit" = docker ] && [ -n "${FAKE_DOCKER_RESTART_FAIL:-}" ] && [ ! -f "$S/docker-restart-failed" ]; then
                      touch "$S/docker-restart-failed"; exit 1
                    fi
                    # zona docker je samo u trajnoj konfiguraciji firewalld-a: dockerd ne krene (INVALID_ZONE) dok
                    # firewalld ne napravi reload; FAKE_DOCKER_ZONE_STUCK: ne krene ni nakon reloada
                    if [ "$unit" = docker ] && [ -n "${FAKE_DOCKER_ZONE_STUCK:-}" ]; then exit 1; fi
                    if [ "$unit" = docker ] && [ -n "${FAKE_DOCKER_ZONE_PERMANENT_ONLY:-}" ] \\
                        && [ -f "$S/active.firewalld" ] && [ ! -f "$S/firewalld-reloaded" ]; then
                      exit 1
                    fi
                    touch "$S/active.$unit"; if [ "$unit" = docker ]; then lr_from_file; fi ;;
                  reload|reload-or-restart)
                    touch "$S/active.$unit"
                    if [ "$unit" = docker ] && [ -z "${FAKE_LR_STUCK:-}" ]; then lr_from_file; fi ;;
                  show) if [ "$unit" = ssh.socket ]; then echo "${FAKE_SOCKET_LISTEN:-}"; fi ;;
                esac ;;
              sshd)
                case "$1" in
                  -t) exit "${SSHD_T_EXIT:-0}" ;;
                  -T) echo "port ${FAKE_SSHD_PORT:-22}"
                      if [ -n "${FAKE_SSHD_EXTRA:-}" ]; then echo "$FAKE_SSHD_EXTRA"; fi
                      cat "$R"/etc/ssh/sshd_config.d/*.conf 2>/dev/null | grep -v '^#' \\
                        | awk 'NF { k = tolower($1); $1 = ""; sub(/^ /, ""); print k, tolower($0) }' ;;
                esac ;;
              nft)
                case "$*" in
                  "list table inet spaas") if [ -f "$S/nft" ]; then cat "$S/nft"; else exit 1; fi ;;
                  "-c -f "*) exit 0 ;;
                  "-f "*) cp "$2" "$S/nft" ;;
                esac ;;
              firewall-cmd|firewall-offline-cmd)
                case "$*" in
                  --get-zone-of-interface=*)
                    echo "${FAKE_IFACE_ZONE:-$(sed -n 's/^DefaultZone=//p' "$R/etc/firewalld/firewalld.conf")}" ;;
                  *--set-default-zone=*)
                    printf 'DefaultZone=%s\\n' "${last#--set-default-zone=}" > "$R/etc/firewalld/firewalld.conf" ;;
                  --reload) touch "$S/firewalld-reloaded" ;;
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
              findmnt)
                if [[ " $* " == *" -s "* ]]; then
                  tab=""; prev=""
                  for a in "$@"; do if [ "$prev" = --tab-file ]; then tab="$a"; fi; prev="$a"; done
                  awk -v mp="$last" '$1 !~ /^#/ && $2 == mp { print $4; f = 1 } END { exit f ? 0 : 1 }' "$tab"; exit
                fi
                if [ -z "${FAKE_MOUNT:-}" ]; then exit 1; fi
                cat "$S/mountopts" 2>/dev/null || echo rw,relatime ;;
              mount)
                case "$2" in
                  remount,*) o="$(cat "$S/mountopts" 2>/dev/null || echo rw,relatime),${2#remount,}"; echo "$o" > "$S/mountopts" ;;
                esac ;;
            esac
            exit 0
            """;

    /** Pozivi koji mijenjaju stanje noda; drugo pokretanje ih ne smije imati. */
    private static final Pattern MUTATING = Pattern.compile("(?m)^(dnf (-y (install|upgrade)|config-manager)"
            + "|apt-get .*\\b(install|update|full-upgrade)\\b|curl |systemctl (enable|start|restart|reload|daemon-reload)"
            + "|nft -f|firewall-cmd (--reload|--set-default-zone|--permanent)|firewall-offline-cmd|sysctl -p"
            + "|systemd-tmpfiles --create|timedatectl set-timezone|usermod|semanage fcontext -[am]|restorecon"
            + "|setenforce|mount |subscription-manager|rpm --import)");

    static final String FOREIGN = "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQC7 admin@laptop";

    @TempDir Path tmp;
    Path root;
    Path state;
    Path log;
    Path out;
    Path err;

    @BeforeAll
    static void tools() {
        for (String t : List.of("bash", "base64", "sha256sum", "install", "awk", "sed", "stat", "mktemp", "python3")) {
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
        return prepare(f, p, BootstrapRendererTest.node("n1", sshPort, "/services"), hooks);
    }

    private Path prepare(Family f, Profile p, NodeConfig node, Map<String, byte[]> hooks) throws IOException {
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
        Files.writeString(script, BootstrapRenderer.render(p, f, node, BootstrapRendererTest.cluster(List.of()),
                BootstrapRendererTest.KEYS, hooks));
        return script;
    }

    private JsonNode readJson(String rel) throws IOException {
        return JSON.readTree(read(rel));
    }

    private List<String> callLines() throws IOException {
        return calls().lines().toList();
    }

    /** Docker radi (nakon prvog pokretanja); live-restore je kako kaže {@code liveRestore}. */
    private void dockerRunning(boolean liveRestore) throws IOException {
        Files.writeString(state.resolve("active.docker"), "");
        Files.writeString(state.resolve("enabled.docker"), "");
        Files.writeString(state.resolve("live-restore"), liveRestore + "\n");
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

    /**
     * rootShell (fish) se pokreće samo za interaktivnu prijavu iz {@code /root/.bashrc}; login shell ostaje bash
     * (kontroler i alati očekuju POSIX shell). Node na kojem je stari profil postavio fish kao login shell vraća se
     * na {@code /bin/bash}; tuđi retci u {@code .bashrc} ostaju.
     */
    @ParameterizedTest
    @EnumSource(Family.class)
    void rootShellStartsFromBashrcAndLoginShellStaysBash(Family f) throws Exception {
        Path script = prepare(f);
        Files.writeString(state.resolve("shell"), tmp.resolve("bin/fish") + "\n");
        write("root/.bashrc", "# vlastito\nalias ll='ls -l'\n");
        assertEquals(0, run(script), output());
        assertEquals("/bin/bash", Files.readString(state.resolve("shell")).strip());
        String rc = read("root/.bashrc");
        assertTrue(rc.startsWith("# vlastito\nalias ll='ls -l'\n"), rc);
        assertTrue(rc.contains("[ -t 0 ] && case $- in *i*) command -v fish >/dev/null && exec fish;; esac"), rc);
        assertFalse(calls().contains("usermod -s " + tmp.resolve("bin/fish")), calls());

        Map<String, String> before = snapshot();
        Thread.sleep(20);
        assertEquals(0, run(script), output());
        assertEquals(before, snapshot(), "drugo pokretanje mijenja datoteke");
        assertFalse(calls().contains("usermod"), calls());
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
                "sshd /etc/ssh/sshd_config.d/00-spaas.conf", "fail2ban /etc/fail2ban/jail.d/spaas.local",
                "firewall /etc/nftables.d/spaas.nft", "system /etc/sysctl.d/90-spaas.conf", "packages paket curl",
                "spaas_dirs /services", "spaas_dirs /etc/spaas", "upgrade prvo ažuriranje sustava",
                "bootstrap /etc/spaas/bootstrap.sha256")) {
            assertTrue(items.contains(expected), expected + " nije u " + items);
        }
        if (f == Family.RHEL) {
            assertTrue(items.contains("firewall /etc/firewalld/zones/spaas.xml"), items.toString());
            assertTrue(items.contains("selinux fcontext /services(/.*)?"), items.toString());
        } else {
            assertTrue(items.contains("system /etc/needrestart/conf.d/50-spaas.conf"), items.toString());
        }
    }

    /**
     * Odstupanje prihvaćeno u git (driftAccepted, datoteka od kontrolera) primjena ne vraća; provjera ga i dalje
     * ispisuje (kontroler ga označava). Sigurnosni korak se ne prihvaća ni kad ga datoteka navodi.
     */
    @Test
    void acceptedItemNotRevertedByApply() throws Exception {
        Path script = prepare(Family.DEBIAN);
        assertEquals(0, run(script), output());
        String sysctl = "etc/sysctl.d/90-spaas.conf";
        String fail2ban = "etc/fail2ban/jail.d/spaas.local";
        String original = read(sysctl);
        String originalF2b = read(fail2ban);
        Files.writeString(root.resolve(sysctl), "vm.swappiness = 60\n");
        Files.writeString(root.resolve(fail2ban), "[sshd]\nenabled = false\n");
        String tsv = "system\t/" + sysctl + "\t" + sig(sysctl) + "\nfail2ban\t/" + fail2ban + "\t" + sig(fail2ban)
                + "\n";
        write("etc/spaas/drift-accepted.tsv", tsv);

        assertEquals(0, run(script), output());

        assertEquals("vm.swappiness = 60\n", read(sysctl), "prihvaćeno ostaje");
        assertEquals(originalF2b, read(fail2ban), "sigurnosni korak se uvijek vraća");
        assertTrue(output().contains("prihvaćeno odstupanje"), output());
        // provjera ga i dalje ispisuje (kontroler ga označava kao prihvaćenog)
        assertEquals(3, run(script, "--check"), output());
        assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText().equals("/" + sysctl)));

        // bez datoteke prihvaćenih: vraća se iz profila
        Files.delete(root.resolve("etc/spaas/drift-accepted.tsv"));
        assertEquals(0, run(script), output());
        assertEquals(original, read(sysctl));
    }

    /** {@code file_sig} skripte: sha256 (16 znakova) i mode. */
    private String sig(String rel) throws Exception {
        Path p = root.resolve(rel);
        String hex = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
        int mode = 0;
        for (var perm : Files.getPosixFilePermissions(p)) {
            mode |= switch (perm) {
                case OWNER_READ -> 0400; case OWNER_WRITE -> 0200; case OWNER_EXECUTE -> 0100;
                case GROUP_READ -> 040; case GROUP_WRITE -> 020; case GROUP_EXECUTE -> 010;
                case OTHERS_READ -> 04; case OTHERS_WRITE -> 02; case OTHERS_EXECUTE -> 01;
            };
        }
        return "sha256:" + hex.substring(0, 16) + " mode:" + Integer.toOctalString(mode);
    }

    /**
     * Svjež cloud server: cloud-init u prvim minutama sam pokreće apt/dnf i drži bravu paketa. Skripta prije prvog
     * poziva upravitelja paketa jednom čeka {@code cloud-init status --wait} (ne u --check), a apt-get uz to čeka
     * bravu dpkg-a do 10 min.
     */
    @ParameterizedTest
    @EnumSource(Family.class)
    void waitsForCloudInitBeforeFirstPackageManagerCall(Family f) throws Exception {
        Path script = prepare(f);
        Path ci = tmp.resolve("bin/cloud-init");
        Files.writeString(ci, SHIM);
        Files.setPosixFilePermissions(ci, PosixFilePermissions.fromString("rwxr-xr-x"));

        assertEquals(3, run(script, "--check"), output());
        assertFalse(calls().contains("cloud-init"), "--check ne čeka cloud-init:\n" + calls());

        assertEquals(0, run(script), output());
        List<String> lines = callLines();
        String pm = f == Family.RHEL ? "dnf " : "apt-get ";
        int wait = lines.indexOf("cloud-init status --wait");
        int first = -1;
        for (int i = 0; i < lines.size() && first < 0; i++) {
            if (lines.get(i).startsWith(pm)) first = i;
        }
        assertTrue(first >= 0, lines.toString());
        assertTrue(wait >= 0 && wait < first, "cloud-init se ne čeka prije " + pm + ":\n" + lines);
        assertEquals(1, lines.stream().filter(l -> l.startsWith("cloud-init")).count(), lines.toString());
        if (f == Family.DEBIAN) {
            List<String> apt = lines.stream().filter(l -> l.startsWith("apt-get ")).toList();
            assertTrue(apt.stream().allMatch(l -> l.contains("-o DPkg::Lock::Timeout=600")), apt.toString());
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
        write("etc/ssh/sshd_config.d/00-spaas.conf", "PasswordAuthentication yes\n");
        assertEquals(3, run(script, "--check"), output());
        List<String> items = jsonLines().stream().map(d -> d.get("item").asText()).toList();
        assertTrue(items.contains("/etc/ssh/sshd_config.d/00-spaas.conf"), items.toString());
        assertTrue(items.contains("sshd -T passwordauthentication"), items.toString());
        assertEquals("PasswordAuthentication yes\n", read("etc/ssh/sshd_config.d/00-spaas.conf"));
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
        assertEquals(JSON.readTree(BootstrapRendererTest.b64var(Files.readString(script), "DAEMON_JSON_B64")),
                readJson("etc/docker/daemon.json"));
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
                """, read("etc/ssh/sshd_config.d/00-spaas.conf"));

        // sshd -t ne prolazi: vraća se prethodna datoteka i korak puca
        write("etc/ssh/sshd_config.d/00-spaas.conf", "MaxAuthTries 6\n");
        assertNotEquals(0, run(script, Map.of("SSHD_T_EXIT", "1"), "--step", "sshd"));
        assertEquals("MaxAuthTries 6\n", read("etc/ssh/sshd_config.d/00-spaas.conf"));
        assertTrue(output().contains("sshd -t"), output());

        // bez prethodne datoteke: nova se briše
        Files.delete(root.resolve("etc/ssh/sshd_config.d/00-spaas.conf"));
        assertNotEquals(0, run(script, Map.of("SSHD_T_EXIT", "1"), "--step", "sshd"));
        assertFalse(Files.exists(root.resolve("etc/ssh/sshd_config.d/00-spaas.conf")));
    }

    @Test
    void legacySshdDropInRemovedOnlyIfOurs() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("etc/ssh/sshd_config.d/50-spaas.conf",
                "# spaas: ojačavanje sshd-a iz profila (generirano; ne mijenjaj ručno)\nMaxAuthTries 3\n");
        assertEquals(3, run(script, "--check", "--step", "sshd"), output());
        assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText()
                .equals("/etc/ssh/sshd_config.d/50-spaas.conf")), jsonLines().toString());
        assertEquals(0, run(script, "--step", "sshd"), output());
        assertFalse(Files.exists(root.resolve("etc/ssh/sshd_config.d/50-spaas.conf")));
        assertTrue(Files.exists(root.resolve("etc/ssh/sshd_config.d/00-spaas.conf")));
        assertEquals(0, run(script, "--check", "--step", "sshd"), output());

        // tuđa datoteka istog imena ostaje
        write("etc/ssh/sshd_config.d/50-spaas.conf", "MaxAuthTries 10\n");
        assertEquals(0, run(script, "--step", "sshd"), output());
        assertEquals("MaxAuthTries 10\n", read("etc/ssh/sshd_config.d/50-spaas.conf"));
    }

    @Test
    void skipUpgradeFlag() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(0, run(script, "--skip-upgrade"), output());
        assertFalse(calls().contains("upgrade"), calls());
        assertTrue(read("etc/spaas/first-upgrade.done").contains("--skip-upgrade"));
        assertTrue(output().contains("--skip-upgrade"), output());
        // preskočeno prvo ažuriranje nije odstupanje
        assertEquals(0, run(script, "--check"), output());

        // izričit --step upgrade ga ipak radi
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
        // bootstrap.sha256 tek nakon punog pokretanja
        // i prazan log fail2bana za jail recidive (novi var/ mijenja i korijen)
        assertEquals(List.of("", "etc", "etc/fail2ban", "etc/fail2ban/jail.d", "etc/fail2ban/jail.d/spaas.local", "var",
                "var/log", "var/log/fail2ban.log"),
                changed);
        assertEquals(FOREIGN + "\n", read("root/.ssh/authorized_keys"));
        assertTrue(calls().lines().allMatch(l -> l.startsWith("systemctl") && l.endsWith("fail2ban")
                || l.equals("fail2ban-client -t")), calls());

        assertEquals(0, run(script, "--step", "spaas-dirs"), output());
        assertTrue(Files.isDirectory(root.resolve("services")));

        assertNotEquals(0, run(script, "--step", "nepostojeci"));
        assertTrue(output().contains("nepostojeci"), output());
        assertNotEquals(0, run(script, "--bogus"));
    }

    /**
     * RHEL paket fail2bana ne pokreće uslugu, pa na novom nodeu nema {@code /var/log/fail2ban.log} koji čita jail
     * recidive, a {@code fail2ban-client -t} bez njega ne prolazi (ProvisionE2EIT na Rocky 9). Skripta ga stvara prije
     * provjere, a drugo pokretanje ga ne dira.
     */
    @ParameterizedTest
    @EnumSource(Family.class)
    void fail2banRecidiveLogExistsBeforeValidation(Family f) throws Exception {
        Path script = prepare(f);
        assertEquals(0, run(script, "--step", "fail2ban"), output());
        assertTrue(Files.isRegularFile(root.resolve("var/log/fail2ban.log")));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(root.resolve("var/log/fail2ban.log"))));
        Files.writeString(root.resolve("var/log/fail2ban.log"), "zapis fail2bana\n");
        Map<String, String> before = snapshot();
        assertEquals(0, run(script, "--step", "fail2ban"), output());
        assertEquals(before, snapshot());
    }

    /** Skripta preuzetog servera prije revizije vatrozida (Task 7): samo njen korak, vatrozid se ne može pokrenuti. */
    @ParameterizedTest
    @EnumSource(Family.class)
    void partialScriptRunsOnlyItsStepsAndNeverTheFirewall(Family f) throws Exception {
        Path script = prepare(f);
        Files.writeString(script, BootstrapRenderer.render(BootstrapRendererTest.all(), f,
                BootstrapRendererTest.node("n1", 22, "/services"), BootstrapRendererTest.cluster(List.of()),
                BootstrapRendererTest.KEYS, Map.of(), List.of(BootstrapStep.FAIL2BAN), true));
        Map<String, String> before = snapshot();
        assertNotEquals(0, run(script, "--step", "firewall"));
        assertTrue(output().contains("nepoznat korak"), output());
        assertEquals(before, snapshot(), "odbijen korak ništa ne mijenja");

        // i puno pokretanje radi samo fail2ban: bez vatrozida, sshd-a, Dockera i bez sažetka skripte
        assertEquals(0, run(script), output());
        Map<String, String> after = snapshot();
        List<String> changed = after.keySet().stream().filter(k -> !after.get(k).equals(before.get(k))).toList();
        // i prazan log fail2bana za jail recidive (novi var/ mijenja i korijen)
        assertEquals(List.of("", "etc", "etc/fail2ban", "etc/fail2ban/jail.d", "etc/fail2ban/jail.d/spaas.local", "var",
                "var/log", "var/log/fail2ban.log"),
                changed);
        assertFalse(calls().contains("nft"), calls());
        assertFalse(calls().contains("firewall-cmd"), calls());
    }

    @Test
    void userKeysInBlockAreNotDriftButScriptRunRemovesThem() throws Exception {
        Path script = prepare(Family.DEBIAN);
        assertEquals(0, run(script, "--step", "keys"), output());
        String synced = read("root/.ssh/authorized_keys");
        // kontroler upisuje ključ korisnika u blok (UserSshKeys)
        String user = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAILm9JQ5dlh3pvC32OqxthOwYqAz+sEMXMjZJuF1HH0H8 spaas-user:op";
        String withUser = synced.replace("\n# <<< spaas\n", "\n" + user + "\n# <<< spaas\n");
        write("root/.ssh/authorized_keys", withUser);

        assertEquals(0, run(script, "--check", "--step", "keys"), output());
        assertEquals(List.of(), jsonLines());

        // ostali retci bloka i dalje jesu odstupanje
        write("root/.ssh/authorized_keys", withUser.replace("\n# <<< spaas\n", "\n" + FOREIGN + "\n# <<< spaas\n"));
        assertEquals(3, run(script, "--check", "--step", "keys"), output());
        write("root/.ssh/authorized_keys", withUser);

        // ručno pokretanje skripte zamjenjuje blok (sljedeći upis kontrolera vraća ključ)
        assertEquals(0, run(script, "--step", "keys"), output());
        assertEquals(synced, read("root/.ssh/authorized_keys"));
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

    private static Profile withDocker(Map<String, Object> daemon) {
        return ProfileMerger.merge(List.of(BootstrapRendererTest.builtins("base"), new Profile("x", null, daemon, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null)));
    }

    @Test
    void dockerDaemonJsonMergedWithExistingKeys() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("etc/docker/daemon.json", "{\"insecure-registries\": [\"r:5000\"], \"log-driver\": \"json-file\"}\n");
        assertEquals(0, run(script, "--step", "docker"), output());
        JsonNode d = readJson("etc/docker/daemon.json");
        assertEquals("r:5000", d.get("insecure-registries").get(0).asText(), "tuđi ključ ostaje");
        assertEquals("local", d.get("log-driver").asText(), "ključ profila pobjeđuje");
        assertTrue(d.get("live-restore").asBoolean());
        assertEquals("20m", d.get("log-opts").get("max-size").asText());
        assertEquals(0, run(script, "--check", "--step", "docker"), output());

        // neispravan postojeći daemon.json: ništa se ne mijenja; --check ga javlja kao odstupanje (ne kao grešku)
        write("etc/docker/daemon.json", "{ne json");
        assertNotEquals(0, run(script, "--step", "docker"));
        assertEquals("{ne json", read("etc/docker/daemon.json"));
        assertTrue(output().contains("daemon.json"), output());
        assertEquals(3, run(script, "--check", "--step", "docker"), output());
        assertTrue(jsonLines().stream().anyMatch(j -> j.get("item").asText().equals("/etc/docker/daemon.json")
                && j.get("have").asText().contains("neispravan")), jsonLines().toString());
    }

    @Test
    void dockerFailsClosedWhenContainerListFails() throws Exception {
        Path script = prepare(Family.DEBIAN, withDocker(Map.of("data-root", "/data/docker")), 22, Map.of());
        String old = "{\"log-driver\": \"json-file\"}\n";
        write("etc/docker/daemon.json", old);
        dockerRunning(true);
        assertNotEquals(0, run(script, Map.of("FAKE_DOCKER_PS_FAIL", "1"), "--step", "docker"));
        assertEquals(old, read("etc/docker/daemon.json"));
        assertTrue(output().contains("kontejner"), output());
        assertFalse(calls().contains("reload docker") || calls().contains("restart docker"), calls());
        // --check javlja promjenu opasnog ključa
        assertEquals(3, run(script, Map.of("FAKE_CONTAINERS", "c1"), "--check", "--step", "docker"), output());
        assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText().equals("daemon.json data-root")),
                jsonLines().toString());
    }

    @Test
    void dockerContainersFoundInOldDataRootWhenStopped() throws Exception {
        Path script = prepare(Family.DEBIAN, withDocker(Map.of("data-root", "/data/docker")), 22, Map.of());
        String old = "{\"data-root\": \"/srv/docker\"}\n";
        write("etc/docker/daemon.json", old);
        Files.createDirectories(root.resolve("srv/docker/containers/abc123"));
        assertNotEquals(0, run(script, "--step", "docker"));
        assertEquals(old, read("etc/docker/daemon.json"));
        assertTrue(output().contains("data-root"), output());
    }

    @Test
    void dockerNotRestartedWhenDockerInfoFails() throws Exception {
        Path script = prepare(Family.DEBIAN);
        String old = "{\"log-driver\": \"json-file\"}\n";
        write("etc/docker/daemon.json", old);
        dockerRunning(true);
        assertNotEquals(0, run(script, Map.of("FAKE_DOCKER_INFO_FAIL", "1"), "--step", "docker"));
        assertFalse(calls().contains("systemctl restart docker"), calls());
        assertEquals(old, read("etc/docker/daemon.json"));
    }

    @Test
    void rollbackKeepsLiveRestoreAppliedByReload() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("etc/docker/daemon.json", "{\"log-driver\": \"json-file\"}\n");
        dockerRunning(false);
        assertNotEquals(0, run(script, Map.of("FAKE_CONTAINERS", "c1", "FAKE_DOCKER_RESTART_FAIL", "1"),
                "--step", "docker"));
        assertEquals(JSON.readTree("{\"live-restore\": true, \"log-driver\": \"json-file\"}"),
                readJson("etc/docker/daemon.json"));
        assertEquals(2, callLines().stream().filter(l -> l.equals("systemctl restart docker")).count(), calls());
    }

    /**
     * Docker 29 sam reagira na prvo pokretanje firewalld-a (trajna zona docker, pa reload). Restart iz skripte koji ga
     * prekine između ta dva poziva ostavi zonu samo u trajnoj konfiguraciji, a svaki novi dockerd tada pada s
     * INVALID_ZONE: docker dok firewalld ne napravi reload (ProvisionE2EIT na Rocky 9, Docker CE 29.9.3).
     */
    @Test
    void firewalldFirstStartRecoversDockerWhenDockerZoneIsOnlyPermanent() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(0, run(script, Map.of("FAKE_DOCKER_ZONE_PERMANENT_ONLY", "1")), output());
        List<String> c = callLines();
        int start = c.indexOf("systemctl start firewalld");
        assertTrue(start >= 0, calls());
        List<String> after = c.subList(start, c.size());
        int failed = after.indexOf("systemctl restart docker");
        int reload = after.indexOf("firewall-cmd --reload");
        int reset = after.indexOf("systemctl reset-failed docker");
        int retry = after.lastIndexOf("systemctl restart docker");
        assertTrue(failed >= 0 && failed < reload && reload < reset && reset < retry, calls());
        assertTrue(Files.exists(state.resolve("active.docker")), "Docker radi nakon pripreme");
        assertTrue(output().contains("INVALID_ZONE"), output());
    }

    @Test
    void firewalldFirstStartDiesWithDockerJournalWhenDockerStaysDown() throws Exception {
        Path script = prepare(Family.RHEL);
        assertEquals(0, run(script, "--step", "docker"), output());
        assertNotEquals(0, run(script, Map.of("FAKE_DOCKER_ZONE_STUCK", "1"), "--step", "firewall"));
        assertEquals(2, callLines().stream().filter(l -> l.equals("systemctl restart docker")).count(), calls());
        assertTrue(callLines().contains("journalctl -u docker -n 80 --no-pager"), calls());
        assertTrue(output().contains("GREŠKA") && output().contains("Docker"), output());
    }

    @Test
    void firewalldFirstStartDoesNotRestartDockerWhenStateUnknown() throws Exception {
        Path script = prepare(Family.RHEL);
        Map<String, String> env = Map.of("FAKE_DOCKER_PS_FAIL", "1", "FAKE_DOCKER_INFO_FAIL", "1");
        assertEquals(0, run(script, env), output());
        assertTrue(callLines().contains("systemctl start firewalld"), calls());
        assertFalse(calls().contains("systemctl restart docker"), calls());
        assertTrue(output().contains("live-restore"), output());
    }

    @Test
    void sshPortGuardReadsListenAddressAndSshSocket() throws Exception {
        Path script = prepare(Family.DEBIAN);
        Map<String, String> listen = Map.of("FAKE_SSHD_EXTRA", "listenaddress [::]:2200");
        assertNotEquals(0, run(script, listen, "--step", "firewall"));
        assertTrue(output().contains("2200"), output());
        assertFalse(Files.exists(root.resolve("etc/nftables.d/spaas.nft")));

        // Ubuntu: ssh.socket određuje port (Port iz sshd_config se ne koristi)
        Files.writeString(state.resolve("active.ssh.socket"), "");
        assertNotEquals(0, run(script, Map.of("FAKE_SOCKET_LISTEN", "[::]:2200 (Stream)"), "--step", "firewall"));
        assertTrue(output().contains("2200"), output());
        assertFalse(Files.exists(root.resolve("etc/nftables.d/spaas.nft")));
        assertEquals(0, run(script, Map.of("FAKE_SOCKET_LISTEN", "0.0.0.0:22 (Stream)"), "--step", "firewall"),
                output());
    }

    @Test
    void dockerRefusesStorageChangeWhenContainersExist() throws Exception {
        Path script = prepare(Family.DEBIAN, withDocker(Map.of("data-root", "/data/docker")), 22, Map.of());
        String old = "{\"log-driver\": \"json-file\"}\n";
        write("etc/docker/daemon.json", old);
        dockerRunning(true);
        assertNotEquals(0, run(script, Map.of("FAKE_CONTAINERS", "c1"), "--step", "docker"));
        assertTrue(output().contains("data-root"), output());
        assertEquals(old, read("etc/docker/daemon.json"));
        assertFalse(calls().contains("reload docker") || calls().contains("restart docker"), calls());

        // bez kontejnera je promjena dopuštena
        assertEquals(0, run(script, "--step", "docker"), output());
        assertEquals("/data/docker", readJson("etc/docker/daemon.json").get("data-root").asText());
    }

    @Test
    void dockerEnablesLiveRestoreByReloadBeforeRestart() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("etc/docker/daemon.json", "{\"log-driver\": \"json-file\"}\n");
        dockerRunning(false);
        assertEquals(0, run(script, Map.of("FAKE_CONTAINERS", "c1"), "--step", "docker"), output());
        List<String> c = callLines();
        int reload = c.indexOf("systemctl reload docker");
        int restart = c.indexOf("systemctl restart docker");
        assertTrue(reload >= 0 && restart > reload, calls());
        assertTrue(c.subList(reload, restart).stream().anyMatch(l -> l.startsWith("docker info")), calls());
    }

    @Test
    void dockerNotRestartedWhenLiveRestoreStaysOff() throws Exception {
        Path script = prepare(Family.DEBIAN);
        String old = "{\"log-driver\": \"json-file\"}\n";
        write("etc/docker/daemon.json", old);
        dockerRunning(false);
        assertNotEquals(0, run(script, Map.of("FAKE_CONTAINERS", "c1", "FAKE_LR_STUCK", "1"), "--step", "docker"));
        assertFalse(calls().contains("systemctl restart docker"), calls());
        assertEquals(old, read("etc/docker/daemon.json"));
        assertTrue(output().contains("live-restore"), output());
    }

    @Test
    void dockerRestartFailureRestoresOldConfig() throws Exception {
        Path script = prepare(Family.DEBIAN);
        String old = "{\"live-restore\": true, \"log-driver\": \"json-file\"}\n";
        write("etc/docker/daemon.json", old);
        dockerRunning(true);
        assertNotEquals(0, run(script, Map.of("FAKE_DOCKER_RESTART_FAIL", "1"), "--step", "docker"));
        assertEquals(old, read("etc/docker/daemon.json"));
        assertEquals(2, callLines().stream().filter(l -> l.equals("systemctl restart docker")).count(), calls());
        assertTrue(output().contains("vraćen"), output());
    }

    @Test
    void dockerReloadOnlyForReloadableChange() throws Exception {
        Path script = prepare(Family.DEBIAN);
        assertEquals(0, run(script, "--step", "docker"), output());
        String cur = read("etc/docker/daemon.json");
        String changed = cur.replace("\"max-concurrent-downloads\": 2", "\"max-concurrent-downloads\": 5");
        assertNotEquals(cur, changed);
        write("etc/docker/daemon.json", changed);
        assertEquals(0, run(script, "--step", "docker"), output());
        assertTrue(callLines().contains("systemctl reload docker"), calls());
        assertFalse(calls().contains("systemctl restart docker"), calls());
        assertEquals(2, readJson("etc/docker/daemon.json").get("max-concurrent-downloads").asInt());
    }

    @Test
    void firewallRefusesWhenSshdListensOnDisallowedPort() throws Exception {
        Path script = prepare(Family.DEBIAN);
        Map<String, String> env = Map.of("FAKE_SSHD_PORT", "2200");
        assertNotEquals(0, run(script, env, "--step", "firewall"));
        assertTrue(output().contains("2200"), output());
        assertFalse(Files.exists(root.resolve("etc/nftables.d/spaas.nft")));
        assertFalse(calls().contains("nft -f"), calls());
        assertEquals(3, run(script, env, "--check", "--step", "firewall"), output());
        assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText().equals("sshd port 2200")),
                jsonLines().toString());

        // port SSH-a noda je 2200: vatrozid ga dopušta
        Path ok = prepare(Family.DEBIAN, BootstrapRendererTest.all(), 2200, Map.of());
        assertEquals(0, run(ok, env, "--step", "firewall"), output());
    }

    @Test
    void firewallGuardAcceptsSshdPortInsideAllowedRange() throws Exception {
        Path script = prepare(Family.DEBIAN, BootstrapRendererTest.all(),
                BootstrapRendererTest.adopted(List.of("2000-2300/tcp"), "deny"), Map.of());
        assertEquals(0, run(script, Map.of("FAKE_SSHD_PORT", "2200"), "--step", "firewall"), output());
        assertTrue(read("etc/nftables.d/spaas.nft").contains("2000-2300"), read("etc/nftables.d/spaas.nft"));
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void checkDetectsLiveFirewallDrift(Family f) throws Exception {
        Path script = prepare(f);
        assertEquals(0, run(script), output());
        Files.writeString(state.resolve("nft"), "table inet spaas {\n}\n");
        assertEquals(3, run(script, "--check"), output());
        assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText().equals("nft tablica inet spaas")),
                jsonLines().toString());
        assertEquals(0, run(script, "--step", "firewall"), output());
        assertTrue(calls().contains("nft -f"), calls());
        assertEquals(0, run(script, "--check"), output());
        if (f == Family.RHEL) {
            assertEquals(3, run(script, Map.of("FAKE_IFACE_ZONE", "public"), "--check"), output());
            assertTrue(jsonLines().stream().anyMatch(d -> d.get("item").asText().equals("eth0 u zoni")
                    && d.get("have").asText().equals("public")), jsonLines().toString());
        }
    }

    @Test
    void basePathMountOptionsRemountAndFstab() throws Exception {
        Path script = prepare(Family.DEBIAN);
        write("etc/fstab", "# fstab\nUUID=abc / ext4 defaults 0 1\nUUID=def /services ext4 defaults,nofail 0 2\n");
        Files.setPosixFilePermissions(root.resolve("etc/fstab"), PosixFilePermissions.fromString("rw-r--r--"));
        Map<String, String> env = Map.of("FAKE_MOUNT", "1");
        assertEquals(0, run(script, env, "--step", "system"), output());
        assertTrue(callLines().contains("mount -o remount,noatime /services"), calls());
        String fstab = read("etc/fstab");
        assertTrue(fstab.startsWith("# fstab\nUUID=abc / ext4 defaults 0 1\n"), fstab);
        assertTrue(fstab.contains("UUID=def /services ext4 defaults,nofail,noatime 0 2\n"), fstab);
        assertEquals("rw-r--r--", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(root.resolve("etc/fstab"))));
        try (Stream<Path> etc = Files.list(root.resolve("etc"))) {
            assertFalse(etc.anyMatch(p -> p.getFileName().toString().startsWith(".fstab")), "privremena datoteka");
        }
        assertEquals(0, run(script, env, "--step", "system"), output());
        assertEquals(List.of(), mutating(), calls());
    }

    @Test
    void dockerAptKeyFingerprintVerified() throws Exception {
        Path script = prepare(Family.DEBIAN);
        assertNotEquals(0, run(script, Map.of("FAKE_GPG_BAD", "1"), "--step", "repos"), output());
        assertTrue(output().contains("9DC85822"), output());
        assertFalse(Files.exists(root.resolve("etc/apt/keyrings/docker.asc")));
        assertEquals(0, run(script, "--step", "repos"), output());
        assertTrue(Files.exists(root.resolve("etc/apt/keyrings/docker.asc")));
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void dockerFromOtherSourceLeftAlone(Family f) throws Exception {
        Path script = prepare(f);
        // skripta uz SPAAS_ROOT traži dockerd ispod njega (Docker računala s testovima ne smeta)
        Path dockerd = Files.createDirectories(root.resolve("usr/bin")).resolve("dockerd");
        Files.writeString(dockerd, SHIM);
        Files.setPosixFilePermissions(dockerd, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertEquals(0, run(script, "--step", "repos"), output());
        assertFalse(callLines().stream().anyMatch(l -> l.startsWith("curl ") || l.contains("--add-repo")), calls());
        assertFalse(Files.exists(root.resolve("etc/apt/sources.list.d/docker.list")));
        assertFalse(Files.exists(root.resolve("etc/yum.repos.d/docker-ce.repo")));
        assertEquals(0, run(script, "--step", "docker"), output());
        assertFalse(callLines().stream().anyMatch(l -> l.contains(" install ") && l.contains("docker-ce")), calls());
    }

    @Test
    void epelOnRhelImportsKeyAndChecksSignature() throws Exception {
        Path script = prepare(Family.RHEL);
        write("etc/os-release", "NAME=\"Red Hat Enterprise Linux\"\nID=\"rhel\"\nVERSION_ID=\"9.4\"\n");
        assertEquals(0, run(script, "--step", "repos"), output());
        List<String> c = callLines();
        int imp = c.indexOf("rpm --import https://dl.fedoraproject.org/pub/epel/RPM-GPG-KEY-EPEL-9");
        int inst = c.indexOf("dnf -y install --setopt=localpkg_gpgcheck=1 -- "
                + "https://dl.fedoraproject.org/pub/epel/epel-release-latest-9.noarch.rpm");
        assertTrue(imp >= 0 && inst > imp, calls());
        assertTrue(calls().contains("subscription-manager repos --enable codeready-builder-for-rhel-9-"), calls());
    }

    @Test
    void scriptPassesShellcheck() throws Exception {
        assumeTrue(dockerAvailable(), "Docker nije dostupan");
        List<Path> scripts = new ArrayList<>();
        for (Family f : Family.values()) {
            Path script = prepare(f);
            Path copy = tmp.resolve("full-" + f + ".sh");
            Files.copy(script, copy);
            scripts.add(copy);
        }
        // i skripta s dijelom koraka (preuzeti server prije revizije vatrozida)
        Path partial = tmp.resolve("partial.sh");
        Files.writeString(partial, BootstrapRenderer.render(BootstrapRendererTest.all(), Family.DEBIAN,
                BootstrapRendererTest.node("n1", 22, "/services"), BootstrapRendererTest.cluster(List.of()),
                BootstrapRendererTest.KEYS, Map.of(), List.of(BootstrapStep.FAIL2BAN, BootstrapStep.SSHD), true));
        scripts.add(partial);
        for (Path script : scripts) {
            Process proc = new ProcessBuilder("docker", "run", "--rm", "-i", "koalaman/shellcheck-alpine:v0.10.0",
                    "shellcheck", "-S", "warning", "-").redirectInput(script.toFile()).redirectErrorStream(true)
                    .start();
            String o = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(proc.waitFor(300, TimeUnit.SECONDS));
            assertEquals(0, proc.exitValue(), script.getFileName() + ":\n" + o);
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
