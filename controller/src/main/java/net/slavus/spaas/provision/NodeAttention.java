package net.slavus.spaas.provision;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.NodeRemoved;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.wg.WireguardService;

/**
 * Popis "treba pažnju" po nodeu (Nodeovi, Detalj noda):
 * <ul>
 *   <li>{@code script-stale} (error): {@code bootstrap/<n>.sh} nije iscrtana nakon promjene ključeva klastera
 *       ({@link StaleScript})</li>
 *   <li>{@code profile-drift}, {@code profile-check-failed} i {@code script-pending} (info): zadnja provjera profila
 *       ({@link ProfileDriftService})</li>
 *   <li>{@code user-key-pending} (error): uklanjanje SSH ključa korisnika s noda nije uspjelo ({@link UserSshKeys})</li>
 *   <li>{@code wg-peer-missing} (error): node ima {@code wgIp}, ali nema javni ključ u gitu, pa ga sinkronizacija
 *       edgea preskače (samo kad edge ima WireGuard)</li>
 *   <li>{@code wg-handshake}: zadnji WireGuard handshake s edgeom stariji od 3 min, ili ga nema (samo node s javnim
 *       ključem u gitu, ne edge)</li>
 *   <li>{@code security-updates} i {@code reboot-required}: iz {@link OsUpdateHints} (ažuriranja OS-a, Task 9)</li>
 *   <li>pragovi, dostupnost metrika, sat noda i certifikati: iz {@code metrics.MetricsAttention}</li>
 * </ul>
 * Handshakeovi svih peerova čitaju se jednom naredbom na edgeu ({@link WireguardService#handshakeAges}) i drže u kešu
 * {@value #CACHE_SECONDS} s; i greška edgea se kešira, pa nedostupan edge ne znači SSH pokušaj po nodeu i zahtjevu.
 */
@ApplicationScoped
public class NodeAttention implements NodeRemoved {

    static final Duration HANDSHAKE_MAX_AGE = ProvisionSteps.HANDSHAKE_MAX_AGE;
    static final long CACHE_SECONDS = 45;

    /**
     * Upozorenje: vrsta, težina ({@code info}, {@code warn} ili {@code error}) i poruka za GUI. {@code ref} razlikuje
     * više stavki iste vrste na istom nodeu (mount diska, domena certifikata), za stabilan ključ u popisu pažnje i
     * obavijestima; null kad je stavka vrste na nodeu jedna (tada ga nema ni u JSON-u).
     */
    public record Issue(String kind, String severity, String message,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
            String ref) {

        public Issue(String kind, String severity, String message) {
            this(kind, severity, message, null);
        }
    }

    /**
     * Starost zadnjeg WireGuard handshakea s edgeom po nodeu, u sekundama, za popis nodeova: samo nodeovi s javnim
     * ključem u gitu (ne edge); null znači da handshakea nema. {@code error}: edge se nije mogao pročitati (tada je
     * {@code ages} prazan).
     */
    public record HandshakeView(Map<String, Long> ages, String error) {}

    /** Handshakeovi s edgea (javni ključ → starost) ili greška, s vremenom čitanja. */
    private record Handshakes(Instant at, Map<String, Optional<Duration>> ages, String error) {}

    /**
     * Javni WG ključevi nodeova (bez edgea) i razlozi zastarjelih skripti ({@link StaleScript}) iz jedne snimke repoa.
     */
    private record Peers(List<String> nodes, Map<String, String> keys, Map<String, String> staleScripts,
            List<String> noPeerKey, String edge) {}

    private final GitStore git;
    private final ProfileDriftService drift;
    private final WireguardService wireguard;
    private final Iterable<OsUpdateHints> hints;
    Supplier<Instant> now = Instant::now;
    private Handshakes cache;
    private volatile net.slavus.spaas.wg.EdgeProblems edgeProblems = new net.slavus.spaas.wg.EdgeProblems();

    /** Greška zadnjeg čitanja noda za drift noda (npr. host ključ ne odgovara), ili null. */
    java.util.function.Function<String, String> driftCheckError = n -> null;

    /** Greške čitanja nodeova iz provjere drifta ({@code DriftService#nodeCheckErrors}) kao pažnja noda. */
    @Inject
    void setDriftCheckErrors(jakarta.enterprise.inject.Instance<net.slavus.spaas.drift.DriftService> d) {
        this.driftCheckError = n -> d.isResolvable() ? d.get().nodeCheckErrors().get(n) : null;
    }

