package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import net.slavus.spaas.compose.ComposeEdit;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Kartica Postavke servisa: domena, izloženi kontejner i limiti po kontejneru. Iz zahtjeva se grade novi
 * {@code app.yml} i {@code compose.yml} (compose se mijenja redak po redak, {@link ComposeEdit}, pa komentari ostaju),
 * a commit, push, Caddyfile, vlasnik domene i primjena idu kroz {@link ChangeService#save}, kao svaka druga promjena.
 *
 * <p>Na edge nodeu (i u Swarm načinu) izloženi kontejner mora biti na mreži {@code edge}, a ostali ne smiju, pa se
 * mreža seli s kontejnerom. Na ne-edge nodeu objavu na {@code <wgIp>:<hostPort>} radi {@code ChangeService}.
 */
@ApplicationScoped
public class ServiceSettings {

    static final BigDecimal MIN_CPUS = new BigDecimal("0.1");
    static final long MIN_MEMORY_MB = 64;
    private static final String EDGE = "edge";

    /** Limit kontejnera: {@code cpus} (jezgre) i {@code memoryMb} (MiB). */
    public record Limit(BigDecimal cpus, Long memoryMb) {}

    /**
     * {@code domain} null ili prazno: servis bez domene. {@code limits}: kontejner → limit; kontejneri kojih nema ili
     * čiji se limit ne razlikuje od composea ostaju kakvi jesu.
     */
    public record Request(String domain, ServiceSpec.Expose expose, Map<String, Limit> limits, String expectedHead) {}

    private final ChangeService changes;
    private final net.slavus.spaas.repo.GitStore git;

    @Inject
    public ServiceSettings(net.slavus.spaas.repo.GitStore git, ChangeService changes) {
        this.git = git;
        this.changes = changes;
    }

    /**
     * Spremanje uvijek s primjenom (gumb „Spremi, commitaj i primijeni“); node servisa drži {@link ChangeService}.
     *
     * @throws ConflictException kad se HEAD pomaknuo od {@code expectedHead}
     * @throws ValidationException za neispravne postavke ili neusklađen preuzeti servis (ništa nije commitano)
     */
    public ChangeResult save(String svc, Request req, String author) {
        ServiceName.validate(svc);
        if (req == null) {
            throw new IllegalArgumentException("Nedostaju postavke");
        }
        // compose i app.yml čitaju se izvan RepoLocka (NodeOps → RepoLock); ChangeService pod bravom ponovno
        // provjerava expectedHead, pa izmjena izgrađena na starijem stanju ne može proći
        String head = git.head();
        if (!Objects.equals(head, req.expectedHead())) {
            throw new ConflictException(head);
        }
        ClusterState state = ClusterState.load(git);
        ServiceSpec existing = state.services().get(svc);
        if (existing == null) {
            throw new ServiceNotFoundException(svc);
        }
        if (!existing.isManaged()) {
            throw new ValidationException(List.of(new Violation("SERVICE_UNMANAGED", null,
                    "Servis je preuzet i nije usklađen. Najprije ga uskladi.")));
        }
        byte[] compose = state.compose(svc);
        if (compose == null) {
            throw new ValidationException(List.of(new Violation("COMPOSE_MISSING", null,
                    "Servis nema compose.yml u repou")));
        }
        ComposeFile parsed;
        try {
            parsed = ComposeFile.parse(compose);
        } catch (RuntimeException e) {
            throw new ValidationException(List.of(new Violation("COMPOSE_INVALID", null,
                    "Compose nije ispravan: " + e.getMessage())));
        }
        NodeConfig node = state.nodes().get(existing.node());
        String domain = req.domain() == null || req.domain().isBlank() ? null
                : req.domain().strip().toLowerCase(Locale.ROOT);
        ServiceSpec.Expose expose = req.expose();

        List<Violation> v = new ArrayList<>();
        if (expose != null && !parsed.containers().contains(expose.container())) {
            v.add(new Violation("EXPOSE_CONTAINER_MISSING", null,
                    "Izloženi kontejner ne postoji u compose.yml: " + expose.container()));
        }
        if (expose != null && (expose.port() < 1 || expose.port() > 65535)) {
            v.add(new Violation("EXPOSE_PORT_INVALID", null, "Port mora biti između 1 i 65535: " + expose.port()));
        }
        Map<String, Limit> changed = changedLimits(req.limits(), parsed, node, v);
        if (!v.isEmpty()) {
            throw new ValidationException(v);
        }

        ComposeEdit edit = ComposeEdit.of(compose);
        boolean editable = true;
        for (var e : changed.entrySet()) {
            editable &= edit.setLimits(e.getKey(), cpusText(e.getValue().cpus()), e.getValue().memoryMb() + "M");
        }
        if (node != null && !ComposeValidator.isRemoteWg(state.cluster(), node)) {
            editable &= moveEdgeNetwork(edit, parsed, expose == null ? null : expose.container(), domain != null);
        }
        if (!editable || !edit.matchesModel()) {
            throw new ValidationException(List.of(new Violation("COMPOSE_NOT_EDITABLE", null,
                    "Postavke ne mogu sigurno izmijeniti compose.yml (neuobičajen zapis limita ili mreža)."
                            + " Promijeni ga na kartici Compose.")));
        }

        ServiceSpec spec = new ServiceSpec(existing.name(), existing.node(), existing.labels(), domain, expose,
                existing.hostPort(), existing.backup(), existing.admins(), existing.adoption());
        List<String> what = new ArrayList<>();
        if (!Objects.equals(domain, existing.domain())) what.add("domena");
        if (!Objects.equals(expose, existing.expose())) what.add("izloženi kontejner");
        if (!changed.isEmpty()) what.add("limiti");
        if (what.isEmpty()) {
            throw new ValidationException(List.of(new Violation("SETTINGS_UNCHANGED", null,
                    "Postavke su iste kao u gitu; nema se što spremiti.")));
        }
        return changes.save(new ChangeRequest(svc, edit.bytes(), spec, null,
                svc + ": postavke (" + String.join(", ", what) + ")", true, req.expectedHead(), author));
    }

    /** Limiti koji se razlikuju od composea, provjereni prema rasponu noda; kršenja idu u {@code v}. */
    private static Map<String, Limit> changedLimits(Map<String, Limit> requested, ComposeFile parsed, NodeConfig node,
            List<Violation> v) {
        Map<String, Limit> out = new java.util.LinkedHashMap<>();
        if (requested == null) {
            return out;
        }
        NodeConfig.Hw hw = node == null ? null : node.hw();
        Integer cores = hw == null ? null : hw.cores();
        Long memMb = hw == null ? null : hw.memMb();
        requested.forEach((c, l) -> {
            if (!parsed.containers().contains(c)) {
                v.add(new Violation("LIMITS_CONTAINER_MISSING", c, "Kontejner ne postoji u compose.yml: " + c));
                return;
            }
            if (l == null || l.cpus() == null || l.memoryMb() == null) {
                v.add(new Violation("LIMIT_OUT_OF_RANGE", c, "Nedostaje limit CPU-a ili memorije"));
                return;
            }
            BigDecimal cpus = l.cpus().setScale(2, RoundingMode.HALF_UP);
            BigDecimal oldCpus = parsed.cpusLimit(c);
            boolean same = oldCpus != null && oldCpus.compareTo(cpus) == 0
                    && l.memoryMb().equals(parsed.memoryLimitMb(c));
            if (same) {
                return;
            }
            if (cpus.compareTo(MIN_CPUS) < 0 || (cores != null && cpus.compareTo(BigDecimal.valueOf(cores)) > 0)) {
                v.add(new Violation("LIMIT_OUT_OF_RANGE", c, "CPU limit mora biti od 0,1 do "
                        + (cores == null ? "broja jezgri noda" : cores) + ": " + cpusText(cpus)));
            }
            if (l.memoryMb() < MIN_MEMORY_MB || (memMb != null && l.memoryMb() > memMb)) {
                v.add(new Violation("LIMIT_OUT_OF_RANGE", c, "Memorijski limit mora biti od " + MIN_MEMORY_MB
                        + " MB do " + (memMb == null ? "RAM-a noda" : memMb + " MB") + ": " + l.memoryMb() + " MB"));
            }
            out.put(c, new Limit(cpus, l.memoryMb()));
        });
        return out;
    }

    /**
     * Mreža {@code edge} samo na izloženom kontejneru s domenom (pravila EDGE_ON_NON_EXPOSED i EXPOSED_NOT_ON_EDGE);
     * na kontejneru koji već odgovara ništa se ne dira.
     */
    private static boolean moveEdgeNetwork(ComposeEdit edit, ComposeFile parsed, String exposed, boolean hasDomain) {
        boolean ok = true;
        for (String c : parsed.containers()) {
            boolean on = parsed.networks(c).contains(EDGE);
            if (on && !c.equals(exposed)) {
                ok &= edit.removeNetwork(c, EDGE);
            } else if (!on && c.equals(exposed) && hasDomain) {
                ok &= edit.addNetwork(c, EDGE) && edit.ensureExternalNetwork(EDGE);
            }
        }
        return ok;
    }

    private static String cpusText(BigDecimal cpus) {
        return cpus.stripTrailingZeros().toPlainString();
    }
}
