package net.slavus.spaas.provision;

import net.slavus.spaas.Mappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.init.InitCommand;
import net.slavus.spaas.provision.Profile.Fail2ban;
import net.slavus.spaas.provision.Profile.FileSpec;
import net.slavus.spaas.provision.Profile.Jail;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.IpCidr;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.wg.WgAddressing;

/**
 * Generator skripte pripreme noda {@code bootstrap/<node>.sh} (spec 13) iz spojenog profila
 * ({@link ProfileStore#forNode}).
 *
 * <p>Skripta je jedna bash datoteka: zaglavlje, podaci noda (varijable u jednostrukim navodnicima; sadržaj datoteka,
 * {@code daemon.json}, vatrozida, fail2bana i hookova kao base64) i logika iz klasnih resursa
 * {@code provision/bootstrap-common.sh} i {@code provision/bootstrap-<obitelj>.sh}. Svaki korak ({@link BootstrapStep})
 * je funkcija {@code step_<ime>}; {@code --step <ime>} pokreće jedan korak, {@code --check} samo uspoređuje (JSON
 * linije {@code {"step","item","want","have"}}, izlaz 0 ili {@value #CHECK_DIFF_EXIT}), a {@code --skip-upgrade}
 * preskače prvo ažuriranje sustava. Na kraju skripta zapisuje {@code /etc/spaas/bootstrap.sha256}.
 *
 * <p>Profil u repou može mijenjati svatko s pravom pisanja, pa generator ne vjeruje provjeri iz {@link ProfileStore}:
 * svaka vrijednost koja ulazi u skriptu ponovno se provjerava, a slobodni sadržaj (datoteke, hookovi, JSON) ulazi samo
 * kao base64 i dekodira se u privremenu datoteku. {@code description} profila se nikad ne ispisuje. U skripti nema
 * tajni: WG privatni ključ nastaje na nodeu (Task 2), a lozinke i {@code .env} vrijednosti generator ne prima.
 *
 * <p>Vatrozid: dopušteni su portovi profila, uvijek i port SSH-a noda ({@code sshPort}) i {@value #WG_PORT}/udp.
 * Docker objavljene portove šalje DNAT-om mimo ulaznog lanca, pa tablica {@code inet spaas} u lancu {@code forward}
 * novim DNAT vezama dopušta samo dolazak s {@code wg0}, s Dockerovih mostova i lokalno te na dopuštene portove
 * (izvorni odredišni port prije DNAT-a); sve ostalo se odbacuje. Uspostavljene veze uvijek prolaze.
 */
public final class BootstrapRenderer {

    /** Izlaz {@code --check} kad stanje noda odstupa od profila. */
    public static final int CHECK_DIFF_EXIT = 3;
    public static final int WG_PORT = 51820;

    private static final String RESOURCE_DIR = "/provision/";
    private static final ObjectMapper JSON = Mappers.jsonBuilder()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build();
    /** Port ili raspon s protokolom: {@code 443/tcp}, {@code 8000-9000/udp}. */
    private static final Pattern PORT_RANGE = Pattern.compile("^([0-9]{1,5})(?:-([0-9]{1,5}))?/(tcp|udp)$");
    private static final Pattern SAFE_PATH = Pattern.compile("^/[A-Za-z0-9._/-]+$");
    private static final Pattern AUTHORIZED_KEY = Pattern.compile("^(ssh-ed25519|ssh-rsa|ecdsa-sha2-nistp(256|384|521)"
            + "|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com)"
            + " [A-Za-z0-9+/]+={0,3}( [^\\p{Cntrl}]*)?$");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final List<String> F2B_BACKENDS = List.of("systemd", "auto");
    /** Datoteke koje skripta sama piše ili čita kao stanje; profil ih ne smije preko {@code files} prepisati. */
    public static final Set<String> MANAGED_FILES = Set.of(
            "/etc/ssh/sshd_config", "/etc/ssh/sshd_config.d/00-spaas.conf", "/etc/ssh/sshd_config.d/50-spaas.conf",
            "/etc/docker/daemon.json", "/etc/fail2ban/jail.d/spaas.local", "/etc/nftables.d/spaas.nft",
            "/etc/systemd/system/spaas-firewall.service", "/etc/firewalld/firewalld.conf",
            "/etc/firewalld/zones/spaas.xml", "/etc/firewalld/zones/trusted.xml", "/etc/sysctl.d/90-spaas.conf",
            "/etc/tmpfiles.d/spaas-thp.conf", "/etc/systemd/journald.conf.d/50-spaas.conf",
            "/etc/needrestart/conf.d/50-spaas.conf", "/etc/apt/apt.conf.d/20auto-upgrades",
            "/etc/apt/apt.conf.d/52spaas-unattended-upgrades", "/etc/dnf/automatic.conf",
            "/etc/systemd/zram-generator.conf", "/etc/apt/sources.list.d/docker.list", "/etc/apt/keyrings/docker.asc",
            "/etc/yum.repos.d/docker-ce.repo", "/etc/fstab", "/etc/selinux/config", "/etc/os-release",
            "/etc/passwd", "/etc/shadow", "/etc/sudoers");
    /** Cijeli sshd_config.d: drop-in profila bi mogao nadjačati 00-spaas.conf ili postaviti Port mimo provjere. */
    private static final List<String> MANAGED_DIRS = List.of("/root/.ssh/", "/etc/spaas/", "/etc/wireguard/",
            "/etc/ssh/sshd_config.d/");

