package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.attention.AttentionFeed;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.ServiceName;

/** Popis "treba pažnju" (Nodeovi, Detalj noda). */
@Path("/api/attention")
@Produces(MediaType.APPLICATION_JSON)
public class AttentionResource {

    @Inject
    NodeAttention attention;

    @Inject
    AttentionFeed feed;

    @Inject
    Access access;

    /**
     * Jedan popis „treba pažnju“ (drift, primjena, servisi, nodeovi, klaster, nadogradnje), filtriran po stavci prema
     * pravima (u načinu „prikaži kao“ po pravima gledanog korisnika).
     */
    @AnyUser
    @GET
    public List<AttentionItem> all() {
        return feed.visible(access);
    }

    /** Za sve nodeove: {@code {node: [{kind, severity, message}]}}. */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/nodes")
    public Map<String, List<NodeAttention.Issue>> nodes() {
        // certifikat domene skrivenog servisa ili ručne stranice Caddyja nije za svakog s node.view
        return feed.visibleNodeIssues(attention.all(), access);
    }

    /**
     * Starost WireGuard handshakea po nodeu u sekundama ({@code {ages: {node: s|null}, error}}), za popis nodeova;
     * isti keš kao pažnja, pa najviše jedno čitanje edgea u 45 s.
     */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/handshakes")
    public NodeAttention.HandshakeView handshakes() {
        return attention.handshakes();
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/nodes/{name}")
    public List<NodeAttention.Issue> node(@PathParam("name") String name) {
        ServiceName.validate(name);
        return feed.visibleNodeIssues(Map.of(name, attention.issues(name)), access).get(name);
    }
}
