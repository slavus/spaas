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
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.caddy.ConfSecrets;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.caddy.ExternalCaddyFiles;
import net.slavus.spaas.caddy.ExternalCaddyService;
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.caddy.ManualCaddyService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeBusyException;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.routes.ExternalRouteService;

/**
 * Drift Caddyfilea na edgeu ({@link Drift#CADDY}, predmet je edge node): sve datoteke ispod {@code <base>/<dir>/conf/}
 * (Caddyfile, {@code caddy/conf/*} iz repoa i datoteke kojih u repou nema, a Caddyfile ih može uvoziti globom), jednim
 * {@code find … -exec sha256sum}.
 *
 * <p>Osnovica je sažetak bajtova zadnje uspješne primjene ({@link ApplyState#caddyAppliedSha()}), pa Caddyfile koji je
 * primjena zapisala drugačije od gita (npr. bez {@code layer4} na imageu bez L4 modula) nije drift. Datoteka koja je
 * ista kao iscrtavanje iz gita također nije drift. Bez osnovice se uspoređuje samo s iscrtavanjem iz gita, a drift to
 * kaže ({@link #UNKNOWN_BASELINE}). Dok Caddy čeka primjenu ({@link ApplyState#caddyPending()}: git je noviji od edgea)
 * drift je samo ono što se razlikuje i od osnovice i od novog gita; bez osnovice se tada ne prijavljuje ništa.
 * Doslovne tajne se u diffu ne prikazuju.
 *
 * <p>Prihvaćanje ide istim putem kao spremanje ručnog dijela ({@link ManualCaddyService#acceptFromEdge}: provjere,
 * {@code caddy validate} na edgeu prije commita), i to samo za ručni dio i conf datoteke (i nove); izmjena generiranog
 * dijela se ne prihvaća ({@value #GENERATED_CODE}), a dok git čeka primjenu samo uz izričito poništavanje
 * ({@value #NOT_APPLIED_CODE}). Pregazivanje iscrtava Caddyfile iz gita i primjenjuje ga kroz {@link CaddyApplier}
 * (validacija prije reloada; promjena L4 portova uz {@link NodeOps} edgea; datoteke kojih nema u gitu briše prije
 * provjere), pa neuspjela provjera ne dira Caddy koji radi.
 */
public final class CaddyDrift {

