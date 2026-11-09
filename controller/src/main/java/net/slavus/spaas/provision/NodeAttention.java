package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.wg.WireguardService;

/**
 * Popis "treba pažnju" po nodeu (Nodeovi, Detalj noda):
 * <ul>
 *   <li>{@code profile-drift} / {@code profile-check-failed}: zadnja provjera profila ({@link ProfileDriftService})</li>
 *   <li>{@code wg-handshake}: zadnji WireGuard handshake s edgeom stariji od 3 min, ili ga nema (samo node s javnim
 *       ključem u gitu, ne edge)</li>
 *   <li>{@code security-updates} i {@code reboot-required}: iz {@link OsUpdateHints} (ažuriranja OS-a, Task 9)</li>
 * </ul>
 */
@ApplicationScoped
public class NodeAttention {

    static final Duration HANDSHAKE_MAX_AGE = ProvisionSteps.HANDSHAKE_MAX_AGE;

    /** Upozorenje: vrsta, težina ({@code warn} ili {@code error}) i poruka za GUI. */
    public record Issue(String kind, String severity, String message) {}

    private final GitStore git;
    private final ProfileDriftService drift;
    private final WireguardService wireguard;
    private final Iterable<OsUpdateHints> hints;

    @Inject
    public NodeAttention(GitStore git, ProfileDriftService drift, WireguardService wireguard,
            Instance<OsUpdateHints> hints) {
        this(git, drift, wireguard, (Iterable<OsUpdateHints>) hints);
    }

    public NodeAttention(GitStore git, ProfileDriftService drift, WireguardService wireguard,
            Iterable<OsUpdateHints> hints) {
        this.git = git;
        this.drift = drift;
        this.wireguard = wireguard;
        this.hints = hints;
    }

    /** Pažnja za sve nodeove (node bez upozorenja ima prazan popis). */
    public Map<String, List<Issue>> all() {
        Map<String, List<Issue>> out = new LinkedHashMap<>();
        for (String n : RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()))) {
            out.put(n, issues(n));
        }
        return out;
    }

    public List<Issue> issues(String node) {
        List<Issue> out = new ArrayList<>(drift.attention(node));
        handshake(node).ifPresent(out::add);
        for (OsUpdateHints h : hints) {
            h.hint(node).ifPresent(hint -> {
                if (hint.securityUpdates() > 0) {
                    out.add(new Issue("security-updates", "warn", "čeka " + hint.securityUpdates()
                            + " sigurnosnih ažuriranja"));
                }
                if (hint.rebootRequired()) {
                    out.add(new Issue("reboot-required", "warn", "treba restart (npr. novi kernel)"));
                }
            });
        }
        return out;
    }

    private Optional<Issue> handshake(String node) {
        boolean peer = RepoLock.run(() -> !node.equals(ClusterState.load(git).cluster().edgeNode())
                && git.read(RepoPaths.wgPeer(node)).isPresent());
        if (!peer) return Optional.empty();
        try {
            Optional<Duration> age = wireguard.handshakeAge(node);
            if (age.isEmpty()) {
                return Optional.of(new Issue("wg-handshake", "error", "nema WireGuard handshakea s edgeom"));
            }
            if (age.get().compareTo(HANDSHAKE_MAX_AGE) > 0) {
                return Optional.of(new Issue("wg-handshake", "error", "zadnji WireGuard handshake s edgeom prije "
                        + age.get().toMinutes() + " min"));
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.of(new Issue("wg-handshake", "warn", "WireGuard handshake nije provjeren: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())));
        }
    }
}
