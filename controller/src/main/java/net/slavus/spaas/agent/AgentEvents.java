package net.slavus.spaas.agent;

import net.slavus.spaas.Mappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.node.NodeOps;

/**
 * Događaji kontejnera iz agenta ({@code POST /agent/v1/events}) idu u {@link ContainerStatusCache}, pa popis
 * servisa pokazuje pad ili oporavak kontejnera odmah, ne tek nakon sljedećeg uzorka. Zauzet node ({@link NodeOps}:
 * operacija upravo zaustavlja i pokreće kontejnere) se preskače, kao i kod uzoraka.
 */
@ApplicationScoped
public class AgentEvents {

    private static final ObjectMapper JSON = Mappers.json();
    private static final Set<String> ACTIONS = Set.of("start", "die", "oom");
    private static final String HEALTH = "health_status";
    /** ID kontejnera (heksadecimalno, 12–64 znaka). */
    private static final Pattern ID = Pattern.compile("[0-9a-f]{12,64}");
    /** Najviše događaja po zahtjevu (tijelo je ionako ograničeno na 256 KiB). */
    static final int MAX_EVENTS = 2000;

    private final ContainerStatusCache containers;
    private final NodeOps nodeOps;

    @Inject
    public AgentEvents(ContainerStatusCache containers, NodeOps nodeOps) {
        this.containers = containers;
        this.nodeOps = nodeOps;
    }

    /** Primjena događaja noda, redom. */
    public void accept(String node, List<DockerEvent> events) {
        if (events.isEmpty() || nodeOps.busy(node).isPresent()) return;
        for (DockerEvent e : events) {
            containers.apply(node, e);
        }
    }

    /**
     * JSON redovi ({@code docker events --format '{{json .}}'}): {@code time}, {@code Action},
     * {@code Actor.ID} i {@code Actor.Attributes} ({@code name}, {@code com.docker.compose.project},
     * {@code com.docker.compose.service}). Neispravni redovi i ostale radnje (npr. {@code exec_start}) se preskaču.
     */
    public static List<DockerEvent> parse(byte[] body) {
        List<DockerEvent> out = new ArrayList<>();
        for (String line : new String(body, StandardCharsets.UTF_8).split("\n")) {
            if (out.size() >= MAX_EVENTS) break;
            if (line.isBlank()) continue;
            DockerEvent e = parseLine(line);
            if (e != null) out.add(e);
        }
        return out;
    }

    static DockerEvent parseLine(String line) {
        JsonNode n;
        try {
            n = JSON.readTree(line);
        } catch (tools.jackson.core.JacksonException e) {
            return null;
        }
        if (n == null || !n.isObject()) return null;
        String action = n.path("Action").asText("");
        String health = null;
        if (action.startsWith(HEALTH + ":")) {
            health = action.substring(HEALTH.length() + 1).strip();
            action = HEALTH;
            if (health.isEmpty()) return null;
        } else if (!ACTIONS.contains(action)) {
            return null;
        }
        String id = n.path("Actor").path("ID").asText("");
        if (!ID.matcher(id).matches()) return null;
        JsonNode attrs = n.path("Actor").path("Attributes");
        long ts = n.path("time").asLong(0);
        return new DockerEvent(ts, action, id, text(attrs, "name"), text(attrs, "com.docker.compose.project"),
                text(attrs, "com.docker.compose.service"), health);
    }

    private static String text(JsonNode attrs, String key) {
        JsonNode v = attrs.get(key);
        if (v == null || !v.isTextual() || v.asString("").isEmpty()) return null;
        return v.asString("");
    }
}
