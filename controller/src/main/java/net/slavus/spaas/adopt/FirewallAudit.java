package net.slavus.spaas.adopt;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Revizija vatrozida preuzetog servera, samo čitanjem: portovi koje slušaju postojeći procesi ({@code ss -H -lntup})
 * i portovi objavljeni za kontejnere ({@code docker ps}), s imenima procesa i kontejnera. Portovi vezani samo na
 * loopback ne trebaju dopuštenje u vatrozidu i ne ulaze u popis; portovi sshd-a ({@code sshd -T}) uvijek ulaze.
 */
public final class FirewallAudit {

    public static final String LISTENERS = "ss -H -lntup";
    public static final String CONTAINERS =
            "if command -v docker >/dev/null 2>&1; then docker ps --format '{{.Names}}\\t{{.Ports}}'; fi";
    public static final String SSHD_PORTS = "sshd -T 2>/dev/null | awk '$1 == \"port\" {print $2}'";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern PROCESS = Pattern.compile("\\(\"([^\"]+)\",pid=");
    private static final Pattern PORT_SPEC = Pattern.compile("^([0-9]{1,5})(?:-([0-9]{1,5}))?$");
    private static final int MAX_RANGE = 1000;

    /**
     * Port u upotrebi. {@code sources}: tko ga koristi (npr. {@code proces caddy (0.0.0.0)}, {@code kontejner web});
     * {@code ssh}: port sshd-a, koji vatrozid uvijek dopušta.
     */
    public record Port(int port, String proto, List<String> sources, boolean ssh) {

        public String key() {
            return port + "/" + proto;
        }
    }

    private FirewallAudit() {}

    /** Revizija na nodeu; naredbe samo čitaju. Baca ako {@code ss} ne uspije (bez njega popis nije potpun). */
    public static List<Port> discover(NodeExecutor ex, int sshPort) {
        ExecResult ss = ex.exec(LISTENERS, TIMEOUT);
        if (!ss.ok()) {
            throw new IllegalStateException("Popis portova (ss -lntup) nije uspio: " + ss.stderr().strip());
        }
        ExecResult docker = ex.exec(CONTAINERS, TIMEOUT);
        if (!docker.ok()) {
            throw new IllegalStateException("Popis objavljenih portova kontejnera (docker ps) nije uspio: "
                    + docker.stderr().strip());
        }
        Set<Integer> sshPorts = new TreeSet<>();
        sshPorts.add(sshPort);
        ExecResult sshd = ex.exec(SSHD_PORTS, TIMEOUT);
        if (sshd.ok()) {
            for (String p : sshd.stdout().split("\\s+")) {
                if (p.matches("[0-9]{1,5}")) sshPorts.add(Integer.parseInt(p));
            }
        }
        return parse(ss.stdout(), docker.stdout(), sshPorts);
    }

    /** Spaja slušatelje i objavljene portove kontejnera u popis po portu (sortiran po broju porta pa protokolu). */
    static List<Port> parse(String ss, String dockerPs, Set<Integer> sshPorts) {
        Map<String, Set<String>> sources = new TreeMap<>(Comparator
                .comparingInt((String k) -> Integer.parseInt(k.substring(0, k.indexOf('/'))))
                .thenComparing(k -> k.substring(k.indexOf('/') + 1)));
        for (String line : ss.split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length < 5 || !(t[0].equals("tcp") || t[0].equals("udp"))) continue;
            String local = t[4];
            int colon = local.lastIndexOf(':');
            if (colon <= 0) continue;
            int port = port(local.substring(colon + 1));
            if (port == 0) continue;
            String host = local.substring(0, colon);
            String iface = null;
            int pct = host.indexOf('%');
            if (pct >= 0) {
                iface = host.substring(pct + 1);
                host = host.substring(0, pct);
            }
            host = host.replace("[", "").replace("]", "");
            if (loopback(host) || "lo".equals(iface)) continue;
            List<String> names = new ArrayList<>();
            Matcher m = PROCESS.matcher(line);
            while (m.find()) {
                String n = safe(m.group(1));
                if (!names.contains(n)) names.add(n);
            }
            String who = names.isEmpty() ? "proces (nepoznat)" : "proces " + String.join(", ", names);
            sources.computeIfAbsent(port + "/" + t[0], k -> new LinkedHashSet<>()).add(who + " (" + safe(host) + ")");
        }
        for (String line : dockerPs.split("\n")) {
            int tab = line.indexOf('\t');
            if (tab <= 0) continue;
            String name = safe(line.substring(0, tab).strip());
            for (String entry : line.substring(tab + 1).split(",")) {
                published(entry.strip(), name, sources);
            }
        }
        for (int p : sshPorts) {
            sources.computeIfAbsent(p + "/tcp", k -> new LinkedHashSet<>()).add("sshd (sshd -T)");
        }
        List<Port> out = new ArrayList<>();
        for (var e : sources.entrySet()) {
            String[] k = e.getKey().split("/");
            int port = Integer.parseInt(k[0]);
            Set<String> s = e.getValue();
            // "sshd (sshd -T)" je samo oznaka ako ss već pokazuje proces
            if (s.size() > 1) s.remove("sshd (sshd -T)");
            out.add(new Port(port, k[1], List.copyOf(s), k[1].equals("tcp") && sshPorts.contains(port)));
        }
        return List.copyOf(out);
    }

    /** {@code 0.0.0.0:8080->80/tcp}, {@code [::]:8080->80/tcp}, {@code 0.0.0.0:8000-8001->8000-8001/tcp}. */
    private static void published(String entry, String container, Map<String, Set<String>> sources) {
        int arrow = entry.indexOf("->");
        if (arrow <= 0) return; // izložen, ali ne objavljen na hostu
        int slash = entry.lastIndexOf('/');
        String proto = slash > arrow ? entry.substring(slash + 1) : "tcp";
        if (!proto.equals("tcp") && !proto.equals("udp")) return;
        String hostPart = entry.substring(0, arrow);
        int colon = hostPart.lastIndexOf(':');
        if (colon < 0) return;
        String host = hostPart.substring(0, colon).replace("[", "").replace("]", "");
        if (loopback(host)) return;
        Matcher m = PORT_SPEC.matcher(hostPart.substring(colon + 1));
        if (!m.matches()) return;
        int from = Integer.parseInt(m.group(1));
        int to = m.group(2) == null ? from : Integer.parseInt(m.group(2));
        if (from < 1 || to > 65535 || to < from || to - from > MAX_RANGE) return;
        for (int p = from; p <= to; p++) {
            sources.computeIfAbsent(p + "/" + proto, k -> new LinkedHashSet<>()).add("kontejner " + container);
        }
    }

    private static boolean loopback(String host) {
        return host.startsWith("127.") || host.equals("::1") || host.startsWith("::ffff:127.");
    }

    private static int port(String s) {
        try {
            int p = Integer.parseInt(s);
            return p >= 1 && p <= 65535 ? p : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Ime iz izlaza noda za GUI: samo sigurni znakovi, skraćeno. */
    private static String safe(String s) {
        String clean = s.replaceAll("[^A-Za-z0-9._:*/@+-]", "");
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }
}
