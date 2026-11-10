package net.slavus.spaas.change;

import java.time.Duration;
import net.slavus.spaas.adopt.DomainProbe;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Provjera {@code https://<domena>/} s edge noda ({@link DomainProbe}: {@code curl -sk --resolve} preko 127.0.0.1, uz
 * ponavljanje dok odgovor nije prihvatljiv). Dijele je čarobnjak novog servisa i nadogradnja kontejnera.
 */
public final class HttpsProbe {

    /** Ishod provjere. */
    public sealed interface Result {
        /** Poruka za korisnika. */
        String message();
    }

    /** Domena odgovara prihvatljivim kodom (ne {@code 000} ni {@code 5xx}). */
    public record Ok(String domain, String code) implements Result {
        @Override
        public String message() {
            return "https://" + domain + " odgovara (" + code + ")";
        }
    }

    /** Edge je odgovorio, ali domena vraća {@code 5xx} ili curl nije dobio odgovor ({@code 000}). */
    public record BadStatus(String domain, String code) implements Result {
        @Override
        public String message() {
            return "https://" + domain + " ne odgovara ispravno (HTTP " + code + "); certifikat se možda još"
                    + " izdaje, provjeri DNS, Caddy log i log kontejnera";
        }
    }

    /** Provjera se nije mogla izvesti (npr. SSH do edgea): o servisu ne govori ništa. */
    public record Unreachable(String domain, String error) implements Result {
        @Override
        public String message() {
            return "provjera https://" + domain + " s edgea nije izvedena: " + error;
        }
    }

    private HttpsProbe() {}

    /** Ne baca. */
    public static Result check(NodeExecutors ex, ClusterState state, String domain, int attempts, Duration delay) {
        try (NodeExecutor edge = ex.forNode(state.cluster().edgeNode())) {
            String code = DomainProbe.probe(edge, domain, 443, attempts, delay);
            return DomainProbe.accepted(code) ? new Ok(domain, code) : new BadStatus(domain, code);
        } catch (RuntimeException e) {
            return new Unreachable(domain, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }
}
