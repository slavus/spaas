package net.slavus.spaas.change;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import net.slavus.spaas.adopt.CaddyTakeover;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.caddy.L4Ports;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.routes.ExternalRouteService;

/** Provjere koje svaka promjena servisa mora proći prije commita. */
public final class ChangeChecks {

    private ChangeChecks() {}

    /** Pravila koja ComposeValidator ne pokriva jer ovise o repou; vraća node servisa. */
    /**
     * Swarm: upravljani servis s domenom na ne-edge nodeu samo na članu spaasovog swarma ({@code swarm.members}), jer
     * mu je izloženi kontejner na overlayu. Zove se samo pri spremanju (ne pri iscrtavanju Caddyfilea, da servis na
     * nodeu koji se tek prebacuje ne izgubi rutu).
     *
     * @throws ValidationException 422 {@code NODE_NOT_IN_SWARM}
     */
    public static void requireSwarmMember(ServiceSpec spec, ClusterState state, NodeConfig node) {
        if (node == null || spec.domain() == null || !spec.isManaged()
                || !ComposeValidator.isRemoteSwarm(state.cluster(), node)
                || state.cluster().swarmSettings().isMember(node.name())) {
            return;
        }
        throw new ValidationException(List.of(new Violation("NODE_NOT_IN_SWARM", null, "Node " + node.name()
                + " još nije u swarmu klastera (prebacivanje mreže ili priprema noda nije došla do njega); servis s"
                + " domenom na njemu ne bi bio dostupan preko overlaya. Dovrši prebacivanje mreže ili pripremu noda.")));
    }

