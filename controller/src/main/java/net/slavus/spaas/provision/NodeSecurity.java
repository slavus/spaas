package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.IpCidr;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;

/**
 * Sigurnosno stanje noda (Detalj noda → Sigurnost), samo čitanjem preko SSH-a, i fail2ban (popis blokiranih IP adresa,
 * deblokiranje, konfiguracija jaila spaas). Svaka provjera je {@link Check} {@code {id, ok, detail}}:
 * <ul>
 *   <li>{@code sshd.<ključ>}: učinkovita vrijednost ({@code sshd -T}) četiri ključa iz base profila</li>
 *   <li>{@code firewall}: firewalld radi (RHEL) ili postoji nftables tablica {@code inet spaas} (Debian)</li>
 *   <li>{@code fail2ban}: usluga radi</li>
 *   <li>{@code selinux} (samo RHEL): {@code getenforce} je Enforcing</li>
 *   <li>{@code auto-updates}: dnf-automatic.timer uključen (RHEL) ili APT::Periodic::Unattended-Upgrade "1"</li>
 *   <li>{@code docker-ports}: objavljeni portovi kontejnera su samo na wg IP-u noda ili na loopbacku; na edgeu su na
 *       svim adresama dopušteni još samo 80 i 443 (Caddy)</li>
 *   <li>{@code kernel}: pokrenut je zadnji instalirani kernel</li>
 *   <li>{@code apparmor} (samo Debian obitelj): AppArmor je uključen</li>
 *   <li>{@code time-sync}: chrony je sinkroniziran (leap status Normal) i odstupanje sata je manje od 100 ms</li>
 * </ul>
 * Ništa iz izlaza noda ne ulazi u naredbe: ime jaila i IP adresa za deblokiranje strogo se provjeravaju, a jail mora
 * biti na popisu {@code fail2ban-client status}.
 */
@ApplicationScoped
public class NodeSecurity {

    /** sshd ključevi i vrijednosti iz base profila (spec 13). */
    static final Map<String, String> BASE_SSHD = baseSshd();
    static final String SSHD = "sshd -T";
    static final String FIREWALL_RHEL = "firewall-cmd --state";
    static final String FIREWALL_DEBIAN = "nft list table inet spaas";
    static final String FAIL2BAN = "systemctl is-active fail2ban";
    static final String SELINUX = "getenforce";
    static final String AUTO_RHEL = "systemctl is-enabled dnf-automatic.timer";
    static final String AUTO_DEBIAN = "apt-config dump APT::Periodic::Unattended-Upgrade";
    static final String DOCKER_PORTS = "if command -v docker >/dev/null 2>&1; then "
            + "docker ps --format '{{.Names}}|{{.Ports}}'; fi";
    /** Prvi redak pokrenuti kernel, drugi zadnji instalirani (po verziji, bez rescue slike). */
    static final String KERNEL = "uname -r; ls -1 /boot/vmlinuz-* 2>/dev/null | sed 's|^/boot/vmlinuz-||' "
            + "| grep -v rescue | sort -V | tail -n 1";
    static final String APPARMOR = "cat /sys/module/apparmor/parameters/enabled";
    static final String CHRONY = "chronyc -c tracking";
    static final String F2B_JAILS = "fail2ban-client status";
    static final String JAIL_CONFIG = "/etc/fail2ban/jail.d/spaas.local";
    static final double MAX_OFFSET_SECONDS = 0.1;
    private static final Pattern JAIL = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    public record Check(String id, boolean ok, String detail) {}

    public record Status(String node, List<Check> checks) {}

    public record Jail(String name, List<String> banned) {}

    public record Fail2banConfig(String path, boolean exists, String content) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;

