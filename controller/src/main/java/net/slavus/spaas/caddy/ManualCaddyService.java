package net.slavus.spaas.caddy;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyfileBlocks.Block;
import net.slavus.spaas.caddy.CaddyfileBlocks.Kind;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRouteService;
import net.slavus.spaas.routes.ExternalRouteService.Saved;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Ručni dio Caddyfilea (ispod {@link CaddyfileRenderer#MARKER}) i datoteke koje uvozi ({@code caddy/conf/*}): pregled
 * po blokovima ({@link CaddyfileBlocks}), uređivanje cijelog dijela, jednog bloka ili conf datoteke, i pretvaranje
 * jednostavnog {@code reverse_proxy} bloka u vanjsku rutu ili domenu servisa.
 *
 * <p>Svako spremanje: edge {@link NodeOps} pa RepoLock, {@code expectedHead} (409), provjere prije edgea (raščlanjivanje,
 * globalni blok, domena koju već ima servis ili ruta, doslovne tajne), pa {@code caddy validate} na edgeu nad cijelim
 * novim Caddyfileom i conf datotekama ({@link CaddyApplier#validate}); neispravno → 422 s porukom Caddyja, a provjera
 * koja nije došla do Caddyja (Caddy ne radi, edge) → 503 {@link CaddyValidateUnavailableException}; u oba slučaja se
 * ništa ne commita. Zatim commit (izvor GUI), audit i primjena ({@link CaddyApplier#apply}: reload; rekreacija samo kad se
 * mijenja skup L4 portova).
 */
@ApplicationScoped
public class ManualCaddyService {

    static final String AUDIT_MANUAL = "ručni dio Caddyfilea spremljen";
    static final String AUDIT_CONF = "caddy/conf datoteka spremljena";
    static final String AUDIT_CONVERT = "ručni Caddy blok pretvoren";
    /** {@code Caddyfile:12} u poruci Caddyja (nakon micanja privremene putanje). */
    private static final Pattern CADDYFILE_LINE = Pattern.compile("(?<![\\w./-])Caddyfile:(\\d+)");
    /** Direktive koje jednostavan blok smije imati uz {@code reverse_proxy}; spaas ruta ih ne generira. */
    private static final Set<String> DROPPABLE = Set.of("encode", "header");

    /**
     * Može li se blok pretvoriti: {@code reason} kad ne može; {@code dropped}: linije koje spaas ruta ne generira (i
     * nestaju), {@code services}: servisi čiji je izloženi kontejner upravo upstream bloka.
     */
    public record Conversion(boolean ok, String reason, String domain, String upstream, List<String> dropped,
            List<String> services) {
        static Conversion no(String reason) {
            return new Conversion(false, reason, null, null, List.of(), List.of());
        }
    }

    /** {@code sha256}: sažetak teksta bloka; spremanje i pretvaranje bloka ga šalju natrag ({@link BlockChangedException}). */
    public record BlockView(int index, String kind, List<String> addresses, String text, int startLine, int endLine,
            Conversion conversion, String sha256) {}

    /**
     * {@code text}: ručni dio, {@code blocks}: prazno uz {@code parseError}; {@code generatedPreview}: generirani dio
     * (samo za čitanje), {@code lineOffset}: broj linija Caddyfilea prije ručnog dijela.
     */
    public record View(String head, String text, List<BlockView> blocks, String parseError, String generatedPreview,
            List<String> confFiles, int lineOffset) {}

    public record ConfView(String path, String text) {}

    /**
     * {@code to}: {@code route} (vanjska ruta {@code name}, uz {@code via}/{@code peer}/{@code allowPrivate} kao na
     * stranici Rute) ili {@code service} (servis {@code service} dobiva domenu bloka). {@code acceptDropped}: korisnik
     * je potvrdio da linije koje spaas ruta ne generira ({@link Conversion#dropped}) nestaju; bez toga se blok s takvim
     * linijama ne pretvara. {@code expectedBlock}: {@link BlockView#sha256} bloka koji je korisnik pregledao.
     */
    public record ConvertRequest(String to, String name, String service, String via, String peer,
            boolean allowPrivate, String expectedHead, boolean acceptDropped, String expectedBlock) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final CaddyApplier caddy;
    private final NodeOps nodeOps;
    private final ChangeService changes;
    private final ExternalRouteService routes;
    /** Sync, iscrtavanje, vatrozid i primjena Caddyja, zajedno s vanjskim rutama. */
    private final EdgeCaddyChange edgeCaddy;

    @Inject
    public ManualCaddyService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            NodeOps nodeOps, ChangeService changes, ExternalRouteService routes,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, audit, applyState, new CaddyApplier(nodeOps), nodeOps, changes, routes,
                () -> net.slavus.spaas.node.SshKeys.publicOpenSsh(java.nio.file.Path.of(keysDir, "id_ed25519")) + " "
                        + net.slavus.spaas.provision.ClusterKeys.CONTROL);
    }

    public ManualCaddyService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            CaddyApplier caddy, NodeOps nodeOps, ChangeService changes, ExternalRouteService routes,
            Supplier<String> controlKey) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.caddy = caddy;
        this.nodeOps = nodeOps;
        this.changes = changes;
        this.routes = routes;
        this.edgeCaddy = new EdgeCaddyChange(git, executors, audit, applyState, caddy, controlKey);
    }

    // ---------------------------------------------------------------- čitanje

    public View view() {
        record Snap(String head, ClusterState state, byte[] caddyfile) {}
        Snap s = RepoLock.run(() -> new Snap(git.head(), ClusterState.load(git),
                git.read(RepoPaths.caddyfile()).orElse(null)));
        String text = CaddyfileBlocks.manualPart(s.caddyfile());
        List<BlockView> blocks = new ArrayList<>();
        String parseError = null;
        try {
            List<Block> parsed = CaddyfileBlocks.parse(text);
            for (int i = 0; i < parsed.size(); i++) {
                Block b = parsed.get(i);
                blocks.add(new BlockView(i, b.kind().name(), b.addresses(), b.text(), b.startLine(), b.endLine(),
                        analyze(b, s.state()), blockSha256(b.text())));
            }
        } catch (IllegalArgumentException e) {
            parseError = e.getMessage();
        }
        return new View(s.head(), text, blocks, parseError, CaddyfileBlocks.generatedPart(s.caddyfile()),
                List.copyOf(s.state().caddyConfFiles().keySet()), CaddyfileBlocks.manualOffset(s.caddyfile()));
    }

    /**
     * Tekst datoteke {@code caddy/conf/<path>}.
     *
     * @throws IllegalArgumentException datoteka nije u {@code caddy/conf/} repoa ili nije tekst (UTF-8)
     */
    public ConfView conf(String path) {
        byte[] b = RepoLock.run(() -> confFile(ClusterState.load(git), path));
        return new ConfView(path, utf8(b, path));
    }

    // ---------------------------------------------------------------- spremanje

    /** Cijeli ručni dio. */
    public Saved saveManual(String text, String expectedHead, String author) {
        if (text == null) throw new IllegalArgumentException("Nedostaje tekst ručnog dijela");
        return save(expectedHead, author, (state, manual) -> new Edit(matchEndings(normalize(text), manual),
                Map.of()), AUDIT_MANUAL, "caddy: ručni dio Caddyfilea", CommitSource.GUI);
    }

    /**
     * Jedan blok ručnog dijela ({@code index} iz {@link #view}); ostatak ostaje bajt po bajt. {@code expectedBlock}:
     * {@link BlockView#sha256} bloka koji je korisnik uređivao.
     *
     * @throws BlockChangedException blok na tom indeksu više nije taj (409 {@value BlockChangedException#CODE})
     */
    public Saved saveBlock(int index, String text, String expectedBlock, String expectedHead, String author) {
        if (text == null) throw new IllegalArgumentException("Nedostaje tekst bloka");
        if (expectedBlock == null || expectedBlock.isBlank()) {
            throw new IllegalArgumentException("Nedostaje sažetak bloka koji se uređuje (expectedBlock)");
        }
        return save(expectedHead, author, (state, manual) -> {
            Block b = block(manual, index);
            if (!blockSha256(b.text()).equals(expectedBlock)) throw new BlockChangedException(index);
            return new Edit(CaddyfileBlocks.replace(manual, b, matchEndings(normalize(text), b.text())), Map.of());
        }, AUDIT_MANUAL, "caddy: ručni blok " + (index + 1), CommitSource.GUI);
    }

    /** Datoteka {@code caddy/conf/<path>} koja već postoji u repou, uz istu provjeru kao ručni dio. */
    public Saved saveConf(String path, String text, String expectedHead, String author) {
        if (text == null) throw new IllegalArgumentException("Nedostaje tekst datoteke");
        // ime prije brava: samo postojeće datoteke ispod caddy/conf/, bez izlaska iz direktorija
        RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            CaddyExternalException.requireManaged(state.cluster(), "Uređivanje caddy/conf datoteka");
            return confFile(state, path);
        });
        return save(expectedHead, author, (state, manual) -> {
            String before = new String(confFile(state, path), StandardCharsets.UTF_8);
            return new Edit(manual, Map.of(path, matchEndings(normalize(text), before).getBytes(StandardCharsets.UTF_8)));
        }, AUDIT_CONF, "caddy: conf/" + path, CommitSource.GUI);
    }

    /**
     * Prihvaćanje drifta Caddyja: ručni dio ({@code manual}, null: ostaje iz gita) i postojeće {@code caddy/conf/*}
     * datoteke ({@code conf}, po relativnom imenu) s edgea idu u git bajt po bajt, istim putem kao {@link #saveManual} i
     * {@link #saveConf}: provjere prije edgea (raščlanjivanje, globalni blok, zauzeta domena, doslovne tajne), pa
     * {@code caddy validate} na edgeu prije commita (neispravno: 422 s porukom Caddyja, ništa se ne commita). Commit
     * ima izvor {@code drift}.
     */
    public Saved acceptFromEdge(String manual, Map<String, byte[]> conf, String expectedHead, String author,
            String message) {
        Map<String, byte[]> files = Map.copyOf(conf);
        // imena prije brava: postojeće datoteke ispod caddy/conf/ ili nova s jednostavnim relativnim imenom
        RepoLock.run(() -> {
            ClusterState state = ClusterState.load(git);
            files.keySet().forEach(p -> {
                if (!state.caddyConfFiles().containsKey(p) && !isSafeConfName(p)) {
                    throw new ValidationException(List.of(new Violation("CADDY_CONF_NAME", null, "Ime conf/" + p
                            + " nije dopušteno u caddy/conf/ (samo slova, brojke, . _ - @ +, bez skrivenih dijelova"
                            + " i ..)")));
                }
                // nova datoteka s edgea koja nije Caddy konfiguracija (ključ, vjerodajnice) ne ide u git kao tekst
                if (!state.caddyConfFiles().containsKey(p) && !ConfSecrets.caddyLike(p)) {
                    throw new ValidationException(List.of(new Violation(ConfSecrets.CODE, null, "conf/" + p
                            + " nije Caddy konfiguracija (.caddy, .conf, Caddyfile*); takva datoteka s gatewaya (npr."
                            + " ključ ili vjerodajnice) ne ide u git. Premjesti je izvan conf/ ili pregazi.")));
                }
            });
            return null;
        });
        return save(expectedHead, author, (state, old) -> new Edit(manual == null ? old : manual, files), AUDIT_DRIFT,
                message, CommitSource.DRIFT);
    }

    static final String AUDIT_DRIFT = "drift Caddyfilea prihvaćen";
    private static final Pattern SAFE_CONF = Pattern.compile("[A-Za-z0-9._/@+-]+");

    /**
     * Relativno ime nove datoteke u {@code caddy/conf/} (i datoteke koju primjena smije obrisati na edgeu): samo
     * jednostavni znakovi, bez praznih ili skrivenih dijelova ({@code .}, {@code ..}, {@code .spaas-validate-*}) i bez
     * samog Caddyfilea.
     */
    public static boolean isSafeConfName(String rel) {
        if (rel == null || !SAFE_CONF.matcher(rel).matches()) return false;
        for (String part : rel.split("/", -1)) {
            if (part.isEmpty() || part.startsWith(".")) return false;
        }
        return !rel.equals("Caddyfile") && !rel.equals("Caddyfile.new");
    }

    /** Nova verzija ručnog dijela i conf datoteka koje se mijenjaju (relativno ime → sadržaj). */
    private record Edit(String manual, Map<String, byte[]> conf) {}

    private Saved save(String expectedHead, String author, BiFunction<ClusterState, String, Edit> change,
            String auditAction, String message, CommitSource source) {
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        return nodeOps.hold(edgeName, "ručna Caddy konfiguracija", () -> RepoLock.run(() -> {
            String oldHead = edgeCaddy.sync(author);
            if (!Objects.equals(oldHead, expectedHead)) throw new ConflictException(oldHead);
            ClusterState state = ClusterState.load(git);
            CaddyExternalException.requireManaged(state.cluster(), "Uređivanje ručnog dijela Caddyfilea");
            byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
            String oldManual = CaddyfileBlocks.manualPart(gitCaddyfile);
            Edit e = change.apply(state, oldManual);
            Map<String, byte[]> conf = state.caddyConfFiles();
            Map<String, byte[]> changedConf = new LinkedHashMap<>();
            e.conf().forEach((p, b) -> {
                if (!java.util.Arrays.equals(conf.get(p), b)) changedConf.put(p, b);
            });
            if (e.manual().equals(oldManual) && changedConf.isEmpty()) {
                return new Saved(null, false, null, List.of("Bez promjene: ništa nije commitano"));
            }
            List<Violation> v = new ArrayList<>(manualViolations(oldManual, e.manual(), state));
            changedConf.forEach((p, b) -> {
                if (ConfSecrets.hasPrivateKey(b)) {
                    v.add(new Violation(ConfSecrets.CODE, null, "caddy/conf/" + p + " sadrži privatni ključ (PEM);"
                            + " ključ ne ide u git kao tekst"));
                }
                v.addAll(CaddyTakeover.literalSecrets("caddy/conf/" + p, new String(b, StandardCharsets.UTF_8),
                        "pa spremi ponovno"));
                conf.put(p, b);
            });
            if (!v.isEmpty()) throw new ValidationException(v);

            EdgeCaddyChange.Rendered rendered = edgeCaddy.render(state, CaddyfileBlocks.withManual(e.manual()),
                    new HashMap<>());
            // nova ručna stranica na portu L4 rute (npr. :7000 {) ne smije tiho istisnuti tog slušatelja
            edgeCaddy.guardListeners(state, gitCaddyfile, rendered, Set.of());
            byte[] caddyfile = rendered.caddyfile();
            NodeConfig edge = edgeOf(state);
            CaddyApplier.Validation check;
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                check = caddy.validate(ex, edge.basePath(), state.cluster().caddyDir(), caddyfile, conf);
            } catch (RuntimeException ex) {
                check = new CaddyApplier.Validation(CaddyApplier.ValidationKind.UNAVAILABLE,
                        "Provjera Caddyfilea na gatewayu nije uspjela: " + ex.getMessage());
            }
            switch (check.kind()) {
                case VALID -> { }
                case INVALID -> throw new ValidationException(List.of(new Violation("CADDYFILE_INVALID", null,
                        "Caddy odbija konfiguraciju: " + withManualLines(check.message(),
                                CaddyfileBlocks.manualOffset(caddyfile)) + "; ništa nije spremljeno")));
                case UNAVAILABLE -> throw new CaddyValidateUnavailableException("Caddyfile se ne može provjeriti na "
                        + edge.name() + ": " + check.message() + "; ništa nije spremljeno");
            }

            Map<String, byte[]> writes = new LinkedHashMap<>();
            if (!java.util.Arrays.equals(caddyfile, gitCaddyfile)) writes.put(RepoPaths.caddyfile(), caddyfile);
            changedConf.forEach((p, b) -> writes.put(RepoPaths.caddyConfDir() + "/" + p, b));
            List<String> warnings = new ArrayList<>();
            EdgeFirewall.Plan fw = edgeCaddy.firewall(state, caddyfile, writes, warnings);
            String commit = CommitPush.run(source, git, oldHead, writes, Set.of(), message, author);
            List<String> objects = new ArrayList<>();
            if (!e.manual().equals(oldManual) || changedConf.isEmpty()) objects.add("Caddyfile");
            changedConf.keySet().forEach(p -> objects.add("caddy/conf/" + p));
            audit.record(author, auditAction, String.join(", ", objects));
            String err = edgeCaddy.apply(state, rendered, conf, fw);
            return new Saved(commit, err == null, err, warnings);
        }));
    }

    /**
     * Provjere ručnog dijela prije edgea: raščlanjivanje, bez globalnog bloka (spaas ga generira, a Caddy dopušta samo
     * jedan), nova domena koju već ima servis, ruta ili kontroler, i doslovne tajne.
     */
    static List<Violation> manualViolations(String oldManual, String manual, ClusterState state) {
        if (manual.equals(oldManual)) return List.of();
        List<Block> blocks;
        try {
            blocks = CaddyfileBlocks.parse(manual);
        } catch (IllegalArgumentException e) {
            return List.of(new Violation("CADDYFILE_MANUAL_INVALID", null, "Ručni dio se ne može raščlaniti: "
                    + e.getMessage()));
        }
        List<Violation> v = new ArrayList<>();
        for (Block b : blocks) {
            if (b.kind() == Kind.GLOBAL) {
                v.add(new Violation("CADDYFILE_MANUAL_GLOBAL", null, "Globalne opcije { … } (linija " + b.startLine()
                        + ") ne mogu u ručni dio: spaas generira globalni blok na početku Caddyfilea, a Caddy dopušta"
                        + " samo jedan"));
            }
        }
        List<String> before;
        try {
            before = CaddyfileBlocks.domains(oldManual);
        } catch (IllegalArgumentException e) {
            before = List.of();
        }
        Map<String, String> taken = new HashMap<>();
        taken.put(("spaas." + state.cluster().baseDomain()).toLowerCase(Locale.ROOT), "kontroler");
        state.routes().values().stream().filter(r -> r.domain() != null)
                .forEach(r -> taken.put(r.domain().toLowerCase(Locale.ROOT), "vanjska ruta " + r.name()));
        // samo servisi koje spaas usmjerava (neusklađen preuzeti servis ima rutu upravo u ručnom dijelu)
        state.services().values().stream().filter(s -> s.domain() != null && s.isRouted())
                .forEach(s -> taken.put(s.domain().toLowerCase(Locale.ROOT), "servis " + s.name()));
        for (String d : CaddyfileBlocks.domains(manual)) {
            String holder = taken.get(d);
            if (holder != null && !before.contains(d)) {
                v.add(new Violation("MANUAL_DOMAIN_TAKEN", null, "Domenu " + d + " već koristi " + holder
                        + " (generirani dio Caddyfilea); ručni blok za nju bi se sudario s generiranim"));
            }
        }
        v.addAll(CaddyTakeover.literalSecrets("Caddyfile (ručni dio)", manual, "pa spremi ponovno"));
        return v;
    }

    /** sha256 (hex) teksta bloka, kako ga vraća {@link #view}. */
    public static String blockSha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---------------------------------------------------------------- pretvaranje

    /**
     * Jednostavan blok ({@link #analyze}) postaje vanjska ruta ili domena servisa; blok nestaje iz ručnog dijela u istom
     * commitu, a vlasnik domene se zapisuje nakon primjene (kao kod svake rute i servisa).
     *
     * @throws ValidationException {@code CADDY_BLOCK_COMPLEX} s razlogom, {@code CADDY_UPSTREAM_MISMATCH}, …
     */
    public Saved convert(int index, ConvertRequest req, String author) {
        if (req == null || req.to() == null) throw new IllegalArgumentException("Nedostaje cilj pretvaranja (to)");
        record Snap(ClusterState state, Block block) {}
        Snap s = RepoLock.run(() -> {
            String head = git.head();
            if (!Objects.equals(head, req.expectedHead())) throw new ConflictException(head);
            ClusterState state = ClusterState.load(git);
            CaddyExternalException.requireManaged(state.cluster(), "Pretvaranje ručnog bloka");
            String manual = CaddyfileBlocks.manualPart(git.read(RepoPaths.caddyfile()).orElse(null));
            Block b = block(manual, index);
            if (req.expectedBlock() == null || !blockSha256(b.text()).equals(req.expectedBlock())) {
                throw new BlockChangedException(index);
            }
            return new Snap(state, b);
        });
        Conversion c = analyze(s.block(), s.state());
        if (!c.ok()) {
            throw new ValidationException(List.of(new Violation("CADDY_BLOCK_COMPLEX", null, c.reason())));
        }
        if (!c.dropped().isEmpty() && !req.acceptDropped()) {
            throw new ValidationException(List.of(new Violation("CADDY_DROPPED_NOT_ACCEPTED", null,
                    "Pretvaranjem nestaju linije koje spaas ruta ne generira: " + String.join("; ", c.dropped())
                            + ". Potvrdi pretvaranje (acceptDropped) ili ih najprije ukloni iz bloka")));
        }
        String text = s.block().text();
        UnaryOperator<String> remove = manual -> {
            Block b = block(manual, index);
            if (!b.text().equals(text)) throw new BlockChangedException(index);
            return CaddyfileBlocks.remove(manual, b);
        };
        List<String> notes = new ArrayList<>();
        if (!c.dropped().isEmpty()) {
            notes.add("Iz ručnog bloka nestaju linije koje spaas ne generira: " + String.join("; ", c.dropped()));
        }
        Saved saved = switch (req.to().strip().toLowerCase(Locale.ROOT)) {
            case "route" -> {
                String upstream = c.upstream().contains("://") ? c.upstream() : "http://" + c.upstream();
                String via = req.via() == null || req.via().isBlank() ? "direct" : req.via();
                yield routes.save(req.name(), new ExternalRouteService.RouteRequest(c.domain(), upstream, false, via,
                        req.peer(), null, null, req.allowPrivate(), req.expectedHead()), author, remove);
            }
            case "service" -> bind(req, s.state(), c, author, remove);
            default -> throw new IllegalArgumentException("to mora biti route ili service: " + req.to());
        };
        audit.record(author, AUDIT_CONVERT, c.domain() + " → " + req.to());
        List<String> warnings = new ArrayList<>(saved.warnings());
        warnings.addAll(notes);
        return new Saved(saved.commit(), saved.applied(), saved.applyError(), warnings);
    }

    /** Servis dobiva domenu bloka; upstream bloka mora biti njegov izloženi kontejner (ili wg IP:hostPort). */
    private Saved bind(ConvertRequest req, ClusterState state, Conversion c, String author,
            UnaryOperator<String> remove) {
        String svc = req.service();
        ServiceSpec spec = svc == null ? null : state.services().get(svc);
        if (spec == null) {
            throw new ValidationException(List.of(new Violation("CADDY_SERVICE_NOT_FOUND", null,
                    "Servis ne postoji: " + svc)));
        }
        if (spec.domain() != null && !spec.domain().equalsIgnoreCase(c.domain())) {
            throw new ValidationException(List.of(new Violation("CADDY_SERVICE_HAS_DOMAIN", null, "Servis " + svc
                    + " već ima domenu " + spec.domain() + "; promijeni je u postavkama servisa ili pretvori blok u"
                    + " vanjsku rutu")));
        }
        if (!c.services().contains(svc)) {
            String expected = expectedUpstream(spec, state);
            throw new ValidationException(List.of(new Violation("CADDY_UPSTREAM_MISMATCH", null, "Upstream bloka ("
                    + c.upstream() + ") nije izloženi kontejner servisa " + svc + (expected == null
                            ? " (servis nema izloženi kontejner s portom; postavi ga u postavkama servisa)"
                            : " (" + expected + ")"))));
        }
        ServiceSpec bound = new ServiceSpec(spec.name(), spec.node(), spec.labels(), c.domain(), spec.expose(),
                spec.hostPort(), spec.backup(), spec.admins(), spec.adoption(), spec.l4());
        ChangeResult r = changes.save(new ChangeRequest(svc, state.compose(svc), bound, null,
                svc + ": domena " + c.domain() + " (iz ručnog dijela Caddyfilea)", true, req.expectedHead(), author),
                remove);
        return new Saved(r.commit(), r.applied(), r.applyError(),
                r.warnings().stream().map(Violation::message).toList());
    }

    /**
     * Jednostavan blok: stranica s jednom domenom (bez sheme {@code http://}, porta osim 443 i puta) i točno jednim
     * {@code reverse_proxy <upstream>} bez matchera i podbloka; uz to smiju samo {@code encode} i {@code header} (bez
     * podbloka, nestaju) te {@code tls internal} kad klaster ionako koristi interni CA.
     */
    static Conversion analyze(Block b, ClusterState state) {
        if (b.kind() != Kind.SITE) {
            return Conversion.no("Pretvara se samo stranica (blok s adresom), ne " + switch (b.kind()) {
                case GLOBAL -> "globalne opcije";
                case SNIPPET -> "snippet";
                case IMPORT -> "import";
                case COMMENT -> "komentar";
                default -> "ovaj blok";
            });
        }
        if (b.addresses().size() != 1) {
            return Conversion.no("Stranica ima više adresa (" + String.join(", ", b.addresses())
                    + "); pretvara se samo stranica s jednom domenom");
        }
        String addr = b.addresses().get(0);
        String domain = CaddyfileBlocks.domain(addr);
        String bare = addr.toLowerCase(Locale.ROOT);
        if (bare.startsWith("https://")) bare = bare.substring("https://".length());
        if (bare.endsWith(":443")) bare = bare.substring(0, bare.length() - 4);
        if (domain == null || !bare.equals(domain) || !ComposeValidator.isValidDomain(domain)) {
            return Conversion.no("Adresa " + addr + " nije obična domena (wildcard, placeholder, http://, drugi port"
                    + " ili put); spaas ruta je uvijek https://<domena>");
        }
        List<CaddyfileBlocks.Token> toks = CaddyfileBlocks.tokens(b.text());
        int open = 0;
        while (open < toks.size() && !toks.get(open).is("{")) open++;
        // direktiva: tokeni od prvog u liniji do kraja linije, s cijelim podblokom ako ga otvara
        List<List<CaddyfileBlocks.Token>> directives = new ArrayList<>();
        int depth = 0;
        int lastEnd = 0;
        for (int i = open + 1; i < toks.size() - 1; i++) {
            CaddyfileBlocks.Token t = toks.get(i);
            if (depth == 0 && (directives.isEmpty() || t.line() > lastEnd)) directives.add(new ArrayList<>());
            last(directives).add(t);
            if (t.is("{")) depth++;
            else if (t.is("}")) depth--;
            lastEnd = t.endLine();
        }
        List<String> complex = new ArrayList<>();
        List<String> dropped = new ArrayList<>();
        List<String> upstreams = new ArrayList<>();
        int proxies = 0;
        for (List<CaddyfileBlocks.Token> d : directives) {
            String name = d.get(0).text();
            List<String> args = d.subList(1, d.size()).stream().map(CaddyfileBlocks.Token::text).toList();
            boolean block = args.contains("{");
            if (name.equals("reverse_proxy") && !block) {
                proxies++;
                if (args.size() == 1 && !args.get(0).startsWith("@") && !args.get(0).startsWith("/")
                        && !args.get(0).equals("*") && !args.get(0).contains("{")) {
                    upstreams.add(unquote(args.get(0)));
                } else {
                    complex.add("reverse_proxy s matcherom, placeholderom ili više upstreamova");
                }
            } else if (DROPPABLE.contains(name) && !block) {
                dropped.add(name + (args.isEmpty() ? "" : " " + String.join(" ", args)));
            } else if (name.equals("tls") && args.equals(List.of("internal"))
                    && state.cluster().tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
                // isto kao generirana ruta u internom načinu
            } else {
                complex.add(name + (block ? " { … }" : ""));
            }
        }
        if (proxies != 1 && complex.isEmpty()) complex.add(proxies == 0 ? "nema reverse_proxy" : "više reverse_proxy");
        if (!complex.isEmpty()) {
            return Conversion.no("Složen blok (" + String.join(", ", complex) + "): pretvara se samo stranica s"
                    + " jednim reverse_proxy <upstream> i najviše encode/header; ovaj ostaje u ručnom dijelu");
        }
        String upstream = upstreams.get(0);
        String normalized = upstream.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("http://")) normalized = normalized.substring("http://".length());
        List<String> services = new ArrayList<>();
        for (ServiceSpec s : state.services().values()) {
            String expected = expectedUpstream(s, state);
            if (s.isManaged() && expected != null && expected.equalsIgnoreCase(normalized)
                    && (s.domain() == null || s.domain().equalsIgnoreCase(domain))) {
                services.add(s.name());
            }
        }
        return new Conversion(true, null, domain, upstream, List.copyOf(dropped), List.copyOf(services));
    }

    /** Upstream koji generirani dio daje servisu ({@link Upstreams#of}); null bez izloženog kontejnera ili porta. */
    private static String expectedUpstream(ServiceSpec s, ClusterState state) {
        NodeConfig node = s.node() == null ? null : state.nodes().get(s.node());
        if (s.expose() == null || node == null) return null;
        List<String> upstreams = Upstreams.of(s, state.cluster(), node);
        // wg upstream bez host porta ili wg IP-a nije adresa
        if ((s.hostPort() == null || node.wgIp() == null) && upstreams.contains(node.wgIp() + ":" + s.hostPort())) {
            return null;
        }
        return String.join(" ", upstreams);
    }

    // ---------------------------------------------------------------- pomoćno

    private static <T> T last(List<T> list) {
        return list.get(list.size() - 1);
    }

    private static String unquote(String s) {
        return s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("`") && s.endsWith("`"))
                ? s.substring(1, s.length() - 1) : s;
    }

    /** Blok {@code index} ručnog dijela; neispravan ručni dio ili indeks → 422/400. */
    private static Block block(String manual, int index) {
        List<Block> blocks;
        try {
            blocks = CaddyfileBlocks.parse(manual);
        } catch (IllegalArgumentException e) {
            throw new ValidationException(List.of(new Violation("CADDYFILE_MANUAL_INVALID", null,
                    "Ručni dio se ne može raščlaniti (" + e.getMessage() + "); uredi ga cijelog")));
        }
        if (index < 0 || index >= blocks.size()) {
            throw new IllegalArgumentException("Ručni dio nema blok " + index);
        }
        return blocks.get(index);
    }

    /** Sadržaj postojeće {@code caddy/conf/<path>} iz snimke; ime mora biti točno jedan od ključeva (nema izlaska). */
    private static byte[] confFile(ClusterState state, String path) {
        Map<String, byte[]> files = state.caddyConfFiles();
        if (path == null || path.isBlank() || path.startsWith("/") || path.contains("\\")
                || List.of(path.split("/", -1)).stream().anyMatch(p -> p.isEmpty() || p.equals("..") || p.equals("."))
                || !files.containsKey(path)) {
            throw new IllegalArgumentException("Nema datoteke caddy/conf/" + path + " u repou");
        }
        return files.get(path);
    }

    private static String utf8(byte[] b, String path) {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("caddy/conf/" + path + " nije tekstualna datoteka (UTF-8)");
        }
    }

    /** Završni novi red, da sljedeći blok ne završi u istoj liniji. */
    private static String normalize(String text) {
        return text.isEmpty() || text.endsWith("\n") ? text : text + "\n";
    }

    /**
     * Završeci linija prema postojećem tekstu: GUI šalje {@code \n}, pa tekst koji se razlikuje samo u završecima je
     * nepromijenjen ({@code existing}), a u datoteci koja je cijela {@code \r\n} nove linije također dobivaju
     * {@code \r\n}. Mješoviti završeci ostaju kako ih je korisnik poslao.
     */
    static String matchEndings(String text, String existing) {
        if (!existing.contains("\r\n")) return text;
        String lf = text.replace("\r\n", "\n");
        if (lf.equals(existing.replace("\r\n", "\n"))) return existing;
        boolean bareLf = existing.replace("\r\n", "").contains("\n");
        return bareLf ? text : lf.replace("\n", "\r\n");
    }

    /** {@code Caddyfile:N} iza generiranog dijela dobiva i liniju ručnog dijela. */
    static String withManualLines(String message, int offset) {
        Matcher m = CADDYFILE_LINE.matcher(message);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            int line = Integer.parseInt(m.group(1));
            String repl = line > offset && offset > 0 ? m.group() + " (ručni dio, linija " + (line - offset) + ")"
                    : m.group();
            m.appendReplacement(sb, Matcher.quoteReplacement(repl));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static NodeConfig edgeOf(ClusterState state) {
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null) {
            throw new IllegalStateException("Gateway ne postoji u nodes/: " + state.cluster().edgeNode());
        }
        return edge;
    }
}
