package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.jboss.logging.Logger;

/**
 * Domene konfigurirane u klasteru: adrese stranica iz {@code caddy/Caddyfile} na HEAD-u (generirani dio sa servisima,
 * vanjskim rutama i vlastitim domenama te ručni dio). Caddy uz {@code per_host} bilježi i domene koje pošalju klijenti
 * s interneta, pa se sve ostale broje pod {@link CaddyCounters#OTHER} ({@link SampleParser}): broj serija domena tako
 * ovisi o konfiguraciji, a ne o skenerima. Skup se računa ponovno samo kad se HEAD promijeni; git se čita bez
 * RepoLocka ({@link GitStore} je sinkroniziran). Wildcard stranice ({@code *.example.com}) se ne šire: njihove
 * poddomene su pod {@code _other}.
 */
@ApplicationScoped
public class ConfiguredHosts implements Predicate<String> {

    private static final Logger LOG = Logger.getLogger(ConfiguredHosts.class);

    private record Cached(String head, Set<String> domains) {}

    private final GitStore git;
    private volatile Cached cached = new Cached(null, Set.of());

    @Inject
    public ConfiguredHosts(GitStore git) {
        this.git = git;
    }

    /** Domene (mala slova, bez porta) iz Caddyfilea na HEAD-u; prazno bez commita ili Caddyfilea. */
    public Set<String> domains() {
        String head = git.head();
        Cached c = cached;
        if (Objects.equals(head, c.head())) {
            return c.domains();
        }
        Set<String> domains = c.domains();
        try {
            domains = head == null ? Set.of() : git.readAt(head, RepoPaths.caddyfile())
                    .map(b -> Set.copyOf(CaddyfileBlocks.domains(new String(b, StandardCharsets.UTF_8))))
                    .orElse(Set.of());
        } catch (IllegalArgumentException e) {
            // neispravan Caddyfile (npr. ručni dio): zadnji poznati skup ostaje
            LOG.warnf("Domene za metrike: Caddyfile na %s se ne može raščlaniti (%s); ostaje prethodni skup",
                    head, e.getMessage());
        }
        cached = new Cached(head, domains);
        return domains;
    }

    @Override
    public boolean test(String host) {
        return domains().contains(CaddyCounters.normalize(host));
    }
}