    public static final String GENERATED_CODE = "CADDY_GENERATED_DRIFT";
    /** Razlog uz drift koji mijenja generirani dio ({@link Drift#acceptBlocked()}). */
    public static final String GENERATED = "generirani dio se iscrtava iz app.yml i ruta; premjesti izmjenu u ručni dio"
            + " ili pregazi";
    /** Razlog uz drift spaasovih datoteka na korisnikovu Caddyju. */
    static final String EXTERNAL = "datoteke u spaas/ iscrtava spaas; svoje izmjene stavi u svoj Caddyfile, a ove"
            + " pregazi";
    static final String UNKNOWN_BASELINE = "! osnovica nepoznata: kontroler nema sažetak zadnje primjene Caddyfilea, pa"
            + " se gateway uspoređuje s iscrtavanjem iz gita";
    static final String MISSING = "datoteka nedostaje na gatewayu";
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
            boolean baselineKnown, boolean external) {
        /** Zašto se drift ne može prihvatiti u git; null kad može. */
        String blocked() {
            return external ? EXTERNAL : manualOnly ? null : GENERATED;
        }
    }

    /**
     * Drift Caddyfilea na {@code edge} prema gitu ({@code s}, {@code gitCaddyfile} = {@code caddy/Caddyfile} iz istog
     * HEAD-a). Prazno kad nema drifta, kad Caddy čeka primjenu ili kad {@code <base>/<dir>} ne drži spaas Caddy. Ne
     * uzima brave: zovi izvan RepoLocka, sa snimkom stanja.
     *
     * @throws RuntimeException edge se ne može pročitati
     */
    public static Optional<Drift> detect(ClusterState s, byte[] gitCaddyfile, NodeExecutor edge, ApplyState a) {
        Optional<Map<String, String>> applied = a.caddyAppliedSha();
        // git noviji od edgea bez osnovice: edge se ne bi imao s čim usporediti osim s novim gitom (lažni drift)
        if (a.caddyPending() && applied.isEmpty()) return Optional.empty();
        return read(s, gitCaddyfile, edge, applied, a.domainOwners()).map(CaddyDrift::toDrift);
    }

    /** Sve datoteke ispod {@code <root>/conf} sa sažetkom, bez privremenih provjera i {@code Caddyfile.new}. */
    static String listCommand(String conf) {
        return "LC_ALL=C find " + quote(conf) + " -type f ! -path " + quote(conf + "/" + CaddyApplier.VALIDATE_DIR
                + "*") + " ! -path " + quote(conf + "/Caddyfile.new") + " -exec sha256sum -- {} +";
    }

    static Optional<Read> read(ClusterState s, byte[] gitCaddyfile, NodeExecutor edge,
            Optional<Map<String, String>> applied, Map<String, String> owners) {
        String edgeName = s.cluster().edgeNode();
        NodeConfig n = s.nodes().get(edgeName);
        if (n == null) return Optional.empty();
        if (s.cluster().externalCaddy()) return readExternal(s, gitCaddyfile, edge, applied, owners);
        String root = n.basePath() + "/" + s.cluster().caddyDir();
        // korisnikov Caddy (prije preuzimanja) nije pod spaasom: nema što uspoređivati
        if (!CaddyApplier.isSpaasCaddy(edge.read(root + "/compose.yml").orElse(null))) return Optional.empty();

        byte[] rendered = EdgeCaddyChange.render(s, gitCaddyfile, new HashMap<>(), owners).caddyfile();
        Map<String, byte[]> expected = new LinkedHashMap<>();
        expected.put(CaddyApplier.CADDYFILE, rendered);
        s.caddyConfFiles().forEach((rel, b) -> expected.put(CaddyApplier.CONF_PREFIX + rel, b));

        // jedan poziv: sve datoteke u conf/ (i one kojih nema u gitu, a Caddyfile ih uvozi globom)
        String conf = root + "/conf";
        ExecResult r = edge.exec(listCommand(conf), TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("Popis " + conf + " na gatewayu nije uspio: "
                    + (r.stderr().isBlank() ? "izlaz " + r.exitCode() : r.stderr().strip()));
        }
        Map<String, String> sums = new LinkedHashMap<>();
        DriftDetector.parseSums(r.stdout()).forEach((path, sum) -> {
            if (path.startsWith(conf + "/")) sums.put(name(path.substring(conf.length() + 1)), sum);
        });
        Map<String, String> baseline = applied.orElse(Map.of());
        Map<String, byte[]> drifting = new LinkedHashMap<>();
        Set<String> names = new LinkedHashSet<>(expected.keySet());
        sums.keySet().stream().sorted().forEach(names::add);
        for (String name : names) {
            String sum = sums.get(name);
            if (sum == null) {
                drifting.put(name, null);
                continue;
            }
            if (expected.containsKey(name) && sum.equals(baseline.get(name))) continue;
            byte[] actual = edge.read(conf + "/" + rel(name)).orElse(null);
            if (actual == null && !expected.containsKey(name)) continue;
            if (actual != null && expected.containsKey(name) && sameAsGit(name, actual, expected.get(name))) continue;
            drifting.put(name, actual);
        }
        if (drifting.isEmpty()) return Optional.empty();
        boolean manualOnly = !drifting.containsKey(CaddyApplier.CADDYFILE)
                || manualOnly(s, drifting.get(CaddyApplier.CADDYFILE), rendered, owners);
        return Optional.of(new Read(edgeName, drifting, expected, manualOnly, applied.isPresent(), false));
    }

    /**
     * Korisnikov Caddy: samo {@code spaas/sites.caddy} i {@code spaas/global.caddy}. Stranica koju ima korisnikov
     * Caddyfile se ni ne primjenjuje, pa nije drift.
     */
    private static Optional<Read> readExternal(ClusterState s, byte[] gitSites, NodeExecutor edge,
            Optional<Map<String, String>> applied, Map<String, String> owners) {
        Map<String, byte[]> actual = ExternalCaddyFiles.read(edge, s.cluster().caddyTarget());
        Map<String, String> baseline = applied.orElse(Map.of());
        Map<String, byte[]> expected = new LinkedHashMap<>();
        Map<String, byte[]> drifting = new LinkedHashMap<>();
        ExternalCaddyFiles.expected(EdgeCaddyChange.render(s, gitSites, new HashMap<>(), owners).caddyfile())
                .forEach((file, want) -> {
                    String name = ExternalCaddyFiles.PREFIX + file;
                    byte[] have = actual.get(file);
                    expected.put(name, want);
                    boolean same = have != null && (Arrays.equals(have, want)
                            || DriftDetector.sha256(have).equals(baseline.get(file)));
                    if (!same) drifting.put(name, have);
                });
        return drifting.isEmpty() ? Optional.empty() : Optional.of(new Read(s.cluster().edgeNode(), drifting, expected,
                false, applied.isPresent(), true));
    }

    /** Ime u driftu za datoteku {@code <root>/conf/<rel>}: {@code Caddyfile} ili {@code conf/<rel>}. */
    private static String name(String rel) {
        return rel.equals(CaddyApplier.CADDYFILE) ? CaddyApplier.CADDYFILE : CaddyApplier.CONF_PREFIX + rel;
    }

    /** Putanja ispod {@code <root>/conf} za ime u driftu. */
    private static String rel(String name) {
        return name.equals(CaddyApplier.CADDYFILE) ? name : name.substring(CaddyApplier.CONF_PREFIX.length());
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

    /**
     * Razlog zašto conf datoteka s edgea ne ide u git ni u prikaz (privatni ključ, ili nova datoteka koja nije Caddy
     * konfiguracija), ili null.
     */
    static String secretReason(String name, byte[] actual, boolean inGit) {
        if (name.equals(CaddyApplier.CADDYFILE) || actual == null) return null;
        if (ConfSecrets.hasPrivateKey(actual)) return SECRET_KEY;
        if (!inGit && !ConfSecrets.caddyLike(rel(name))) return NOT_CONFIG;
        return null;
    }

    static final String SECRET_KEY = "sadrži privatni ključ (PEM); ne ide u git";
    static final String NOT_CONFIG = "nije Caddy konfiguracija (.caddy, .conf, Caddyfile*); ne ide u git";

    private static Drift toDrift(Read r) {
        StringBuilder out = new StringBuilder();
        if (!r.baselineKnown()) out.append(UNKNOWN_BASELINE).append('\n');
        Map<String, String> blocked = new LinkedHashMap<>();
        r.drifting().forEach((name, actual) -> {
            byte[] expected = r.expected().get(name);
            String secret = secretReason(name, actual, expected != null);
            String body;
            if (actual == null) {
                body = MISSING + "\n";
            } else if (secret != null) {
                // sadržaj se ne sprema u bazu ni ne prikazuje: samo sažetak i veličina
                blocked.put(name, secret);
                body = (expected == null ? EXTRA + "\n" : "") + "sadržaj se ne prikazuje (" + secret + "): sha256 "
                        + DriftDetector.sha256(actual) + ", " + actual.length + " B\n";
            } else {
                body = DriftDetector.unified(name, expected, actual);
                if (name.equals(CaddyApplier.CADDYFILE)) {
                    // edge bez L4 modula: razlika prema onome što bi primjena stvarno zapisala
                    String stripped = DriftDetector.unified(name, CaddyfileRenderer.withoutLayer4(expected), actual);
                    if (stripped.length() < body.length()) body = stripped;
                }
                body = maskSecrets(body);
                if (r.external()) body = ExternalCaddyService.maskHashes(body);
                if (expected == null) body = EXTRA + "\n" + body;
            }
            DriftDetector.section(out, name, body);
        });
        String rowBlocked = r.blocked() != null ? r.blocked()
                : !blocked.isEmpty() && blocked.keySet().containsAll(r.drifting().keySet()) ? Drift.ALL_ITEMS_BLOCKED
                : null;
        return new Drift(Drift.CADDY, r.edge(), r.edge(), Instant.now(), out.toString(),
                List.copyOf(r.drifting().keySet()), rowBlocked, blocked);
    }

    /**
     * Redak diffa s doslovnom tajnom ({@link CaddyTakeover#literalSecrets}, npr. {@code api_token sk_…}) ostaje samo s
     * direktivom i oznakom {@code (tajna)}: diff se sprema u bazu i prikazuje u GUI-ju.
     */
    static String maskSecrets(String diff) {
        StringBuilder out = new StringBuilder();
        for (String line : diff.split("\n", -1)) {
            boolean change = !line.isEmpty() && "+- ".indexOf(line.charAt(0)) >= 0 && !line.startsWith("+++")
                    && !line.startsWith("---");
            String content = change ? line.substring(1) : "";
            if (change && !CaddyTakeover.literalSecrets("Caddyfile", content, "").isEmpty()) {
                String directive = content.strip().split("\\s+", 2)[0];
                line = line.charAt(0) + content.substring(0, content.indexOf(directive)) + directive + " …" + SECRET;
            }
            out.append(line).append('\n');
        }
        out.setLength(out.length() - 1);
        return out.toString();
    }

    static final String SECRET = " (tajna)";
    static final String EXTRA = "datoteka postoji samo na gatewayu (nije u gitu); Caddyfile je može uvoziti";

    // ---------------------------------------------------------------- prihvaćanje

    /**
     * Ručni dio Caddyfilea i odabrane conf datoteke s edgea postaju commit ({@code files} prazno: sve što odstupa).
     * Edge se čita ponovno (izvan RepoLocka). Vraća prihvaćene datoteke (prazno: ništa više ne odstupa).
     *
     * @throws ValidationException {@value #GENERATED_CODE} kad se Caddyfile mijenja i u generiranom dijelu,
     *     {@code DRIFT_FILE_UNKNOWN} za datoteku koja ne odstupa, {@code CADDYFILE_INVALID} kad ga Caddy odbija
     */
    public Accepted accept(String edgeName, Set<String> files, boolean revertUnapplied, String user) {
        record Snap(ClusterState state, String head, byte[] caddyfile) {}
        Snap snap = RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            return new Snap(state, git.head(), git.read(RepoPaths.caddyfile(state.cluster())).orElse(null));
        });
        requireEdge(snap.state(), edgeName);
        NodeConfig edge = snap.state().nodes().get(edgeName);
        // operacija na edgeu ili primjena Caddyja u tijeku: stanje edgea nije za git
        Optional<String> holder = nodeOps.busy(edgeName);
        if (holder.isPresent()) throw new NodeBusyException(edgeName, holder.get());
        if (EdgeCaddyState.busy(edge.basePath(), snap.state().cluster().caddyDir())) {
            throw new NodeBusyException(edgeName, "primjena ili nadogradnja Caddyja");
        }
        if (applyState.caddyPending() && !revertUnapplied) {
            throw new ValidationException(List.of(new Violation(NOT_APPLIED_CODE, null, "Caddyfile iz gita (noviji"
                    + " commit) još nije primijenjen na gatewayu " + edgeName + "; prihvaćanje stanja gatewaya poništilo bi"
                    + " ručni dio i conf datoteke iz tog commita. Pričekaj primjenu ili izričito potvrdi"
                    + " poništavanje.")));
        }
        Optional<Read> read;
        try (NodeExecutor ex = executors.forNode(edgeName)) {
            read = read(snap.state(), snap.caddyfile(), ex, applyState.caddyAppliedSha(), applyState.domainOwners());
        }
        if (read.isEmpty()) return new Accepted(Set.of(), null);
        Read r = read.get();
        if (r.blocked() != null) {
            // ni conf datoteke same: sljedeća primjena iz gita bi tiho pregazila izmjenu generiranog dijela
            throw new ValidationException(List.of(new Violation(GENERATED_CODE, null,
                    "Caddyfile na gatewayu " + edgeName + " se ne može prihvatiti u git: " + r.blocked())));
        }
        Set<String> selected = files;
        if (files == null || files.isEmpty()) {
            // sve što odstupa, osim datoteka koje ne idu u git (ključ, nije konfiguracija)
            selected = new LinkedHashSet<>();
            for (var e : r.drifting().entrySet()) {
                if (secretReason(e.getKey(), e.getValue(), r.expected().containsKey(e.getKey())) == null) {
                    selected.add(e.getKey());
                }
            }
            if (selected.isEmpty()) {
                throw new ValidationException(List.of(new Violation(ConfSecrets.CODE, null, "Na gatewayu " + edgeName
                        + " odstupaju samo datoteke koje ne idu u git (privatni ključ ili nije Caddy konfiguracija);"
                        + " samo pregazi")));
            }
        }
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
                manualPart = text(f, CaddyfileBlocks.manualPart(actual), actual);
                continue;
            }
            String secret = secretReason(f, actual, r.expected().containsKey(f));
            if (secret != null) {
                throw new ValidationException(List.of(new Violation(ConfSecrets.CODE, null, f + " na gatewayu " + secret
                        + ". Odznači je ili pregazi.")));
            }
            if (actual == null) {
                throw new ValidationException(List.of(new Violation("CADDY_CONF_MISSING_ON_EDGE", null, f
                        + " nedostaje na gatewayu; brisanje datoteke iz gita se ne prihvaća odavde (pregazi ili je obriši"
                        + " u gitu)")));
            }
            text(f, null, actual);
            conf.put(f.substring(CaddyApplier.CONF_PREFIX.length()), actual);
        }
        Set<String> taken = new LinkedHashSet<>(selected);
        ExternalRouteService.Saved saved = manual.acceptFromEdge(manualPart, conf, snap.head(), user,
                "caddy: prihvaćena ručna izmjena s " + edgeName + " (" + String.join(", ", taken) + ")");
        // bez commita („Bez promjene“) ništa nije prihvaćeno: red ostaje do sljedeće provjere
        return new Accepted(saved.commit() == null ? Set.of() : taken, saved);
    }

    /**
     * Ishod prihvaćanja: prihvaćene datoteke (prazno: ništa nije commitano) i ishod spremanja ({@code commit},
     * {@code applyError}, upozorenja); {@code saved} null kad edge više ne odstupa.
     */
    public record Accepted(Set<String> files, ExternalRouteService.Saved saved) {}

    public static final String NOT_APPLIED_CODE = "CADDY_NOT_APPLIED";

    /** UTF-8 tekst (git i provjere rade s tekstom); inače 422. */
    private static String text(String name, String value, byte[] bytes) {
        try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes));
        } catch (CharacterCodingException e) {
            throw new ValidationException(List.of(new Violation("CADDY_DRIFT_NOT_TEXT", null, name
                    + " na gatewayu nije tekst (UTF-8), pa se ne prihvaća u git")));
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
        List<String> kept = new java.util.ArrayList<>();
        String err = nodeOps.hold(edgeName, "pregazivanje drifta Caddyfilea", () -> RepoLock.run(() -> {
            change.sync(user);
            ClusterState state = ClusterState.load(git);
            requireEdge(state, edgeName);
            byte[] gitCaddyfile = git.read(RepoPaths.caddyfile(state.cluster())).orElse(null);
            EdgeCaddyChange.Rendered r = change.render(state, gitCaddyfile, new HashMap<>());
            // datoteke u conf/ kojih nema u gitu: primjena ih briše prije provjere (vraća ih kad ne uspije)
            Map<String, byte[]> conf = new java.util.TreeMap<>(state.caddyConfFiles());
            Optional<Read> read;
            try (NodeExecutor ex = executors.forNode(edgeName)) {
                read = read(state, gitCaddyfile, ex, applyState.caddyAppliedSha(), applyState.domainOwners());
            }
            read.ifPresent(rd -> rd.drifting().forEach((name, actual) -> {
                if (rd.expected().containsKey(name) || actual == null) return;
                String rel = rel(name);
                if (ManualCaddyService.isSafeConfName(rel)) conf.put(rel, null);
                else kept.add(name);
            }));
            String[] notice = {null};
            String e = change.applyCaddy(state, r, conf, notice);
            if (e == null) {
                applyState.setCaddyPending(false);
                audit.record(user, AUDIT_OVERWRITE, edgeName);
            }
            return e;
        }));
        if (err != null) {
            throw new ValidationException(List.of(new Violation("CADDY_OVERWRITE_FAILED", null,
                    overwriteFailure(edgeName, err))));
        }
        String fw = applyState.edgeFirewallReady()
                ? EdgeFirewall.applyPendingHeld(git, executors, nodeOps, applyState, edgeName) : null;
        if (kept.isEmpty()) return fw;
        String note = "Na gatewayu ostaju datoteke s imenom koje kontroler ne briše (obriši ih ručno): "
                + String.join(", ", kept);
        return fw == null ? note : fw + "; " + note;
    }

    /** Poruka neuspjelog pregazivanja prema vrsti greške primjene (provjera, zauzeće ili reload/rekreacija). */
    static String overwriteFailure(String edgeName, String err) {
        String retry = " Kontroler primjenu iz gita ponavlja automatski.";
        if (err.startsWith("Caddyfile nije valjan")) {
            return "Caddy na " + edgeName + " odbija verziju iz gita, pa ništa nije zamijenjeno i Caddy radi dalje s"
                    + " dosadašnjom konfiguracijom: " + err + "." + retry + " Dok se git ne ispravi, i ta primjena ne"
                    + " uspijeva.";
        }
        if (err.startsWith(CaddyApplier.BUSY) || err.startsWith(CaddyApplier.NOT_TAKEN_OVER)
                || err.startsWith("Caddyfile čeka razrješenje premještanja")) {
            return "Caddyfile iz gita nije primijenjen na " + edgeName + ", ništa nije promijenjeno: " + err;
        }
        return "Caddyfile iz gita nije potpuno primijenjen na " + edgeName + ": " + err + "." + retry
                + " Stanje Caddyja provjeri na stranici Rute.";
    }

    private static void requireEdge(ClusterState state, String edgeName) {
        if (!state.cluster().edgeNode().equals(edgeName) || state.nodes().get(edgeName) == null) {
            throw new IllegalArgumentException("Node " + edgeName + " nije gateway klastera ("
                    + state.cluster().edgeNode() + ")");
        }
    }
}
