package net.slavus.spaas.net;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeEdit;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Prepisivanje composeova servisa pri prebacivanju mreže klastera (spec 8, plan 9, bez SSH-a):
 * <ul>
 *   <li><b>Swarm oblik</b> udaljenog servisa s domenom: izloženi kontejner je na overlayu ({@code swarm.overlay},
 *       {@code external: true}) i <b>zadržava</b> objavu {@code <wgIp>:<hostPort>:<port>} (dvostruki upstream za
 *       vrijeme prijelaza, povratak na WireGuard u svakom trenutku);</li>
 *   <li><b>WireGuard oblik:</b> samo objava, bez overlaya (ni na jednom kontejneru, ni na vrhu).</li>
 * </ul>
 * Servisi na edgeu (mreža {@code edge}), neupravljani i oni u usklađivanju se ne mijenjaju. Izmjena ide redak po redak
 * ({@link ComposeEdit}: komentari i zapis ostaju, a povratak daje iste bajtove); compose koji tako ne može (npr.
 * kontejner bez {@code networks}, mreže u jednom retku na vrhu) prepisuje se preko modela ({@link ComposeFile}).
 */
public final class NetworkRewrite {

    private NetworkRewrite() {}

    /** Kao {@link #rewrite(ClusterState, Map, ClusterConfig.Network)} nad composeovima iz stanja. */
    public static Map<String, byte[]> rewrite(ClusterState state, ClusterConfig.Network to) {
        Map<String, byte[]> composes = new LinkedHashMap<>();
        for (String svc : state.services().keySet()) {
            byte[] c = state.compose(svc);
            if (c != null) composes.put(svc, c);
        }
        return rewrite(state, composes, to);
    }

    /**
     * Composeovi za mrežu {@code to}.
     *
     * @param composes ime servisa → trenutni compose
     * @return samo promijenjeni, po repo putanji ({@code services/<svc>/compose.yml})
     */
    public static Map<String, byte[]> rewrite(ClusterState state, Map<String, byte[]> composes,
            ClusterConfig.Network to) {
        ClusterConfig c = state.cluster();
        String overlay = c.swarmSettings().overlay();
        Map<String, byte[]> out = new LinkedHashMap<>();
        for (var e : composes.entrySet()) {
            String svc = e.getKey();
            ServiceSpec spec = state.services().get(svc);
            NodeConfig node = spec == null || spec.node() == null ? null : state.nodes().get(spec.node());
            if (spec == null || node == null || !spec.isManaged() || node.name().equals(c.edgeNode())
                    || e.getValue() == null) {
                continue;
            }
            byte[] next;
            try {
                next = to == ClusterConfig.Network.SWARM ? toSwarm(e.getValue(), spec, overlay)
                        : toWireguard(e.getValue(), overlay);
            } catch (RuntimeException ex) {
                continue; // neispravan compose: prijavljuje ga validacija pri sljedećoj izmjeni, prijelaz ga ne dira
            }
            if (!Arrays.equals(next, e.getValue())) {
                out.put(RepoPaths.composeYml(svc), next);
            }
        }
        return out;
    }

    /** Izloženi kontejner servisa s domenom na overlayu; ostalo ostaje. */
    static byte[] toSwarm(byte[] compose, ServiceSpec spec, String overlay) {
        ComposeFile f = ComposeFile.parse(compose);
        String exposed = spec.expose() == null ? null : spec.expose().container();
        if (spec.domain() == null || exposed == null || !f.containers().contains(exposed)) {
            return compose;
        }
        boolean on = f.networks(exposed).contains(overlay);
        boolean defined = f.definitions("networks").containsKey(overlay);
        if (on && defined) {
            return compose;
        }
        ComposeEdit edit = ComposeEdit.of(compose);
        boolean ok = (on || edit.addNetwork(exposed, overlay)) && edit.ensureExternalNetwork(overlay);
        if (ok && edit.matchesModel()) {
            return edit.bytes();
        }
        return f.withExternalNetwork(overlay, List.of(exposed)).toYaml();
    }

    /** Bez overlaya na kontejnerima i na vrhu; ostalo ostaje. */
    static byte[] toWireguard(byte[] compose, String overlay) {
        ComposeFile f = ComposeFile.parse(compose);
        List<String> on = f.containers().stream().filter(n -> f.networks(n).contains(overlay)).toList();
        if (on.isEmpty() && !f.definitions("networks").containsKey(overlay)) {
            return compose;
        }
        ComposeEdit edit = ComposeEdit.of(compose);
        boolean ok = true;
        for (String n : on) {
            ok &= edit.removeNetwork(n, overlay);
        }
        ok &= edit.removeTopLevelNetwork(overlay);
        if (ok && edit.matchesModel()) {
            return edit.bytes();
        }
        return f.withoutNetwork(overlay).toYaml();
    }
}
