package net.slavus.spaas.change;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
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
        return preCheck(svc, spec, state, state.services(), Set.of(svc));
    }

    /**
     * Kao {@link #preCheck(String, ServiceSpec, ClusterState)}, uz zadani popis servisa i skup {@code newer}
     * (servisi čiji je app.yml noviji). Dvije strane iste domene: kršenje {@code DOMAIN_DUPLICATE} dobiva samo
     * noviji servis; ako se ne može odrediti koji je noviji (oba ili nijedan u {@code newer}), dobiju ga oba.
     */
    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state,
            Map<String, ServiceSpec> services, Set<String> newer) {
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
            services.forEach((other, s) -> {
                if (other.equals(svc) || !spec.domain().equalsIgnoreCase(String.valueOf(s.domain()))) {
                    return;
                }
                boolean olderThanOther = !newer.contains(svc) && newer.contains(other);
                if (!olderThanOther) {
                    boolean ambiguous = newer.contains(svc) == newer.contains(other);
                    v.add(new Violation("DOMAIN_DUPLICATE", null, "Domenu " + spec.domain() + " već koristi servis "
                            + other + (ambiguous ? " (nije moguće odrediti koji je noviji, oba su izostavljena)" : "")));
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

    /** Poruka kršenja pravila (preCheck i compose pravila) ili null kad je servis potpuno ispravan. */
    public static String violations(String svc, ServiceSpec spec, byte[] compose, ClusterState state,
            Map<String, ServiceSpec> services, Set<String> newer) {
        try {
            NodeConfig node = preCheck(svc, spec, state, services, newer);
            validateCompose(compose, spec, state, node);
            return null;
        } catch (ValidationException e) {
            return e.getMessage();
        }
    }

    /**
     * Servisi koji smiju ući u Caddyfile: upravljani i potpuno ispravni. Neispravan servis ne ulazi u rute (da
     * ruta ne treperi), a razlog se upisuje u {@code excluded}. {@code composeOf} daje compose servisa.
     */
    public static List<ServiceSpec> renderable(ClusterState state, Map<String, ServiceSpec> services,
            Function<String, byte[]> composeOf, Set<String> newer, Map<String, String> excluded) {
        List<ServiceSpec> valid = new ArrayList<>();
        new TreeMap<>(services).forEach((svc, spec) -> {
            if (!spec.isManaged()) {
                return; // preuzeti servis nema compose.yml i ne ulazi u Caddyfile
            }
            byte[] compose = composeOf.apply(svc);
            String err = compose == null ? "nedostaje compose.yml"
                    : violations(svc, spec, compose, state, services, newer);
            if (err == null) {
                valid.add(spec);
            } else {
                excluded.put(svc, err);
            }
        });
        return valid;
    }
}
