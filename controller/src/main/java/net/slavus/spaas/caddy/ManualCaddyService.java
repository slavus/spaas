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
import net.slavus.spaas.change.ChangeChecks;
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
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.routes.ExternalRouteService;
import net.slavus.spaas.routes.ExternalRouteService.Saved;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Ručni dio Caddyfilea (ispod {@link CaddyfileRenderer#MARKER}) i datoteke koje uvozi ({@code caddy/conf/*}): pregled
 * po blokovima ({@link CaddyfileBlocks}), uređivanje cijelog dijela, jednog bloka ili conf datoteke, i pretvaranje
 * jednostavnog {@code reverse_proxy} bloka u vanjsku rutu ili domenu servisa.
 *
 * <p>Svako spremanje: edge {@link NodeOps} pa RepoLock, {@code expectedHead} (409), provjere prije edgea (raščlanjivanje,
 * globalni blok, domena koju već ima servis ili ruta, doslovne tajne), pa {@code caddy validate} na edgeu nad cijelim
 * novim Caddyfileom i conf datotekama ({@link CaddyApplier#validate}); neispravno → 422 s porukom Caddyja i ništa se ne
 * commita. Zatim commit (izvor GUI), audit i primjena ({@link CaddyApplier#apply}: reload; rekreacija samo kad se
 * mijenja skup L4 portova).
 */
@ApplicationScoped
public class ManualCaddyService {

    static final String AUDIT_MANUAL = "ručni dio Caddyfilea spremljen";
    static final String AUDIT_CONF = "caddy/conf datoteka spremljena";
    static final String AUDIT_CONVERT = "ručni Caddy blok pretvoren";
    private static final Logger LOG = Logger.getLogger(ManualCaddyService.class);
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

    public record BlockView(int index, String kind, List<String> addresses, String text, int startLine, int endLine,
            Conversion conversion) {}

    /**
     * {@code text}: ručni dio, {@code blocks}: prazno uz {@code parseError}; {@code generatedPreview}: generirani dio
     * (samo za čitanje), {@code lineOffset}: broj linija Caddyfilea prije ručnog dijela.
     */
    public record View(String head, String text, List<BlockView> blocks, String parseError, String generatedPreview,
            List<String> confFiles, int lineOffset) {}

    public record ConfView(String path, String text) {}

    /**
     * {@code to}: {@code route} (vanjska ruta {@code name}, uz {@code via}/{@code peer}/{@code allowPrivate} kao na
     * stranici Rute) ili {@code service} (servis {@code service} dobiva domenu bloka).
     */
    public record ConvertRequest(String to, String name, String service, String via, String peer,
            boolean allowPrivate, String expectedHead) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final CaddyApplier caddy;
    private final NodeOps nodeOps;
    private final ChangeService changes;
    private final ExternalRouteService routes;
    private final Supplier<String> controlKey;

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
        this.applyState = applyState;
        this.caddy = caddy;
        this.nodeOps = nodeOps;
        this.changes = changes;
        this.routes = routes;
        this.controlKey = controlKey;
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
                        analyze(b, s.state())));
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
        return save(expectedHead, author, (state, manual) -> new Edit(normalize(text), null, null),
                AUDIT_MANUAL, "caddy: ručni dio Caddyfilea");
    }

    /** Jedan blok ručnog dijela ({@code index} iz {@link #view}); ostatak ostaje bajt po bajt. */
    public Saved saveBlock(int index, String text, String expectedHead, String author) {
        if (text == null) throw new IllegalArgumentException("Nedostaje tekst bloka");
        return save(expectedHead, author, (state, manual) -> {
            Block b = block(manual, index);
            return new Edit(CaddyfileBlocks.replace(manual, b, normalize(text)), null, null);
        }, AUDIT_MANUAL, "caddy: ručni blok " + (index + 1));
    }

    /** Datoteka {@code caddy/conf/<path>} koja već postoji u repou, uz istu provjeru kao ručni dio. */
    public Saved saveConf(String path, String text, String expectedHead, String author) {
        if (text == null) throw new IllegalArgumentException("Nedostaje tekst datoteke");
        // ime prije brava: samo postojeće datoteke ispod caddy/conf/, bez izlaska iz direktorija
        RepoLock.run(() -> confFile(ClusterState.load(git), path));
        return save(expectedHead, author, (state, manual) -> {
            confFile(state, path);
            return new Edit(manual, path, normalize(text).getBytes(StandardCharsets.UTF_8));
        }, AUDIT_CONF, "caddy: conf/" + path);
    }

    /** Nova verzija ručnog dijela i (opcionalno) jedne conf datoteke. */
    private record Edit(String manual, String confPath, byte[] confBytes) {}

    private Saved save(String expectedHead, String author, BiFunction<ClusterState, String, Edit> change,
            String auditAction, String message) {
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        return nodeOps.hold(edgeName, "ručna Caddy konfiguracija", () -> RepoLock.run(() -> {
            String oldHead = sync(author);
            if (!Objects.equals(oldHead, expectedHead)) throw new ConflictException(oldHead);
            ClusterState state = ClusterState.load(git);
            byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
            String oldManual = CaddyfileBlocks.manualPart(gitCaddyfile);
            Edit e = change.apply(state, oldManual);
            Map<String, byte[]> conf = state.caddyConfFiles();
            boolean confChanged = e.confPath() != null && !java.util.Arrays.equals(conf.get(e.confPath()),
                    e.confBytes());
            if (e.manual().equals(oldManual) && !confChanged) {
                return new Saved(null, false, null, List.of("Bez promjene: ništa nije commitano"));
            }
            List<Violation> v = new ArrayList<>(manualViolations(oldManual, e.manual(), state));
            if (confChanged) {
                v.addAll(CaddyTakeover.literalSecrets("caddy/conf/" + e.confPath(),
                        new String(e.confBytes(), StandardCharsets.UTF_8), "pa spremi ponovno"));
                conf.put(e.confPath(), e.confBytes());
            }
            if (!v.isEmpty()) throw new ValidationException(v);

            Rendered rendered = render(state, CaddyfileBlocks.withManual(e.manual()));
            byte[] caddyfile = rendered.caddyfile();
            NodeConfig edge = edgeOf(state);
            String invalid;
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                invalid = caddy.validate(ex, edge.basePath(), state.cluster().caddyDir(), caddyfile, conf);
            } catch (RuntimeException ex) {
                invalid = "Provjera Caddyfilea na edgeu nije uspjela: " + ex.getMessage();
            }
            if (invalid != null) {
                boolean unavailable = invalid.startsWith(CaddyApplier.NOT_TAKEN_OVER)
                        || invalid.startsWith("Provjera Caddyfilea na edgeu nije uspjela");
                throw new ValidationException(List.of(new Violation(unavailable ? "CADDY_VALIDATE_UNAVAILABLE"
                        : "CADDYFILE_INVALID", null, (unavailable ? "" : "Caddy odbija konfiguraciju: ")
                        + withManualLines(invalid, CaddyfileBlocks.manualOffset(caddyfile))
                        + "; ništa nije spremljeno")));
            }

            Map<String, byte[]> writes = new LinkedHashMap<>();
            if (!java.util.Arrays.equals(caddyfile, gitCaddyfile)) writes.put(RepoPaths.caddyfile(), caddyfile);
            if (confChanged) writes.put(RepoPaths.caddyConfDir() + "/" + e.confPath(), e.confBytes());
            List<String> warnings = new ArrayList<>();
            EdgeFirewall.Plan fw = EdgeFirewall.plan(git, state, gitCaddyfile, caddyfile,
                    () -> net.slavus.spaas.provision.ClusterKeys.authorizedKeys(git, controlKey.get()), writes);
            if (fw.note() != null) warnings.add(fw.note());
            String commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(), message, author);
            audit.record(author, auditAction, e.confPath() == null ? "Caddyfile" : "caddy/conf/" + e.confPath());
            String err = apply(state, rendered, conf, fw);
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
            String manual = CaddyfileBlocks.manualPart(git.read(RepoPaths.caddyfile()).orElse(null));
            return new Snap(state, block(manual, index));
        });
        Conversion c = analyze(s.block(), s.state());
        if (!c.ok()) {
            throw new ValidationException(List.of(new Violation("CADDY_BLOCK_COMPLEX", null, c.reason())));
        }
        String text = s.block().text();
        UnaryOperator<String> remove = manual -> {
            Block b = block(manual, index);
            if (!b.text().equals(text)) throw new ConflictException(git.head());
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
        boolean local = node.name().equals(state.cluster().edgeNode())
                || state.cluster().network() == ClusterConfig.Network.SWARM;
        if (!local && (s.hostPort() == null || node.wgIp() == null)) return null;
        return Upstreams.of(s, state.cluster(), node);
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
            throw new IllegalStateException("Edge node ne postoji u nodes/: " + state.cluster().edgeNode());
        }
        return edge;
    }

    /** Iscrtani Caddyfile sa servisima i rutama koji su u njemu (vlasnici domena nakon primjene). */
    private record Rendered(byte[] caddyfile, List<ServiceSpec> routable, List<ExternalRoute> routes) {}

    /** Caddyfile iz stanja repoa uz ručni dio iz {@code existing} (isto kao spremanje servisa ili rute). */
    private Rendered render(ClusterState state, byte[] existing) {
        Map<String, String> owners = applyState.domainOwners();
        List<ServiceSpec> routable = ChangeChecks.renderable(state, state.services(), state::compose,
                new ChangeChecks.DomainOwnership(owners, Set.of()), new HashMap<>());
        List<ExternalRoute> rs = ChangeChecks.renderableRoutes(state, routable, existing, owners, new HashMap<>());
        return new Rendered(CaddyfileRenderer.render(state.cluster(), routable, rs, state.nodes(), existing),
                routable, rs);
    }

    /** Caddy pa vatrozid edgea koji čeka; null kad je oboje primijenjeno. Zovi unutar RepoLocka. */
    private String apply(ClusterState state, Rendered r, Map<String, byte[]> conf, EdgeFirewall.Plan fw) {
        byte[] caddyfile = r.caddyfile();
        if (fw.changed()) applyState.setEdgeFirewallPending(true);
        NodeConfig edge = edgeOf(state);
        DeployResult d;
        try (NodeExecutor ex = executors.forNode(edge.name())) {
            d = caddy.apply(ex, edge.name(), edge.basePath(), state.cluster().caddyDir(), caddyfile, conf, true);
        } catch (RuntimeException e) {
            applyState.setCaddyPending(true);
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        if (!d.ok()) {
            applyState.setCaddyPending(true);
            return applyState.edgeFirewallPending() ? d.error() + "; vatrozid edgea čeka primjenu nakon Caddyja"
                    : d.error();
        }
        applyState.replaceDomainOwners(ChangeChecks.routeOwners(r.routable(), r.routes()));
        if (!applyState.edgeFirewallPending()) return null;
        try (NodeExecutor ex = executors.forNode(edge.name())) {
            String fwErr = EdgeFirewall.applyPending(git, ex, edge.name());
            if (fwErr == null) applyState.setEdgeFirewallPending(false);
            return fwErr;
        } catch (RuntimeException e) {
            return "Vatrozid edgea nije primijenjen: " + e.getMessage();
        }
    }

    /** Fetch i fast-forward; razišla grana se vraća na remote (kao {@link ChangeService}). Zovi unutar RepoLocka. */
    private String sync(String author) {
        SyncResult s = git.fetchAndFastForward();
        if (s.diverged()) {
            SyncResult reset = git.resetToRemote();
            LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                    reset.oldHead(), reset.newHead());
            audit.record(author, ChangeService.AUDIT_DISCARDED, reset.oldHead());
        }
        return git.head();
    }
}
