package net.slavus.spaas.adopt;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import net.slavus.spaas.provision.BootstrapRenderer;

/**
 * Revizija vatrozida preuzetog servera, samo čitanjem:
 * <ul>
 *   <li>portovi koje slušaju postojeći procesi ({@code ss -H -lntup}), s imenima procesa</li>
 *   <li>portovi svih kontejnera ({@code docker ps -aq} + {@code docker inspect}): za pokrenute stvarna objava
 *       ({@code NetworkSettings.Ports}), za zaustavljene {@code HostConfig.PortBindings} (označeni kao
 *       zaustavljeni, jer bi nakon pokretanja trebali vatrozid)</li>
 *   <li>portovi na kojima sshd stvarno sluša, istom logikom kao vatrozid skripte
 *       ({@link BootstrapRenderer#sshListenPortsCommand()}: ssh.socket, port, listenaddress)</li>
 * </ul>
 * Portovi vezani samo na loopback ne trebaju dopuštenje i ne ulaze u popis. Ništa se ne odbacuje potiho: niz od
 * {@value #RANGE_MIN} ili više uzastopnih portova istih izvora postaje jedan raspon ({@code 20000-30000/tcp}), a objava
 * koja se ne može utvrditi (zaustavljeni kontejner sa slučajnim portom) ide u {@code warnings}.
 */
public final class FirewallAudit {

    public static final String LISTENERS = "ss -H -lntup";
    /** Ime, radi li, NetworkSettings.Ports i HostConfig.PortBindings svih kontejnera (i zaustavljenih), tab između. */
    public static final String CONTAINERS = "if command -v docker >/dev/null 2>&1; then ids=\"$(docker ps -aq)\"; "
            + "if [ -n \"$ids\" ]; then docker inspect --format '{{.Name}}{{\"\\t\"}}{{.State.Running}}{{\"\\t\"}}"
            + "{{json .NetworkSettings.Ports}}{{\"\\t\"}}{{json .HostConfig.PortBindings}}' $ids; fi; fi";
    static final int RANGE_MIN = 3;
    private static final Duration TIMEOUT = Duration.ofSeconds(120);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PROCESS = Pattern.compile("\\(\"([^\"]+)\",pid=");
    private static final Pattern CONTAINER_PORT = Pattern.compile("^([0-9]{1,5})/(tcp|udp)$");
    private static final String SSHD_SOURCE = "sshd (stvarni port sshd-a)";

    /**
     * Port ili raspon u upotrebi ({@code port..portEnd}; jedan port: jednaki). {@code sources}: tko ga koristi (npr.
     * {@code proces caddy (0.0.0.0)}, {@code kontejner web}); {@code ssh}: port sshd-a, koji vatrozid uvijek dopušta;
     * {@code stopped}: koriste ga samo zaustavljeni kontejneri.
     */
    public record Port(int port, int portEnd, String proto, List<String> sources, boolean ssh, boolean stopped) {

        public String key() {
            return (port == portEnd ? String.valueOf(port) : port + "-" + portEnd) + "/" + proto;
        }
    }

    /** Rezultat revizije: portovi i upozorenja (što se nije moglo utvrditi). */
    public record Result(List<Port> ports, List<String> warnings) {

        /** Ključevi portova ({@code 443/tcp}, {@code 8000-9000/tcp}). */
        public Set<String> keys() {
            Set<String> out = new LinkedHashSet<>();
            for (Port p : ports) out.add(p.key());
            return out;
        }
    }

    private FirewallAudit() {}

    /** Revizija na nodeu; naredbe samo čitaju. Baca ako popis ne uspije (bez njega revizija nije potpuna). */
    public static Result discover(NodeExecutor ex, int sshPort) {
        ExecResult ss = ex.exec(LISTENERS, TIMEOUT);
        if (!ss.ok()) {
            throw new IllegalStateException("Popis portova (ss -lntup) nije uspio: " + ss.stderr().strip());
        }
        ExecResult docker = ex.exec(CONTAINERS, TIMEOUT);
        if (!docker.ok()) {
            throw new IllegalStateException("Popis portova kontejnera (docker ps -aq, docker inspect) nije uspio: "
                    + docker.stderr().strip());
        }
        Set<Integer> sshPorts = new TreeSet<>();
        sshPorts.add(sshPort);
        ExecResult sshd = ex.exec(BootstrapRenderer.sshListenPortsCommand(), TIMEOUT);
        if (sshd.ok()) {
            for (String p : sshd.stdout().split("\\s+")) {
                if (p.matches("[0-9]{1,5}")) sshPorts.add(Integer.parseInt(p));
            }
        }
        return parse(ss.stdout(), docker.stdout(), sshPorts);
    }