    /**
     * Domena servisa je rezervirana za drugi postojeći servis čija ruta čeka uspješan postInstall
     * ({@code waiting}: domena malim slovima → servis): kršenje DOMAIN_DUPLICATE koje imenuje taj servis, ili null.
     */
    public static Violation waitingDomain(String svc, String domain, ClusterState state, Map<String, String> waiting) {
        if (domain == null) {
            return null;
        }
        String owner = waiting.get(domain.toLowerCase(java.util.Locale.ROOT));
        if (owner == null || owner.equals(svc) || !state.services().containsKey(owner)) {
            return null;
        }
        return new Violation("DOMAIN_DUPLICATE", null, "Domenu " + domain + " drži servis " + owner
                + " (ruta čeka uspješan postInstall; ponovno ga pokreni ili obriši taj servis)");
    }

    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state) {
        return preCheck(svc, spec, state, state.services(), new DomainOwnership(Map.of(), Set.of(svc)));
    }

    /**
     * Vlasništvo domena kad dva servisa traže istu: {@code recorded} je domena (mala slova) → servis koji je zadnji
     * uspješno primijenio njezinu rutu, a {@code changed} su servisi koji se upravo spremaju ili su u promijenjenim
     * putanjama. Bez zabilježenog vlasnika domenu zadržava servis koji se ne mijenja; ako je i to neodređeno,
     * vlasnik je abecedno prvi, a poruka imenuje oba.
     */
    public record DomainOwnership(Map<String, String> recorded, Set<String> changed) {}

    private record Owner(String service, boolean ambiguous) {}

    private static Owner ownerOf(String domain, List<String> contenders, DomainOwnership o) {
        String rec = o.recorded().get(domain.toLowerCase(java.util.Locale.ROOT));
        if (rec != null && contenders.contains(rec)) {
            return new Owner(rec, false);
        }
        List<String> stable = contenders.stream().filter(c -> !o.changed().contains(c)).toList();
        List<String> pool = stable.isEmpty() ? contenders : stable;
        if (pool.size() == 1) {
            return new Owner(pool.get(0), false);
        }
        return new Owner(pool.stream().sorted().findFirst().orElseThrow(), true);
    }

    /** Domena nema dva vlasnika: poruka za servis koji je ne smije koristiti, ili null. */
    private static String duplicateDomain(String svc, ServiceSpec spec, Map<String, ServiceSpec> services,
            DomainOwnership ownership) {
        List<String> contenders = new ArrayList<>(List.of(svc));
        services.forEach((other, s) -> {
            if (!other.equals(svc) && spec.domain().equalsIgnoreCase(String.valueOf(s.domain()))) {
                contenders.add(other);
            }
        });
        if (contenders.size() == 1) {
            return null;
        }
        Owner owner = ownerOf(spec.domain(), contenders, ownership);
        if (owner.service().equals(svc)) {
            return null;
        }
        return "Domenu " + spec.domain() + " već koristi servis " + owner.service()
                + (owner.ambiguous() ? " (vlasnik nije utvrđen: " + String.join(", ", contenders.stream().sorted().toList())
                        + " traže istu domenu, ruta ide abecedno prvom)" : "");
    }

    /** Prefiks vlasnika domene u {@code domain_owner} za vanjsku rutu ({@code route:<ime>}). */
    public static final String ROUTE_OWNER = "route:";

    /**
     * Servis koji se mijenja ne smije uzeti domenu vanjske rute (osim ako je on zabilježeni vlasnik, npr. ruta je
     * gurnuta mimo kontrolera nakon servisa). Servis koji se ne mijenja zadržava domenu, a ruta se izostavlja
     * ({@link #renderableRoutes}).
     */
    private static String routeDomain(String svc, ServiceSpec spec, ClusterState state, DomainOwnership o) {
        if (!o.changed().contains(svc)
                || svc.equals(o.recorded().get(spec.domain().toLowerCase(java.util.Locale.ROOT)))) {
            return null;
        }
        return state.routes().values().stream()
                .filter(r -> spec.domain().equalsIgnoreCase(String.valueOf(r.domain())))
                .map(r -> "Domenu " + spec.domain() + " već koristi vanjska ruta " + r.name())
                .findFirst().orElse(null);
    }

    /**
     * Vanjske rute koje smiju ući u Caddyfile uz {@code routable} servise: ispravne
     * ({@link ExternalRouteService#violations}), a domena nije servisa, kontrolera, ručnog dijela Caddyfilea
     * ({@code existing}) ni ranije rute (zabilježeni vlasnik {@code route:<ime>} ima prednost, inače abecedno prva).
     * Razlog izostavljanja ide u {@code excluded} pod ključem {@code route:<ime>}.
     */
    public static List<ExternalRoute> renderableRoutes(ClusterState state, List<ServiceSpec> routable,
            byte[] existing, Map<String, String> recorded, Map<String, String> excluded) {
        Map<String, String> taken = new java.util.HashMap<>();
        routable.stream().filter(s -> s.domain() != null)
                .forEach(s -> taken.put(s.domain().toLowerCase(java.util.Locale.ROOT), "servis " + s.name()));
        taken.put(("spaas." + state.cluster().baseDomain()).toLowerCase(java.util.Locale.ROOT), "kontroler");
        List<ExternalRoute> ordered = new ArrayList<>(state.routes().values());
        boolean external = state.cluster().externalCaddy();
        try {
            if (external) EdgeCaddyState.userDomains().forEach(d -> taken.putIfAbsent(d, "tvoj Caddyfile"));
            else CaddyTakeover.manualDomains(existing).forEach(d -> taken.putIfAbsent(d, "ručni dio Caddyfilea"));
        } catch (IllegalArgumentException e) {
            // sudar s ručnom stranicom se ne može isključiti: nijedna vanjska ruta ne ulazi (servisi ostaju)
            ordered.forEach(r -> excluded.put(ROUTE_OWNER + r.name(), e.getMessage()));
            return List.of();
        }
        // zabilježeni vlasnik prvi, pa abecedno
        ordered.sort(java.util.Comparator.<ExternalRoute, Boolean>comparing(r -> !(ROUTE_OWNER + r.name())
                .equals(recorded.get(String.valueOf(r.domain()).toLowerCase(java.util.Locale.ROOT))))
                .thenComparing(ExternalRoute::name));
        List<ExternalRoute> out = new ArrayList<>();
        for (ExternalRoute r : ordered) {
            List<Violation> v = ExternalRouteService.violations(r, state);
            if (!v.isEmpty()) {
                excluded.put(ROUTE_OWNER + r.name(), String.join("; ", v.stream().map(Violation::message).toList()));
                continue;
            }
            if (r.isL4()) {
                out.add(r); // bez domene; sudar portova rješava L4Ports pri iscrtavanju (l4Excluded)
                continue;
            }
            String d = r.domain().toLowerCase(java.util.Locale.ROOT);
            String holder = taken.putIfAbsent(d, "vanjska ruta " + r.name());
            if (holder != null) {
                excluded.put(ROUTE_OWNER + r.name(), "domenu " + r.domain() + " već koristi " + holder);
                continue;
            }
            out.add(r);
        }
        out.sort(java.util.Comparator.comparing(ExternalRoute::name));
        return out;
    }

    public static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state,
            Map<String, ServiceSpec> services, DomainOwnership ownership) {
        List<Violation> v = new ArrayList<>();
        if (!svc.equals(spec.name())) {
            v.add(new Violation("NAME_MISMATCH", null,
                    "Ime u app.yml (" + spec.name() + ") ne odgovara servisu " + svc));
        }
        NodeConfig node = spec.node() == null ? null : state.nodes().get(spec.node());
        if (node == null) {
            v.add(new Violation("NODE_NOT_FOUND", null, "Node ne postoji u nodes/: " + spec.node()));
        } else if (node.name().equals(state.cluster().edgeNode()) && !state.cluster().allowServicesOnEdge()) {
            v.add(new Violation("EDGE_SERVICES_DISABLED", null,
                    "Servisi na gatewayu nisu dopušteni (allowServicesOnEdge: false)"));
        }
        if (node != null && spec.isManaged() && node.provisioning() != null) {
            v.add(new Violation("NODE_PROVISIONING", null, NodeConfig.PROVISIONING_RUNNING.equals(node.provisioning())
                    ? "Node " + node.name() + " je još u pripremi; servis se može smjestiti kad priprema završi."
                    : "Priprema noda " + node.name() + " nije uspjela (korak " + node.provisioningStep() + "); nastavi"
                            + " pripremu prije smještaja servisa."));
        }
        if (node != null && spec.domain() != null && ComposeValidator.isRemote(state.cluster(), node)
                && (node.wgIp() == null || node.wgIp().isBlank())) {
            v.add(new Violation("NODE_NO_WG", null, "Node " + node.name() + " nema WireGuard adresu (wgIp), pa Caddy"
                    + " na gatewayu ne može doći do servisa. Najprije pripremi WireGuard na nodeu."));
        }
        if (node != null && ComposeValidator.isRemote(state.cluster(), node)) {
            List<Integer> own = hostPortsOf(spec);
            java.util.Set<Integer> distinct = new java.util.HashSet<>();
            for (Integer p : own) {
                if (!distinct.add(p)) {
                    v.add(new Violation("HOST_PORT_DUPLICATE", null, "Host port " + p + " je u servisu " + svc
                            + " naveden više puta"));
                }
            }
            for (Integer p : distinct) {
                List<String> same = services.entrySet().stream()
                        .filter(e -> !e.getKey().equals(svc) && node.name().equals(e.getValue().node())
                                && hostPortsOf(e.getValue()).contains(p))
                        .map(Map.Entry::getKey).sorted().toList();
                if (!same.isEmpty()) {
                    v.add(new Violation("HOST_PORT_DUPLICATE", null, "Host port " + p + " na nodeu "
                            + node.name() + " već koristi servis " + String.join(", ", same)));
                }
            }
        }
        if (spec.domain() != null && spec.expose() == null) {
            v.add(new Violation("EXPOSE_MISSING", null, "Servis s domenom mora imati expose (kontejner i port)"));
        }
        if (spec.domain() != null) {
            String dup = duplicateDomain(svc, spec, services, ownership);
            if (dup == null) {
                dup = routeDomain(svc, spec, state, ownership);
            }
            if (dup != null) {
                v.add(new Violation("DOMAIN_DUPLICATE", null, dup));
            }
        }
        if (!v.isEmpty()) {
            throw new ValidationException(v);
        }
        return node;
    }

    /**
     * Nova ili promijenjena domena servisa koju već ima stranica u ručnom dijelu Caddyfilea ({@code caddyfile}):
     * {@code DOMAIN_IN_MANUAL} (dvije stranice za istu domenu Caddy odbija ili jedna tiho pobjeđuje). Domena koju servis
     * već ima se ne provjerava ponovno. Ručni dio koji se ne može raščlaniti daje {@code CADDYFILE_MANUAL_INVALID}.
     * Null kad nema sudara.
     */
    public static Violation manualDomain(ServiceSpec spec, ServiceSpec existing, byte[] caddyfile) {
        if (spec.domain() == null
                || existing != null && spec.domain().equalsIgnoreCase(String.valueOf(existing.domain()))) {
            return null;
        }
        List<String> manual;
        try {
            manual = CaddyTakeover.manualDomains(caddyfile);
        } catch (IllegalArgumentException e) {
            return new Violation("CADDYFILE_MANUAL_INVALID", null, e.getMessage());
        }
        if (!manual.contains(spec.domain().toLowerCase(java.util.Locale.ROOT))) return null;
        return new Violation("DOMAIN_IN_MANUAL", null, "Domenu " + spec.domain() + " već ima ručni blok u Caddyfileu "
                + "(ispod oznake „" + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER + "“). Veži taj blok na servis u "
                + "Postavke → Caddy ili ga ukloni iz ručnog dijela.");
    }

    /** Kod sudara domene sa stranicom iz korisnikova Caddyfilea ({@code caddy.mode: external}). */
    public static final String USER_DOMAIN = "DOMAIN_IN_USER_CADDY";

    /**
     * Nova ili promijenjena domena servisa koju već poslužuje netko drugi: korisnikov Caddyfile ({@value #USER_DOMAIN})
     * ili ručni dio spaasova ({@link #manualDomain}). Null kad nema sudara.
     */
    public static Violation domainTaken(ClusterConfig c, ServiceSpec spec, ServiceSpec existing, byte[] caddyfile) {
        if (!c.externalCaddy()) return manualDomain(spec, existing, caddyfile);
        if (spec.domain() == null
                || existing != null && spec.domain().equalsIgnoreCase(String.valueOf(existing.domain()))) {
            return null;
        }
        return userDomain(spec.domain());
    }

    /** Mogućnost koju spaas uz korisnikov Caddy (još) ne podržava. */
    public static Violation externalUnsupported(String what) {
        return new Violation("CADDY_EXTERNAL_UNSUPPORTED", null, what + ": nije podržano dok gateway koristi tvoj Caddy");
    }

    /** Poruka kad je zadnja primjena na korisnikov Caddy izostavila baš {@code domain}; inače null. */
    public static String omitted(ClusterConfig c, String domain) {
        if (!c.externalCaddy() || domain == null
                || !EdgeCaddyState.omitted().contains(domain.toLowerCase(java.util.Locale.ROOT))) {
            return null;
        }
        return "Ruta za " + domain + " nije primijenjena: tu domenu već ima tvoj Caddyfile";
    }

    /** {@value #USER_DOMAIN} kad korisnikov Caddyfile ima stranicu za {@code domain}, inače null. */
    public static Violation userDomain(String domain) {
        if (!EdgeCaddyState.userDomains().contains(domain.toLowerCase(java.util.Locale.ROOT))) return null;
        return new Violation(USER_DOMAIN, null, "Domenu " + domain + " već ima tvoj Caddyfile. Ukloni taj blok ili "
                + "odaberi drugu domenu.");
    }

    /**
     * Ručni dio Caddyfilea ({@code existing}) koji se ne može raščlaniti: poruka, inače null. Iscrtavanje uz takav dio
     * izostavlja sve vanjske rute ({@link #renderableRoutes}), pa se ni spremanje ni primjena s remotea ne rade.
     */
    public static String manualProblem(byte[] existing) {
        try {
            CaddyTakeover.manualDomains(existing);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    /**
     * Spremanje iz GUI-ja uz ručni dio koji se ne može raščlaniti bi iscrtalo Caddyfile bez ijedne vanjske rute.
     *
     * @throws ValidationException {@code CADDYFILE_MANUAL_INVALID}
     */
    public static void requireManualParsable(byte[] existing) {
        String problem = manualProblem(existing);
        if (problem != null) {
            throw new ValidationException(List.of(new Violation("CADDYFILE_MANUAL_INVALID", null, problem
                    + ". Caddyfile bi ostao bez vanjskih ruta, pa ništa nije spremljeno; najprije ispravi ručni dio u "
                    + "Postavke → Caddy")));
        }
    }

    /** Novi L4 zapis dok edge pokreće Caddy bez L4 modula ({@code image}). */
    public static Violation l4ImageOutdated(String image) {
        return new Violation("L4_IMAGE_OUTDATED", null, "Caddy na gatewayu (" + image + ") nema L4 modul, pa se L4 ruta ne "
                + "bi primijenila; najprije pokreni nadogradnju Caddyja na stranici Rute");
    }

    /** HTTP {@code hostPort} i host portovi L4 zapisa servisa (bez null). */
    private static List<Integer> hostPortsOf(ServiceSpec s) {
        List<Integer> out = new ArrayList<>();
        if (s.hostPort() != null) out.add(s.hostPort());
        s.l4Entries().forEach(l -> { if (l.hostPort() != null) out.add(l.hostPort()); });
        return out;
    }

    /**
     * L4 zapisi servisa {@code svc} uz ostale slušatelje: sshd port edgea, certifikat za {@code terminate} i sudar
     * porta s drugim servisom ili L4 rutom (servis ne istiskuje postojećeg slušatelja). {@code routable} su servisi
     * koji ulaze u Caddyfile (sa spremljenim servisom), {@code routes} rute.
     */
    public static List<Violation> l4Conflicts(String svc, ServiceSpec spec, ClusterState state,
            List<ServiceSpec> routable, List<ExternalRoute> routes, byte[] existingCaddyfile) {
        List<Violation> v = new ArrayList<>();
        if (spec.l4Entries().isEmpty()) return v;
        ClusterConfig c = state.cluster();
        NodeConfig edge = state.nodes().get(c.edgeNode());
        Map<String, String> blocked = L4Ports.blocked(existingCaddyfile);
        for (ServiceSpec.L4 l : spec.l4Entries()) {
            v.addAll(L4Ports.edgeViolations(l.port(), edge));
            String key = l.port() + "/" + l.protocol();
            if (blocked.containsKey(key)) {
                v.add(new Violation("L4_PORT_IN_USE", l.container(), "Port " + key + ": " + blocked.get(key)));
            }
            if (ExternalRoute.TLS_TERMINATE.equals(l.tls())) {
                String cert = L4Ports.certificateProblem(l.sni(), c, routable, routes);
                if (cert != null) v.add(new Violation("L4_SNI_NO_CERT", l.container(), cert));
            }
        }
        if (!v.isEmpty()) return v;
        List<ServiceSpec> others = routable.stream().filter(s -> !s.name().equals(svc)).toList();
        List<L4Ports.Listener> existing = L4Ports.listeners(c, others, routes, state.nodes(), new java.util.HashMap<>());
        for (L4Ports.Listener mine : L4Ports.listeners(c, List.of(spec), List.of(), state.nodes(), new TreeMap<>())) {
            for (L4Ports.Listener o : existing) {
                String clash = L4Ports.clash(mine, o);
                if (clash != null) v.add(new Violation("L4_PORT_TAKEN", null, "L4 ruta servisa " + svc + ": " + clash));
            }
        }
        if (!v.isEmpty()) return v;
        // ostali razlozi izostavljanja (vlastiti zapisi koji se sudaraju, hostPort, …) uz sve servise i rute, jer
        // certifikat za terminate može biti domena drugog servisa ili rute
        List<ServiceSpec> withSpec = new ArrayList<>(others);
        withSpec.add(spec);
        Map<String, String> excluded = new TreeMap<>();
        L4Ports.listeners(c, withSpec, routes, state.nodes(), excluded);
        if (excluded.containsKey(svc)) v.add(new Violation("L4_PORT_TAKEN", null, excluded.get(svc)));
        return v;
    }

    /** Baca {@link ValidationException} ako compose krši pravila ili se ne može parsirati. */
    public static void validateCompose(byte[] compose, ServiceSpec spec, ClusterState state, NodeConfig node) {
        List<Violation> violations;
        try {
            violations = ComposeValidator.validate(ComposeFile.parse(compose), spec, state.cluster(), node);
        } catch (RuntimeException e) {
            violations = List.of(new Violation("COMPOSE_INVALID", null, "Compose nije ispravan: " + e.getMessage()));
        }
        if (!violations.isEmpty()) {
            throw new ValidationException(violations);
        }
    }

    /**
     * Pravila identiteta na dijeljenim mrežama ({@link ComposeValidator#networkIdentity}) za servis koji se upravo
     * sprema.
     */
    public static void validateNetworkIdentity(byte[] compose, ServiceSpec spec, ClusterState state, NodeConfig node) {
        List<Violation> violations;
        try {
            violations = ComposeValidator.networkIdentity(ComposeFile.parse(compose), spec, state.cluster(), node);
        } catch (RuntimeException e) {
            return; // neispravan compose već je prijavio validateCompose
        }
        if (!violations.isEmpty()) {
            throw new ValidationException(violations);
        }
    }

    /**
     * Kao {@link #violations}, uz pravila identiteta na dijeljenim mrežama ({@link #validateNetworkIdentity}) za
     * servis koji se upravo primjenjuje (s remotea).
     */
    public static String violationsForApply(String svc, ServiceSpec spec, byte[] compose, ClusterState state,
            Map<String, ServiceSpec> services, DomainOwnership ownership) {
        String err = violations(svc, spec, compose, state, services, ownership);
        if (err != null) {
            return err;
        }
        try {
            NodeConfig node = spec.node() == null ? null : state.nodes().get(spec.node());
            if (node != null) {
                validateNetworkIdentity(compose, spec, state, node);
            }
            return null;
        } catch (ValidationException e) {
            return e.getMessage();
        }
    }

    /** Poruka kršenja pravila (preCheck i compose pravila) ili null kad je servis potpuno ispravan. */
    public static String violations(String svc, ServiceSpec spec, byte[] compose, ClusterState state,
            Map<String, ServiceSpec> services, DomainOwnership ownership) {
        try {
            NodeConfig node = preCheck(svc, spec, state, services, ownership);
            validateCompose(compose, spec, state, node);
            return null;
        } catch (ValidationException e) {
            return e.getMessage();
        }
    }

    /**
     * Servisi koji smiju ući u Caddyfile: upravljani ili u usklađivanju, i potpuno ispravni. Neispravan servis ne ulazi u rute (da
     * ruta ne treperi), a razlog se upisuje u {@code excluded}. {@code composeOf} daje compose servisa.
     *
     * <p>Upravljani servis čiju domenu već ima stranica u ručnom dijelu {@code existing} (npr. app.yml gurnut u git
     * mimo kontrolera) također ne ulazi: dvije stranice za istu domenu Caddy odbija, pa bi pala svaka primjena.
     * Ručna stranica ga i dalje poslužuje. Servis u usklađivanju se ne izostavlja (njegovu ručnu stranicu uklanja posao
     * usklađivanja u istoj primjeni). Ručni dio koji se ne može raščlaniti ne izostavlja nijedan servis (rute se tada
     * izostavljaju, {@link #renderableRoutes}).
     */
    public static List<ServiceSpec> renderable(ClusterState state, Map<String, ServiceSpec> services,
            Function<String, byte[]> composeOf, DomainOwnership ownership, Map<String, String> excluded,
            byte[] existing) {
        boolean external = state.cluster().externalCaddy();
        java.util.Collection<String> manualDomains;
        try {
            manualDomains = external ? EdgeCaddyState.userDomains() : CaddyTakeover.manualDomains(existing);
        } catch (IllegalArgumentException e) {
            manualDomains = List.of();
        }
        java.util.Collection<String> manual = manualDomains;
        List<ServiceSpec> valid = new ArrayList<>();
        new TreeMap<>(services).forEach((svc, spec) -> {
            if (!spec.isRouted()) {
                return; // neusklađen preuzeti servis nema compose.yml i ne ulazi u Caddyfile
            }
            byte[] compose = composeOf.apply(svc);
            String err = compose == null ? "nedostaje compose.yml"
                    : violations(svc, spec, compose, state, services, ownership);
            if (err == null && spec.isManaged() && spec.domain() != null
                    && manual.contains(spec.domain().toLowerCase(java.util.Locale.ROOT))) {
                err = external ? "domenu " + spec.domain() + " već ima tvoj Caddyfile; ukloni taj blok ili promijeni "
                        + "domenu servisa"
                        : "domenu " + spec.domain() + " već ima ručni blok Caddyfilea (ispod oznake „"
                        + net.slavus.spaas.caddy.CaddyfileRenderer.MARKER + "“); veži taj blok na servis u Postavke → "
                        + "Caddy ili ga ukloni iz ručnog dijela";
            }
            if (err == null) {
                valid.add(spec);
            } else {
                excluded.put(svc, err);
            }
        });
        return valid;
    }

    /**
     * Domena (mala slova) → servis ili {@code route:<ime>} vanjske rute, za rute koje ulaze u Caddyfile (zapis u
     * {@code domain_owner} nakon uspješne primjene Caddyja).
     */
    public static Map<String, String> routeOwners(List<ServiceSpec> routable, List<ExternalRoute> routes) {
        Map<String, String> out = new java.util.LinkedHashMap<>();
        // domena izostavljena pri primjeni na korisnikov Caddy nije naša
        java.util.Set<String> user = EdgeCaddyState.omitted();
        routable.stream().filter(s -> s.domain() != null)
                .forEach(s -> out.put(s.domain().toLowerCase(java.util.Locale.ROOT), s.name()));
        routes.stream().filter(r -> !r.isL4())
                .forEach(r -> out.putIfAbsent(r.domain().toLowerCase(java.util.Locale.ROOT), ROUTE_OWNER + r.name()));
        out.keySet().removeAll(user);
        return out;
    }

    /**
     * L4 zapisi koji ne ulaze u Caddyfile (sudar porta, rezervirani port, nema certifikata za {@code terminate}):
     * {@code route:<ime>} ili ime servisa → razlog, iz {@link L4Ports#listeners}.
     */
    public static Map<String, String> l4Excluded(ClusterState state, List<ServiceSpec> routable,
            List<ExternalRoute> routes, byte[] existingCaddyfile) {
        Map<String, String> excluded = new TreeMap<>();
        L4Ports.listeners(state.cluster(), routable, routes, state.nodes(), excluded,
                L4Ports.blocked(existingCaddyfile));
        return excluded;
    }

    /** Slušatelji L4 koji ulaze u Caddyfile za stanje {@code state} (za vatrozid edgea i GUI). */
    public static List<L4Ports.Listener> l4Listeners(ClusterState state, List<ServiceSpec> routable,
            List<ExternalRoute> routes, byte[] existingCaddyfile) {
        return L4Ports.listeners(state.cluster(), routable, routes, state.nodes(), new java.util.HashMap<>(),
                L4Ports.blocked(existingCaddyfile));
    }
}