    private BootstrapRenderer() {}

    /** Skripta noda bez hookova; profil s hookovima traži inačicu s {@code hookFiles}. */
    public static String render(Profile p, Distro.Family family, NodeConfig node, ClusterConfig cluster,
            List<String> authorizedKeys) {
        return render(p, family, node, cluster, authorizedKeys, Map.of());
    }

    /**
     * Skripta noda iz spojenog profila. {@code authorizedKeys} su javni ključevi u bloku spaas u
     * {@code /root/.ssh/authorized_keys} (barem ključ {@code spaas-control}); {@code hookFiles} je sadržaj hookova po
     * repo putanji ({@code profiles/hooks/...}). Baca {@link IllegalArgumentException} s porukom na hrvatskom za
     * svaku neispravnu vrijednost.
     */
    public static String render(Profile p, Distro.Family family, NodeConfig node, ClusterConfig cluster,
            List<String> authorizedKeys, Map<String, byte[]> hookFiles) {
        return render(p, family, node, cluster, authorizedKeys, hookFiles, List.of(BootstrapStep.values()), false);
    }

    /**
     * Skripta s koracima {@code steps}. Za node s politikom vatrozida {@code deferred} korak FIREWALL se izostavlja.
     * {@code partial}: skripta s dijelom koraka ({@link #forAdoptedSteps}), koja ne zapisuje sažetak primijenjene
     * skripte ({@code bootstrap.sha256}).
     */
    static String render(Profile p, Distro.Family family, NodeConfig node, ClusterConfig cluster,
            List<String> authorizedKeys, Map<String, byte[]> hookFiles, List<BootstrapStep> steps, boolean partial) {
        Objects.requireNonNull(p, "profil");
        Objects.requireNonNull(family, "obitelj distribucije");
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(cluster, "cluster");
        if (NodeConfig.FIREWALL_DEFERRED.equals(node.effectiveFirewallPolicy())) {
            steps = steps.stream().filter(st -> st != BootstrapStep.FIREWALL).toList();
        }
        Ctx ctx = new Ctx(p, family, node, cluster, authorizedKeys, hookFiles == null ? Map.of() : hookFiles, steps,
                partial);
        StringBuilder s = new StringBuilder();
        s.append("#!/usr/bin/env bash\n");
        s.append("# spaas: bootstrap script for node ").append(ctx.node).append(" (generated from profile ")
                .append(p.name() == null || p.name().isEmpty() ? "-" : safeName(p.name()))
                .append("; do not edit by hand, change the profiles instead)\n");
        if (partial) {
            s.append("# Only steps: ").append(steps.stream().map(BootstrapStep::scriptName)
                    .collect(Collectors.joining(" "))).append(" (adopted server, gradual hardening)\n");
        }
        s.append("# Usage: bash bootstrap.sh [--check] [--step <step>] [--skip-upgrade]\n");
        s.append("set -euo pipefail\n\n");
        ctx.data(s);
        s.append('\n').append(resource("bootstrap-common.sh"));
        s.append('\n').append(resource("bootstrap-" + ctx.familyName + ".sh"));
        s.append("\nmain \"$@\"\n");
        return s.toString();
    }

    /**
     * Skripta noda koji je pripremio spaas; obitelj distribucije je {@code os.family} iz {@code nodes/<n>.yml}.
     * Preuzeti server se odbija (vidi {@link #forNode(ClusterState, NodeConfig, Distro.Family, List, boolean)}).
     */
    public static String forNode(ClusterState state, NodeConfig node, List<String> authorizedKeys) {
        requireSpaasNode(node, false);
        return forNode(state, node, Distro.family(node), authorizedKeys, false);
    }

