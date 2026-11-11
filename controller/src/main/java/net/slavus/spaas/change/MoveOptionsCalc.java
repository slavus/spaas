package net.slavus.spaas.change;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import net.slavus.spaas.backup.RestoreService;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Pregled premještanja ({@link ServiceMove#options}): veličina {@code _data} na izvoru ({@code du -sb}, zapamćena
 * {@value #CACHE_SECONDS} s po servisu i nodeu, da otvaranje Postavki ne radi SSH svaki put), procjena zastoja,
 * kandidati s RAM-om i upozorenjima, problemi klastera, zahtjevi ciljnog noda i pažnja prijašnjeg premještanja.
 */
final class MoveOptionsCalc {

    static final long CACHE_SECONDS = 60;
    static final Duration DU_TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern DIGITS = Pattern.compile("^\\d+$");

    /** Zapamćena veličina podataka. */
    private record Size(Instant at, Long bytes, String note) {}

    private final ServiceMove m;
    private final Map<String, Size> sizes = new ConcurrentHashMap<>();
    /** Sat za predmemoriju; testovi ga pomiču. */
    Supplier<Instant> now = Instant::now;

    MoveOptionsCalc(ServiceMove m) {
        this.m = m;
    }

    ServiceMove.MoveOptions options(String svc) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(m.git));
        ServiceSpec spec = ServiceMove.managed(state, svc);
        NodeConfig src = state.nodes().get(spec.node());
        long need = ServiceMove.limitsMb(state.compose(svc));
        Size size = src == null ? new Size(now.get(), null, "Node " + spec.node() + " ne postoji u nodes/")
                : size(svc, src, state.cluster());
        List<ServiceMove.Candidate> candidates = new ArrayList<>();
        for (String n : state.nodes().keySet().stream().sorted().toList()) {
            if (!n.equals(spec.node())) candidates.add(candidate(state, spec, n, need));
        }
        ClusterConfig.BackupTarget backup = state.cluster().backup();
        List<String> requirements = backup == null || backup.url() == null || backup.url().isBlank() ? List.of()
                : RestoreService.moveRequirements(svc, null, backup.url());
        return new ServiceMove.MoveOptions(size.bytes(), size.bytes() == null ? null
                : ServiceMove.estimateSeconds(size.bytes(), measuredRate(svc)), candidates, size.note(),
                m.clusterProblems(state), requirements, m.runs.issues(svc));
    }

    private Size size(String svc, NodeConfig src, ClusterConfig cluster) {
        String key = svc + "@" + src.name();
        Size cached = sizes.get(key);
        Instant t = now.get();
        if (cached != null && cached.at().plusSeconds(CACHE_SECONDS).isAfter(t)) return cached;
        String data = ServiceMove.base(src, cluster) + "/" + svc + "/_data";
        Size fresh;
        try (NodeExecutor ex = m.executors.forNode(src.name())) {
            ExecResult r = ex.exec("du -sb -- " + quote(data) + " | cut -f1", DU_TIMEOUT);
            String out = r.stdout().strip();
            fresh = r.ok() && DIGITS.matcher(out).matches() ? new Size(t, Long.parseLong(out), null)
                    : new Size(t, null, "Veličina " + data + " nije pročitana: " + ServiceMove.tail(r));
        } catch (RuntimeException e) {
            fresh = new Size(t, null, "Veličina " + data + " nije pročitana: " + ServiceMove.message(e));
        }
        sizes.put(key, fresh);
        return fresh;
    }

    /** Protok zadnje uspješne snimke ({@code sizeBytes / durationSec}) ili null. */
    private Double measuredRate(String svc) {
        try {
            return m.backups.snapshots(svc).stream()
                    .filter(s -> "ok".equals(s.status()) && s.sizeBytes() != null && s.durationSec() != null
                            && s.sizeBytes() > 0 && s.durationSec() > 0)
                    .findFirst().map(s -> (double) s.sizeBytes() / s.durationSec()).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private ServiceMove.Candidate candidate(ClusterState state, ServiceSpec spec, String name, long need) {
        NodeConfig node = state.nodes().get(name);
        ServiceCreation.NodeMemory mem = m.memory.apply(name);
        Long avail = mem == null ? null : mem.availableMb();
        Long total = mem != null && mem.totalMb() != null ? mem.totalMb()
                : node.hw() == null ? null : node.hw().memMb();
        long reserved = 0;
        for (ServiceSpec other : state.services().values()) {
            if (name.equals(other.node()) && !other.name().equals(spec.name())) {
                reserved += ServiceMove.limitsMb(state.compose(other.name()));
            }
        }
        boolean fits = avail != null ? avail >= need : total == null || total - reserved >= need;
        List<Violation> warnings = new ArrayList<>(ServiceMove.placementProblems(state, spec, node));
        Violation creds = m.targetCredsMissing(state, name);
        if (creds != null) warnings.add(creds);
        if (!node.acceptsNewServices()) {
            warnings.add(new Violation("NODE_CORDONED", null, "Node " + name + " je isključen iz smještaja novih"
                    + " servisa (ne smještaj nove); premještanje je ipak moguće."));
        }
        if (!fits) {
            warnings.add(new Violation("LOW_RAM", null, "Node " + name + " ima " + (avail != null ? avail
                    + " MB slobodnog" : (total - reserved) + " MB nerezerviranog") + " RAM-a, a limiti servisa "
                    + spec.name() + " traže " + need + " MB."));
        }
        return new ServiceMove.Candidate(name, avail, reserved, total, fits, warnings);
    }
}
