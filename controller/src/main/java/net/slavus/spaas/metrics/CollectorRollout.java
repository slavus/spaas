package net.slavus.spaas.metrics;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.node.NodeOps;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Postupno uvođenje kolektora metrika na nodeove koji ga nemaju (stari image {@code spaas/node} nakon nadogradnje
 * kontrolera, neuspjela instalacija) ili kojima ne radi ({@link MetricsCollector#health()} {@code no-collector} ili
 * {@code stale}). Svakih 5 min najviše jedan node: ponovna instalacija {@code spaas-node} (ista kao gumb „ponovi
 * instalaciju“), uz zauzimanje noda ({@link NodeOps}, bez čekanja; zauzet node se preskače). Instalacija se ne izvodi
 * dok na nodeu radi backup ili vraćanje (postojeća provjera u {@link BackupInstaller}: to je neuspjeh pokušaja).
 * Neuspjeh se ponavlja s odgodom (30 min, udvostručuje se do 24 h), a od trećeg zaredom node dobiva pažnju
 * {@code metrics-rollout-failed}. I uspjeh čeka 30 min do sljedeće provjere istog noda, pa se node ne instalira u
 * krug dok kolektor ne javi prvi uzorak.
 */
@ApplicationScoped
public class CollectorRollout {

    private static final Logger LOG = Logger.getLogger(CollectorRollout.class);
    static final String HOLDER = "uvođenje kolektora metrika";
    static final Duration RETRY = Duration.ofMinutes(30);
    static final Duration MAX_RETRY = Duration.ofHours(24);
    static final int ATTENTION_AFTER = 3;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("d.M.yyyy. HH:mm")
            .withZone(ZoneId.systemDefault());

    /** Pokušaji po nodeu: uzastopni neuspjesi, sljedeći pokušaj (epoch s) i zadnja greška. */
    record Attempt(int failures, long nextAt, String error) {}

    private final MetricsCollector collector;
    private final NodeOps ops;
    private final boolean enabled;
    Clock clock = Clock.systemUTC();
    /** Instalacija noda; vraća grešku (priprema noda ili kolektor) ili null. */
    Function<String, String> install;
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();

    @Inject
    public CollectorRollout(MetricsCollector collector, NodeOps ops, Instance<BackupInstaller> installer,
            @ConfigProperty(name = "spaas.metrics.enabled", defaultValue = "true") boolean enabled) {
        this(collector, ops, enabled, node -> {
            if (!installer.isResolvable()) return "instalacija nije dostupna";
            BackupInstaller i = installer.get();
            i.retryCollector(node);
            i.installNode(node);
            String nodeError = i.errors().get(BackupInstaller.NODE_ERROR_PREFIX + node);
            return nodeError != null ? nodeError : i.metricsError(node).orElse(null);
        });
    }

    CollectorRollout(MetricsCollector collector, NodeOps ops, boolean enabled, Function<String, String> install) {
        this.collector = collector;
        this.ops = ops;
        this.enabled = enabled;
        this.install = install;
    }

    @Scheduled(every = "5m", delayed = "3m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduled() {
        if (!enabled) return;
        try {
            run();
        } catch (RuntimeException e) {
            LOG.warn("Uvođenje kolektora metrika nije uspjelo", e);
        }
    }

    /** Jedan krug: instalira najviše jedan node kojemu kolektor ne radi; vraća taj node ili null. */
    String run() {
        long now = clock.instant().getEpochSecond();
        Map<String, MetricsCollector.NodeHealth> health = collector.health();
        attempts.keySet().retainAll(health.keySet());
        for (Map.Entry<String, MetricsCollector.NodeHealth> e : new TreeMap<>(health).entrySet()) {
            String node = e.getKey();
            String state = e.getValue().state();
            if (!"no-collector".equals(state) && !"stale".equals(state)) {
                attempts.remove(node);
                continue;
            }
            Attempt a = attempts.get(node);
            if (a != null && a.nextAt() > now) continue;
            if (!ops.tryClaim(node, HOLDER)) continue;
            String error;
            try {
                error = ops.asOwner(node, () -> install.apply(node));
            } catch (RuntimeException ex) {
                error = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            } finally {
                ops.release(node);
            }
            if (error == null) {
                attempts.put(node, new Attempt(0, now + RETRY.toSeconds(), null));
                collector.readSoon(node);
                LOG.infof("Kolektor metrika uveden na node %s", node);
            } else {
                int failures = a == null ? 1 : a.failures() + 1;
                long delay = Math.min(RETRY.toSeconds() << Math.min(10, failures - 1), MAX_RETRY.toSeconds());
                attempts.put(node, new Attempt(failures, now + delay, error));
                LOG.warnf("Uvođenje kolektora metrika na node %s nije uspjelo (%d. put): %s", node, failures, error);
            }
            return node;
        }
        return null;
    }

    /** Nodeovi kojima uvođenje ne uspijeva {@value #ATTENTION_AFTER} ili više puta zaredom → poruka za pažnju. */
    public Map<String, String> problems() {
        Map<String, String> out = new TreeMap<>();
        attempts.forEach((node, a) -> {
            if (a.failures() >= ATTENTION_AFTER) {
                out.put(node, "kolektor metrika se ne može uvesti (" + a.failures() + " pokušaja zaredom): "
                        + a.error() + "; sljedeći pokušaj " + TIME.format(Instant.ofEpochSecond(a.nextAt())));
            }
        });
        return out;
    }
}
