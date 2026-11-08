package net.slavus.spaas.change;

import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/** Provjere koje svaka promjena servisa mora proći prije commita. */
public final class ChangeChecks {

    private ChangeChecks() {}

    /** Pravila koja ComposeValidator ne pokriva jer ovise o repou; vraća node servisa. */
    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state) {
        List<Violation> v = new ArrayList<>();
        if (!svc.equals(spec.name())) {
            v.add(new Violation("NAME_MISMATCH", null,
                    "Ime u app.yml (" + spec.name() + ") ne odgovara servisu " + svc));
        }
        NodeConfig node = spec.node() == null ? null : state.nodes().get(spec.node());
        if (node == null) {
            v.add(new Violation("NODE_NOT_FOUND", null, "Node ne postoji u nodes/: " + spec.node()));
        } else if (node.name().equals(state.cluster().edgeNode()) && !state.cluster().allowServicesOnEdge()) {
            v.add(new Violation("EDGE_SERVICES_DISABLED", null,
                    "Servisi na edge nodeu nisu dopušteni (allowServicesOnEdge: false)"));
        }
        if (node != null && spec.isManaged() && !node.name().equals(state.cluster().edgeNode())) {
            v.add(new Violation("NODE_NOT_EDGE", null,
                    "Usklađeni servisi u ovoj verziji rade samo na edge nodeu."));
        }
        if (spec.domain() != null && spec.expose() == null) {
            v.add(new Violation("EXPOSE_MISSING", null, "Servis s domenom mora imati expose (kontejner i port)"));
        }
        if (spec.domain() != null) {
            state.services().forEach((other, s) -> {
                if (!other.equals(svc) && spec.domain().equalsIgnoreCase(String.valueOf(s.domain()))) {
                    v.add(new Violation("DOMAIN_DUPLICATE", null,
                            "Domenu " + spec.domain() + " već koristi servis " + other));
                }
            });
        }
        if (!v.isEmpty()) {
            throw new ValidationException(v);
        }
        return node;
    }

    /** Baca {@link ValidationException} ako compose krši pravila ili se ne može parsirati. */
    public static void validateCompose(byte[] compose, ServiceSpec spec, ClusterState state, NodeConfig node) {
        List<Violation> violations;
        try {
            violations = ComposeValidator.validate(ComposeFile.parse(compose), spec, state.cluster(), node);
        } catch (RuntimeException e) {
            violations = List.of(new Violation("COMPOSE_INVALID", null, "Compose nije ispravan: " + e.getMessage()));
        }
        if (!violations.isEmpty()) {
            throw new ValidationException(violations);
        }
    }
}