    @Inject
    public NodeSecurity(GitStore git, NodeExecutors executors, Audit audit) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
    }

    private static Map<String, String> baseSshd() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("PasswordAuthentication", "no");
        m.put("KbdInteractiveAuthentication", "no");
        m.put("PermitRootLogin", "prohibit-password");
        m.put("MaxAuthTries", "3");
        return java.util.Collections.unmodifiableMap(m);
    }

    // ---- sigurnosno stanje ----

    public Status status(String name) {
        Target t = target(name);
        List<Check> out = new ArrayList<>();
        try (NodeExecutor ex = executors.forNode(name)) {
            Distro.Family family = family(t.node, ex);
            sshd(ex, out);
            if (family == Distro.Family.RHEL) {
                ExecResult fw = ex.exec(FIREWALL_RHEL, TIMEOUT);
                out.add(new Check("firewall", fw.ok() && fw.stdout().strip().equals("running"),
                        "firewalld: " + word(fw)));
            } else {
                ExecResult fw = ex.exec(FIREWALL_DEBIAN, TIMEOUT);
                out.add(new Check("firewall", fw.ok(), fw.ok() ? "nftables tablica inet spaas postoji"
                        : "nema nftables tablice inet spaas"));
            }
            ExecResult f2b = ex.exec(FAIL2BAN, TIMEOUT);
            out.add(new Check("fail2ban", f2b.ok() && f2b.stdout().strip().equals("active"), "fail2ban: " + word(f2b)));
            if (family == Distro.Family.RHEL) {
                ExecResult se = ex.exec(SELINUX, TIMEOUT);
                out.add(new Check("selinux", se.ok() && se.stdout().strip().equals("Enforcing"),
                        "SELinux: " + word(se)));
                ExecResult au = ex.exec(AUTO_RHEL, TIMEOUT);
                out.add(new Check("auto-updates", au.ok() && au.stdout().strip().equals("enabled"),
                        "dnf-automatic.timer: " + word(au)));
            } else {
                ExecResult au = ex.exec(AUTO_DEBIAN, TIMEOUT);
                boolean on = au.ok() && au.stdout().contains("APT::Periodic::Unattended-Upgrade \"1\";");
                out.add(new Check("auto-updates", on, on ? "unattended-upgrades uključen"
                        : "APT::Periodic::Unattended-Upgrade nije \"1\""));
            }
            out.add(dockerPorts(ex.exec(DOCKER_PORTS, TIMEOUT), t.node.wgIp(), t.edge));
            out.add(kernel(ex.exec(KERNEL, TIMEOUT)));
            if (family == Distro.Family.DEBIAN) {
                ExecResult aa = ex.exec(APPARMOR, TIMEOUT);
                boolean on = aa.ok() && aa.stdout().strip().equals("Y");
                out.add(new Check("apparmor", on, on ? "AppArmor uključen" : "AppArmor nije uključen"));
            }
            out.add(chrony(ex.exec(CHRONY, TIMEOUT)));
        }
        return new Status(name, out);
    }

    private static void sshd(NodeExecutor ex, List<Check> out) {
        ExecResult r = ex.exec(SSHD, TIMEOUT);
        Map<String, String> effective = new LinkedHashMap<>();
        if (r.ok()) {
            for (String line : r.stdout().split("\n")) {
                String l = line.strip();
                int sp = l.indexOf(' ');
                if (sp > 0) effective.putIfAbsent(l.substring(0, sp).toLowerCase(Locale.ROOT), l.substring(sp + 1).strip());
            }
        }
        BASE_SSHD.forEach((key, want) -> {
            String k = key.toLowerCase(Locale.ROOT);
            String have = effective.get(k);
            String norm = "without-password".equalsIgnoreCase(have) ? "prohibit-password" : have;
            boolean ok = norm != null && norm.equalsIgnoreCase(want);
            out.add(new Check("sshd." + k, ok, !r.ok() ? "sshd -T nije uspio" : key + " " + (have == null
                    ? "nije postavljeno" : clean(have)) + (ok ? "" : " (profil traži " + want + ")")));
        });
    }

    /** Objavljeni portovi izvan wg IP-a i loopbacka (na edgeu osim 80 i 443). */
    static Check dockerPorts(ExecResult r, String wgIp, boolean edge) {
        if (!r.ok()) return new Check("docker-ports", false, "popis kontejnera nije pročitan: " + clean(r.stderr()));
        List<String> exposed = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            int bar = line.indexOf('|');
            if (bar < 0) continue;
            String container = clean(line.substring(0, bar));
            for (String entry : line.substring(bar + 1).split(",")) {
                String e = entry.strip();
                int arrow = e.indexOf("->");
                if (arrow < 0) continue; // port bez objave (samo EXPOSE)
                String host = e.substring(0, arrow);
                int colon = host.lastIndexOf(':');
                if (colon < 0) continue;
                String addr = host.substring(0, colon).replace("[", "").replace("]", "");
                String port = host.substring(colon + 1);
                if (addr.equals(wgIp) || addr.equals("127.0.0.1") || addr.equals("::1")) continue;
                if (edge && (port.equals("80") || port.equals("443"))) continue;
                String shown = container + " " + (addr.isEmpty() || addr.equals("::") ? "[::]" : addr) + ":" + port;
                if (!exposed.contains(clean(shown))) exposed.add(clean(shown));
            }
        }
        if (exposed.isEmpty()) {
            return new Check("docker-ports", true, "objavljeni portovi samo na wg IP-u " + (wgIp == null ? "(nema)"
                    : wgIp) + (edge ? " (i 80/443 na gatewayu)" : ""));
        }
        return new Check("docker-ports", false, "objavljeno mimo wg IP-a: " + String.join(", ", exposed));
    }

    static Check kernel(ExecResult r) {
        String[] lines = r.stdout().strip().split("\n");
        if (!r.ok() || lines.length < 2) {
            return new Check("kernel", false, "kernel nije pročitan" + (lines.length == 1 && !lines[0].isBlank()
                    ? " (pokrenut " + clean(lines[0]) + ", instalirani nisu pročitani)" : ""));
        }
        String running = clean(lines[0].strip());
        String latest = clean(lines[1].strip());
        boolean ok = running.equals(latest);
        return new Check("kernel", ok, ok ? "pokrenut je zadnji instalirani kernel " + running
                : "pokrenut je " + running + ", a instaliran je " + latest + " (treba restart)");
    }

    static Check chrony(ExecResult r) {
        String[] f = r.stdout().strip().split(",");
        if (!r.ok() || f.length < 5) return new Check("time-sync", false, "chrony ne odgovara (chronyc tracking)");
        String leap = f.length >= 14 ? f[13].strip() : "";
        if (!leap.isEmpty() && !leap.equals("Normal")) {
            return new Check("time-sync", false, "sat nije sinkroniziran (chrony: " + clean(leap) + ")");
        }
        try {
            double offset = Math.abs(Double.parseDouble(f[4]));
            long ms = Math.round(offset * 1000);
            boolean ok = offset < MAX_OFFSET_SECONDS;
            return new Check("time-sync", ok, "odstupanje sata " + ms + " ms" + (ok ? "" : " (najviše 100 ms)"));
        } catch (NumberFormatException e) {
            return new Check("time-sync", false, "neispravan izlaz chronyc tracking");
        }
    }

    // ---- fail2ban ----

    /** Jailovi i blokirane adrese ({@code fail2ban-client status}). */
    public List<Jail> fail2ban(String name) {
        target(name);
        try (NodeExecutor ex = executors.forNode(name)) {
            List<Jail> out = new ArrayList<>();
            for (String jail : jails(ex)) {
                ExecResult r = ex.exec(F2B_JAILS + " " + BootstrapRenderer.sq(jail), TIMEOUT);
                if (!r.ok()) throw new IllegalStateException("fail2ban-client status " + jail + ": " + clean(r.stderr()));
                List<String> banned = new ArrayList<>();
                for (String line : r.stdout().split("\n")) {
                    int at = line.indexOf("Banned IP list:");
                    if (at < 0) continue;
                    for (String ip : line.substring(at + "Banned IP list:".length()).strip().split("\\s+")) {
                        if (IpCidr.isValid(ip)) banned.add(ip);
                    }
                }
                out.add(new Jail(jail, banned));
            }
            return out;
        }
    }

    /** Deblokira adresu u jailu; IP mora biti IPv4 ili IPv6 adresa (bez prefiksa), a jail s popisa na nodeu. */
    public void unban(String name, String jail, String ip, String user) {
        target(name);
        if (ip == null || ip.contains("/") || !IpCidr.isValid(ip)) {
            throw new IllegalArgumentException("Neispravna IP adresa (IPv4 ili IPv6, bez prefiksa): "
                    + (ip == null ? "" : clean(ip)));
        }
        if (jail == null || !JAIL.matcher(jail).matches()) {
            throw new IllegalArgumentException("Neispravno ime jaila: " + (jail == null ? "" : clean(jail)));
        }
        try (NodeExecutor ex = executors.forNode(name)) {
            List<String> jails = jails(ex);
            if (!jails.contains(jail)) {
                throw new IllegalArgumentException("Jail " + jail + " nije na nodeu " + name + " (jailovi: "
                        + String.join(", ", jails) + ")");
            }
            ExecResult r = ex.exec("fail2ban-client set " + BootstrapRenderer.sq(jail) + " unbanip "
                    + BootstrapRenderer.sq(ip), TIMEOUT);
            if (!r.ok()) {
                throw new IllegalStateException("Deblokiranje " + ip + " u jailu " + jail + " nije uspjelo: "
                        + clean((r.stderr() + " " + r.stdout()).strip()));
            }
        }
        audit.record(user, "fail2ban: IP deblokiran", name + " " + jail + " " + ip);
    }

    /** Sadržaj {@value #JAIL_CONFIG} (samo za čitanje). */
    public Fail2banConfig fail2banConfig(String name) {
        target(name);
        try (NodeExecutor ex = executors.forNode(name)) {
            Optional<byte[]> b = ex.read(JAIL_CONFIG);
            return new Fail2banConfig(JAIL_CONFIG, b.isPresent(),
                    b.map(x -> new String(x, StandardCharsets.UTF_8)).orElse(null));
        }
    }

    private static List<String> jails(NodeExecutor ex) {
        ExecResult r = ex.exec(F2B_JAILS, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("fail2ban-client status nije uspio (radi li fail2ban?): "
                    + clean(r.stderr()));
        }
        List<String> out = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            int at = line.indexOf("Jail list:");
            if (at < 0) continue;
            for (String j : line.substring(at + "Jail list:".length()).split(",")) {
                String s = j.strip();
                if (JAIL.matcher(s).matches()) out.add(s);
            }
        }
        return out.stream().sorted().toList();
    }

    // ---- pomoćno ----

    private record Target(NodeConfig node, boolean edge) {}

    private Target target(String name) {
        ServiceName.validate(name);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        NodeConfig node = state.nodes().get(name);
        if (node == null) throw new NotFoundException("Node ne postoji: " + name);
        return new Target(node, name.equals(state.cluster().edgeNode()));
    }

    private static Distro.Family family(NodeConfig node, NodeExecutor ex) {
        if (node.os() != null && node.os().family() != null) return Distro.family(node);
        ExecResult os = ex.exec("cat /etc/os-release", TIMEOUT);
        if (!os.ok()) throw new IllegalStateException("/etc/os-release nije pročitan: " + clean(os.stderr()));
        return Distro.parse(os.stdout()).family();
    }

    private static String word(ExecResult r) {
        String s = r.stdout().strip();
        return s.isEmpty() ? "greška " + r.exitCode() : clean(s.split("\n")[0]);
    }

    /** Tekst s noda za poruku: bez kontrolnih znakova, najviše 200 znakova. */
    private static String clean(String s) {
        String c = s == null ? "" : s.replaceAll("\\p{Cntrl}", " ").strip();
        return c.length() > 200 ? c.substring(0, 200) + "…" : c;
    }
}