    /** Pažnja ključeva korisnika ({@code user-key-pending}) po nodeu. */
    java.util.function.Function<String, List<Issue>> userKeys = n -> List.of();

    @Inject
    void setUserKeys(Instance<UserSshKeys> keys) {
        this.userKeys = n -> keys.isResolvable() ? keys.get().attention(n) : List.of();
    }

    /** Pažnja iz metrika (pragovi, dostupnost, sat, certifikati; {@code MetricsAttention}): node i je li edge. */
    java.util.function.BiFunction<String, Boolean, List<Issue>> metrics = (n, edge) -> List.of();

    @Inject
    void setMetrics(Instance<net.slavus.spaas.metrics.MetricsAttention> m) {
        this.metrics = (n, edge) -> m.isResolvable() ? m.get().issues(n, edge) : List.of();
    }

    /** Problemi edgea (vanjski peerovi, rute, sinkronizacija WireGuarda) kao pažnja edge noda. */
    @Inject
    void setEdgeProblems(net.slavus.spaas.wg.EdgeProblems edgeProblems) {
        this.edgeProblems = edgeProblems;
    }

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

    /** Pažnja za sve nodeove (node bez upozorenja ima prazan popis); repo se čita jednom. */
    public Map<String, List<Issue>> all() {
        Peers peers = peers();
        Map<String, List<Issue>> out = new LinkedHashMap<>();
        for (String n : peers.nodes()) out.put(n, issues(n, peers));
        return out;
    }

    /** Starosti handshakea svih nodeova iz istog keša kao pažnja (jedno čitanje edgea); bez peerova bez SSH-a. */
    public HandshakeView handshakes() {
        Peers peers = peers();
        if (peers.keys().isEmpty()) return new HandshakeView(Map.of(), null);
        Handshakes h = cached();
        if (h.error() != null) return new HandshakeView(Map.of(), h.error());
        Map<String, Long> ages = new LinkedHashMap<>();
        peers.keys().forEach((node, key) -> ages.put(node, h.ages().getOrDefault(key, Optional.empty())
                .map(Duration::toSeconds).orElse(null)));
        return new HandshakeView(ages, null);
    }

    /**
     * Starosti handshakea vanjskih WireGuard peerova (ime → javni ključ) iz istog keša (jedno čitanje edgea), u
     * sekundama; null znači da handshakea nema.
     */
    public HandshakeView externalHandshakes(Map<String, String> keys) {
        if (keys.isEmpty()) return new HandshakeView(Map.of(), null);
        Handshakes h = cached();
        if (h.error() != null) return new HandshakeView(Map.of(), h.error());
        Map<String, Long> ages = new LinkedHashMap<>();
        keys.forEach((name, key) -> ages.put(name, h.ages().getOrDefault(key, Optional.empty())
                .map(Duration::toSeconds).orElse(null)));
        return new HandshakeView(ages, null);
    }

    public List<Issue> issues(String node) {
        Peers peers = peers();
        if (!peers.nodes().contains(node)) throw new NotFoundException("Node ne postoji: " + node);
        return issues(node, peers);
    }

    private List<Issue> issues(String node, Peers peers) {
        List<Issue> out = new ArrayList<>();
        String stale = peers.staleScripts().get(node);
        if (stale != null) out.add(new Issue("script-stale", "error", stale));
        if (peers.noPeerKey().contains(node)) {
            out.add(new Issue("wg-peer-missing", "error", "node ima wgIp, ali u gitu nema javnog WireGuard ključa ("
                    + RepoPaths.wgPeer(node) + "), pa nije peer na gatewayu i promet prema njemu ne radi; ponovi korak "
                    + "WireGuard pripreme noda"));
        }
        out.addAll(drift.attention(node));
        out.addAll(userKeys.apply(node));
        String driftError = driftCheckError.apply(node);
        if (driftError != null) out.add(new Issue("drift-check-failed", "warn", driftError));
        if (node.equals(peers.edge())) {
            // npr. wg-route:<cidr> → vrsta wg-route, ref <cidr>
            edgeProblems.all().forEach((key, msg) -> out.add(new Issue(kindOf(key), "warn", msg, refOf(key))));
            // Caddy ne radi (ni vraćanje nije uspjelo) je kritično; nedostupan L4 port je upozorenje
            net.slavus.spaas.caddy.EdgeCaddyState.attention().forEach((key, msg) -> out.add(new Issue(kindOf(key),
                    key.equals("caddy-down") ? "error" : "warn", msg, refOf(key))));
        }
        handshake(peers.keys().get(node)).ifPresent(out::add);
        try {
            out.addAll(metrics.apply(node, node.equals(peers.edge())));
        } catch (RuntimeException e) {
            // baza metrika nedostupna: ostala pažnja noda i dalje vrijedi; vlastita vrsta (ne sudara se s
            // metrics-unavailable kolektora) i stalna poruka (tekst iznimke može imati putanje i ide u obavijesti)
            out.add(new Issue("metrics-attention-failed", "info", "pažnja iz metrika nije dostupna (baza metrika)"));
        }
        for (OsUpdateHints h : hints) {
            h.hint(node).ifPresent(hint -> {
                if (hint.securityUpdates() > 0) {
                    out.add(new Issue("security-updates", "warn", "čeka " + hint.securityUpdates()
                            + " sigurnosnih ažuriranja"));
                }
                if (hint.rebootRequired()) {
                    out.add(new Issue("reboot-required", "warn", "treba restart (npr. novi kernel)"));
                }
                if (hint.notes() != null) {
                    hint.notes().forEach(n -> out.add(new Issue(n.kind(), n.severity(), n.message())));
                }
            });
        }
        return out;
    }

