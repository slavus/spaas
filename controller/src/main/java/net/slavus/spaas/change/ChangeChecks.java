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
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/** Provjere koje svaka promjena servisa mora proći prije commita. */
public final class ChangeChecks {

    private ChangeChecks() {}

    /** Pravila koja ComposeValidator ne pokriva jer ovise o repou; vraća node servisa. */
    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state) {
        return preCheck(svc, spec, state, state.services(), new DomainOwnership(Map.of(), Set.of(svc)));
    }

    /**
     * Vlasništvo domena kad dva servisa traže istu: {@code recorded} je domena (mala slova) → servis koji je zadnji
     * uspješno primijenio njezinu rutu, a {@code changed} su servisi koji se upravo spremaju ili su u promijenjenim
     * putanjama. Bez zabilježenog vlasnika domenu zadržava servis koji se ne mijenja; ako je i to neodređeno,
     * vlasnik je abecedno prvi, a poruka imenuje oba.
     */
    public record DomainOwnership(Map<String, String> recorded, Set<String> changed) {}

    private record Owner(String service, boolean ambiguous) {}

    private static Owner ownerOf(String domain, List<String> contenders, DomainOwnership o) {
        String rec = o.recorded().get(domain.toLowerCase(java.util.Locale.ROOT));
        if (rec != null && contenders.contains(rec)) {
            return new Owner(rec, false);
        }
        List<String> stable = contenders.stream().filter(c -> !o.changed().contains(c)).toList();
        List<String> pool = stable.isEmpty() ? contenders : stable;
        if (pool.size() == 1) {
            return new Owner(pool.get(0), false);
        }
        return new Owner(pool.stream().sorted().findFirst().orElseThrow(), true);
    }

    /** Domena nema dva vlasnika: poruka za servis koji je ne smije koristiti, ili null. */
    private static String duplicateDomain(String svc, ServiceSpec spec, Map<String, ServiceSpec> services,
            DomainOwnership ownership) {
        List<String> contenders = new ArrayList<>(List.of(svc));
        services.forEach((other, s) -> {
            if (!other.equals(svc) && spec.domain().equalsIgnoreCase(String.valueOf(s.domain()))) {
                contenders.add(other);
            }
        });
        if (contenders.size() == 1) {
            return null;
        }
        Owner owner = ownerOf(spec.domain(), contenders, ownership);
        if (owner.service().equals(svc)) {
            return null;
        }
        return "Domenu " + spec.domain() + " već koristi servis " + owner.service()
                + (owner.ambiguous() ? " (vlasnik nije utvrđen: " + String.join(", ", contenders.stream().sorted().toList())
                        + " traže istu domenu, ruta ide abecedno prvom)" : "");
    }

    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state,
            Map<String, ServiceSpec> services, DomainOwnership ownership) {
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
        if (node != null && spec.isManaged() && node.provisioning() != null) {
            v.add(new Violation("NODE_PROVISIONING", null, NodeConfig.PROVISIONING_RUNNING.equals(node.provisioning())
                    ? "Node " + node.name() + " je još u pripremi; servis se može smjestiti kad priprema završi."
                    : "Priprema noda " + node.name() + " nije uspjela (korak " + node.provisioningStep() + "); nastavi"
                            + " pripremu prije smještaja servisa."));
        }
        if (node != null && spec.domain() != null && ComposeValidator.isRemoteWg(state.cluster(), node)
                && (node.wgIp() == null || node.wgIp().isBlank())) {
            v.add(new Violation("NODE_NO_WG", null, "Node " + node.name() + " nema WireGuard adresu (wgIp), pa Caddy"
                    + " na edge nodeu ne može doći do servisa. Najprije pripremi WireGuard na nodeu."));
        }
        if (node != null && spec.isManaged() && state.cluster().network() == ClusterConfig.Network.SWARM
                && !node.name().equals(state.cluster().edgeNode())) {
            v.add(new Violation("NODE_NOT_EDGE_SWARM", null, "U Swarm načinu upravljani servisi zasad rade samo na"
                    + " edge nodeu (" + state.cluster().edgeNode() + ")."));
        }
        if (node != null && spec.hostPort() != null && ComposeValidator.isRemoteWg(state.cluster(), node)) {
            List<String> same = services.entrySet().stream()
                    .filter(e -> !e.getKey().equals(svc) && node.name().equals(e.getValue().node())
                            && spec.hostPort().equals(e.getValue().hostPort()))
                    .map(Map.Entry::getKey).sorted().toList();
            if (!same.isEmpty()) {
                v.add(new Violation("HOST_PORT_DUPLICATE", null, "Host port " + spec.hostPort() + " na nodeu "
                        + node.name() + " već koristi servis " + String.join(", ", same)));
            }
        }
        if (spec.domain() != null && spec.expose() == null) {
            v.add(new Violation("EXPOSE_MISSING", null, "Servis s domenom mora imati expose (kontejner i port)"));
        }
        if (spec.domain() != null) {
            String dup = duplicateDomain(svc, spec, services, ownership);
            if (dup != null) {
                v.add(new Violation("DOMAIN_DUPLICATE", null, dup));
            }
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
            Map<String, ServiceSpec> services, DomainOwnership ownership) {
        try {
            NodeConfig node = preCheck(svc, spec, state, services, ownership);
            validateCompose(compose, spec, state, node);
            return null;
        } catch (ValidationException e) {
            return e.getMessage();
        }
    }

    /**
     * Servisi koji smiju ući u Caddyfile: upravljani ili u usklađivanju, i potpuno ispravni. Neispravan servis ne ulazi u rute (da
     * ruta ne treperi), a razlog se upisuje u {@code excluded}. {@code composeOf} daje compose servisa.
     */
    public static List<ServiceSpec> renderable(ClusterState state, Map<String, ServiceSpec> services,
            Function<String, byte[]> composeOf, DomainOwnership ownership, Map<String, String> excluded) {
        List<ServiceSpec> valid = new ArrayList<>();
        new TreeMap<>(services).forEach((svc, spec) -> {
            if (!spec.isRouted()) {
                return; // neusklađen preuzeti servis nema compose.yml i ne ulazi u Caddyfile
            }
            byte[] compose = composeOf.apply(svc);
            String err = compose == null ? "nedostaje compose.yml"
                    : violations(svc, spec, compose, state, services, ownership);
            if (err == null) {
                valid.add(spec);
            } else {
                excluded.put(svc, err);
            }
        });
        return valid;
    }

    /** Domena (mala slova) → servis, za rute koje ulaze u Caddyfile. */
    public static Map<String, String> routeOwners(List<ServiceSpec> routable) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        routable.stream().filter(s -> s.domain() != null)
                .forEach(s -> out.put(s.domain().toLowerCase(java.util.Locale.ROOT), s.name()));
        return out;
    }
}
