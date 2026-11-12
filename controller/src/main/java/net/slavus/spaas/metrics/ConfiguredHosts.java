package net.slavus.spaas.metrics;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.jboss.logging.Logger;

/**
 * Domene konfigurirane u klasteru: adrese stranica iz {@code caddy/Caddyfile} na HEAD-u (generirani dio sa servisima,
 * vanjskim rutama i vlastitim domenama te ručni dio) i iz uvezenih datoteka {@code caddy/conf/**}. Caddy uz
 * {@code per_host} bilježi i domene koje pošalju klijenti s interneta, pa se sve ostale broje pod
 * {@link CaddyCounters#OTHER} ({@link SampleParser}): broj serija domena tako ovisi o konfiguraciji, a ne o skenerima
 * (uz granicu {@link CaddyCounters#MAX_HOSTS} po uzorku). Skup se računa ponovno samo kad se HEAD promijeni; git se
 * čita bez RepoLocka ({@link GitStore} je sinkroniziran).
 *
 * <p>Isto pravilo primjenjuje kolektor na edgeu ({@code images/node/spaas-metrics caddy-hosts}, nad {@code conf/}
 * Caddyja), pa node i kontroler broje iste domene:
 * <ul>
 *   <li>adresa stranice bez sheme, puta i porta, malim slovima; mora imati točku i slovo (bez {@code localhost},
 *       golih portova, IP adresa i placeholdera);</li>
 *   <li>wildcard stranica {@code *.example.com} pokriva domene s točno jednom oznakom više
 *       ({@code shop.example.com}, ne {@code a.shop.example.com}), kao što ih poslužuje Caddy; takva domena se broji
 *       kao ona sama.</li>
 * </ul>
 * {@code host} matcheri unutar stranice se ne čitaju: sužavaju adrese stranice, pa su već pokriveni njome.
 */
@ApplicationScoped
public class ConfiguredHosts implements Predicate<String> {

    private static final Logger LOG = Logger.getLogger(ConfiguredHosts.class);
    private static final Pattern PATTERN = Pattern.compile("(\\*\\.)?[a-z0-9.-]+");

    private record Cached(String head, Set<String> domains) {}

    private final GitStore git;
    private volatile Cached cached = new Cached(null, Set.of());

    @Inject
    public ConfiguredHosts(GitStore git) {
        this.git = git;
    }

    /**
     * Domene i wildcardi ({@code *.example.com}) iz Caddyfilea i {@code caddy/conf/**} na HEAD-u; prazno bez commita
     * ili Caddyfilea.
     */
    public Set<String> domains() {
        String head = git.head();
        Cached c = cached;
        if (Objects.equals(head, c.head())) {
            return c.domains();
        }
        Set<String> domains = c.domains();
        try {
            if (head == null) {
                domains = Set.of();
            } else {
                String caddyfile = git.readAt(head, RepoPaths.caddyfile())
                        .map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
                Map<String, String> conf = new TreeMap<>();
                String prefix = RepoPaths.caddyConfDir() + "/";
                for (String p : git.listTree()) {
                    if (p.startsWith(prefix)) {
                        git.readAt(head, p).ifPresent(b -> conf.put(p, new String(b, StandardCharsets.UTF_8)));
                    }
                }
                domains = caddyfile == null ? Set.of() : patterns(caddyfile, conf);
            }
        } catch (IllegalArgumentException e) {
            // neispravan Caddyfile (npr. ručni dio): zadnji poznati skup ostaje
            LOG.warnf("Domene za metrike: Caddyfile na %s se ne može raščlaniti (%s); ostaje prethodni skup",
                    head, e.getMessage());
        }
        cached = new Cached(head, domains);
        return domains;
    }

    /**
     * Domene i wildcardi stranica iz Caddyfilea i uvezenih datoteka. Datoteka iz {@code conf} koja se ne može
     * raščlaniti (npr. ulomak s direktivama) se preskače.
     *
     * @throws IllegalArgumentException kad se sam Caddyfile ne može raščlaniti
     */
    static Set<String> patterns(String caddyfile, Map<String, String> conf) {
        Set<String> out = new LinkedHashSet<>();
        sites(CaddyfileBlocks.parse(caddyfile), out);
        conf.forEach((path, text) -> {
            try {
                sites(CaddyfileBlocks.parse(text), out);
            } catch (IllegalArgumentException e) {
                LOG.debugf("Domene za metrike: %s se ne raščlanjuje kao Caddyfile (%s)", path, e.getMessage());
            }
        });
        return Set.copyOf(out);
    }

    private static void sites(java.util.List<CaddyfileBlocks.Block> blocks, Set<String> out) {
        for (CaddyfileBlocks.Block b : blocks) {
            if (b.kind() != CaddyfileBlocks.Kind.SITE) continue;
            for (String a : b.addresses()) {
                String p = sitePattern(a);
                if (p != null) out.add(p);
            }
        }
    }

    /** Domena ili wildcard iz adrese stranice (bez sheme, puta i porta); null kad nije domena s točkom i slovom. */
    static String sitePattern(String addr) {
        String a = addr.strip().toLowerCase(Locale.ROOT);
        int scheme = a.indexOf("://");
        if (scheme >= 0) a = a.substring(scheme + 3);
        int slash = a.indexOf('/');
        if (slash >= 0) a = a.substring(0, slash);
        int colon = a.lastIndexOf(':');
        if (colon >= 0 && a.substring(colon + 1).chars().allMatch(Character::isDigit)) a = a.substring(0, colon);
        if (!PATTERN.matcher(a).matches() || a.indexOf('.') < 0 || a.chars().noneMatch(ch -> ch >= 'a' && ch <= 'z')) {
            return null;
        }
        return a;
    }

    /** Je li domena (bilo kakva, normalizira se) konfigurirana: točno ili ispod wildcarda za jednu oznaku. */
    @Override
    public boolean test(String host) {
        return matches(domains(), CaddyCounters.normalize(host));
    }

    static boolean matches(Set<String> domains, String host) {
        if (domains.contains(host)) return true;
        int dot = host.indexOf('.');
        return dot > 0 && domains.contains("*" + host.substring(dot));
    }
}
