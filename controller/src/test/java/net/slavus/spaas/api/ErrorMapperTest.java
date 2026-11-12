package net.slavus.spaas.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) r.getEntity();
        assertEquals("Greška na kontroleru: U repou nedostaje cluster.yml", body.get("error"));
        assertTrue(body.get("errorId").matches("[0-9a-f]{1,10}"), body.toString());
    }

    @Test
    void unexpectedExceptionIs500WithTypeMessageAndErrorId() {
        Response r = new ErrorMapper().unexpected(new NullPointerException("spec.node() je null"));

        assertEquals(500, r.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) r.getEntity();
        assertEquals("Neočekivana greška na kontroleru (NullPointerException): spec.node() je null", body.get("error"));
        assertTrue(body.get("errorId").matches("[0-9a-f]{1,10}"), body.toString());
    }

    @Test
    void webApplicationExceptionKeepsItsOwnResponse() {
        Response r = new ErrorMapper().unexpected(new jakarta.ws.rs.NotFoundException());

        assertEquals(404, r.getStatus());
    }

    @Test
    void rangeInvalidIs400() {
        Response r = new ErrorMapper().rangeInvalid(org.junit.jupiter.api.Assertions.assertThrows(
                net.slavus.spaas.metrics.Range.InvalidException.class,
                () -> net.slavus.spaas.metrics.Range.parse("2h")));

        assertEquals(400, r.getStatus());
        @SuppressWarnings("unchecked")
        Map<String, String> body = (Map<String, String>) r.getEntity();
        assertEquals("RANGE_INVALID", body.get("code"));
        assertTrue(body.get("error").contains("2h"), body.toString());
    }

    @Test
    void serviceBusyIs409() {
        Response r = new ErrorMapper().serviceBusy(
                new net.slavus.spaas.change.ServiceBusyException("alfa", "vraćanje backupa u tijeku"));

        assertEquals(409, r.getStatus());
        assertEquals(Map.of("code", "SERVICE_BUSY",
                "error", "Servis alfa je zauzet (vraćanje backupa u tijeku); pokušaj kad posao završi"), r.getEntity());
    }
}
