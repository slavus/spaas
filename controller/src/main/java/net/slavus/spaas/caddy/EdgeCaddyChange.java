package net.slavus.spaas.caddy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.routes.ExternalRoute;
import org.jboss.logging.Logger;

/**
 * Zajednički koraci izmjene Caddyfilea iz GUI-ja (vanjske rute, ručni dio i {@code caddy/conf/*}): sinkronizacija
 * repoa, iscrtavanje iz stanja repoa, plan vatrozida edgea za skup L4 portova i primjena Caddyja pa vatrozida koji
 * čeka. Sve metode zovi unutar {@link net.slavus.spaas.change.RepoLock}.
 */
public final class EdgeCaddyChange {

    private static final Logger LOG = Logger.getLogger(EdgeCaddyChange.class);

    /**
     * Iscrtani Caddyfile sa servisima i rutama koji su u njemu (vlasnici domena nakon primjene) i L4 slušateljima
     * ({@link L4ListenerGuard}).
     */
    public record Rendered(byte[] caddyfile, List<ServiceSpec> routable, List<ExternalRoute> routes,
            L4ListenerGuard.Snapshot l4) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final CaddyApplier caddy;
    /** Javni ključ kontrolera za skriptu edgea (vatrozid L4 portova). */
    private final Supplier<String> controlKey;

    public EdgeCaddyChange(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            CaddyApplier caddy, Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.applyState = applyState;
        this.caddy = caddy;
        this.controlKey = controlKey;
    }

    /** Fetch i fast-forward; razišla grana se vraća na remote (kao {@link ChangeService}). Vraća HEAD. */
    public String sync(String author) {
        SyncResult s = git.fetchAndFastForward();
        if (s.diverged()) {
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(author, ChangeService.AUDIT_DISCARDED, reset.oldHead());
        }
        return git.head();
    }

    /**
     * Caddyfile za stanje {@code state} uz ručni dio iz {@code existing} (isto kao spremanje servisa); razlozi
     * izostavljenih vanjskih ruta idu u {@code excludedRoutes} ({@link ChangeChecks#renderableRoutes}).
     *
     * @throws net.slavus.spaas.change.ValidationException {@code CADDYFILE_MANUAL_INVALID}: ručni dio se ne može
     *     raščlaniti (iscrtavanje bi izostavilo sve vanjske rute)
     */
    public Rendered render(ClusterState state, byte[] existing, Map<String, String> excludedRoutes) {
        return render(state, existing, excludedRoutes, applyState.domainOwners());
    }

