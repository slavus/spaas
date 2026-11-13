package net.slavus.spaas.upgrade;

import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceNotFoundException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;
import net.slavus.spaas.upgrade.TagScheme.Candidate;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Provjera novih verzija imageova usklađenih servisa. Tagovi se dohvaćaju u pozadini (svakih 6 h i na zahtjev) i
 * čuvaju u {@link TagCache}; sve što čita GUI ({@link #options}, {@link #hints}) dolazi samo iz predmemorije, pa
 * nijedan GUI zahtjev ne čeka na registry. Stanje repoa se čita pod {@link RepoLock}, a mreža ide izvan njega.
 */
@ApplicationScoped
public class UpgradeCheckService {

    static final Duration MIN_MANUAL_INTERVAL = Duration.ofMinutes(5);
    static final Duration HOST_SPACING = Duration.ofSeconds(1);
    private static final String BACKUP_LABEL = "spaas.backup";
    private static final Logger LOG = Logger.getLogger(UpgradeCheckService.class);

    /** Kandidati jednog kontejnera; {@code error} je zadnja greška registryja, {@code checkedAt} zadnji uspjeli dohvat. */
    public record ContainerOptions(String container, String image, String currentTag, List<Candidate> newer,
            String error, Instant checkedAt, boolean postgres) {}

    /** {@code refreshing}: ručno osvježavanje ovog servisa je u tijeku (GUI ponovno čita dok ne završi). */
    public record Options(List<ContainerOptions> containers, boolean refreshing) {}

    /** Najnovija verzija servisa za popis i pažnju ({@code ServiceSummary.upgrade}). */
    public record UpgradeHint(String container, String tag, TagScheme.Kind kind) {}

    /** Čekanje između zahtjeva prema istom hostu (zamjenjivo u testu). */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration d);
    }

    private record Target(String cacheKey, ImageRef ref, Optional<Creds> creds, boolean insecure) {}

    /** Ključ zapamćenih kandidata; {@code fetchedAt} se mijenja sa svakim uspjelim dohvatom. */
    private record HintKey(String cacheKey, Instant fetchedAt, String currentTag) {}

    private static final int MEMO_MAX = 2000;

    private final GitStore git;
    private final RegistryClient client;
    private final RegistryCredentials credentials;
    private final TagCache cache;
    private final Supplier<Instant> clock;
    private final Sleeper sleeper;
    private final Executor background;
    private final boolean enabled;
    private final Object fetchLock = new Object();
    private final Map<String, Instant> lastRequest = new HashMap<>();
    private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
    private final Map<HintKey, List<Candidate>> memo = new ConcurrentHashMap<>();

    @Inject
    public UpgradeCheckService(GitStore git, RegistryClient client, RegistryCredentials credentials, TagCache cache,
            @ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(git, client, credentials, cache, Instant::now, UpgradeCheckService::sleep,
                Executors.newSingleThreadExecutor(Thread.ofVirtual().name("registry-refresh").factory()),
                net.slavus.spaas.repo.GitStoreProducer.remoteConfigured(repoUrl, stateDir));
    }

    public UpgradeCheckService(GitStore git, RegistryClient client, RegistryCredentials credentials, TagCache cache,
            Supplier<Instant> clock, Sleeper sleeper, Executor background, boolean enabled) {
        this.git = git;
        this.client = client;
        this.credentials = credentials;
        this.cache = cache;
        this.clock = clock;
        this.sleeper = sleeper;
        this.background = background;
        this.enabled = enabled;
    }

    /** Zaustavlja pozadinsko osvježavanje pri gašenju kontrolera. */
    @PreDestroy
    void shutdown() {
        if (background instanceof ExecutorService es) es.shutdownNow();
    }

    private static void sleep(Duration d) {
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Scheduled(every = "6h", delayed = "5m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledRefresh() {
        if (!enabled) return;
        try {
            refreshAll();
        } catch (RuntimeException e) {
            LOG.warnf("Provjera novih verzija imageova nije uspjela: %s", e.getMessage());
        }
    }

    /** Svi različiti repozitoriji usklađenih servisa, redom; preskače one kojima {@code next_try} nije prošao. */
    public void refreshAll() {
        List<Target> targets = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            List<String> managed = state.services().entrySet().stream().filter(e -> e.getValue().isManaged())
                    .map(Map.Entry::getKey).toList();
            return targets(state, managed);
        });
        // retci imageova koje više nijedan usklađen servis ne koristi
        cache.retain(targets.stream().map(Target::cacheKey).collect(Collectors.toSet()));
        fetch(targets, true);
    }

    /**
     * Ručno osvježavanje tagova servisa: provjera i prijava odmah, dohvat u pozadini ({@link Options#refreshing}).
     *
     * @throws RefreshTooSoonException kad je neki repozitorij servisa provjeren u zadnjih 5 min ili registry traži
     *         pauzu (429), ili osvježavanje već traje
     */
    public void refreshService(String svc) {
        ServiceName.validate(svc);
        List<Target> targets = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            ServiceSpec spec = state.services().get(svc);
            if (spec == null) throw new ServiceNotFoundException(svc);
            if (!spec.isManaged()) {
                throw new ValidationException(List.of(new Violation("SERVICE_UNMANAGED", null, "Servis " + svc
                        + " nije usklađen; nove verzije se provjeravaju samo za usklađene servise")));
            }
            return targets(state, List.of(svc));
        });
        Instant now = clock.get();
        for (Target t : targets) {
            Optional<TagCache.Entry> e = cache.get(t.cacheKey());
            if (e.isEmpty()) continue;
            Instant until = null;
            if (e.get().triedAt() != null) until = e.get().triedAt().plus(MIN_MANUAL_INTERVAL);
            if (e.get().nextTry() != null && (until == null || e.get().nextTry().isAfter(until))) {
                until = e.get().nextTry();
            }
            if (until != null && until.isAfter(now)) {
                Duration wait = Duration.between(now, until);
                throw new RefreshTooSoonException("Tagovi za " + t.cacheKey() + " su nedavno provjereni; ponovno za "
                        + Math.max(1, (wait.toSeconds() + 59) / 60) + " min", wait);
            }
        }
        if (targets.isEmpty()) return;
        if (!refreshing.add(svc)) {
            throw new RefreshTooSoonException("Osvježavanje tagova za " + svc + " je već u tijeku",
                    Duration.ofSeconds(5));
        }
        try {
            background.execute(() -> {
                try {
                    fetch(targets, false);
                } finally {
                    refreshing.remove(svc);
                }
            });
        } catch (RuntimeException e) {
            refreshing.remove(svc);
            throw e;
        }
    }

    /** Opcije nadogradnje servisa, samo iz predmemorije. */
    public Options options(String svc) {
        ServiceName.validate(svc);
        byte[] compose = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            if (!state.services().containsKey(svc)) throw new ServiceNotFoundException(svc);
            return state.compose(svc);
        });
        return new Options(containerOptions(compose, cache.all()), refreshing.contains(svc));
    }

    /** Najnoviji kandidat servisa (glavni kontejner prvi), samo iz predmemorije. */
    public Optional<Candidate> newest(String svc) {
        ServiceName.validate(svc);
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        UpgradeHint h = hints(state).get(svc);
        return h == null ? Optional.empty() : Optional.of(new Candidate(h.tag(), h.kind()));
    }

    /**
     * Najnovija verzija po usklađenom servisu (servisi bez kandidata nisu u mapi). Popis servisa ovo zove na svakom
     * zahtjevu, pa se kandidati pamte po (repozitorij, zadnji uspjeli dohvat, tag) i tagovi se čitaju tek kad stigne
     * novi popis. Greška predmemorije ne ruši popis servisa: tada nema oznaka.
     */
    public Map<String, UpgradeHint> hints(ClusterState state) {
        try {
            Map<String, Instant> stamps = cache.stamps();
            Map<String, UpgradeHint> out = new LinkedHashMap<>();
            state.services().forEach((name, spec) -> {
                if (!spec.isManaged() || state.compose(name) == null) return;
                ComposeFile f;
                try {
                    f = ComposeFile.parse(state.compose(name));
                } catch (RuntimeException e) {
                    return;
                }
                String main = spec.expose() == null ? null : spec.expose().container();
                List<String> ordered = new ArrayList<>();
                f.containers().stream().filter(c -> c.equals(main)).forEach(ordered::add);
                f.containers().stream().filter(c -> !c.equals(main)).forEach(ordered::add);
                for (String c : ordered) {
                    List<Candidate> newer = memoNewer(f.image(c), stamps);
                    if (!newer.isEmpty()) {
                        Candidate last = newer.getLast();
                        out.put(name, new UpgradeHint(c, last.tag(), last.kind()));
                        return;
                    }
                }
            });
            return out;
        } catch (RuntimeException e) {
            LOG.warnf("Oznake novih verzija nisu pročitane: %s", e.getMessage());
            return Map.of();
        }
    }

    private List<Candidate> memoNewer(String image, Map<String, Instant> stamps) {
        ImageRef ref;
        try {
            ref = ImageRef.parse(image);
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        if (!checkable(ref)) return List.of();
        Instant at = stamps.get(ref.cacheKey());
        if (at == null) return List.of();
        HintKey key = new HintKey(ref.cacheKey(), at, ref.tag());
        List<Candidate> hit = memo.get(key);
        if (hit != null) return hit;
        List<Candidate> newer = cache.get(ref.cacheKey()).map(e -> TagScheme.newer(ref.tag(), e.tags()))
                .orElse(List.of());
        if (memo.size() >= MEMO_MAX) memo.clear();
        memo.put(key, newer);
        return newer;
    }

    private List<ContainerOptions> containerOptions(byte[] compose, Map<String, TagCache.Entry> entries) {
        if (compose == null) return List.of();
        ComposeFile f;
        try {
            f = ComposeFile.parse(compose);
        } catch (RuntimeException e) {
            return List.of();
        }
        List<ContainerOptions> out = new ArrayList<>();
        for (String c : f.containers()) {
            String image = f.image(c);
            String label = f.labels(c).get(BACKUP_LABEL);
            boolean postgres = label != null ? label.equals(BackupKind.POSTGRES.label())
                    : BackupKind.detect(image, !f.volumes(c).isEmpty()) == BackupKind.POSTGRES;
            ImageRef ref;
            try {
                ref = ImageRef.parse(image);
            } catch (IllegalArgumentException e) {
                out.add(new ContainerOptions(c, image, null, List.of(),
                        "image se ne može pročitati (" + image + "), nove verzije se ne provjeravaju", null, postgres));
                continue;
            }
            TagCache.Entry entry = checkable(ref) ? entries.get(ref.cacheKey()) : null;
            List<Candidate> newer = entry == null ? List.of() : TagScheme.newer(ref.tag(), entry.tags());
            out.add(new ContainerOptions(c, image, ref.tag(), newer, entry == null ? null : entry.error(),
                    entry == null ? null : entry.fetchedAt(), postgres));
        }
        return out;
    }

    /** Ima li smisla tražiti tagove: tag s verzijom, bez digesta. */
    private static boolean checkable(ImageRef ref) {
        return ref.digest() == null && ref.tag() != null && TagScheme.parse(ref.tag()).isPresent();
    }

    /** Različiti repozitoriji imageova zadanih servisa, s vjerodajnicama i oznakom insecure; zovi pod RepoLockom. */
    private List<Target> targets(ClusterState state, List<String> services) {
        Map<String, Target> out = new LinkedHashMap<>();
        Map<String, Optional<Creds>> credsByHost = new HashMap<>();
        for (String svc : services) {
            byte[] compose = state.compose(svc);
            if (compose == null) continue;
            ComposeFile f;
            try {
                f = ComposeFile.parse(compose);
            } catch (RuntimeException e) {
                continue;
            }
            for (String c : f.containers()) {
                ImageRef ref;
                try {
                    ref = ImageRef.parse(f.image(c));
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (!checkable(ref) || out.containsKey(ref.cacheKey())) continue;
                Optional<Creds> creds = credsByHost.computeIfAbsent(ref.registry(), credentials::get);
                ClusterConfig.Registry reg = state.cluster().registry(RegistryCredentials.normalizeHost(ref.registry()));
                out.put(ref.cacheKey(), new Target(ref.cacheKey(), ref, creds, reg != null && reg.insecure()));
            }
        }
        return List.copyOf(out.values());
    }

    private void fetch(List<Target> targets, boolean honourNextTry) {
        synchronized (fetchLock) {
            for (Target t : targets) {
                if (honourNextTry) {
                    Optional<TagCache.Entry> e = cache.get(t.cacheKey());
                    if (e.isPresent() && e.get().nextTry() != null && e.get().nextTry().isAfter(clock.get())) {
                        continue;
                    }
                }
                pace(t.ref().apiHost());
                TagList r;
                try {
                    r = client.listTags(t.ref(), t.creds(), t.insecure());
                } catch (RuntimeException e) {
                    r = new TagList.Failed("dohvat tagova nije uspio: " + e.getClass().getSimpleName());
                }
                Instant done = clock.get();
                lastRequest.put(t.ref().apiHost(), done);
                cache.store(t.cacheKey(), r, done);
                if (r instanceof TagList.Failed failed) {
                    LOG.infof("Tagovi za %s nisu dohvaćeni: %s", t.cacheKey(), failed.message());
                }
            }
        }
    }

    private void pace(String host) {
        Instant last = lastRequest.get(host);
        if (last == null) return;
        Duration wait = Duration.between(clock.get(), last.plus(HOST_SPACING));
        if (!wait.isNegative() && !wait.isZero()) sleeper.sleep(wait);
    }
}
