package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Response;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.repo.RepoFormatGuard;
import net.slavus.spaas.repo.RepoFormatNewerException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.resteasy.reactive.server.ServerRequestFilter;
import org.jboss.resteasy.reactive.server.SimpleResourceInfo;

/**
 * Repo u formatu novijem od {@link RepoFormat#CURRENT} (noviji kontroler ga je migrirao, pa je spaas vraćen): ovaj
 * kontroler radi samo za čitanje. {@link RepoFormatGuard} brani commitove, ali radnje na nodeovima (restart servisa,
 * pregazi drift, ponovna instalacija spaas-node, ažuriranje noda) bi stari kod izveo po svom modelu novijeg repoa prije
 * commita. Zato se svaka izmjena kroz API odbija ovdje s 409 {@code REPO_FORMAT_NEWER}, prije resursa. Prolaze čitanja,
 * iznimke {@link RestartPendingFilter#ALLOWED} (prijava, TOTP, odjava, lozinka, jezik, „prikaži kao“, webhook: ništa
 * od toga ne dira git ni nodeove) i nadogradnja spaasa, jer je ona izlaz iz tog stanja. SSH ključ korisnika nije
 * iznimka: ide u git i na nodeove.
 */
public class RepoFormatNewerFilter {

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    /** {@code Klasa#metoda} resursa koje prolaze i uz noviji format. */
    static final Set<String> ALLOWED;

    static {
        Set<String> s = new HashSet<>(RestartPendingFilter.ALLOWED);
        s.add(RestartPendingFilter.key(SystemResource.class, "start"));
        s.add(RestartPendingFilter.key(SystemResource.class, "refresh"));
        ALLOWED = Set.copyOf(s);
    }

    @Inject
    jakarta.enterprise.inject.Instance<GitStore> git;

    @ConfigProperty(name = "spaas.repo-url")
    Optional<String> repoUrl;

    @ConfigProperty(name = "spaas.state-dir")
    String stateDir;

    @ServerRequestFilter(priority = Priorities.USER)
    public Optional<Response> filter(ContainerRequestContext ctx, SimpleResourceInfo info) {
        if (READS.contains(ctx.getMethod())) return Optional.empty();
        if (info != null && info.getResourceClass() != null
                && ALLOWED.contains(RestartPendingFilter.key(info.getResourceClass(), info.getMethodName()))) {
            return Optional.empty();
        }
        // bez remotea (način postavljanja) nema repoa ni formata
        if (!GitStoreProducer.remoteConfigured(repoUrl, stateDir) || !git.isResolvable()) return Optional.empty();
        GitStore g = git.get();
        if (!RepoFormatGuard.newer(g)) return Optional.empty();
        int format = RepoFormatGuard.formatOrEmpty(g).orElse(RepoFormat.CURRENT + 1);
        return Optional.of(new ErrorMapper().repoFormatNewer(
                new RepoFormatNewerException(format, RepoFormat.CURRENT)));
    }
}
