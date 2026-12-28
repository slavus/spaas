package net.slavus.spaas.caddy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.routes.ExternalRoute;

/**
 * Generira Caddyfile; dio iza oznake {@value #MARKER} kopira se bajt po bajt iz postojeće datoteke.
 *
 * <p>Sintaksa provjerena prema Caddy dokumentaciji (globalne opcije, {@code metrics { per_host }}):
 * https://caddyserver.com/docs/caddyfile/options ; {@code tls { dns <provider> {env.X} }} prema
 * https://caddyserver.com/docs/caddyfile/directives/tls ; {@code dns} blok po provideru u {@link DnsProviders}
 */
public final class CaddyfileRenderer {

    public static final String MARKER = "# --- ručno ---";
    /** Prefiks matchera vanjske rute u wildcard bloku. */
    static final String ROUTE_MATCHER = "route_";

    private CaddyfileRenderer() {}

    /** Bez vanjskih ruta (npr. prvi Caddyfile pri inicijalizaciji). */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            Map<String, NodeConfig> nodes,
            byte[] existing) {
        return render(c, services, List.of(), nodes, existing);
    }

    /**
     * {@code routes}: vanjske rute koje su prošle provjere repoa ({@code ChangeChecks#renderableRoutes}); ruta s
     * neispravnim poljima ({@link ExternalRoute#violations}) ili domenom koju već ima servis ili ranija ruta se
     * preskače, da ne ubaci vlastite direktive ni dvostruku stranicu.
     */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes,
            byte[] existing) {
        return render(c, services, routes, nodes, existing, new java.util.TreeSet<>());
    }

    /**
     * Kao {@link #render(ClusterConfig, List, List, Map, byte[], java.util.SortedSet)} s imenima certifikata iz labela
     * {@code spaas.tls.name} servisa {@code services} ({@code compose}: compose.yml servisa po imenu).
     */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes,
            byte[] existing,
            java.util.function.Function<String, byte[]> compose) {
        return render(c, services, routes, nodes, existing,
                net.slavus.spaas.tls.CaddyCertNames.required(c, services, compose));
    }

    /**
     * {@code certNames}: imena za koja Caddy dohvaća certifikat iako ih ne poslužuje
     * ({@link net.slavus.spaas.tls.CaddyCertNames}, isporuka aplikacijama). Globalna opcija
     * {@code tls_automate_names} (Caddy >= 2.11.6, https://caddyserver.com/docs/caddyfile/options#tls_automate_names)
     * upravlja certifikatom bez rute; ime s vlastitom stranicom zadržava njezine postavke. U internom načinu
     * {@code local_certs} daje i tim imenima interni CA. Wildcard traži DNS-01 pa dobiva vlastiti blok s
     * {@code tls { dns … }} koji ne poslužuje ništa ({@code abort}).
     */
    public static byte[] render(
            ClusterConfig c,
            List<ServiceSpec> services,
            List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes,
            byte[] existing,
            java.util.SortedSet<String> certNames) {
        List<String> bad = clusterViolations(c);
        if (!bad.isEmpty()) {
            // cluster.yml gurnut mimo kontrolera: radije bez primjene nego s ubačenim direktivama
            throw new IllegalArgumentException("cluster.yml: " + String.join("; ", bad)
                    + "; Caddyfile se ne iscrtava dok se ne ispravi");
        }
        // servis s nepoznatim stanjem commita premještanja iscrtava se sa smještajem prije premještanja
        services = MovePins.apply(services);
        if (c.externalCaddy()) return externalSites(c, services, routes, nodes);
        StringBuilder sb = new StringBuilder();
        sb.append("# spaas: generirano iz gita. Ne uređuj iznad linije \"").append(MARKER).append("\".\n");
        sb.append("{\n\temail ").append(c.acmeEmail()).append("\n");
        sb.append("\tadmin localhost:2019\n\tmetrics {\n\t\tper_host\n\t}\n");
        // spori klijent ne drži vezu otvorenom slanjem zaglavlja (tijela servisa nisu ograničena: uploadi)
        sb.append("\tservers {\n\t\ttimeouts {\n\t\t\tread_header 10s\n\t\t}\n\t}\n");
        List<L4Ports.Listener> listeners = L4Ports.listeners(c,
                services.stream().filter(ServiceSpec::isRouted).toList(), routes, nodes, new java.util.HashMap<>(),
                L4Ports.blocked(existing));
        sb.append(layer4(listeners));
        java.util.SortedSet<String> automate = new java.util.TreeSet<>();
        java.util.SortedSet<String> wildcards = new java.util.TreeSet<>();
        for (String n : certNames) {
            if (n.startsWith("*.") && ComposeValidator.isValidDomain(n.substring(2))) {
                if (!n.substring(2).equals(c.baseDomain())
                        && (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL || c.dnsProvider() != null)) {
                    wildcards.add(n);
                }
            } else if (ComposeValidator.isValidDomain(n)) {
                automate.add(n);
            }
        }
        if (!automate.isEmpty() || !wildcards.isEmpty()) {
            if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) sb.append("\tlocal_certs\n");
        }
        if (!automate.isEmpty()) sb.append("\ttls_automate_names ").append(String.join(" ", automate)).append('\n');
        sb.append("}\n\n");
        for (String w : wildcards) {
            sb.append(w).append(" {\n");
            if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
                sb.append("\ttls internal\n");
            } else {
                sb.append(DnsProviders.tlsBlock(c.dnsProvider(), "\t"));
            }
            sb.append("\thandle {\n\t\tabort\n\t}\n}\n\n");
        }
        sb.append("*.").append(c.baseDomain()).append(" {\n");
        if (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL) {
            sb.append("\ttls internal\n");
        } else {
            sb.append(DnsProviders.tlsBlock(c.dnsProvider(), "\t"));
        }
        sb.append("\t@spaas host spaas.").append(c.baseDomain()).append("\n");
        sb.append("\thandle @spaas {\n").append(controllerRoute(ProxySecret.CADDY_FILE, "\t\t")).append("\t}\n");
        List<ServiceSpec> routed = routed(services, nodes);
        List<ExternalRoute> external = httpRoutes(c, routed, routes);
        routed.stream().filter(s -> ComposeValidator.isWildcardDomain(s.domain(), c)).forEach(s -> {
            sb.append("\t@").append(s.name()).append(" host ").append(s.domain()).append("\n");
            sb.append("\thandle @").append(s.name()).append(" {\n");
            sb.append(route(s, c, nodes, "\t\t")).append("\t}\n");
        });
        // matcher rute ima prefiks route_: ime servisa ne smije imati podvlaku, pa se ne mogu sudariti
        external.stream().filter(r -> ComposeValidator.isWildcardDomain(r.domain(), c)).forEach(r -> {
            sb.append("\t@").append(ROUTE_MATCHER).append(r.name()).append(" host ").append(r.domain()).append("\n");
            sb.append("\thandle @").append(ROUTE_MATCHER).append(r.name()).append(" {\n");
            sb.append(externalRoute(r, "\t\t")).append("\t}\n");
        });
        sb.append("\thandle {\n\t\tabort\n\t}\n}\n\n");
        // vlastite domene i više razina ispod bazne (a.b.<bazna>): wildcard *.<bazna> ih ne pokriva, pa imaju svoj
        // blok; certifikat je automatski (HTTP-01/TLS-ALPN), a u internom načinu interni CA
        routed.stream().filter(s -> !ComposeValidator.isWildcardDomain(s.domain(), c))
                .forEach(s -> sb.append(site(c, s.domain(), route(s, c, nodes, "\t"))).append('\n'));
        external.stream().filter(r -> !ComposeValidator.isWildcardDomain(r.domain(), c))
                .forEach(r -> sb.append(site(c, r.domain(), externalRoute(r, "\t"))).append('\n'));
        sb.append(MARKER).append("\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.writeBytes(manualPart(existing));
        return out.toByteArray();
    }

    /** Servisi s rutom, po imenu. */
    private static List<ServiceSpec> routed(List<ServiceSpec> services, Map<String, NodeConfig> nodes) {
        return services.stream()
                .filter(ServiceSpec::isRouted)
                .filter(s -> s.domain() != null)
                // obrana od neispravnog app.yml (npr. push mimo kontrolera): takav servis ne ulazi u Caddyfile,
                // umjesto da sruši generiranje za sve ili ubaci vlastite direktive
                .filter(s -> renderable(s, nodes))
                .sorted(Comparator.comparing(ServiceSpec::name))
                .toList();
    }

    /** Ispravne vanjske HTTP rute čiju domenu nema GUI, servis ni ranija ruta, po imenu. */
    private static List<ExternalRoute> httpRoutes(ClusterConfig c, List<ServiceSpec> routed,
            List<ExternalRoute> routes) {
        Set<String> taken = new HashSet<>();
        taken.add(("spaas." + c.baseDomain()).toLowerCase(Locale.ROOT));
        routed.forEach(s -> taken.add(s.domain().toLowerCase(Locale.ROOT)));
        return routes.stream()
                .filter(r -> !r.isL4())
                .filter(r -> r.violations().isEmpty())
                .sorted(Comparator.comparing(ExternalRoute::name))
                .filter(r -> taken.add(r.domain().toLowerCase(Locale.ROOT)))
                .toList();
    }

    /** Vlastiti blok stranice s već iscrtanim direktivama {@code body}. */
    private static String site(ClusterConfig c, String domain, String body) {
        return domain + " {\n" + (c.tlsMode() == ClusterConfig.TlsMode.INTERNAL ? "\ttls internal\n" : "") + body
                + "}\n";
    }

    /** Direktive GUI-ja i API-ja; {@code secretFile} je tajna proxyja u kontejneru Caddyja. */
    private static String controllerRoute(String secretFile, String indent) {
        // webhook bez sesije: tijelo ograničeno već na Caddyju, kao u kontroleru (WebhookResource.MAX_BODY)
        return indent + "request_body /api/webhook/* {\n" + indent + "\tmax_size 1MiB\n" + indent + "}\n"
                // adresa klijenta za kontroler (throttle prijave, audit): Caddy prepisuje oba zaglavlja, a kontroler
                // adresu prihvaća samo uz tajnu iz datoteke u kontejneru Caddyja (ProxySecret), ne iz gita
                + indent + "reverse_proxy spaas-controller-1:8080 {\n"
                + indent + "\theader_up " + ProxySecret.CLIENT_IP_HEADER + " {remote_host}\n"
                + indent + "\theader_up " + ProxySecret.SECRET_HEADER + " {file." + secretFile + "}\n"
                + indent + "}\n";
    }

    // ---------------------------------------------------------------- korisnikov Caddy (caddy.mode: external)

    private static final String EXTERNAL_HEADER =
            "# spaas: generated from git. Do not edit; add your own sites to your Caddyfile.\n";
    /** Prvi redak bloka koji je napisao {@link #site}. */
    private static final java.util.regex.Pattern SITE_OPEN = java.util.regex.Pattern.compile("^(\\S+) \\{$");

    /** Datoteka za korisnikov Caddy bez ijedne stranice ili opcije. */
    public static byte[] emptyExternal() {
        return EXTERNAL_HEADER.getBytes(StandardCharsets.UTF_8);
    }

    /** Je li to datoteka iz {@code caddy/external/}: cijelu ju je iscrtao spaas, bez ručnog dijela. */
    static boolean isExternal(byte[] file) {
        byte[] header = emptyExternal();
        return file.length >= header.length
                && java.util.Arrays.equals(file, 0, header.length, header, 0, header.length);
    }

    /**
     * {@code spaas/sites.caddy}: jedan blok po domeni (GUI, servisi, vanjske HTTP rute). Bez globalnih opcija i bez
     * wildcard bloka: njih, kao i certifikate izvan internog načina, određuje korisnikov Caddyfile.
     */
    private static byte[] externalSites(ClusterConfig c, List<ServiceSpec> services, List<ExternalRoute> routes,
            Map<String, NodeConfig> nodes) {
        List<ServiceSpec> routed = routed(services, nodes);
        StringBuilder sb = new StringBuilder(EXTERNAL_HEADER);
        sb.append('\n').append(site(c, "spaas." + c.baseDomain(),
                controllerRoute(ProxySecret.EXTERNAL_CADDY_FILE, "\t")));
        routed.forEach(s -> sb.append('\n').append(site(c, s.domain(), route(s, c, nodes, "\t"))));
        httpRoutes(c, routed, routes).forEach(r -> sb.append('\n').append(site(c, r.domain(), externalRoute(r, "\t"))));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Domene stranica u {@code sites.caddy}, malim slovima, redom kao u datoteci. */
    public static List<String> siteDomains(byte[] sites) {
        return new String(sites, StandardCharsets.UTF_8).lines().map(SITE_OPEN::matcher)
                .filter(java.util.regex.Matcher::matches).map(m -> m.group(1).toLowerCase(Locale.ROOT)).toList();
    }

    /** {@code sites.caddy} bez bloka domene {@code domain}; ostatak ostaje bajt po bajt. */
    public static byte[] withoutSite(byte[] sites, String domain) {
        StringBuilder out = new StringBuilder();
        boolean skip = false;
        for (String line : new String(sites, StandardCharsets.UTF_8).split("(?<=\n)")) {
            java.util.regex.Matcher m = SITE_OPEN.matcher(line.stripTrailing());
            if (m.matches() && m.group(1).equalsIgnoreCase(domain)) {
                skip = true;
                // prazan redak ispred bloka pripada bloku
                if (out.toString().endsWith("\n\n")) out.setLength(out.length() - 1);
            }
            if (!skip) out.append(line);
            if (skip && line.stripTrailing().equals("}")) skip = false;
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Dio Caddyfilea koji pripada servisu: matcher i {@code handle} u wildcard bloku ili vlastiti blok domene (isto
     * kao {@link #render}); null kad servis nema rutu.
     */
    public static String snippet(ClusterConfig c, ServiceSpec s, Map<String, NodeConfig> nodes) {
        if (!s.isRouted() || s.domain() == null || !renderable(s, nodes)) {
            return null;
        }
        if (!c.externalCaddy() && ComposeValidator.isWildcardDomain(s.domain(), c)) {
            return "@" + s.name() + " host " + s.domain() + "\nhandle @" + s.name() + " {\n"
                    + route(s, c, nodes, "\t") + "}\n";
        }
        return site(c, s.domain(), route(s, c, nodes, "\t"));
    }

    /** Isječak Caddyfilea vanjske rute (kao u {@link #render}); null kad ruta ima neispravna polja. */
    public static String routeSnippet(ClusterConfig c, ExternalRoute r) {
        if (!r.violations().isEmpty()) return null;
        if (r.isL4()) {
            ExternalRoute.Upstream u = r.parsed();
            L4Ports.Listener l = new L4Ports.Listener(L4Ports.ROUTE + r.name(), r.listen(), r.kind(),
                    L4Ports.tlsOf(r.tls()), r.sni(), u.l4Target(r.resolved()));
            return server(l.protocol() + "/:" + l.port(), List.of(l), "");
        }
        if (!c.externalCaddy() && ComposeValidator.isWildcardDomain(r.domain(), c)) {
            return "@" + ROUTE_MATCHER + r.name() + " host " + r.domain() + "\nhandle @" + ROUTE_MATCHER + r.name()
                    + " {\n" + externalRoute(r, "\t") + "}\n";
        }
        return site(c, r.domain(), externalRoute(r, "\t"));
    }

    /**
     * Direktive vanjske rute: {@code basic_auth} (bcrypt hash), {@code reverse_proxy} sa zaglavljima prema upstreamu
     * ({@code header_up}, abecedno) i {@code tls_insecure_skip_verify}. Sintaksa prema
     * https://caddyserver.com/docs/caddyfile/directives/basic_auth i .../reverse_proxy (Caddy 2.11 sam postavlja
     * {@code Host} za https upstream). Polja su već provjerena ({@link ExternalRoute#violations}).
     */
    private static String externalRoute(ExternalRoute r, String indent) {
        StringBuilder sb = new StringBuilder();
        if (r.basicAuth() != null) {
            sb.append(indent).append("basic_auth {\n").append(indent).append('\t').append(r.basicAuth().user())
                    .append(' ').append(r.basicAuth().hash()).append('\n').append(indent).append("}\n");
        }
        Map<String, String> headers = r.headers() == null ? Map.of() : new TreeMap<>(r.headers());
        ExternalRoute.Upstream u = ExternalRoute.parseUpstream(r.upstream());
        // ime hosta: Caddy ide na adresu provjerenu pri spremanju (DNS kasnije ne može preusmjeriti rutu), a ime
        // ostaje u Host i SNI
        boolean pinned = u.hostname();
        sb.append(indent).append("reverse_proxy ").append(pinned ? u.pinnedUrl(r.resolved()) : u.url());
        boolean serverName = pinned && u.https();
        if (headers.isEmpty() && !r.tlsSkipVerify() && !pinned) {
            return sb.append('\n').toString();
        }
        sb.append(" {\n");
        if (pinned) {
            sb.append(indent).append("\theader_up Host ").append(u.hostHeader()).append('\n');
        }
        headers.forEach((k, v) -> sb.append(indent).append("\theader_up ").append(k).append(" \"").append(v)
                .append("\"\n"));
        if (r.tlsSkipVerify() || serverName) {
            sb.append(indent).append("\ttransport http {\n");
            if (serverName) sb.append(indent).append("\t\ttls_server_name ").append(u.host()).append('\n');
            if (r.tlsSkipVerify()) sb.append(indent).append("\t\ttls_insecure_skip_verify\n");
            sb.append(indent).append("\t}\n");
        }
        return sb.append(indent).append("}\n").toString();
    }

    /** Isječak L4 slušatelja servisa za GUI ({@code tcp/:636 { … }} po zapisu), null kad servis nema L4 ruta. */
    public static String l4Snippet(ClusterConfig c, ServiceSpec s, Map<String, NodeConfig> nodes) {
        List<L4Ports.Listener> ls = L4Ports.listeners(c, List.of(s), List.of(), nodes, new java.util.HashMap<>());
        if (ls.isEmpty()) return null;
        StringBuilder sb = new StringBuilder();
        for (L4Ports.Listener l : ls) sb.append(server(l.protocol() + "/:" + l.port(), List.of(l), ""));
        return sb.toString();
    }

    /**
     * Globalna opcija {@code layer4} (caddy-l4, https://github.com/mholt/caddy-l4 docs/servers.md, docs/matchers/tls.md):
     * jedan poslužitelj po portu i protokolu ({@code tcp/:636}), u njemu {@code route} po slušatelju. SNI: matcher
     * {@code tls sni}; {@code terminate}: handler {@code tls} prije {@code proxy}; bez SNI-ja: {@code route} bez
     * matchera. Prazan popis: ništa (Caddy bez L4 modula ne zna za {@code layer4}).
     */
    private static String layer4(List<L4Ports.Listener> listeners) {
        if (listeners.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("\tlayer4 {\n");
        Map<String, List<L4Ports.Listener>> byServer = new java.util.LinkedHashMap<>();
        listeners.forEach(l -> byServer.computeIfAbsent(l.protocol() + "/:" + l.port(), k -> new java.util.ArrayList<>())
                .add(l));
        byServer.forEach((address, ls) -> sb.append(server(address, ls, "\t\t")));
        return sb.append("\t}\n").toString();
    }

    private static String server(String address, List<L4Ports.Listener> ls, String indent) {
        StringBuilder sb = new StringBuilder(indent).append(address).append(" {\n");
        String in = indent + "\t";
        for (L4Ports.Listener l : ls) {
            String name = "";
            if (l.bySni()) {
                name = " @" + l.matcher();
                sb.append(in).append('@').append(l.matcher()).append(" tls sni ").append(l.sni()).append('\n');
            }
            sb.append(in).append("route").append(name).append(" {\n");
            if (ExternalRoute.TLS_TERMINATE.equals(l.tls())) sb.append(in).append("\ttls\n");
            sb.append(in).append("\tproxy ").append(l.target()).append('\n');
            sb.append(in).append("}\n");
        }
        return sb.append(indent).append("}\n").toString();
    }

    /** Poslužitelj u {@code layer4} bloku generiranog dijela: {@code \t\ttcp/:636 {}. */
    private static final java.util.regex.Pattern L4_SERVER =
            java.util.regex.Pattern.compile("^\t\t(tcp|udp)/:([0-9]{1,5}) \\{$");

    /**
     * Objave L4 portova ({@code 636:636/tcp}) koje Caddyfile traži, iz generiranog dijela (prije oznake
     * {@value #MARKER}); globalni blok je uvijek prvi, pa ručni dio ne može imati vlastiti {@code layer4}. Redom kao u
     * datoteci.
     */
    public static List<String> l4Publishes(byte[] caddyfile) {
        String text = new String(caddyfile, StandardCharsets.UTF_8);
        int marker = text.indexOf("\n" + MARKER);
        String generated = marker < 0 ? text : text.substring(0, marker);
        List<String> out = new java.util.ArrayList<>();
        boolean inLayer4 = false;
        for (String line : generated.split("\n")) {
            String l = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            if (l.equals("\tlayer4 {")) {
                inLayer4 = true;
            } else if (inLayer4 && l.equals("\t}")) {
                inLayer4 = false;
            } else if (inLayer4) {
                java.util.regex.Matcher m = L4_SERVER.matcher(l);
                if (m.matches()) {
                    String p = m.group(2) + ":" + m.group(2) + "/" + m.group(1);
                    if (!out.contains(p)) out.add(p);
                }
            }
        }
        return out;
    }

    /**
     * Caddyfile bez globalne opcije {@code layer4} generiranog dijela (Caddy bez L4 modula je ne zna); ostatak ostaje
     * bajt po bajt. Bez {@code layer4}: isti niz.
     */
    public static byte[] withoutLayer4(byte[] caddyfile) {
        byte[] open = "\n\tlayer4 {\n".getBytes(StandardCharsets.UTF_8);
        byte[] close = "\n\t}\n".getBytes(StandardCharsets.UTF_8);
        int marker = indexOf(caddyfile, ("\n" + MARKER).getBytes(StandardCharsets.UTF_8), 0);
        int start = indexOf(caddyfile, open, 0);
        if (start < 0 || marker >= 0 && start > marker) return caddyfile;
        int end = indexOf(caddyfile, close, start + open.length - 1);
        if (end < 0) return caddyfile;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(caddyfile, 0, start + 1);
        int from = end + close.length;
        out.write(caddyfile, from, caddyfile.length - from);
        return out.toByteArray();
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        outer:
        for (int i = Math.max(0, from); i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) if (data[i + j] != pattern[j]) continue outer;
            return i;
        }
        return -1;
    }

    /** Port na kraju adrese stranice: {@code :8080}, {@code a.hr:8443}, {@code http://a.hr:81}, {@code [::1]:9000}. */
    private static final java.util.regex.Pattern ADDRESS_PORT =
            java.util.regex.Pattern.compile("^(?:[a-z]+://)?(?:\\[[0-9a-fA-F:.]*\\]|[^\\s:/]*):([0-9]{1,5})(?:/.*)?$");

    /**
     * TCP portovi stranica u ručnom dijelu Caddyfilea ({@code existing} iza oznake), iz adresa stranica koje daje
     * {@link CaddyfileBlocks#parse} (i popis adresa kroz više redaka, {@code a.hr:8443,\n:9000 {}); snippeti i
     * komentari se preskaču. L4 slušatelj na takvom portu bi se sudario s HTTP poslužiteljem Caddyja. Ručni dio koji
     * se ne može raščlaniti: retci bez uvlake koji otvaraju blok (spremanje ga ionako odbija).
     */
    public static java.util.Set<Integer> manualPorts(byte[] existing) {
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        if (existing == null) return out;
        List<CaddyfileBlocks.Block> blocks;
        try {
            blocks = CaddyfileBlocks.parse(new String(manualPart(existing), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            return lineManualPorts(existing);
        }
        for (CaddyfileBlocks.Block b : blocks) {
            if (b.kind() != CaddyfileBlocks.Kind.SITE) continue;
            for (String a : b.addresses()) addPort(a, out);
        }
        return out;
    }

    private static void addPort(String address, java.util.Set<Integer> out) {
        java.util.regex.Matcher m = ADDRESS_PORT.matcher(address.strip());
        if (m.matches()) {
            int p = Integer.parseInt(m.group(1));
            if (p >= 1 && p <= 65535) out.add(p);
        }
    }

    private static java.util.Set<Integer> lineManualPorts(byte[] existing) {
        java.util.Set<Integer> out = new java.util.TreeSet<>();
        String manual = new String(manualPart(existing), StandardCharsets.UTF_8);
        for (String raw : manual.split("\n")) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isEmpty() || Character.isWhitespace(line.charAt(0)) || line.startsWith("#")
                    || line.startsWith("(") || line.startsWith("{") || !line.strip().endsWith("{")) {
                continue;
            }
            String addresses = line.strip();
            addresses = addresses.substring(0, addresses.length() - 1);
            for (String a : addresses.split("[,\\s]+")) addPort(a, out);
        }
        return out;
    }

    /**
     * Direktive rute servisa (iste u wildcard bloku i u vlastitom bloku). Više upstreama (prijelaz na Swarm: overlay
     * pa wg) ide uz {@code lb_policy first}: prvi dostupan, a neuspio pokušaj se ponavlja na sljedećem do
     * {@code lb_try_duration} i pamti {@code fail_duration} (pasivna provjera); sintaksa iz
     * https://caddyserver.com/docs/caddyfile/directives/reverse_proxy (load balancing, passive health checks).
     */
    private static String route(ServiceSpec s, ClusterConfig c, Map<String, NodeConfig> nodes, String indent) {
        List<String> upstreams = Upstreams.of(s, c, nodes.get(s.node()));
        String line = indent + "reverse_proxy " + String.join(" ", upstreams);
        if (upstreams.size() == 1) {
            return line + "\n";
        }
        return line + " {\n" + indent + "\tlb_policy first\n" + indent + "\tlb_try_duration 5s\n" + indent
                + "\tfail_duration 10s\n" + indent + "}\n";
    }

    private static final java.util.regex.Pattern ACME_EMAIL =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    private static final java.util.regex.Pattern PROVIDER_ID = java.util.regex.Pattern.compile("^[a-z0-9_-]{1,32}$");

    /**
     * Vrijednosti iz {@code cluster.yml} koje idu doslovno u Caddyfile, provjerene i pri iscrtavanju (API ih provjerava
     * pri spremanju, ali git push ide mimo njega): ACME e-mail, bazna domena i id DNS providera.
     */
    public static List<String> clusterViolations(ClusterConfig c) {
        List<String> out = new java.util.ArrayList<>();
        if (c.acmeEmail() == null || !ACME_EMAIL.matcher(c.acmeEmail()).matches()) {
            out.add("acmeEmail nije ispravna e-mail adresa");
        }
        if (c.baseDomain() == null || c.baseDomain().startsWith("*.")
                || !ComposeValidator.isValidDomain(c.baseDomain())) {
            out.add("baseDomain nije ispravno ime hosta");
        }
        if (c.dnsProvider() != null && !PROVIDER_ID.matcher(c.dnsProvider()).matches()) {
            out.add("dnsProvider nije ispravan id providera");
        }
        return out;
    }

    private static boolean renderable(ServiceSpec s, Map<String, NodeConfig> nodes) {
        return ServiceName.isValid(s.name())
                && ComposeValidator.isValidDomain(s.domain())
                && s.expose() != null
                && ComposeValidator.isValidContainerName(s.expose().container())
                && s.expose().port() >= 1 && s.expose().port() <= 65535
                && nodes.get(s.node()) != null;
    }

    /** Bajtovi iza prve linije koja je točno oznaka (uz LF ili CRLF); bez oznake je cijeli existing ručni dio. */
    private static byte[] manualPart(byte[] existing) {
        if (existing == null || isExternal(existing)) return new byte[0];
        byte[] marker = MARKER.getBytes(StandardCharsets.UTF_8);
        int lineStart = 0;
        while (lineStart <= existing.length) {
            int end = lineStart;
            while (end < existing.length && existing[end] != '\n') end++;
            // oznaka s CRLF završetkom (datoteka uređena na Windowsima) vrijedi jednako
            int contentEnd = end > lineStart && existing[end - 1] == '\r' ? end - 1 : end;
            if (matches(existing, lineStart, contentEnd, marker)) {
                int from = Math.min(end + 1, existing.length);
                return java.util.Arrays.copyOfRange(existing, from, existing.length);
            }
            if (end >= existing.length) break;
            lineStart = end + 1;
        }
        return existing;
    }

    private static boolean matches(byte[] data, int from, int to, byte[] marker) {
        if (to - from != marker.length) return false;
        for (int i = 0; i < marker.length; i++) if (data[from + i] != marker[i]) return false;
        return true;
    }
}