    /** Vrsta iz ključa problema edgea ({@code wg-route:<cidr>} → {@code wg-route}). */
    private static String kindOf(String key) {
        int i = key.indexOf(':');
        return i < 0 ? key : key.substring(0, i);
    }

    /** Ostatak ključa problema edgea ({@code wg-route:<cidr>} → {@code <cidr>}), ili null. */
    private static String refOf(String key) {
        int i = key.indexOf(':');
        return i < 0 ? null : key.substring(i + 1);
    }

    private Peers peers() {
        return RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            String edge = state.cluster().edgeNode();
            Map<String, String> keys = new LinkedHashMap<>();
            Map<String, String> stale = new LinkedHashMap<>();
            List<String> noPeerKey = new ArrayList<>();
            java.util.Set<String> revoked = ClusterKeys.revoked(git);
            boolean edgeWg = git.read(RepoPaths.wgPeer(edge)).isPresent();
            for (String n : state.nodes().keySet()) {
                StaleScript.problem(state.nodes().get(n), git.read(RepoPaths.bootstrapScript(n)).orElse(null), revoked)
                        .ifPresent(p -> stale.put(n, p));
                if (n.equals(edge)) continue;
                var pub = git.read(RepoPaths.wgPeer(n));
                pub.ifPresent(b -> keys.put(n, new String(b, StandardCharsets.UTF_8).strip()));
                // sinkronizacija edgea takav node preskače (bez ključa peer bi pokvario wg0.conf)
                if (pub.isEmpty() && edgeWg && state.nodes().get(n).wgIp() != null) noPeerKey.add(n);
            }
            return new Peers(List.copyOf(state.nodes().keySet()), keys, stale, List.copyOf(noPeerKey), edge);
        });
    }

    private Optional<Issue> handshake(String peerKey) {
        if (peerKey == null) return Optional.empty();
        Handshakes h = cached();
        if (h.error() != null) {
            return Optional.of(new Issue("wg-handshake", "warn", "WireGuard handshake nije provjeren: " + h.error()));
        }
        Optional<Duration> age = h.ages().getOrDefault(peerKey, Optional.empty());
        if (age.isEmpty()) {
            return Optional.of(new Issue("wg-handshake", "error", "nema WireGuard handshakea s gatewayem"));
        }
        if (age.get().compareTo(HANDSHAKE_MAX_AGE) > 0) {
            return Optional.of(new Issue("wg-handshake", "error", "zadnji WireGuard handshake s gatewayem prije "
                    + age.get().toMinutes() + " min"));
        }
        return Optional.empty();
    }

    /** Uklonjeni node: keš handshakeova se odbacuje (node istog imena dodan ponovno ne vidi stari peer). */
    @Override
    public synchronized void forget(String node) {
        cache = null;
    }

    /** Keširani handshakeovi; jedno čitanje s edgea u {@value #CACHE_SECONDS} s, i kad ono ne uspije. */
    private synchronized Handshakes cached() {
        Instant t = now.get();
        if (cache != null && Duration.between(cache.at(), t).toSeconds() < CACHE_SECONDS) return cache;
        try {
            cache = new Handshakes(t, wireguard.handshakeAges(), null);
        } catch (RuntimeException e) {
            cache = new Handshakes(t, Map.of(), e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage());
        }
        return cache;
    }
}
