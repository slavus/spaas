package net.slavus.spaas.drift;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.caddy.ManualCaddyService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Drift Caddyfilea na edgeu ({@link Drift#CADDY}, predmet je edge node): {@code <base>/<dir>/conf/Caddyfile} i
 * {@code conf/<rel>} za svaku datoteku iz {@code caddy/conf/} repoa, jednim {@code sha256sum}.
 *
 * <p>Osnovica je sažetak bajtova zadnje uspješne primjene ({@link ApplyState#caddyAppliedSha()}), pa Caddyfile koji je
 * primjena zapisala drugačije od gita (npr. bez {@code layer4} na imageu bez L4 modula) nije drift. Datoteka koja je
 * ista kao iscrtavanje iz gita također nije drift. Bez osnovice se uspoređuje samo s iscrtavanjem iz gita, a drift to
 * kaže ({@link #UNKNOWN_BASELINE}). Dok Caddy čeka primjenu ({@link ApplyState#caddyPending()}: git je noviji od edgea)
 * drift se ne prijavljuje.
 *
 * <p>Prihvaćanje ide istim putem kao spremanje ručnog dijela ({@link ManualCaddyService#acceptFromEdge}: provjere,
 * {@code caddy validate} na edgeu prije commita), i to samo za ručni dio i conf datoteke; izmjena generiranog dijela se
 * ne prihvaća ({@value #GENERATED_CODE}). Pregazivanje iscrtava Caddyfile iz gita i primjenjuje ga kroz
 * {@link CaddyApplier} (validacija prije reloada; promjena L4 portova uz {@link NodeOps} edgea), pa neuspjeh ne dira
 * Caddy koji radi.
 */
public final class CaddyDrift {

    public static final String GENERATED_CODE = "CADDY_GENERATED_DRIFT";
    /** Razlog uz drift koji mijenja generirani dio ({@link Drift#acceptBlocked()}). */
    public static final String GENERATED = "generirani dio se iscrtava iz app.yml i ruta; premjesti izmjenu u ručni dio"
            + " ili pregazi";
    static final String UNKNOWN_BASELINE = "! osnovica nepoznata: kontroler nema sažetak zadnje primjene Caddyfilea, pa"
            + " se edge uspoređuje s iscrtavanjem iz gita";
    static final String MISSING = "datoteka nedostaje na edgeu";
    static final String AUDIT_OVERWRITE = "drift Caddyfilea pregažen";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final NodeOps nodeOps;
    private final CaddyApplier caddy;
    private final ManualCaddyService manual;

    public CaddyDrift(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState, NodeOps nodeOps,
            CaddyApplier caddy, ManualCaddyService manual) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.applyState = applyState;
        this.nodeOps = nodeOps;
        this.caddy = caddy;
        this.manual = manual;
    }

    // ---------------------------------------------------------------- otkrivanje

    /**
     * Stanje edgea za jednu provjeru: datoteke koje odstupaju (ime → bajtovi s edgea, null kad nedostaje), očekivano iz
     * gita (ime → bajtovi; Caddyfile je iscrtavanje), je li izmjena Caddyfilea samo u ručnom dijelu i je li osnovica
     * poznata.
     */
    record Read(String edge, Map<String, byte[]> drifting, Map<String, byte[]> expected, boolean manualOnly,
            boolean baselineKnown) {}

    /**
     * Drift Caddyfilea na {@code edge} prema gitu ({@code s}, {@code gitCaddyfile} = {@code caddy/Caddyfile} iz istog
     * HEAD-a). Prazno kad nema drifta, kad Caddy čeka primjenu ili kad {@code <base>/<dir>} ne drži spaas Caddy. Ne
     * uzima brave: zovi izvan RepoLocka, sa snimkom stanja.
     *
     * @throws RuntimeException edge se ne može pročitati
     */
    public static Optional<Drift> detect(ClusterState s, byte[] gitCaddyfile, NodeExecutor edge, ApplyState a) {
        if (a.caddyPending()) return Optional.empty();
        return read(s, gitCaddyfile, edge, a.caddyAppliedSha(), a.domainOwners()).map(CaddyDrift::toDrift);
    }

    static Optional<Read> read(ClusterState s, byte[] gitCaddyfile, NodeExecutor edge,
            Optional<Map<String, String>> applied, Map<String, String> owners) {
        String edgeName = s.cluster().edgeNode();
        NodeConfig n = s.nodes().get(edgeName);
        if (n == null) return Optional.empty();
        String root = n.basePath() + "/" + s.cluster().caddyDir();
        // korisnikov Caddy (prije preuzimanja) nije pod spaasom: nema što uspoređivati
        if (!CaddyApplier.isSpaasCaddy(edge.read(root + "/compose.yml").orElse(null))) return Optional.empty();

        byte[] rendered = EdgeCaddyChange.render(s, gitCaddyfile, new HashMap<>(), owners).caddyfile();
        Map<String, byte[]> expected = new LinkedHashMap<>();
        expected.put(CaddyApplier.CADDYFILE, rendered);
        s.caddyConfFiles().forEach((rel, b) -> expected.put(CaddyApplier.CONF_PREFIX + rel, b));
        Map<String, String> paths = new LinkedHashMap<>();
        expected.keySet().forEach(name -> paths.put(name, root + "/conf/" + (name.equals(CaddyApplier.CADDYFILE)
                ? CaddyApplier.CADDYFILE : name.substring(CaddyApplier.CONF_PREFIX.length()))));

        ExecResult r = edge.exec("sha256sum -- " + String.join(" ", paths.values().stream().map(p -> quote(p))
                .toList()), TIMEOUT);
        Map<String, String> sums = DriftDetector.parseSums(r.stdout());
        Map<String, String> baseline = applied.orElse(Map.of());
        Map<String, byte[]> drifting = new LinkedHashMap<>();
        for (var e : paths.entrySet()) {
            String name = e.getKey();
            String sum = sums.get(e.getValue());
            boolean missing = sum == null && r.stderr().lines()
                    .anyMatch(l -> l.contains(e.getValue()) && l.contains("No such file"));
            if (sum == null && !missing) {
                // ni sažetak ni „nema datoteke“ (npr. bez prava čitanja): ne zaključuje se ništa
                throw new IllegalStateException("sha256sum na edgeu nije vratio sažetak za " + e.getValue() + ": "
                        + (r.stderr().isBlank() ? "izlaz " + r.exitCode() : r.stderr().strip()));
            }
            if (sum != null && sum.equals(baseline.get(name))) continue;
            byte[] actual = sum == null ? null : edge.read(e.getValue()).orElse(null);
            if (actual != null && sameAsGit(name, actual, expected.get(name))) continue;
            drifting.put(name, actual);
        }
        if (drifting.isEmpty()) return Optional.empty();
        boolean manualOnly = !drifting.containsKey(CaddyApplier.CADDYFILE)
                || manualOnly(s, drifting.get(CaddyApplier.CADDYFILE), rendered, owners);
        return Optional.of(new Read(edgeName, drifting, expected, manualOnly, applied.isPresent()));
    }

    /** Iscrtavanje iz gita, ili ono bez {@code layer4} (kako ga primjena zapisuje na imageu bez L4 modula). */
    private static boolean sameAsGit(String name, byte[] actual, byte[] expected) {
        if (Arrays.equals(actual, expected)) return true;
        return name.equals(CaddyApplier.CADDYFILE) && Arrays.equals(actual, CaddyfileRenderer.withoutLayer4(expected));
    }

    /**
     * Je li Caddyfile s edgea upravo ono što bi iscrtavanje iz gita dalo s njegovim ručnim dijelom (generirani dio
     * ovisi i o ručnom, npr. L4 port koji zauzima ručna stranica). Ručni dio koji se ne može raščlaniti: usporedba samo
     * generiranog dijela s iscrtavanjem iz gita.
     */
    private static boolean manualOnly(ClusterState s, byte[] edgeCaddyfile, byte[] rendered,
            Map<String, String> owners) {
        if (edgeCaddyfile == null) return false;
        try {
            byte[] withEdgeManual = EdgeCaddyChange.render(s, edgeCaddyfile, new HashMap<>(), owners).caddyfile();
            return sameAsGit(CaddyApplier.CADDYFILE, edgeCaddyfile, withEdgeManual);
        } catch (ValidationException e) {
            String generated = CaddyfileBlocks.generatedPart(edgeCaddyfile);
            return !generated.isEmpty() && (generated.equals(CaddyfileBlocks.generatedPart(rendered))
                    || generated.equals(CaddyfileBlocks.generatedPart(CaddyfileRenderer.withoutLayer4(rendered))));
        }
    }

    private static Drift toDrift(Read r) {
        StringBuilder out = new StringBuilder();
        if (!r.baselineKnown()) out.append(UNKNOWN_BASELINE).append('\n');
        r.drifting().forEach((name, actual) -> {
            byte[] expected = r.expected().get(name);
            String body;
            if (actual == null) {
                body = MISSING + "\n";
            } else {
                body = DriftDetector.unified(name, expected, actual);
                if (name.equals(CaddyApplier.CADDYFILE)) {
                    // edge bez L4 modula: razlika prema onome što bi primjena stvarno zapisala
                    String stripped = DriftDetector.unified(name, CaddyfileRenderer.withoutLayer4(expected), actual);
                    if (stripped.length() < body.length()) body = stripped;
                }
            }
            DriftDetector.section(out, name, body);
        });
        return new Drift(Drift.CADDY, r.edge(), r.edge(), Instant.now(), out.toString(),
                List.copyOf(r.drifting().keySet()), r.manualOnly() ? null : GENERATED);
    }

    // ---------------------------------------------------------------- prihvaćanje

    /**
     * Ručni dio Caddyfilea i odabrane conf datoteke s edgea postaju commit ({@code files} prazno: sve što odstupa).
     * Edge se čita ponovno (izvan RepoLocka). Vraća prihvaćene datoteke (prazno: ništa više ne odstupa).
     *
     * @throws ValidationException {@value #GENERATED_CODE} kad se Caddyfile mijenja i u generiranom dijelu,
     *     {@code DRIFT_FILE_UNKNOWN} za datoteku koja ne odstupa, {@code CADDYFILE_INVALID} kad ga Caddy odbija
     */
    public Set<String> accept(String edgeName, Set<String> files, String user) {
        record Snap(ClusterState state, String head, byte[] caddyfile) {}
        Snap snap = RepoLock.run(() -> new Snap(ClusterState.load(git), git.head(),
                git.read(RepoPaths.caddyfile()).orElse(null)));
        requireEdge(snap.state(), edgeName);
        Optional<Read> read;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            read = read(snap.state(), snap.caddyfile(), ex, applyState.caddyAppliedSha(), applyState.domainOwners());
        }
        if (read.isEmpty()) return Set.of();
        Read r = read.get();
        Set<String> selected = files == null || files.isEmpty() ? r.drifting().keySet() : files;
        for (String f : selected) {
            if (!r.drifting().containsKey(f)) {
                throw new ValidationException(List.of(new Violation("DRIFT_FILE_UNKNOWN", null, "Datoteka " + f
                        + " ne odstupa od gita (odstupaju: " + String.join(", ", r.drifting().keySet()) + ")")));
            }
        }
        String manualPart = null;
        Map<String, byte[]> conf = new LinkedHashMap<>();
        for (String f : selected) {
            byte[] actual = r.drifting().get(f);
            if (f.equals(CaddyApplier.CADDYFILE)) {
                if (!r.manualOnly()) {
                    throw new ValidationException(List.of(new Violation(GENERATED_CODE, null,
                            "Caddyfile na edgeu " + edgeName + " se ne može prihvatiti u git: " + GENERATED)));
                }
                manualPart = text(f, CaddyfileBlocks.manualPart(actual), actual);
                continue;
            }
            if (actual == null) {
                throw new ValidationException(List.of(new Violation("CADDY_CONF_MISSING_ON_EDGE", null, f
                        + " nedostaje na edgeu; brisanje datoteke iz gita se ne prihvaća odavde (pregazi ili je obriši"
                        + " u gitu)")));
            }
            text(f, null, actual);
            conf.put(f.substring(CaddyApplier.CONF_PREFIX.length()), actual);
        }
        Set<String> taken = new LinkedHashSet<>(selected);
        manual.acceptFromEdge(manualPart, conf, snap.head(), user, "caddy: prihvaćena ručna izmjena s " + edgeName
                + " (" + String.join(", ", taken) + ")");
        return taken;
    }

    /** UTF-8 tekst (git i provjere rade s tekstom); inače 422. */
    private static String text(String name, String value, byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException e) {
            throw new ValidationException(List.of(new Violation("CADDY_DRIFT_NOT_TEXT", null, name
                    + " na edgeu nije tekst (UTF-8), pa se ne prihvaća u git")));
        }
        return value;
    }

    // ---------------------------------------------------------------- pregazivanje

    /**
     * Caddyfile iscrtan iz gita i conf datoteke iz gita na edge: edge {@link NodeOps} (prije RepoLocka), pa pod
     * RepoLockom sync, iscrtavanje i {@link EdgeCaddyChange#applyCaddy} (validacija prije zamjene i reloada, brava
     * Caddyja edgea bez čekanja). Nakon brava vatrozid edgea koji čeka. Vraća grešku vatrozida ili null.
     *
     * @throws ValidationException {@code CADDY_OVERWRITE_FAILED}: Caddyfile nije primijenjen (npr. Caddy ga odbija),
     *     Caddy na edgeu radi dalje s dosadašnjom konfiguracijom
     * @throws net.slavus.spaas.node.NodeBusyException na edgeu radi druga operacija (409)
     */
    public String overwrite(String edgeName, String user) {
        requireEdge(RepoLock.run(() -> ClusterState.load(git)), edgeName);
        EdgeCaddyChange change = new EdgeCaddyChange(git, executors, audit, applyState, caddy, () -> "");
        String err = nodeOps.hold(edgeName, "pregazivanje drifta Caddyfilea", () -> RepoLock.run(() -> {
            change.sync(user);
            ClusterState state = ClusterState.load(git);
            requireEdge(state, edgeName);
            EdgeCaddyChange.Rendered r = change.render(state, git.read(RepoPaths.caddyfile()).orElse(null),
                    new HashMap<>());
            String[] notice = {null};
            String e = change.applyCaddy(state, r, state.caddyConfFiles(), notice);
            if (e == null) {
                applyState.setCaddyPending(false);
                audit.record(user, AUDIT_OVERWRITE, edgeName);
            }
            return e;
        }));
        if (err != null) {
            throw new ValidationException(List.of(new Violation("CADDY_OVERWRITE_FAILED", null, "Caddyfile iz gita"
                    + " nije primijenjen na " + edgeName + " (Caddy radi dalje s dosadašnjom konfiguracijom): " + err)));
        }
        return applyState.edgeFirewallReady()
                ? EdgeFirewall.applyPendingHeld(git, executors, nodeOps, applyState, edgeName) : null;
    }

    private static void requireEdge(ClusterState state, String edgeName) {
        if (!state.cluster().edgeNode().equals(edgeName) || state.nodes().get(edgeName) == null) {
            throw new IllegalArgumentException("Node " + edgeName + " nije edge klastera ("
                    + state.cluster().edgeNode() + ")");
        }
    }
}
