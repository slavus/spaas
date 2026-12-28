package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.caddy.CaddyImageUpgrade;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeChecks;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.routes.ExternalRouteService;
import net.slavus.spaas.wg.ExternalPeer;

/**
 * Stranica „Rute“: vanjske rute kroz Caddy ({@code /api/routes}) i WireGuard peerovi izvan klastera
 * ({@code /api/wg/external}). Pisanja idu kroz {@link ExternalRouteService}; javni ključ peera dolazi iz preglednika,
 * privatni nikad.
 */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class RouteResource {

    @Inject
    GitStore git;

    @Inject
    ExternalRouteService routes;

    @Inject
    ApplyState applyState;

    @Inject
    NodeAttention attention;

    @Inject
    CaddyImageUpgrade caddyImage;

    /**
     * {@code basicAuthUser}: korisnik basic autha (hash se ne šalje). {@code snippet}: blok u Caddyfileu,
     * {@code excluded}: zašto ruta nije u Caddyfileu (null kad jest).
     */
    public record RouteView(String name, String domain, String upstream, boolean tlsSkipVerify, String via,
            String peer, Map<String, String> headers, String basicAuthUser, boolean allowPrivate, String snippet,
            String excluded, String resolved, String kind, Integer listen, String tls, String sni) {}

    /** {@code handshakeAge}: sekunde od zadnjeg handshakea s edgeom, null kad ga nema; {@code usedBy}: rute. */
    public record PeerView(String name, String publicKey, String ip, List<String> subnets, String endpoint,
            Integer keepalive, Long handshakeAge, List<String> usedBy, boolean allowPublic) {}

    /** L4 slušatelj na edgeu: {@code key} {@code 636/tcp}, vlasnik {@code route:<ime>} ili {@code <servis>/<i>}. */
    public record L4View(String key, String owner, String tls, String sni) {}

    /**
     * {@code handshakeError}: edge se nije mogao pročitati (starosti handshakea tada nema). {@code l4}: L4 slušatelji
     * u Caddyfileu (rute i servisi), {@code caddyImage}: image Caddyja na edgeu, {@code edgeFirewallPolicy}: politika
     * vatrozida edgea ({@code deny|allow|deferred}), {@code l4Excluded}: servis → zašto njegovi L4 zapisi (ili dio
     * njih) nisu u Caddyfileu (L4 rute imaju razlog u {@link RouteView#excluded}).
     */
    public record Overview(String head, String baseDomain, String edgeNode, List<RouteView> routes,
            List<PeerView> peers, String handshakeError, List<L4View> l4, CaddyImageUpgrade.Status caddyImage,
            String edgeFirewallPolicy, Map<String, String> l4Excluded,
            boolean externalCaddy) {}

    /** Odgovor na pokretanje posla. */
    public record JobStarted(String jobId) {}

    public record DeleteRequest(String expectedHead) {}

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/routes")
    public Overview overview() {
        // pod RepoLockom samo čitanje snimke; provjere servisa i ruta rade na nepromjenjivoj snimci izvan brave
        record Snapshot(String head, ClusterState state, byte[] caddyfile) {}
        Snapshot s = RepoLock.run(() -> {
            ClusterState st = ClusterState.load(git);
            return new Snapshot(git.head(), st, git.read(RepoPaths.caddyfile(st.cluster())).orElse(null));
        });
        ClusterState state = s.state();
        Map<String, String> owners = applyState.domainOwners();
        Map<String, String> excluded = new TreeMap<>();
        List<ServiceSpec> routable = ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(owners, java.util.Set.of()), new HashMap<>(), s.caddyfile());
        List<ExternalRoute> renderable = ChangeChecks.renderableRoutes(state, routable, s.caddyfile(), owners,
                excluded);
        Map<String, String> l4Services = new TreeMap<>();
        ChangeChecks.l4Excluded(state, routable, renderable, s.caddyfile()).forEach((k, v) -> {
            if (k.startsWith(ChangeChecks.ROUTE_OWNER)) excluded.merge(k, v, (a, b) -> a + "; " + b);
            else l4Services.put(k, v);
        });
        List<L4View> l4 = ChangeChecks.l4Listeners(state, routable, renderable, s.caddyfile()).stream()
                .map(l -> new L4View(l.key(), l.owner(), l.tls(), l.sni())).toList();
        List<RouteView> rv = state.routes().values().stream()
                .map(r -> view(state, r, excluded.get(ChangeChecks.ROUTE_OWNER + r.name()))).toList();
        Map<String, String> keys = new LinkedHashMap<>();
        state.externalPeers().values().forEach(p -> {
            if (p.publicKey() != null) keys.put(p.name(), p.publicKey());
        });
        NodeAttention.HandshakeView hs = attention.externalHandshakes(keys);
        List<PeerView> pv = state.externalPeers().values().stream()
                .map(p -> view(state, p, hs.ages().get(p.name()))).toList();
        net.slavus.spaas.repo.NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        return new Overview(s.head(), state.cluster().baseDomain(), state.cluster().edgeNode(), rv, pv, hs.error(), l4,
                caddyImage.status(), edge == null ? null : edge.effectiveFirewallPolicy(), l4Services,
                state.cluster().externalCaddy());
    }

    /** Posao nadogradnje Caddyja na edgeu ({@link CaddyImageUpgrade}); 409 NODE_BUSY dok edge radi drugo. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/routes/caddy-image")
    public JobStarted upgradeCaddy(@Context ContainerRequestContext ctx) {
        return new JobStarted(caddyImage.start(author(ctx)));
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/routes/{name}")
    public RouteView route(@PathParam("name") String name) {
        ServiceName.validate(name);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ExternalRoute r = state.routes().get(name);
        if (r == null) throw new NotFoundException("Ruta ne postoji: " + name);
        return view(state, r, null);
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/routes/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved saveRoute(@PathParam("name") String name,
            ExternalRouteService.RouteRequest req, @Context ContainerRequestContext ctx) {
        return routes.save(name, req, author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/routes/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved deleteRoute(@PathParam("name") String name, DeleteRequest req,
            @Context ContainerRequestContext ctx) {
        return routes.delete(name, req == null ? null : req.expectedHead(), author(ctx));
    }

    /** Doseg upstreama s edgea (curl, 5 s): samo HTTP kod ili vrsta greške. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/routes/{name}/probe")
    public ExternalRouteService.Probe probe(@PathParam("name") String name) {
        return routes.probe(name);
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/wg/external")
    public List<PeerView> peers() {
        return overview().peers();
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/wg/external/{name}")
    public PeerView peer(@PathParam("name") String name) {
        ServiceName.validate(name);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ExternalPeer p = state.externalPeers().get(name);
        if (p == null) throw new NotFoundException("Vanjski peer ne postoji: " + name);
        NodeAttention.HandshakeView hs = p.publicKey() == null ? new NodeAttention.HandshakeView(Map.of(), null)
                : attention.externalHandshakes(Map.of(name, p.publicKey()));
        return view(state, p, hs.ages().get(name));
    }

    /** Samo javni ključ; odgovor nosi javni ključ i adresu edgea za {@code wg0.conf} koji slaže preglednik. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/wg/external/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.PeerSaved savePeer(@PathParam("name") String name,
            ExternalRouteService.PeerRequest req, @Context ContainerRequestContext ctx) {
        return routes.savePeer(name, req, author(ctx));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/wg/external/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public ExternalRouteService.Saved deletePeer(@PathParam("name") String name, DeleteRequest req,
            @Context ContainerRequestContext ctx) {
        return routes.deletePeer(name, req == null ? null : req.expectedHead(), author(ctx));
    }

    private static RouteView view(ClusterState state, ExternalRoute r, String excluded) {
        return new RouteView(r.name(), r.domain(), r.upstream(), r.tlsSkipVerify(),
                r.via() == null ? null : r.via().yamlValue(), r.peer(), r.headers(),
                r.basicAuth() == null ? null : r.basicAuth().user(), r.allowPrivate(),
                CaddyfileRenderer.routeSnippet(state.cluster(), r), excluded, r.resolved(), r.kind(), r.listen(),
                r.tls(), r.sni());
    }

    private static PeerView view(ClusterState state, ExternalPeer p, Long age) {
        List<String> usedBy = state.routes().values().stream()
                .filter(r -> r.via() == ExternalRoute.Via.WG && p.name().equals(r.peer()))
                .map(ExternalRoute::name).sorted().toList();
        return new PeerView(p.name(), p.publicKey(), p.ip(), p.subnets(), p.endpoint(), p.keepalive(), age, usedBy,
                p.publicAllowed());
    }

    private static String author(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
