package net.slavus.spaas.rbac;

import io.quarkus.runtime.StartupEvent;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Prelazak na prava: kad {@code cluster/rbac.yml} nikad nije postojao, commita početni ({@code Spaas-Source: job},
 * {@value #MESSAGE}) s ulogom {@code admin} na klasteru za svakog postojećeg lokalnog korisnika osim breakglassa, jer
 * su do sada svi prijavljeni korisnici smjeli sve. Postavlja {@link AuthFlags#RBAC_BOOTSTRAPPED}: nakon toga
 * nestanak datoteke znači neispravan {@code rbac.yml} (radi samo breakglass) i datoteka se nikad ne stvara ponovno.
 * Do uspješnog zapisa nitko osim breakglassa nema prava ({@link RbacState}); neuspjeh (npr. remote nedostupan) se
 * ponavlja svake minute.
 */
@ApplicationScoped
public class RbacBootstrap {

    private static final Logger LOG = Logger.getLogger(RbacBootstrap.class);
    static final String MESSAGE = "rbac: početne uloge";
    static final String AUDIT_ACTION = "početne uloge";
    static final String AUTHOR = "spaas";

    /** {@code WRITTEN} početni zapisan; {@code EXISTS} datoteka postoji; {@code MISSING} postojala je, a sad je nema. */
    public enum Outcome { WRITTEN, EXISTS, MISSING }

    @Inject
    UserStore users;

    @Inject
    AuthFlags flags;

    @Inject
    RbacService rbac;

    @Inject
    Audit audit;

    /** U pozadini (remote ne smije zadržati pokretanje); testovi ga traže prije prve prijave. */
    @ConfigProperty(name = "spaas.rbac.bootstrap-in-background", defaultValue = "true")
    boolean background;

    private final AtomicBoolean done = new AtomicBoolean();

    public RbacBootstrap() {}

    /** Izvan CDI-ja (testovi). */
    RbacBootstrap(UserStore users, AuthFlags flags, RbacService rbac, Audit audit) {
        this.users = users;
        this.flags = flags;
        this.rbac = rbac;
        this.audit = audit;
    }

    /** Nakon {@code UserStore.bootstrapAdmin} (zadani prioritet), da početni admin dobije ulogu. */
    void onStart(@Observes @Priority(Interceptor.Priority.APPLICATION + 1000) StartupEvent ev) {
        if (background) {
            Thread.ofVirtual().name("spaas-rbac-bootstrap").start(this::attempt);
        } else {
            attempt();
        }
    }

    @Scheduled(every = "60s", delayed = "60s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void retry() {
        if (!done.get()) {
            attempt();
        }
    }

    /** Način postavljanja: repoa još nema, pokušaji šute (null izvan CDI-ja). */
    @Inject
    net.slavus.spaas.setup.SetupState setup;

    private void attempt() {
        if (setup != null && setup.required()) {
            LOG.debug("Način postavljanja: početni cluster/rbac.yml čeka repo");
            return;
        }
        try {
            Outcome o = bootstrap();
            done.set(true);
            if (o == Outcome.MISSING) {
                LOG.warn("cluster/rbac.yml je postojao, a sada ga nema; ne stvara se ponovno (radi samo breakglass).");
            }
        } catch (RuntimeException e) {
            LOG.warnf("Početni cluster/rbac.yml nije zapisan (ponovni pokušaj za minutu): %s", e.getMessage());
        }
    }

    /** Jedan pokušaj; baca kad repo ili push ne uspiju. */
    Outcome bootstrap() {
        String[] written = {null};
        Outcome o = RepoLock.run(() -> {
            GitStore g = rbac.git();
            String head = rbac.syncLocked(g);
            if (g.read(RepoPaths.rbacYml()).isPresent()) {
                flags.setIfAbsent(AuthFlags.RBAC_BOOTSTRAPPED, String.valueOf(head));
                return Outcome.EXISTS;
            }
            if (flags.get(AuthFlags.RBAC_BOOTSTRAPPED).isPresent()) {
                return Outcome.MISSING;
            }
            List<Assignment> admins = users.usernames().stream()
                    .filter(u -> !Breakglass.isName(u) && !UserStore.isReserved(u) && RbacYaml.USER.matcher(u)
                            .matches())
                    .map(u -> new Assignment(u, Role.ADMIN, Scope.CLUSTER)).toList();
            RbacConfig cfg = new RbacConfig(RbacConfig.empty().roles(), admins, null);
            written[0] = rbac.commitLocked(g, head, RbacService.validated(cfg), CommitSource.JOB, AUTHOR, MESSAGE);
            audit.record(null, AUDIT_ACTION, written[0], "admin na klasteru: " + String.join(", ",
                    admins.stream().map(Assignment::user).toList()), null);
            return Outcome.WRITTEN;
        });
        if (written[0] != null) {
            LOG.infof("Zapisan početni cluster/rbac.yml (%s).", written[0]);
            rbac.fire(written[0]);
        }
        return o;
    }
}
