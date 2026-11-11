package net.slavus.spaas.rbac;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;

/**
 * Samo u testovima: endpoint namjerno bez {@link Requires}/{@link AnyUser}/{@link Public} i bez unosa u
 * {@link EndpointPolicies}; filtar ga mora odbiti (403 {@code NO_POLICY}), čak i za admina.
 */
@Path("/api/test-no-policy")
public class NoPolicyTestResource {

    @GET
    public String get() {
        return "ne smije se vidjeti";
    }
}