    /** Kao {@link #forNode(ClusterState, NodeConfig, List)}, uz zadanu obitelj (pregled u čarobnjaku). */
    public static String forNode(ClusterState state, NodeConfig node, Distro.Family family,
            List<String> authorizedKeys) {
        return forNode(state, node, family, authorizedKeys, false);
    }

    /**
     * Skripta noda iz repoa. Za preuzeti server ({@code origin} nije {@code spaas}) skripta s vatrozidom
     * {@code deny} bi zatvorila portove postojećih servisa, pa je dopuštena samo uz {@code allowAdopted}: Task 7 je
     * poziva tek nakon revizije, kad su portovi postojećih servisa u {@code firewallAllow} noda.
     */
    public static String forNode(ClusterState state, NodeConfig node, Distro.Family family,
            List<String> authorizedKeys, boolean allowAdopted) {
        requireSpaasNode(node, allowAdopted);
        Profile p = ProfileStore.forNode(state, node);
        return render(p, family, node, state.cluster(), authorizedKeys, hooks(state, p));
    }

    /** Koraci koje preuzeti server smije dobiti prije revizije vatrozida: nijedan ne dira vatrozid. */
    public static final Set<BootstrapStep> ADOPTED_EARLY_STEPS =
            Set.copyOf(EnumSet.of(BootstrapStep.KEYS, BootstrapStep.FAIL2BAN, BootstrapStep.SSHD));

    /**
     * Skripta preuzetog servera koja sadrži samo zadane korake ({@code STEPS}), za postupno ojačavanje prije revizije
     * vatrozida (fail2ban, isključivanje lozinke). Korak FIREWALL (deny) se u nju ne može staviti, pa ni puno
     * pokretanje ni {@code --step firewall} ne mogu zatvoriti portove postojećih servisa; cijelu skriptu za preuzeti
     * server daje samo {@link #forNode(ClusterState, NodeConfig, Distro.Family, List, boolean)} nakon revizije.
     */
    public static String forAdoptedSteps(ClusterState state, NodeConfig node, Distro.Family family,
            List<String> authorizedKeys, Set<BootstrapStep> steps) {
        if (steps == null || steps.isEmpty() || !ADOPTED_EARLY_STEPS.containsAll(steps)) {
            throw new IllegalArgumentException("Prije revizije vatrozida preuzeti server smije dobiti samo korake "
                    + ADOPTED_EARLY_STEPS.stream().map(BootstrapStep::scriptName).sorted().toList() + ": " + steps);
        }
        Profile p = ProfileStore.forNode(state, node);
        List<BootstrapStep> ordered = Stream.of(BootstrapStep.values()).filter(steps::contains).toList();
        return render(p, family, node, state.cluster(), authorizedKeys, hooks(state, p), ordered, true);
    }

    private static Map<String, byte[]> hooks(ClusterState state, Profile p) {
        Map<String, byte[]> hooks = new LinkedHashMap<>();
        for (String h : p.hooks()) {
            if (ProfileStore.validHook(h)) {
                byte[] b = state.profileFile(h.substring(ProfileStore.DIR.length() + 1));
                if (b != null) hooks.put(h, b);
            }
        }
        return hooks;
    }

    private static void requireSpaasNode(NodeConfig node, boolean allowAdopted) {
        if (!allowAdopted && !node.provisionedBySpaas()) {
            throw new IllegalStateException("Node " + node.name() + " je preuzeti server (origin nije "
                    + NodeConfig.ORIGIN_SPAAS + "); skripta pripreme za njega ide tek kroz postupno ojačavanje, "
                    + "nakon revizije vatrozida");
        }
    }

    /**
     * Naredba koja ispisuje portove na kojima sshd stvarno sluša, istom logikom kao vatrozid skripte
     * ({@code ssh_listen_ports}: ssh.socket na Ubuntuu 24.04, inače {@code sshd -T} port i listenaddress); funkcije
     * se uzimaju iz {@code bootstrap-common.sh}, pa revizija i skripta ne mogu razići.
     */
    public static String sshListenPortsCommand() {
        String common = resource("bootstrap-common.sh");
        StringBuilder s = new StringBuilder();
        for (String fn : List.of("svc_active", "ssh_listen_ports")) {
            Matcher m = Pattern.compile("(?ms)^" + fn + "\\(\\) \\{\n.*?^\\}\n").matcher(common);
            if (!m.find()) throw new IllegalStateException("bootstrap-common.sh nema funkcije " + fn);
            s.append(m.group());
        }
        s.append("ssh_listen_ports\n");
        return "bash -c " + sq(s.toString());
    }