    /** Ključ za spajanje: protokol pa port. */
    private record Key(String proto, int port) {}

    /** Izvori po portu i jesu li svi izvori zaustavljeni kontejneri. */
    private static final class Use {
        final Set<String> sources = new LinkedHashSet<>();
        boolean running;
    }

    static Result parse(String ss, String inspect, Set<Integer> sshPorts) {
        // po protokolu pa portu: uzastopni portovi istog protokola su susjedni (za raspone)
        Map<Key, Use> uses = new TreeMap<>(Comparator.comparing(Key::proto).thenComparingInt(Key::port));
        List<String> warnings = new ArrayList<>();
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
            use(uses, t[0], port, who + " (" + safe(host) + ")", true);
        }
        for (String line : inspect.split("\n")) {
            String[] t = line.split("\t", -1);
            if (t.length < 4) continue;
            String name = safe(t[0].startsWith("/") ? t[0].substring(1) : t[0]);
            boolean running = t[1].strip().equals("true");
            // pokrenut: stvarna objava; zaustavljen: tražena objava (vrijedi nakon pokretanja)
            JsonNode ports = json(running ? t[2] : t[3]);
            if (ports == null || !ports.isObject()) continue;
            for (var it = ports.fields(); it.hasNext(); ) {
                var e = it.next();
                Matcher cp = CONTAINER_PORT.matcher(e.getKey());
                if (!cp.matches() || !e.getValue().isArray()) continue; // izložen, ali ne objavljen
                String proto = cp.group(2);
                for (JsonNode b : e.getValue()) {
                    String hostIp = b.path("HostIp").asText("").replace("[", "").replace("]", "");
                    if (loopback(hostIp)) continue;
                    int hostPort = port(b.path("HostPort").asText(""));
                    if (hostPort == 0) {
                        warnings.add("kontejner " + name + ": objava " + e.getKey() + " nema stalni port na hostu "
                                + "(dodjeljuje se pri pokretanju); vatrozid ga ne može unaprijed dopustiti");
                        continue;
                    }
                    use(uses, proto, hostPort, "kontejner " + name + (running ? "" : " (zaustavljen)"), running);
                }
            }
        }
        for (int p : sshPorts) {
            Use u = uses.get(new Key("tcp", p));
            if (u == null) use(uses, "tcp", p, SSHD_SOURCE, true);
        }
        return new Result(collapse(uses, sshPorts), List.copyOf(warnings));
    }

    private static void use(Map<Key, Use> uses, String proto, int port, String source, boolean running) {
        Use u = uses.computeIfAbsent(new Key(proto, port), k -> new Use());
        u.sources.add(source);
        u.running |= running;
    }

    /** Uzastopni portovi istog protokola i istih izvora (bez sshd-a) postaju raspon. */
    private static List<Port> collapse(Map<Key, Use> uses, Set<Integer> sshPorts) {
        List<Port> out = new ArrayList<>();
        Key start = null;
        Key prev = null;
        Use first = null;
        for (var e : uses.entrySet()) {
            Key k = e.getKey();
            Use u = e.getValue();
            boolean ssh = k.proto().equals("tcp") && sshPorts.contains(k.port());
            boolean extends_ = prev != null && !ssh && k.port() == prev.port() + 1 && k.proto().equals(prev.proto())
                    && u.sources.equals(first.sources) && u.running == first.running
                    && !(prev.proto().equals("tcp") && sshPorts.contains(prev.port()));
            if (!extends_) {
                if (start != null) emit(out, start, prev, first, sshPorts);
                start = k;
                first = u;
            }
            prev = k;
        }
        if (start != null) emit(out, start, prev, first, sshPorts);
        out.sort(Comparator.comparingInt(Port::port).thenComparing(Port::proto));
        return List.copyOf(out);
    }

    private static void emit(List<Port> out, Key start, Key end, Use u, Set<Integer> sshPorts) {
        int len = end.port() - start.port() + 1;
        boolean ssh = start.proto().equals("tcp") && sshPorts.contains(start.port()) && len == 1;
        if (len >= RANGE_MIN || len == 1) {
            out.add(new Port(start.port(), end.port(), start.proto(), List.copyOf(u.sources), ssh, !u.running));
        } else {
            for (int p = start.port(); p <= end.port(); p++) {
                out.add(new Port(p, p, start.proto(), List.copyOf(u.sources), false, !u.running));
            }
        }
    }

    private static JsonNode json(String s) {
        String t = s.strip();
        if (t.isEmpty() || t.equals("null")) return null;
        try {
            return JSON.readTree(t);
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static boolean loopback(String host) {
        return host.startsWith("127.") || host.equals("::1") || host.startsWith("::ffff:127.");
    }

    private static int port(String s) {
        try {
            int p = Integer.parseInt(s.strip());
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
