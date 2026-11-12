package net.slavus.spaas.rbac;

import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.core.MediaType;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Akcija bez tijela (POST, PUT, DELETE, PATCH bez parametra za tijelo) u klasi s {@code @Consumes(JSON)} mora imati
 * {@code @Consumes(WILDCARD)}: GUI takve zahtjeve šalje bez tijela i bez {@code Content-Type}, a Quarkus REST bi ih
 * inače odbio s 415.
 */
class BodylessActionConsumesTest {

    static final Set<String> WRITES = Set.of("POST", "PUT", "DELETE", "PATCH");

    /** Tipovi koje Quarkus REST ubacuje i bez anotacije (nisu tijelo). */
    static final Set<String> CONTEXT_TYPES = Set.of("io.vertx.core.http.HttpServerRequest",
            "jakarta.ws.rs.container.ContainerRequestContext", "jakarta.ws.rs.core.SecurityContext",
            "jakarta.ws.rs.core.UriInfo", "jakarta.ws.rs.core.HttpHeaders", "io.vertx.ext.web.RoutingContext");

    static boolean hasEntity(Method m) {
        for (Parameter p : m.getParameters()) {
            boolean annotated = Arrays.stream(p.getAnnotations()).map(Annotation::annotationType)
                    .anyMatch(t -> t.getPackageName().startsWith("jakarta.ws.rs")
                            || t.getPackageName().startsWith("org.jboss.resteasy.reactive"));
            if (!annotated && !CONTEXT_TYPES.contains(p.getType().getName())) {
                return true;
            }
        }
        return false;
    }

    static boolean onlyJson(Consumes c) {
        return c != null && Arrays.stream(c.value()).noneMatch(v -> v.equals(MediaType.WILDCARD))
                && Arrays.stream(c.value()).anyMatch(v -> v.startsWith(MediaType.APPLICATION_JSON));
    }

    @Test
    void bodylessWritesAcceptAnyContentType() throws Exception {
        List<String> problems = new ArrayList<>();
        int checked = 0;
        for (EndpointCoverageTest.Endpoint e : EndpointCoverageTest.endpoints()) {
            String http = EndpointCoverageTest.httpMethod(e);
            if (http == null || !WRITES.contains(http) || hasEntity(e.method())) continue;
            checked++;
            Consumes c = EndpointCoverageTest.find(e.type(), e.method(), Consumes.class);
            if (c == null) c = e.type().getAnnotation(Consumes.class);
            if (onlyJson(c)) problems.add(http + " " + e.id());
        }
        assertTrue(checked >= 20, "premalo akcija bez tijela: " + checked);
        assertTrue(problems.isEmpty(), "akcije bez tijela s @Consumes(JSON) (415 bez Content-Typea): " + problems);
    }
}
