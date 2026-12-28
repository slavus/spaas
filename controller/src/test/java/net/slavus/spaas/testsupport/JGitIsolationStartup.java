package net.slavus.spaas.testsupport;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.interceptor.Interceptor;
import net.slavus.spaas.repo.JGitConfigIsolation;

/**
 * Quarkus aplikacija u testu ne prolazi kroz {@code InitCommand.main}, pa JGit bez konfiguracije računala postavlja
 * ovaj bean, prije ostalih promatrača pokretanja (kao {@link JGitIsolationSession} za obične testove).
 */
@ApplicationScoped
public class JGitIsolationStartup {

    void onStart(@Observes @Priority(Interceptor.Priority.PLATFORM_BEFORE) StartupEvent ev) {
        JGitConfigIsolation.install();
    }
}
