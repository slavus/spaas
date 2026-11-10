package net.slavus.spaas.wg;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Naredba {@code syncconf} protiv stvarnog WireGuarda u neprivilegiranom mrežnom namespaceu ({@code unshare -rn}).
 * Preskače se ako {@code wg}, {@code wg-quick} ili namespace nisu dostupni.
 */
class WgSyncCommandTest {

    static final String SUBNET = "10.10.0.0/24";
    static String wgQuick;

    @TempDir Path dir;

    @BeforeAll
    static void requireWireguard() throws Exception {
        String path = run(List.of("sh", "-c", "command -v wg-quick")).strip();
        assumeTrue(!path.isEmpty() && !run(List.of("sh", "-c", "command -v wg")).isBlank(), "nema wireguard-tools");
        assumeTrue(run(List.of("unshare", "-rn", "sh", "-c", "ip link add wg0 type wireguard && echo ok"))
                .contains("ok"), "nema neprivilegiranog netns-a s WireGuardom");
        // wg ovdje ne smije otvarati obične datoteke (AppArmor), pa ključ ide kroz cjevovod (<(cat ...));
        // wg-quick se pokreće kroz bash jer ga izravno izvođenje u namespaceu ponegdje odbija
        wgQuick = "bash " + path;
    }

    private static String run(List<String> cmd) throws Exception {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assumeTrue(p.waitFor(30, TimeUnit.SECONDS), "isteklo vrijeme: " + cmd);
        return p.exitValue() == 0 ? out : "";
    }

    private static String exec(String script) throws Exception {
        Process p = new ProcessBuilder("unshare", "-rn", "bash", "-c", script).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), out);
        return out;
    }

    private String keyPair(String name) throws Exception {
        Path key = dir.resolve(name);
        exec("umask 077; wg genkey > " + key);
        return exec("wg pubkey < " + key).strip();
    }

    private void writeConf(String conf) throws Exception {
        Path f = dir.resolve("wg0.conf");
        Files.writeString(f, conf);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rw-------"));
    }

    /** Sučelje kao nakon {@code wg-quick up}: ključ iz wg0.key, port 51820; zatim syncconf; ispis stanja. */
    private String[] syncOnLiveInterface() throws Exception {
        String show = "wg show wg0 public-key; wg show wg0 listen-port; echo ---; wg show wg0 peers";
        String out = exec("set -e; ip link add wg0 type wireguard; wg set wg0 private-key <(cat " + dir.resolve("wg0.key")
                + ") listen-port " + WgConfig.PORT + "; " + show + "; echo ===; "
                + WireguardService.syncCommand(dir.toString(), wgQuick) + "; " + show);
        return out.split("===\n");
    }

    @Test
    void edgeSyncKeepsPrivateKeyAndPortAndAddsPeer() throws Exception {
        String pub = keyPair("wg0.key");
        String peerA = keyPair("a.key");
        String peerB = keyPair("b.key");
        writeConf(WgConfig.edge("10.10.0.1", SUBNET, List.of(new WgConfig.Peer("node-a", peerA, "10.10.0.2"),
                new WgConfig.Peer("node-b", peerB, "10.10.0.3"))));

        String[] r = syncOnLiveInterface();
        String after = r[1];
        assertTrue(after.startsWith(pub + "\n" + WgConfig.PORT + "\n"), after);
        assertTrue(after.contains(peerA) && after.contains(peerB), after);
    }

    @Test
    void edgeTableOffAndRoutePostUpAreStrippedForSyncconf() throws Exception {
        String pub = keyPair("wg0.key");
        String peerA = keyPair("a.key");
        String ext = keyPair("x.key");
        String conf = WgConfig.edge("10.10.0.1", SUBNET, List.of(new WgConfig.Peer("node-a", peerA, "10.10.0.2")),
                List.of(new ExternalPeer("nas", ext, "10.10.0.50", List.of("10.10.0.50/32", "192.168.5.0/24"), null,
                        25, null)),
                List.of("192.168.5.0/24"));
        assertTrue(conf.contains("Table = off\n"), conf);
        assertTrue(conf.contains("PostUp = ip -4 route replace 192.168.5.0/24 dev %i proto "
                + WireguardService.ROUTE_PROTO + " || true\n"), conf);
        writeConf(conf);

        // wg-quick strip izbacuje Table i sve PostUp linije, pa ih syncconf ne vidi
        String stripped = exec(wgQuick + " strip " + dir.resolve("wg0.conf"));
        assertFalse(stripped.contains("Table") || stripped.contains("PostUp") || stripped.contains("route"), stripped);
        String after = syncOnLiveInterface()[1];
        assertTrue(after.startsWith(pub + "\n" + WgConfig.PORT + "\n"), after);
        assertTrue(after.contains(peerA) && after.contains(ext), after);
        String allowed = exec("ip link add wg0 type wireguard; wg setconf wg0 <(" + wgQuick + " strip "
                + dir.resolve("wg0.conf") + "); wg show wg0 allowed-ips");
        assertTrue(allowed.contains("10.10.0.50/32 192.168.5.0/24"), allowed);
    }

    @Test
    void nodeSyncKeepsPrivateKeyAndPort() throws Exception {
        String pub = keyPair("wg0.key");
        String edge = keyPair("edge.key");
        writeConf(WgConfig.node("10.10.0.2", SUBNET, edge, "203.0.113.1"));

        String after = syncOnLiveInterface()[1];
        assertTrue(after.startsWith(pub + "\n" + WgConfig.PORT + "\n"), after);
        assertTrue(after.contains(edge), after);
    }
}
