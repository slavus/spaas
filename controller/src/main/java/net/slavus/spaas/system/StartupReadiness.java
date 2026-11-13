package net.slavus.spaas.system;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.util.function.BooleanSupplier;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.repo.RepoMigrator;
import org.eclipse.microprofile.health.HealthCheck;
import org.eclipse.microprofile.health.HealthCheckResponse;
import org.eclipse.microprofile.health.Readiness;

/**
 * Spremnost kontrolera ({@code /q/health/ready}): DOWN dok pokretanje (Flyway, {@link StartupEvent}) i migracija
 * formata repoa ({@link RepoMigrator#done()}) nisu gotovi. Pomoćni kontejner nadogradnje spaasa zadržava novi image tek
 * nakon tri uzastopna UP, pa nova verzija koja ne migrira repo dovodi do povratka. Repo u novijem formatu je UP: stariji
 * kontroler tada radi samo za čitanje, a povratak na njega mora uspjeti.
 */
@Readiness
@ApplicationScoped
public class StartupReadiness implements HealthCheck {

    static final String NAME = "spaas-startup";

    private final BooleanSupplier migrated;
    private final BooleanSupplier formatNewer;
    private volatile boolean started;

    @Inject
    public StartupReadiness(RepoMigrator migrator, GitStore git) {
        this(migrator::done, () -> {
            var f = RepoFormat.at(git);
            return f.isPresent() && f.getAsInt() > RepoFormat.CURRENT;
        });
    }

    public StartupReadiness(BooleanSupplier migrated, BooleanSupplier formatNewer) {
        this.migrated = migrated;
        this.formatNewer = formatNewer;
    }

    void onStart(@Observes StartupEvent ev) {
        started();
    }

    void started() {
        started = true;
    }

    public boolean isReady() {
        if (!started) return false;
        try {
            return migrated.getAsBoolean() || formatNewer.getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public HealthCheckResponse call() {
        return HealthCheckResponse.named(NAME).status(isReady()).withData("started", started).build();
    }
}
