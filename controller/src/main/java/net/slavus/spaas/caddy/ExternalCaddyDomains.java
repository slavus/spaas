package net.slavus.spaas.caddy;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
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

    /** Čita domene; vraća domene spaasovih stranica koje su sada na disku. */
    static List<String> refresh(NodeExecutor ex, CaddyTarget t) {
        ExternalCaddy.Facts f = ExternalCaddy.inspect(ex, t.container());
        String dir = ExternalCaddyApplier.directory(f, null);
        List<String> own = ex.read(dir + "/" + ExternalCaddyApplier.SITES).map(CaddyfileRenderer::siteDomains)
                .orElse(List.of());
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
        EdgeCaddyState.setUserDomains(user);
        return own;
    }

    /** Osvježava domene kad je način {@code external}; nikad ne baca. Pod RepoLockom ne radi ništa. */
    public static void refreshQuietly(GitStore git, NodeExecutors executors) {
        changed(git, executors);
    }

    /**
     * Osvježava domene i vraća treba li Caddy ponovno primijeniti: skup spaasovih domena koje drži korisnik se
     * promijenio, ili (jednom nakon pokretanja kontrolera) na disku nedostaje stranica koju korisnik više nema.
     */
    public static boolean changed(GitStore git, NodeExecutors executors) {
        if (git == null || RepoLock.heldByCurrentThread()) return false;
        try {
            ClusterState state = RepoLock.run(() -> ClusterState.load(git));
            NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
            if (!state.cluster().externalCaddy() || edge == null) return false;
            Set<String> wanted = wanted(state);
            boolean first = !EdgeCaddyState.userDomainsKnown();
            Set<String> before = held(wanted);
            List<String> own;
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                own = refresh(ex, state.cluster().caddyTarget());
            }
            Set<String> after = held(wanted);
            if (!first) return !before.equals(after);
            Set<String> missing = new HashSet<>(wanted);
            missing.removeAll(own);
            missing.removeAll(after);
            return !missing.isEmpty() || own.stream().anyMatch(after::contains);
        } catch (RuntimeException e) {
            LOG.infof("Domene korisnikova Caddyja nisu pročitane: %s", e.getMessage());
            return false;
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
