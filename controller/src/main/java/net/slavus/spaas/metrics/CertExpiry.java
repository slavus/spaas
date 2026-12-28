package net.slavus.spaas.metrics;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeMap;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.GitStore;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Istek TLS certifikata koje drži Caddy na edgeu. Jednom na sat (prvi put 2 min nakon pokretanja) jedna naredba na
 * edgeu ispisuje prvi certifikat svake datoteke {@code *.crt} ispod {@code /data/caddy/certificates} (najviše 500),
 * kroz {@code docker compose exec} u kontejner {@code caddy}, i to samo kad compose datoteka pokreće spaas Caddy
 * (u tuđi Caddy se ne ulazi). Ključ je svako DNS ime iz SAN-a (i {@code *.domena}); za isto ime u više datoteka
 * (npr. obnova kod drugog izdavatelja) vrijedi najkasniji istek. Kad edge nije dostupan, ostaje zadnje poznato stanje.
 */
@ApplicationScoped
public class CertExpiry {

    private static final Logger LOG = Logger.getLogger(CertExpiry.class);
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    static final int MAX_FILES = 500;
    /** Najviše znakova PEM-a po datoteci (jedan certifikat ima nekoliko kB). */
    static final int MAX_PEM = 64 * 1024;
    /** Najveći izlaz naredbe (500 certifikata po nekoliko kB); veći prekida čitanje. */
    static final long MAX_OUTPUT = 8L * 1024 * 1024;
    /** Direktorij certifikata lokalnog CA Caddyja ({@code tls internal}); oni nisu istek za pažnju. */
    static final String LOCAL_ISSUER_DIR = "/certificates/local/";
    private static final String BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String END = "-----END CERTIFICATE-----";

    private final GitStore git;
    private final NodeExecutors executors;
    private final boolean enabled;
    Clock clock = Clock.systemUTC();
    private volatile Map<String, Instant> notAfter = Map.of();
    private volatile String error;

    @Inject
    public CertExpiry(GitStore git, NodeExecutors executors,
            @ConfigProperty(name = "spaas.metrics.enabled", defaultValue = "true") boolean enabled) {
        this.git = git;
        this.executors = executors;
        this.enabled = enabled;
    }

    @Scheduled(every = "1h", delayed = "2m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        try {
            refresh();
        } catch (RuntimeException e) {
            LOG.warn("Čitanje certifikata s gatewaya nije uspjelo", e);
        }
    }

    /** Domena (mala slova, i {@code *.x}) → istek certifikata. */
    public Map<String, Instant> notAfter() {
        return notAfter;
    }

    /** Greška zadnjeg čitanja (stanje je tada zadnje poznato), ili null. */
    public String error() {
        return error;
    }

    /**
     * Dani do isteka certifikata domene (negativno: istekao): točno ime ima prednost pred wildcardom za jednu oznaku;
     * prazno kad certifikata nema.
     */
    public OptionalLong daysLeft(String domain) {
        String d = domain.toLowerCase(Locale.ROOT);
        Map<String, Instant> m = notAfter;
        Instant at = m.get(d);
        int dot = d.indexOf('.');
        if (at == null && dot > 0) at = m.get("*" + d.substring(dot));
        if (at == null) return OptionalLong.empty();
        return OptionalLong.of(Math.floorDiv(at.getEpochSecond() - clock.instant().getEpochSecond(), 86_400L));
    }

    /** Čita certifikate s edgea; greška ostavlja zadnje poznato stanje. */
    public void refresh() {
        String edge = null;
        try {
            ClusterState state = ClusterState.load(git);
            edge = state.cluster().edgeNode();
            NodeConfig node = edge == null ? null : state.nodes().get(edge);
            if (node == null) {
                error = "gateway nije u repou";
                return;
            }
            if (state.cluster().externalCaddy()) {
                notAfter = Map.of();
                error = "istek certifikata nije dostupan: gateway koristi tvoj Caddy";
                return;
            }
            String compose = node.basePath() + "/" + state.cluster().caddyDir() + "/compose.yml";
            try (NodeExecutor ex = executors.forNode(edge)) {
                if (!CaddyApplier.isSpaasCaddy(ex.read(compose).orElse(null))) {
                    error = "Caddy na gatewayu nije spaas Caddy (" + compose + ")";
                    return;
                }
                ExecResult r = ex.exec(command(compose), TIMEOUT, MAX_OUTPUT);
                if (!r.ok()) {
                    String err = r.stderr().strip();
                    error = "certifikati s gatewaya: " + (err.isEmpty() ? "izlaz " + r.exitCode()
                            : err.substring(0, Math.min(200, err.length())));
                    return;
                }
                notAfter = parse(r.stdout());
                error = null;
            }
        } catch (RuntimeException e) {
            error = "certifikati s gatewaya " + edge + ": " + e.getMessage();
            LOG.debug(error, e);
        }
    }

    static String command(String compose) {
        return "docker compose -f " + ComposeCmd.quote(compose) + " exec -T caddy sh -c "
                // sortirano prije granice: isti izbor datoteka u svakom čitanju
                + ComposeCmd.quote("find /data/caddy/certificates -name '*.crt' | sort | head -n " + MAX_FILES
                        + " | while read f; do echo \"@cert $f\"; sed -n '1,/" + END + "/p' \"$f\"; done");
    }

    /** {@code @cert <datoteka>} pa PEM; datoteka bez ispravnog certifikata se preskače. */
    static Map<String, Instant> parse(String out) {
        Map<String, Instant> m = new TreeMap<>();
        StringBuilder pem = null;
        boolean done = false;
        for (String line : (Iterable<String>) out.lines()::iterator) {
            if (line.startsWith("@cert ")) {
                add(m, pem);
                // tls internal: lokalni CA Caddyja izdaje kratke certifikate (~12 h) i sam ih obnavlja
                pem = line.contains(LOCAL_ISSUER_DIR) ? null : new StringBuilder();
                done = false;
                continue;
            }
            if (pem == null || done) continue;
            if (pem.isEmpty() && !line.strip().equals(BEGIN)) continue;
            if (pem.length() + line.length() > MAX_PEM) {
                pem = null;
                continue;
            }
            pem.append(line.strip()).append('\n');
            if (line.strip().equals(END)) done = true;
        }
        add(m, pem);
        return Map.copyOf(m);
    }

    private static void add(Map<String, Instant> m, StringBuilder pem) {
        if (pem == null || pem.isEmpty()) return;
        try {
            X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.toString().getBytes(StandardCharsets.US_ASCII)));
            Instant at = c.getNotAfter().toInstant();
            for (String name : dnsNames(c)) {
                m.merge(name, at, (a, b) -> a.isAfter(b) ? a : b);
            }
        } catch (CertificateException | RuntimeException e) {
            LOG.debugf("Certifikat na gatewayu se ne može pročitati: %s", e.getMessage());
        }
    }

    private static List<String> dnsNames(X509Certificate c) throws CertificateParsingException {
        Collection<List<?>> sans = c.getSubjectAlternativeNames();
        if (sans == null) return List.of();
        return sans.stream()
                .filter(san -> san.size() >= 2 && Integer.valueOf(2).equals(san.get(0)) && san.get(1) instanceof String)
                .map(san -> ((String) san.get(1)).toLowerCase(Locale.ROOT))
                .toList();
    }
}
