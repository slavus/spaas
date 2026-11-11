package net.slavus.spaas.deploy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.List;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Restart, stop, start i logovi servisa na njegovom nodeu. Ne diraju git pa se izvode izvan RepoLocka. Restart, stop
 * i start drže node ({@link NodeOps}) dok rade; na zauzetom nodeu (restart, ažuriranje, vraćanje backupa...) se
 * odbijaju s 409 NODE_BUSY.
 * Preuzeti servis koristi izvorne argumente ({@link ComposeCmd#forAdopted}), ostali {@link ComposeCmd#of}.
 */
@ApplicationScoped
public class ServiceActions {

    public static final int DEFAULT_TAIL = 200;
    static final int MAX_TAIL = 2000;
    private static final Duration ACTION_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration LOGS_TIMEOUT = Duration.ofSeconds(60);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    /** Ishod akcije: {@code output} je stdout i stderr naredbe. */
    public record Result(boolean ok, String output) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final NodeOps nodeOps;
    private final net.slavus.spaas.change.ServiceBusy busy;

    /**
     * {@code busy}: zauzeti servis (posao, čuvar nedovršene nove glavne verzije Postgresa ili premještanja s nepoznatim
     * stanjem commita) se ne pokreće, ne zaustavlja ni ne restartira (409 SERVICE_BUSY).
     */
    @Inject
    public ServiceActions(GitStore git, NodeExecutors executors, NodeOps nodeOps,
            net.slavus.spaas.change.ServiceBusy busy) {
        this.git = git;
        this.executors = executors;
        this.nodeOps = nodeOps;
        this.busy = busy;
    }

    public ServiceActions(GitStore git, NodeExecutors executors, NodeOps nodeOps) {
        this(git, executors, nodeOps, new net.slavus.spaas.change.ServiceBusy());
    }

    public ServiceActions(GitStore git, NodeExecutors executors) {
        this(git, executors, new NodeOps());
    }

    public Result restart(String svc) {
        return action(svc, "restart");
    }

    public Result stop(String svc) {
        return action(svc, "stop");
    }

    /**
     * Usklađeni servis: {@code up -d} (stvara i kontejnere koji ne postoje, npr. nakon {@code down}); preuzeti, još
     * neusklađeni servis: {@code start} s izvornim argumentima, da se ništa ne stvara ni mijenja.
     */
    public Result start(String svc) {
        return action(svc, target(svc).adopted() ? "start" : "up -d");
    }

    /** Stanje kontejnera servisa iz {@code docker compose ps -a}: ime, compose servis, running/exited/..., zdravlje. */
    public record ContainerState(String name, String service, String state, String health) {}

    /**
     * Trenutno stanje kontejnera na nodeu ({@code ps -a --format json}; compose daje jedan JSON objekt po retku ili,
     * u starijim verzijama, JSON niz). Prazan popis znači da kontejneri ne postoje (npr. nakon {@code down}).
     */
    public List<ContainerState> status(String svc) {
        Target t = target(svc);
        try (NodeExecutor ex = executors.forNode(t.node())) {
            ExecResult r = ex.exec(t.prefix() + " ps -a --format json", LOGS_TIMEOUT);
            if (!r.ok()) {
                throw new IllegalStateException("Stanje servisa " + svc + " nije dostupno: " + output(r).strip());
            }
            return parsePs(r.stdout());
        }
    }

    static List<ContainerState> parsePs(String out) {
        List<ContainerState> list = new java.util.ArrayList<>();
        String text = out == null ? "" : out.strip();
        if (text.isEmpty()) {
            return list;
        }
        try {
            List<com.fasterxml.jackson.databind.JsonNode> items = new java.util.ArrayList<>();
            if (text.startsWith("[")) {
                JSON.readTree(text).forEach(items::add);
            } else {
                for (String line : text.split("\\R")) {
                    if (!line.isBlank()) items.add(JSON.readTree(line));
                }
            }
            for (var n : items) {
                list.add(new ContainerState(n.path("Name").asText(""), n.path("Service").asText(""),
                        n.path("State").asText(""), n.path("Health").asText("")));
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Neispravan izlaz docker compose ps: " + e.getMessage(), e);
        }
        list.sort(java.util.Comparator.comparing(ContainerState::service).thenComparing(ContainerState::name));
        return list;
    }

    /** Zadnjih {@code tail} redaka (ograničeno na 1–2000) iz {@code docker compose logs}. */
    public String logs(String svc, int tail) {
        int n = Math.clamp(tail, 1, MAX_TAIL);
        Target t = target(svc);
        try (NodeExecutor ex = executors.forNode(t.node())) {
            ExecResult r = ex.exec(t.prefix() + " logs --no-color --tail " + n, LOGS_TIMEOUT);
            if (!r.ok()) {
                throw new IllegalStateException("Dohvat logova servisa " + svc + " nije uspio: " + output(r).strip());
            }
            return r.stdout();
        }
    }

    /**
     * @throws ValidationException SERVICE_CONVERTING: usklađivanje seli podatke i mijenja projekt, pa restart,
     *     stop ili start izvornog projekta u tom trenutku nije dopušten
     */
    private Result action(String svc, String verb) {
        Target t = target(svc);
        if (t.converting()) {
            throw new ValidationException(List.of(new Violation("SERVICE_CONVERTING", null,
                    "Servis se upravo usklađuje; akcije nisu dostupne.")));
        }
        // stop, start i restart zaustavljaju ili pokreću kontejnere: ne preklapaju se s restartom, ažuriranjem,
        // vraćanjem backupa i sl. na istom nodeu (NodeOps; 409 NODE_BUSY)
        return nodeOps.hold(t.node(), "servis " + svc + ": " + verb.replace(" -d", ""), () -> {
            // pod bravom noda: posao koji drži servis (ili čuvar) ga sam pokreće i zaustavlja
            busy.checkFree(svc);
            try (NodeExecutor ex = executors.forNode(t.node())) {
                ExecResult r = ex.exec(t.prefix() + " " + verb, ACTION_TIMEOUT);
                return new Result(r.ok(), output(r));
            }
        });
    }

    private record Target(String node, String prefix, boolean converting, boolean adopted) {}

    private Target target(String svc) {
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(svc);
        if (spec == null) {
            throw new ServiceNotFoundException(svc);
        }
        NodeConfig node = state.nodes().get(spec.node());
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + spec.node());
        }
        boolean converting = spec.adoption() != null
                && spec.adoption().state() == ServiceSpec.Adoption.State.CONVERTING;
        boolean adopted = spec.adoption() != null
                && spec.adoption().state() == ServiceSpec.Adoption.State.UNMANAGED;
        return new Target(spec.node(), ComposeCmd.forService(node.basePath(), spec), converting, adopted);
    }

    private static String output(ExecResult r) {
        return r.stdout() + r.stderr();
    }
}
