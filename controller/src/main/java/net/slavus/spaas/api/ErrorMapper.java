package net.slavus.spaas.api;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** Pretvara domenske iznimke u JSON odgovore s hrvatskim porukama. */
public class ErrorMapper {

    private static final Logger LOG = Logger.getLogger(ErrorMapper.class);

    @ServerExceptionMapper
    public Response conflict(ConflictException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("currentHead", String.valueOf(e.currentHead()),
                "error", e.getMessage()));
    }

    /** Servis je zauzet dugotrajnim poslom (vraćanje backupa): 409 {@code {code: SERVICE_BUSY, error}}. */
    @ServerExceptionMapper
    public Response serviceBusy(ServiceBusyException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("code", "SERVICE_BUSY", "error", e.getMessage()));
    }

    @ServerExceptionMapper
    public Response validation(ValidationException e) {
        return json(422, Map.of("violations", e.violations()));
    }

    @ServerExceptionMapper
    public Response illegalArgument(IllegalArgumentException e) {
        return json(422, Map.of("error", String.valueOf(e.getMessage())));
    }

    @ServerExceptionMapper
    public Response notFound(ServiceNotFoundException e) {
        return json(Response.Status.NOT_FOUND.getStatusCode(), Map.of("error", e.getMessage()));
    }

    /** Neočekivano stanje (repo, node, git): 500 s porukom umjesto generičke stranice greške. */
    @ServerExceptionMapper
    public Response illegalState(IllegalStateException e) {
        LOG.error("Greška na kontroleru", e);
        return json(500, Map.of("error", "Greška na kontroleru: " + e.getMessage()));
    }

    private static Response json(int status, Object body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build();
    }
}
