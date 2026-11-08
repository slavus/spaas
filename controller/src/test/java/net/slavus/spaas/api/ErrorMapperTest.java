package net.slavus.spaas.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ErrorMapperTest {

    @Test
    void illegalStateIs500WithCroatianError() {
        Response r = new ErrorMapper().illegalState(new IllegalStateException("U repou nedostaje cluster.yml"));

        assertEquals(500, r.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, r.getMediaType());
        assertEquals(Map.of("error", "Greška na kontroleru: U repou nedostaje cluster.yml"), r.getEntity());
    }
}
