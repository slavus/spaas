package net.slavus.spaas.setup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.core.HttpHeaders;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Način postavljanja prima samo veze s localhosta ili Dockerova gatewaya (SSH tunel na 127.0.0.1:8080), a ograničenje
 * pogrešnih tokena vrijedi po adresi (security L4).
 */
class SetupGuardTest {

    static final String GATEWAY = "172.18.0.1";
    SetupResource resource;

    @BeforeEach
    void setUp() {
        resource = new SetupResource();
        resource.state = Mockito.mock(SetupState.class);
        Mockito.when(resource.state.required()).thenReturn(true);
        Mockito.when(resource.state.tokenMatches("dobar")).thenReturn(true);
        resource.gateways = () -> Set.of(GATEWAY);
    }

    static HttpHeaders token(String t) {
        HttpHeaders h = Mockito.mock(HttpHeaders.class);
        Mockito.when(h.getHeaderString(SetupResource.HEADER)).thenReturn(t);
        return h;
    }

    static int status(Optional<jakarta.ws.rs.core.Response> r) {
        return r.map(jakarta.ws.rs.core.Response::getStatus).orElse(200);
    }

    @Test
    void onlyLoopbackOrDockerGateway() {
        assertEquals(200, status(resource.guard(token("dobar"), "127.0.0.1")));
        assertEquals(200, status(resource.guard(token("dobar"), "::1")));
        assertEquals(200, status(resource.guard(token("dobar"), GATEWAY)));
        // port kontrolera objavljen javno: ispravan token ne pomaže
        assertEquals(404, status(resource.guard(token("dobar"), "203.0.113.9")));
        assertEquals(404, status(resource.guard(token("dobar"), "172.18.0.5")));
        assertEquals(404, status(resource.guard(token("dobar"), null)));
    }

    @Test
    void wrongTokensLimitedPerAddress() {
        for (int i = 0; i < SetupResource.MAX_PER_MINUTE; i++) {
            assertEquals(401, status(resource.guard(token("kriv"), GATEWAY)));
        }
        assertEquals(429, status(resource.guard(token("dobar"), GATEWAY)));
        // druga adresa (npr. lokalno na hostu) nije zaključana
        assertEquals(200, status(resource.guard(token("dobar"), "127.0.0.1")));
        assertTrue(resource.guard(token("kriv"), "127.0.0.1").isPresent());
    }
}
