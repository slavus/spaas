package net.slavus.spaas.api;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ValidationException;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;

/** Pretvara domenske iznimke u JSON odgovore s hrvatskim porukama. */
public class ErrorMapper {

    @ServerExceptionMapper
    public Response conflict(ConflictException e) {
        return json(Response.Status.CONFLICT.getStatusCode(), Map.of("currentHead", String.valueOf(e.currentHead()),
                "error", e.getMessage()));
    }

    @ServerExceptionMapper
    public Response validation(ValidationException e) {
        return json(422, Map.of("violations", e.violations()));
    }

    @ServerExceptionMapper
    public Response illegalArgument(IllegalArgumentException e) {
        return json(422, Map.of("error", String.valueOf(e.getMessage())));
    }

    private static Response json(int status, Object body) {
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body).build();
    }
}
