package net.slavus.spaas.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.Arc;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import net.slavus.spaas.api.dto.SaveRequest;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;

/**
 * Servis za QuarkusTestove s tijelom spremanja ({@code PUT /api/services/{n}}): {@code PUT} na nepostojeći servis
 * se odbija ({@code USE_POST_SERVICES}), pa ga testovi stvaraju istim {@link ChangeService} na kontroleru, kao
 * {@code admin}, bez HTTP-a. Primjena ({@code apply}) radi kao u spremanju.
 */
public final class TestServices {

    private TestServices() {}

    public static ChangeResult create(String json) {
        try {
            ObjectMapper om = Arc.container().instance(ObjectMapper.class).get();
            SaveRequest r = om.readValue(json, SaveRequest.class);
            ChangeService changes = Arc.container().instance(ChangeService.class).get();
            ChangeResult res = changes.save(new ChangeRequest(r.spec().name(),
                    r.compose().getBytes(StandardCharsets.UTF_8), r.spec(), r.env(), r.message(), r.apply(),
                    r.expectedHead(), "admin", false, false, r.envFooter()));
            if (r.apply()) {
                Arc.container().instance(ApplyStatus.class).get().record(r.spec().name(), res.applied());
            }
            return res;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public static ChangeResult create(Map<String, ?> body) {
        try {
            return create(Arc.container().instance(ObjectMapper.class).get().writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
