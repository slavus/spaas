package net.slavus.spaas.caddy;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import org.jboss.logging.Logger;

/**
 * Domene korisnikova Caddyfilea ({@link EdgeCaddyState#userDomains}): čitaju se s gatewaya ({@code caddy adapt}) prije
 * RepoLocka, a pamte se samo u memoriji. Nedostupan gateway ostavlja zadnje poznate i ne sprječava spremanje.
 */
public final class ExternalCaddyDomains {

    private static final Logger LOG = Logger.getLogger(ExternalCaddyDomains.class);

    private ExternalCaddyDomains() {}

    /**
     * Čita domene; vraća domene spaasovih stranica koje su sada na disku. {@code root}: ključ brave primjene. Primjena
     * koja je u međuvremenu promijenila datoteke poništava čitanje (vlastita nova domena izgledala bi kao korisnikova):
     * prijašnje domene ostaju, a rezultat je null.
     */
    static List<String> refresh(NodeExecutor ex, String root, CaddyTarget t) {
        long generation = EdgeCaddyState.generation();
        if (EdgeCaddyState.busy(root)) return null;
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, t.container());
        ExternalCaddyApplier.directory(f, null);
        List<String> own = SpaasDir.read(ex, f.confHostDir(), ExternalCaddyApplier.SITES)
                .map(CaddyfileRenderer::siteDomains).orElse(List.of());
        Set<String> user = new TreeSet<>();
        try {
            user.addAll(ExternalCaddy.adapt(ex, f).hosts());
            user.removeAll(own);
        } catch (ExternalCaddyException e) {
            // korisnik je dodao stranicu koju spaas već poslužuje: ostale domene se tada ne vide
            if (e.ambiguousDomain() == null) throw e;
            user.addAll(EdgeCaddyState.userDomains());
            user.add(e.ambiguousDomain());
        }
        if (EdgeCaddyState.busy(root) || EdgeCaddyState.generation() != generation) return null;
        EdgeCaddyState.setUserDomains(user);
        return own;
    }

    /**
     * Osvježava domene kad je način {@code external}; nikad ne baca, a pod RepoLockom ne radi ništa. Kad se skup spaasovih
     * domena koje drži korisnik promijenio, ili (jednom nakon pokretanja kontrolera) na disku nedostaje stranica koju
     * korisnik više nema, Caddy ide na čekanje u {@code applyState}: tako ga primijeni watcher i kad pozivatelj odustane
     * od svoje promjene.
     */
    public static void refresh(GitStore git, NodeExecutors executors, ApplyState applyState) {
        if (git == null || RepoLock.heldByCurrentThread()) return;
        try {
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
            if (!state.cluster().externalCaddy() || edge == null) return;
            CaddyTarget target = state.cluster().caddyTarget();
            Set<String> wanted = wanted(state);
            boolean first = !EdgeCaddyState.userDomainsKnown();
            Set<String> before = held(wanted);
            List<String> own;
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                own = refresh(ex, edge.basePath() + "/" + target.dir(), target);
            }
            if (own == null) return;
            Set<String> after = held(wanted);
            Set<String> missing = new HashSet<>(wanted);
            missing.removeAll(own);
            missing.removeAll(after);
            if (first ? !missing.isEmpty() || own.stream().anyMatch(after::contains) : !before.equals(after)) {
                applyState.setCaddyPending(true);
            }
        } catch (RuntimeException e) {
            LOG.infof("Domene korisnikova Caddyja nisu pročitane: %s", e.getMessage());
        }
    }

    /** Domene koje bi spaas posluživao da ih korisnik nema. */
    static Set<String> wanted(ClusterState state) {
        Set<String> out = new HashSet<>();
        out.add(("spaas." + state.cluster().baseDomain()).toLowerCase(Locale.ROOT));
        state.services().values().stream().filter(s -> s.isRouted() && s.domain() != null)
                .forEach(s -> out.add(s.domain().toLowerCase(Locale.ROOT)));
        state.routes().values().stream().filter(r -> r.domain() != null)
                .forEach(r -> out.add(r.domain().toLowerCase(Locale.ROOT)));
        return out;
    }

    private static Set<String> held(Set<String> wanted) {
        Set<String> out = new HashSet<>(wanted);
        out.retainAll(EdgeCaddyState.userDomains());
        return out;
    }
}
