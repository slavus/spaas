package net.slavus.spaas.change;

import java.time.Duration;
import java.util.Optional;
import net.slavus.spaas.adopt.DomainProbe;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Provjera {@code https://<domena>/} s edge noda ({@link DomainProbe}: {@code curl -sk --resolve} preko 127.0.0.1, uz
 * ponavljanje). Dijele je čarobnjak novog servisa i nadogradnja kontejnera.
 */
public final class HttpsProbe {

    private HttpsProbe() {}

    /** Prazno znači da HTTPS radi; inače poruka zašto ne radi. Ne baca. */
    public static Optional<String> check(NodeExecutors ex, ClusterState state, String domain, int attempts,
            Duration delay) {
        try (NodeExecutor edge = ex.forNode(state.cluster().edgeNode())) {
            String code = DomainProbe.probe(edge, domain, 443, attempts, delay);
            return DomainProbe.accepted(code) ? Optional.empty()
                    : Optional.of("https://" + domain + " još ne odgovara (" + code
                            + "); certifikat se možda još izdaje, provjeri DNS i Caddy log");
        } catch (RuntimeException e) {
            return Optional.of("provjera https://" + domain + " nije uspjela: " + e.getMessage());
        }
    }
}
