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
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Restart, stop, start i logovi servisa na njegovom nodeu. Ne diraju git pa se izvode izvan RepoLocka.
 * Preuzeti servis koristi izvorne argumente ({@link ComposeCmd#forAdopted}), ostali {@link ComposeCmd#of}.
 */
@ApplicationScoped
public class ServiceActions {

    public static final int DEFAULT_TAIL = 200;
    static final int MAX_TAIL = 2000;
    private static final Duration ACTION_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration LOGS_TIMEOUT = Duration.ofSeconds(60);

    /** Ishod akcije: {@code output} je stdout i stderr naredbe. */
    public record Result(boolean ok, String output) {}

    private final GitStore git;
    private final NodeExecutors executors;

    @Inject
    public ServiceActions(GitStore git, NodeExecutors executors) {
        this.git = git;
        this.executors = executors;
    }

    public Result restart(String svc) {
        return action(svc, "restart");
    }

    public Result stop(String svc) {
        return action(svc, "stop");
    }

    public Result start(String svc) {
        return action(svc, "start");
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
        try (NodeExecutor ex = executors.forNode(t.node())) {
            ExecResult r = ex.exec(t.prefix() + " " + verb, ACTION_TIMEOUT);
            return new Result(r.ok(), output(r));
        }
    }

    private record Target(String node, String prefix, boolean converting) {}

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
        return new Target(spec.node(), ComposeCmd.forService(node.basePath(), spec), converting);
    }

    private static String output(ExecResult r) {
        return r.stdout() + r.stderr();
    }
}