    /**
     * Kao {@link #render(ClusterState, byte[], Map)} uz zadane vlasnike domena ({@link ApplyState#domainOwners()}), bez
     * gita i brava (provjera drifta Caddyja iscrtava izvan RepoLocka iz snimke stanja).
     */
    public static Rendered render(ClusterState state, byte[] existing, Map<String, String> excludedRoutes,
            Map<String, String> owners) {
        ChangeChecks.requireManualParsable(existing);
        Map<String, String> excluded = new HashMap<>();
        List<ServiceSpec> routable = ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(owners, Set.of()), excluded, existing);
        List<ExternalRoute> routes = ChangeChecks.renderableRoutes(state, routable, existing, owners, excludedRoutes);
        excluded.putAll(excludedRoutes);
        return new Rendered(CaddyfileRenderer.render(state.cluster(), routable, routes, state.nodes(), existing,
                state::compose),
                routable, routes, L4ListenerGuard.of(state, routable, routes, existing, excluded));
    }

    /**
     * {@link L4ListenerGuard}: L4 slušatelj koji je u Caddyfileu repoa ({@code before}, {@code gitCaddyfile}), a nije
     * u {@code after}, odbija spremanje (422 {@value L4ListenerGuard#CODE}) osim kad mu je vlasnik u {@code edited}.
     */
    public void guardListeners(ClusterState before, byte[] gitCaddyfile, Rendered after, Set<String> edited) {
        L4ListenerGuard.check(L4ListenerGuard.current(before, gitCaddyfile, applyState.domainOwners()), after.l4(),
                edited);
    }

    /**
     * Vatrozid edgea za novi skup L4 portova ({@link EdgeFirewall#plan}, prema Caddyfileu iz gita) u {@code writes};
     * napomena (odgođen vatrozid) i najava rekreacije Caddyja idu u {@code warnings}.
     */
    public EdgeFirewall.Plan firewall(ClusterState next, byte[] caddyfile, Map<String, byte[]> writes,
            List<String> warnings) {
        byte[] old = git.read(RepoPaths.caddyfile(next.cluster())).orElse(null);
        EdgeFirewall.Plan fw = EdgeFirewall.plan(git, next, old, caddyfile,
                () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
        if (!fw.added().isEmpty() || !fw.removed().isEmpty()) {
            warnings.add("Skup L4 portova Caddyja se mijenja (" + (fw.added().isEmpty() ? ""
                    : "+" + String.join(", +", fw.added())) + (fw.added().isEmpty() || fw.removed().isEmpty() ? ""
                    : ", ") + (fw.removed().isEmpty() ? "" : "-" + String.join(", -", fw.removed()))
                    + "): Caddy se rekreira, pa je HTTP kratko nedostupan");
        }
        if (fw.note() != null) warnings.add(fw.note());
        return fw;
    }

    /**
     * Caddy ({@code conf}: datoteke {@code caddy/conf/*}) pa, nakon uspjeha, vatrozid edgea koji čeka
     * ({@link EdgeFirewall#applyPending}, skripta iz gita); null kad je oboje primijenjeno. Neuspio Caddy ostaje na
     * čekanju (watcher ponavlja), a vatrozid čeka Caddy.
     */
    public String apply(ClusterState state, Rendered r, Map<String, byte[]> conf, EdgeFirewall.Plan fw) {
        return apply(state, r, conf, fw, false);
    }

    /**
     * Kao {@link #apply(ClusterState, Rendered, Map, EdgeFirewall.Plan)}; {@code l4Required}: spremanje je L4 ruta, pa
     * Caddy bez L4 modula ({@link CaddyApplier#IMAGE_OUTDATED}: HTTP primijenjen, L4 nije) vraća tu napomenu kao
     * grešku primjene. Inače je napomena samo pažnja edgea.
     */
    public String apply(ClusterState state, Rendered r, Map<String, byte[]> conf, EdgeFirewall.Plan fw,
            boolean l4Required) {
        if (fw.changed()) applyState.setEdgeFirewallPending(true);
        String[] notice = {null};
        String err = applyCaddy(state, r, conf, notice);
        if (err != null) {
            return applyState.edgeFirewallPending() ? err + "; vatrozid gatewaya čeka primjenu nakon Caddyja" : err;
        }
        // korisnikov Caddy: napomena je upravo izostavljena domena
        String skipped = l4Required || state.cluster().externalCaddy() ? notice[0] : null;
        if (!applyState.edgeFirewallPending()) return skipped;
        String edgeName = state.cluster().edgeNode();
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            String fwErr = EdgeFirewall.applyPending(git, ex, edgeName);
            if (fwErr == null) applyState.setEdgeFirewallPending(false);
            return fwErr == null ? skipped : fwErr;
        } catch (RuntimeException e) {
            return "Vatrozid gatewaya nije primijenjen: " + e.getMessage();
        }
    }

    /**
     * Samo Caddy, bez vatrozida (pozivatelj ga primjenjuje nakon brava, {@link EdgeFirewall#applyPendingHeld}). Null kad
     * je primijenjen (vlasnici domena ažurirani, oznaka čekanja vatrozida obrisana), inače greška, a Caddy ostaje na
     * čekanju. Napomena primjene ({@link CaddyApplier#IMAGE_OUTDATED}) ide u {@code notice[0]}.
     */
    public String applyCaddy(ClusterState state, Rendered r, Map<String, byte[]> conf, String[] notice) {
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null) {
            applyState.setCaddyPending(true);
            return "Gateway ne postoji u nodes/: " + state.cluster().edgeNode();
        }
        DeployResult d;
        try (NodeExecutor ex = executors.forNode(edge.name())) {
            d = caddy.apply(ex, edge.name(), edge.basePath(), state.cluster().caddyTarget(), r.caddyfile(), conf, true);
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        if (!d.ok()) {
            applyState.setCaddyPending(true);
            return d.error();
        }
        applyState.caddyApplied(ChangeChecks.routeOwners(r.routable(), r.routes()));
        applyState.setCaddyAppliedSha(d.applied());
        if (!d.error().isEmpty()) notice[0] = d.error();
        return null;
    }
}
