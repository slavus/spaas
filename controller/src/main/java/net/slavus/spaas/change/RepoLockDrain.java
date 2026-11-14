package net.slavus.spaas.change;

import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import java.time.Duration;
import org.jboss.logging.Logger;

/**
 * Gašenje procesa ({@code Quarkus.asyncExit} nakon postavljanja ili restarta, SIGTERM) čeka tok koji drži
 * {@link RepoLock}: push prekinut izlazom ostavio bi commit samo lokalno (npr. {@code rbac: početne uloge} iz
 * pozadinske dretve {@code RbacBootstrap} odmah nakon pokretanja). Granica pokriva jedan push s timeoutom.
 */
@ApplicationScoped
public class RepoLockDrain {

    private static final Logger LOG = Logger.getLogger(RepoLockDrain.class);
    static final Duration MAX_WAIT = Duration.ofSeconds(40);

    void onStop(@Observes ShutdownEvent ev) {
        if (!RepoLock.awaitIdle(MAX_WAIT)) {
            LOG.warnf("Gašenje ne čeka dulje od %s na rad s repoom (push); watcher ga dovršava nakon pokretanja",
                    MAX_WAIT);
        }
    }
}