    /** Početna i završna oznaka spaas bloka u {@code /root/.ssh/authorized_keys}. */
    public static final String KEYS_BEGIN = "# >>> spaas";
    public static final String KEYS_END = "# <<< spaas";

    /** Spaas blok u {@code authorized_keys} (korak KEYS i upis ključa lozinkom, {@link PasswordBootstrap}). */
    public static String authorizedKeysBlock(List<String> keys) {
        return KEYS_BEGIN + "\n# Ključevi klastera: blok održava spaas, ostale linije se ne diraju\n"
                + String.join("\n", keys) + "\n" + KEYS_END + "\n";
    }

    /** Provjera javnog ključa za {@code authorized_keys} (jedan redak: tip, ključ, komentar). */
    public static boolean isAuthorizedKey(String key) {
        return key != null && AUTHORIZED_KEY.matcher(key).matches();
    }

    private static String safeName(String name) {
        return name.replaceAll("[^a-z0-9+-]", "");
    }

    private static String resource(String name) {
        try (InputStream in = BootstrapRenderer.class.getResourceAsStream(RESOURCE_DIR + name)) {
            if (in == null) throw new IllegalStateException("Nedostaje resurs " + RESOURCE_DIR + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static IllegalArgumentException bad(String message) {
        return new IllegalArgumentException(message);
    }

    /** Vrijednost u jednostrukim navodnicima za bash. */
    static String sq(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String b64(String s) {
        return Base64.getEncoder().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static <T> List<T> list(List<T> l) {
        return l == null ? List.of() : l;
    }

    private static <K, V> Map<K, V> map(Map<K, V> m) {
        return m == null ? Map.of() : m;
    }

    /** Provjerene vrijednosti noda i profila te iscrtavanje podataka skripte. */
    private static final class Ctx {

        final Profile p;
        final Distro.Family family;
        final String familyName;
        final String node;
        final String basePath;
        final String wgSubnet;
        final int sshPort;
        final List<String> adminIps;
        final List<String> keys;
        final Map<String, byte[]> hookFiles;
        final List<BootstrapStep> steps;
        final boolean partial;
        final boolean deny;
        /** Dopušteni portovi: početak → kraj raspona (jedan port: početak = kraj). */
        final TreeMap<Integer, Integer> tcp = new TreeMap<>();
        final TreeMap<Integer, Integer> udp = new TreeMap<>();

        Ctx(Profile p, Distro.Family family, NodeConfig n, ClusterConfig c, List<String> keys,
                Map<String, byte[]> hookFiles, List<BootstrapStep> steps, boolean partial) {
            this.p = p;
            this.steps = List.copyOf(steps);
            this.partial = partial;
            this.family = family;
            this.familyName = family.name().toLowerCase(Locale.ROOT);
            if (!ServiceName.isValid(n.name())) throw bad("Neispravno ime noda: " + n.name());
            this.node = n.name();
            this.basePath = basePath(n.basePath() == null ? c.basePath() : n.basePath());
            this.wgSubnet = c.wgSubnet();
            if (!IpCidr.isValid(wgSubnet) || !WgAddressing.isValidSubnet(wgSubnet)) {
                throw bad("Neispravna WireGuard podmreža (wgSubnet): " + wgSubnet);
            }
            this.sshPort = n.sshPort() == 0 ? 22 : n.sshPort();
            if (sshPort < 1 || sshPort > 65535) throw bad("SSH port noda mora biti od 1 do 65535: " + sshPort);
            this.adminIps = list(c.adminIps());
            for (String ip : adminIps) {
                if (!IpCidr.isValid(ip)) throw bad("adminIps: neispravna IP adresa ili CIDR: " + ip);
            }
            this.keys = keys(keys);
            this.hookFiles = hookFiles;
            String policy = p.firewall() == null || p.firewall().policy() == null ? "deny" : p.firewall().policy();
            if (!policy.equals("deny") && !policy.equals("allow")) {
                throw bad("firewall.policy mora biti deny ili allow: " + policy);
            }
            // politika noda allow nadjačava profil; deferred izostavlja korak FIREWALL (render)
            this.deny = policy.equals("deny") && !NodeConfig.FIREWALL_ALLOW.equals(n.effectiveFirewallPolicy());
            for (String a : p.firewall() == null ? List.<String>of() : list(p.firewall().allow())) {
                allow("firewall.allow", a, false);
            }
            // portovi postojećih servisa preuzetog servera (revizija vatrozida, Task 7), i rasponi
            for (String a : list(n.firewallAllow())) allow("firewallAllow noda " + node, a, true);
            // L4 portovi koje drži kontroler (L4 rute kroz Caddy na edgeu)
            for (String a : list(n.l4Allow())) allow("l4Allow noda " + node, a, false);
            add(tcp, sshPort, sshPort);
            add(udp, WG_PORT, WG_PORT);
        }

        private void allow(String field, String a, boolean ranges) {
            Matcher m = a == null ? null : PORT_RANGE.matcher(a);
            int from = m != null && m.matches() ? Integer.parseInt(m.group(1)) : 0;
            int to = from == 0 ? 0 : m.group(2) == null ? from : ranges ? Integer.parseInt(m.group(2)) : 0;
            if (from < 1 || to < from || to > 65535) {
                throw bad(field + ": mora biti port/protokol" + (ranges ? " ili raspon od-do/protokol" : "")
                        + " (tcp ili udp): " + a);
            }
            add(m.group(3).equals("tcp") ? tcp : udp, from, to);
        }

        private static void add(TreeMap<Integer, Integer> set, int from, int to) {
            set.merge(from, to, Math::max);
        }

        /** Rasponi bez preklapanja (nft ne prima preklopljene elemente skupa): {@code 22}, {@code 8000-9000}. */
        private static List<String> merged(TreeMap<Integer, Integer> set) {
            List<int[]> out = new ArrayList<>();
            for (var e : set.entrySet()) {
                int[] last = out.isEmpty() ? null : out.get(out.size() - 1);
                if (last != null && e.getKey() <= last[1]) {
                    last[1] = Math.max(last[1], e.getValue());
                } else {
                    out.add(new int[] {e.getKey(), e.getValue()});
                }
            }
            return out.stream().map(r -> r[0] == r[1] ? String.valueOf(r[0]) : r[0] + "-" + r[1]).toList();
        }

        private static String basePath(String raw) {
            if (!InitCommand.isValidBasePath(raw) || !SAFE_PATH.matcher(raw).matches()) {
                throw bad("Neispravan basePath noda (apsolutna putanja od slova, brojki i ._-): " + raw);
            }
            String t = raw;
            while (t.length() > 1 && t.endsWith("/")) t = t.substring(0, t.length() - 1);
            return t;
        }

        private static List<String> keys(List<String> keys) {
            if (keys == null || keys.isEmpty()) {
                throw bad("Popis ključeva za authorized_keys je prazan (treba barem ključ spaas-control)");
            }
            for (String k : keys) {
                if (k == null || !AUTHORIZED_KEY.matcher(k).matches()) {
                    throw bad("Neispravan javni SSH ključ za authorized_keys (jedan redak: tip, ključ, komentar)");
                }
            }
            return List.copyOf(keys);
        }

        void data(StringBuilder s) {
            s.append("# --- node data (generated) ---\n");
            var(s, "NODE", node);
            var(s, "FAMILY", familyName);
            var(s, "BASE_PATH", basePath);
            var(s, "FIREWALL_POLICY", deny ? "deny" : "allow");
            array(s, "FW_TCP", merged(tcp));
            s.append("STEPS=(").append(steps.stream().map(BootstrapStep::scriptName)
                    .collect(Collectors.joining(" "))).append(")\n");
            // sažetak (bootstrap.sha256) znači "primijenjena je cijela skripta iz gita", pa ga skripta s dijelom
            // koraka nikad ne zapisuje
            var(s, "RECORD_SHA", partial ? "0" : "1");
            array(s, "PACKAGES", packages());
            var(s, "AUTHORIZED_KEYS_B64", b64(authorizedKeysBlock()));
            var(s, "DAEMON_JSON_B64", b64(daemonJson()));
            pairs(s, "SSHD_CONF", sshd(), 2);
            var(s, "FAIL2BAN_B64", b64(fail2ban()));
            var(s, "NFT_B64", b64(nft()));
            if (family == Distro.Family.RHEL) var(s, "FIREWALLD_ZONE_B64", b64(firewalldZone()));
            String sysctl = sysctl();
            var(s, "SYSCTL_B64", sysctl.isEmpty() ? "" : b64(sysctl));
            String journald = journald();
            var(s, "JOURNALD_B64", journald.isEmpty() ? "" : b64(journald));
            var(s, "TIMEZONE", checked("timezone", p.timezone(), ProfileStore.WORD));
            var(s, "TIME_SYNC", oneOf("timeSync", p.timeSync(), "chrony"));
            var(s, "AUTO_UPDATES", oneOf("autoUpdates", p.autoUpdates(), "security", "off"));
            var(s, "ZRAM_PERCENT", zram());
            var(s, "THP", oneOf("transparentHugepages", p.transparentHugepages(), "always", "madvise", "never"));
            String selinux = oneOf("selinux", p.selinux(), "enforcing", "permissive");
            if (family == Distro.Family.RHEL) var(s, "SELINUX_MODE", selinux);
            var(s, "ROOT_SHELL", checked("rootShell", p.rootShell(), ProfileStore.PACKAGE));
            array(s, "MOUNT_OPTIONS", mountOptions());
            pairs(s, "FILES", files(), 3);
            pairs(s, "HOOKS", hooks(), 2);
        }

        private static void var(StringBuilder s, String name, String value) {
            s.append(name).append('=').append(sq(value == null ? "" : value)).append('\n');
        }

        private static void array(StringBuilder s, String name, List<String> values) {
            s.append(name).append("=(").append(values.stream().map(BootstrapRenderer::sq)
                    .collect(Collectors.joining(" "))).append(")\n");
        }

        /** Polje s n-torkama, jedna po retku. */
        private static void pairs(StringBuilder s, String name, List<String> values, int n) {
            s.append(name).append("=(");
            for (int i = 0; i < values.size(); i += n) {
                s.append("\n ");
                for (int j = i; j < i + n; j++) s.append(' ').append(sq(values.get(j)));
            }
            s.append(values.isEmpty() ? ")\n" : "\n)\n");
        }

        private static String checked(String field, String value, Pattern pattern) {
            if (value == null) return "";
            if (!pattern.matcher(value).matches()) throw bad(field + ": neispravna vrijednost: " + value);
            return value;
        }

        private static String oneOf(String field, String value, String... allowed) {
            if (value == null) return "";
            if (!List.of(allowed).contains(value)) {
                throw bad(field + ": dopušteno " + String.join(", ", allowed) + ": " + value);
            }
            return value;
        }

        private List<String> packages() {
            List<String> out = new ArrayList<>();
            for (String pkg : p.packages() == null ? List.<String>of() : p.packages().forFamily(family)) {
                if (pkg == null || !ProfileStore.PACKAGE.matcher(pkg).matches()) {
                    throw bad("Neispravno ime paketa: " + pkg);
                }
                if (!out.contains(pkg)) out.add(pkg);
            }
            return out;
        }

        private String authorizedKeysBlock() {
            return BootstrapRenderer.authorizedKeysBlock(keys);
        }

        private String daemonJson() {
            try {
                return JSON.writeValueAsString(map(p.dockerDaemon())) + "\n";
            } catch (JacksonException e) {
                throw bad("dockerDaemon se ne može zapisati kao JSON: " + e.getOriginalMessage());
            }
        }

        private List<String> sshd() {
            List<String> out = new ArrayList<>();
            for (var e : map(p.sshd()).entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || !ProfileStore.CONF_KEY.matcher(k).matches()
                        || ProfileStore.FORBIDDEN_SSHD.contains(k.toLowerCase(Locale.ROOT))) {
                    throw bad("sshd: direktiva nije dopuštena: " + k);
                }
                if (v == null || !ProfileStore.SAFE_VALUE.matcher(v).matches()) {
                    throw bad("sshd." + k + ": neispravna vrijednost");
                }
                out.add(k);
                out.add(v);
            }
            return out;
        }

        private String fail2ban() {
            Fail2ban f = p.fail2ban() == null ? new Fail2ban(null, null, null, null) : p.fail2ban();
            List<String> ignore = new ArrayList<>();
            for (String ip : list(f.ignoreip())) {
                List<String> expanded = Profile.ADMIN_IPS.equals(ip) ? adminIps
                        : List.of(Profile.WG_SUBNET.equals(ip) ? wgSubnet : String.valueOf(ip));
                for (String e : expanded) {
                    if (!IpCidr.isValid(e)) throw bad("fail2ban.ignoreip: neispravna IP adresa ili CIDR: " + ip);
                    if (!ignore.contains(e)) ignore.add(e);
                }
            }
            StringBuilder s = new StringBuilder("# spaas: fail2ban iz profila (generirano; ne mijenjaj ručno)\n");
            s.append("[DEFAULT]\n");
            if (!ignore.isEmpty()) s.append("ignoreip = ").append(String.join(" ", ignore)).append('\n');
            if (family == Distro.Family.RHEL) {
                s.append("banaction = firewallcmd-rich-rules[actiontype=<multiport>]\n");
                s.append("banaction_allports = firewallcmd-rich-rules[actiontype=<allports>]\n");
            } else {
                s.append("banaction = nftables-multiport\n");
                s.append("banaction_allports = nftables-allports\n");
            }
            s.append("\n[sshd]\nenabled = true\nport = ").append(sshPort).append('\n');
            if (f.backend() != null) {
                if (!F2B_BACKENDS.contains(f.backend())) throw bad("fail2ban.backend: dopušteno systemd, auto");
                s.append("backend = ").append(f.backend()).append('\n');
            }
            Jail j = f.sshd();
            if (j != null) {
                if (j.maxretry() != null) {
                    if (j.maxretry() < 1) throw bad("fail2ban.sshd.maxretry mora biti pozitivan");
                    s.append("maxretry = ").append(j.maxretry()).append('\n');
                }
                time(s, "findtime", j.findtime());
                time(s, "bantime", j.bantime());
                if (j.bantimeIncrement() != null) {
                    s.append("bantime.increment = ").append(j.bantimeIncrement()).append('\n');
                }
                time(s, "bantime.maxtime", j.maxtime());
            }
            if (Boolean.TRUE.equals(f.recidive())) {
                // recidive čita /var/log/fail2ban.log, ne journal
                s.append("\n[recidive]\nenabled = true\nbackend = auto\n");
            }
            return s.toString();
        }

        private static void time(StringBuilder s, String key, String value) {
            if (value == null) return;
            if (!ProfileStore.F2B_TIME.matcher(value).matches()) throw bad("fail2ban: neispravno vrijeme " + key);
            s.append(key).append(" = ").append(value).append('\n');
        }

        private static String ports(TreeMap<Integer, Integer> ports) {
            return "{ " + String.join(", ", merged(ports)) + " }";
        }

        private String nft() {
            StringBuilder s = new StringBuilder("#!/usr/sbin/nft -f\n");
            s.append("# spaas: vatrozid noda ").append(node).append(" (generirano iz profila; ne mijenjaj ručno)\n");
            s.append("# Tablica se zamjenjuje atomski; tablice Dockera, fail2bana i firewalld-a se ne diraju.\n");
            s.append("table inet spaas\ndelete table inet spaas\ntable inet spaas {\n");
            if (deny) {
                if (family == Distro.Family.DEBIAN) {
                    s.append("\tchain input {\n");
                    s.append("\t\ttype filter hook input priority filter; policy drop;\n");
                    s.append("\t\tct state established,related accept\n");
                    s.append("\t\tct state invalid drop\n");
                    s.append("\t\tiifname \"lo\" accept\n");
                    s.append("\t\tiifname \"wg0\" accept\n");
                    s.append("\t\t# kontejneri prema hostu (kao zona docker u firewalldu)\n");
                    s.append("\t\tiifname \"docker0\" accept\n");
                    s.append("\t\tiifname \"br-*\" accept\n");
                    s.append("\t\tmeta l4proto { icmp, ipv6-icmp } accept\n");
                    s.append("\t\tip6 saddr fe80::/10 udp dport 546 accept\n");
                    s.append("\t\ttcp dport ").append(ports(tcp)).append(" accept\n");
                    s.append("\t\tudp dport ").append(ports(udp)).append(" accept\n");
                    s.append("\t}\n\n");
                }
                s.append("\t# objavljeni portovi kontejnera (DNAT mimo ulaznog lanca)\n");
                s.append("\tchain forward {\n");
                s.append("\t\ttype filter hook forward priority filter - 5; policy accept;\n");
                s.append("\t\tct state established,related accept\n");
                s.append("\t\tct status dnat ct state new jump published\n");
                s.append("\t}\n\n");
                s.append("\tchain published {\n");
                s.append("\t\tiifname \"lo\" return\n");
                s.append("\t\tiifname \"wg0\" return\n");
                s.append("\t\tiifname \"docker0\" return\n");
                s.append("\t\tiifname \"br-*\" return\n");
                s.append("\t\tmeta l4proto tcp ct original proto-dst ").append(ports(tcp)).append(" return\n");
                s.append("\t\tmeta l4proto udp ct original proto-dst ").append(ports(udp)).append(" return\n");
                s.append("\t\tdrop\n");
                s.append("\t}\n");
            }
            s.append("}\n");
            return s.toString();
        }

        private String firewalldZone() {
            StringBuilder s = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");
            s.append("<!-- spaas: zona noda ").append(node).append(" (generirano iz profila; ne mijenjaj ručno) -->\n");
            s.append("<zone target=\"").append(deny ? "default" : "ACCEPT").append("\">\n");
            s.append("  <short>spaas</short>\n");
            s.append("  <description>Ulaz noda iz profila spaas</description>\n");
            s.append("  <service name=\"dhcpv6-client\"/>\n");
            for (String port : merged(tcp)) s.append("  <port port=\"").append(port).append("\" protocol=\"tcp\"/>\n");
            for (String port : merged(udp)) s.append("  <port port=\"").append(port).append("\" protocol=\"udp\"/>\n");
            s.append("  <forward/>\n");
            s.append("</zone>\n");
            return s.toString();
        }

        private String sysctl() {
            Map<String, String> m = map(p.sysctl());
            if (m.isEmpty()) return "";
            StringBuilder s = new StringBuilder("# spaas: sysctl iz profila (generirano; ne mijenjaj ručno)\n");
            for (var e : m.entrySet()) {
                if (e.getKey() == null || !ProfileStore.SYSCTL_KEY.matcher(e.getKey()).matches()
                        || e.getValue() == null || !ProfileStore.SAFE_VALUE.matcher(e.getValue()).matches()) {
                    throw bad("sysctl: neispravan unos " + e.getKey());
                }
                s.append(e.getKey()).append(" = ").append(e.getValue()).append('\n');
            }
            return s.toString();
        }

        private String journald() {
            Map<String, String> m = map(p.journald());
            if (m.isEmpty()) return "";
            StringBuilder s = new StringBuilder("# spaas: journald iz profila (generirano; ne mijenjaj ručno)\n");
            s.append("[Journal]\n");
            for (var e : m.entrySet()) {
                if (e.getKey() == null || !ProfileStore.CONF_KEY.matcher(e.getKey()).matches()
                        || e.getValue() == null || !ProfileStore.SAFE_VALUE.matcher(e.getValue()).matches()) {
                    throw bad("journald: neispravan unos " + e.getKey());
                }
                s.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            return s.toString();
        }

        private String zram() {
            if (p.zram() == null) return "";
            int percent = p.zram().percent();
            if (percent < 1 || percent > 100) throw bad("zram.percent mora biti od 1 do 100");
            return String.valueOf(percent);
        }

        private List<String> mountOptions() {
            for (String o : list(p.basePathMountOptions())) {
                if (o == null || !ProfileStore.MOUNT_OPTION.matcher(o).matches()) {
                    throw bad("basePathMountOptions: neispravna opcija " + o);
                }
            }
            return list(p.basePathMountOptions());
        }

        private List<String> files() {
            List<String> out = new ArrayList<>();
            for (FileSpec f : list(p.files())) {
                if (f == null || !ProfileStore.validFilePath(f.path())) {
                    throw bad("files: putanja mora biti apsolutna, ispod /etc, /usr/local ili /root: "
                            + (f == null ? null : f.path()));
                }
                if (MANAGED_FILES.contains(f.path()) || MANAGED_DIRS.stream().anyMatch(f.path()::startsWith)) {
                    throw bad("files " + f.path() + ": datotekom upravlja skripta pripreme (postavlja se kroz "
                            + "odgovarajući ključ profila)");
                }
                if (!ProfileStore.MODE.matcher(f.mode()).matches()) {
                    throw bad("files " + f.path() + ": neispravan mode");
                }
                if (f.content() == null) throw bad("files " + f.path() + ": nema sadržaja");
                String content = f.content().replace(Profile.NODE, node).replace(Profile.BASE_PATH, basePath)
                        .replace(Profile.WG_SUBNET, wgSubnet);
                Matcher left = ProfileStore.PLACEHOLDER.matcher(content);
                if (left.find()) {
                    throw bad("files " + f.path() + ": nepoznata oznaka " + left.group() + " (dopuštene: "
                            + Profile.NODE + ", " + Profile.BASE_PATH + ", " + Profile.WG_SUBNET + ")");
                }
                out.add(f.path());
                out.add(f.mode());
                out.add(b64(content));
            }
            return out;
        }

        private List<String> hooks() {
            List<String> out = new ArrayList<>();
            for (String h : list(p.hooks())) {
                if (!ProfileStore.validHook(h) || CONTROL.matcher(h).find()) {
                    throw bad("Hook mora biti datoteka ispod " + ProfileStore.HOOKS_PREFIX + ": " + h);
                }
                byte[] content = hookFiles.get(h);
                if (content == null) throw bad("Hook " + h + " ne postoji u repou");
                out.add(h);
                out.add(b64(content));
            }
            return out;
        }
    }
}
