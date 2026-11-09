package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.provision.NodeAttention;
import net.slavus.spaas.repo.ServiceName;

/** Popis "treba pažnju" (Nodeovi, Detalj noda). */
@Path("/api/attention")
@Produces(MediaType.APPLICATION_JSON)
public class AttentionResource {

    @Inject
    NodeAttention attention;

    /** Za sve nodeove: {@code {node: [{kind, severity, message}]}}. */
    @GET
    @Path("/nodes")
    public Map<String, List<NodeAttention.Issue>> nodes() {
        return attention.all();
    }

    /**
     * Starost WireGuard handshakea po nodeu u sekundama ({@code {ages: {node: s|null}, error}}), za popis nodeova;
     * isti keš kao pažnja, pa najviše jedno čitanje edgea u 45 s.
     */
    @GET
    @Path("/handshakes")
    public NodeAttention.HandshakeView handshakes() {
        return attention.handshakes();
    }

    @GET
    @Path("/nodes/{name}")
    public List<NodeAttention.Issue> node(@PathParam("name") String name) {
        ServiceName.validate(name);
        return attention.issues(name);
    }
}
