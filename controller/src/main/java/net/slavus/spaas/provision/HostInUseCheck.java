package net.slavus.spaas.provision;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Čarobnjak priprema samo novi, prazan server: skripta mijenja vatrozid (deny), Docker i sshd, što bi srušilo servise
 * koji već rade. Provjera samo čita i ide prije ikakve promjene: kontejneri ({@code docker ps -q}) i slušatelji
 * ({@code ss -H -lntu}). Ne broje se slušatelji na loopbacku (npr. systemd-resolved na 127.0.0.53), portovi sshd-a
 * (TCP), WireGuard (51820/udp), DHCP klijent (68/udp, 546/udp) i chrony (123/udp, 323/udp). Server sa servisima
 * dodaje se preuzimanjem ({@code mode: existing}) i postupnim ojačavanjem.
 */
public final class HostInUseCheck {

    static final String CONTAINERS = "if command -v docker >/dev/null 2>&1; then docker ps -q; fi";
    static final String LISTENERS = "ss -H -lntu";
    static final String SSHD_PORTS = "sshd -T 2>/dev/null | awk '$1 == \"port\" {print $2}'";
    static final Set<Integer> UDP_ALLOWED = Set.of(BootstrapRenderer.WG_PORT, 68, 546, 123, 323);
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private HostInUseCheck() {}

    /** Baca {@link IllegalArgumentException} s uputom na preuzimanje ako na nodeu već rade servisi. */
    public static void require(NodeExecutor ex, int sshPort) {
        ExecResult containers = ex.exec(CONTAINERS, TIMEOUT);
        if (!containers.ok()) {
            throw new IllegalStateException("Provjera kontejnera na nodeu nije uspjela (docker ps): "
                    + containers.stderr().strip());
        }
        ExecResult listeners = ex.exec(LISTENERS, TIMEOUT);
        if (!listeners.ok()) {
            throw new IllegalStateException("Provjera portova na nodeu nije uspjela (ss -lntu): "
                    + listeners.stderr().strip());
        }
        Set<Integer> sshPorts = new TreeSet<>();
        sshPorts.add(sshPort);
        ExecResult ports = ex.exec(SSHD_PORTS, TIMEOUT);
        if (ports.ok()) {
            for (String p : ports.stdout().split("\\s+")) {
                if (p.matches("[0-9]{1,5}")) sshPorts.add(Integer.parseInt(p));
            }
        }
        long running = containers.stdout().lines().filter(l -> !l.isBlank()).count();
        List<String> open = openPorts(listeners.stdout(), sshPorts);
        if (running == 0 && open.isEmpty()) return;
        List<String> what = new ArrayList<>();
        if (running > 0) what.add(running + (running == 1 ? " kontejner" : " kontejnera"));
        if (!open.isEmpty()) what.add("portovi " + String.join(", ", open));
        throw new IllegalArgumentException("Na nodeu već rade servisi (" + String.join("; ", what) + "). Čarobnjak "
                + "priprema samo novi, prazan server: skripta mijenja vatrozid, Docker i sshd, što bi prekinulo "
                + "postojeće servise. Postojeći server dodaj preuzimanjem (Dodaj node → postojeći server, "
                + "mode: existing) pa ga postupno ojačaj.");
    }

    /** Portovi ({@code port/tcp|udp}, sortirani) iz izlaza {@code ss -H -lntu} koji nisu dopušteni na praznom serveru. */
    static List<String> openPorts(String ss, Set<Integer> sshPorts) {
        Set<String> out = new TreeSet<>((a, b) -> {
            int c = Integer.compare(Integer.parseInt(a.substring(0, a.indexOf('/'))),
                    Integer.parseInt(b.substring(0, b.indexOf('/'))));
            return c != 0 ? c : a.compareTo(b);
        });
        for (String line : ss.split("\n")) {
            String[] t = line.strip().split("\\s+");
            if (t.length < 5 || !(t[0].equals("tcp") || t[0].equals("udp"))) continue;
            String local = t[4];
            int colon = local.lastIndexOf(':');
            if (colon <= 0) continue;
            int port;
            try {
                port = Integer.parseInt(local.substring(colon + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            String host = local.substring(0, colon);
            String iface = null;
            int pct = host.indexOf('%');
            if (pct >= 0) {
                iface = host.substring(pct + 1);
                host = host.substring(0, pct);
            }
            host = host.replace("[", "").replace("]", "");
            boolean loopback = host.startsWith("127.") || host.equals("::1") || host.startsWith("::ffff:127.")
                    || "lo".equals(iface);
            if (loopback) continue;
            boolean allowed = t[0].equals("tcp") ? sshPorts.contains(port) : UDP_ALLOWED.contains(port);
            if (!allowed) out.add(port + "/" + t[0]);
        }
        return List.copyOf(out);
    }
}
