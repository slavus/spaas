package net.slavus.spaas.routes;

import com.fasterxml.jackson.annotation.JsonValue;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.wg.WgAddressing;

/**
 * Vanjska ruta ({@code routes/<ime>.yml}): Caddy propušta {@code domain} do upstreama izvan klastera (vanjski server,
 * uređaj, stari VPS), izravno ili kroz WireGuard peer izvan klastera ({@code via: wg}, {@code peer}). Zadana vrsta
 * ({@code kind} izostavljen ili {@code http}) je HTTP(S) reverse proxy. L4 ruta ({@code kind: tcp|udp}) nema domenu:
 * Caddy sluša {@code listen} na edgeu ({@code layer4}) i prosljeđuje do {@code upstream} {@code host:port}, uz
 * {@code tls} ({@code none|terminate|passthrough}) i {@code sni}; ista pravila za upstream (zabranjene adrese,
 * zakucano ime, WireGuard peer) i portovi 2019 i 8080 nikad kao upstream.
 *
 * <p>{@code basicAuth.hash} je bcrypt hash koji je izračunao {@code caddy hash-password}; lozinka nije nigdje u gitu.
 * {@code allowPrivate} dopušta izravan upstream u privatnoj mreži (LAN iza edgea); metapodaci, loopback, WireGuard
 * podmreža i kontroler nikad nisu dopušteni.
 */
public record ExternalRoute(String name, String domain, String upstream, boolean tlsSkipVerify, Via via, String peer,
        Map<String, String> headers, BasicAuth basicAuth, boolean allowPrivate, String resolved, String kind,
        Integer listen, String tls, String sni) {

    /** Vrste rute: HTTP(S) reverse proxy (zadano, {@code kind} izostavljen) ili L4 ({@code tcp}, {@code udp}). */
    public static final String HTTP = "http";
    public static final String TCP = "tcp";
    public static final String UDP = "udp";
    /** L4 TLS: čisti TCP/UDP, Caddy završava TLS (certifikat za {@code sni}), ili SNI usmjeravanje bez dešifriranja. */
    public static final String TLS_NONE = "none";
    public static final String TLS_TERMINATE = "terminate";
    public static final String TLS_PASSTHROUGH = "passthrough";
    /** Portovi upstreama koji L4 nikad ne smije dosegnuti: Caddy admin API i kontroler. */
    public static final Set<Integer> FORBIDDEN_UPSTREAM_PORTS = Set.of(2019, 8080);

    /** HTTP ruta sa zakucanom adresom (ili bez nje, null). */
    public ExternalRoute(String name, String domain, String upstream, boolean tlsSkipVerify, Via via, String peer,
            Map<String, String> headers, BasicAuth basicAuth, boolean allowPrivate, String resolved) {
        this(name, domain, upstream, tlsSkipVerify, via, peer, headers, basicAuth, allowPrivate, resolved, null, null,
                null, null);
    }

    /** Ruta bez zakucane adrese (upstream je IP adresa). */
    public ExternalRoute(String name, String domain, String upstream, boolean tlsSkipVerify, Via via, String peer,
            Map<String, String> headers, BasicAuth basicAuth, boolean allowPrivate) {
        this(name, domain, upstream, tlsSkipVerify, via, peer, headers, basicAuth, allowPrivate, null);
    }

    /** L4 ruta ({@code kind} tcp ili udp): sluša {@code listen} na edgeu i prosljeđuje do {@code host:port}. */
    public static ExternalRoute l4(String name, String kind, int listen, String upstream, String tls, String sni,
            Via via, String peer, boolean allowPrivate) {
        return new ExternalRoute(name, null, upstream, false, via, peer, null, null, allowPrivate, null, kind, listen,
                tls, sni);
    }

    /** Ista ruta sa zakucanom adresom upstreama (null: bez). */
    public ExternalRoute withResolved(String ip) {
        return new ExternalRoute(name, domain, upstream, tlsSkipVerify, via, peer, headers, basicAuth, allowPrivate,
                ip, kind, listen, tls, sni);
    }

    /** L4 ruta (tcp ili udp); HTTP ruta je {@code kind} null ili {@value #HTTP}. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isL4() {
        return TCP.equals(kind) || UDP.equals(kind);
    }

    /**
     * Raščlanjen upstream za vrstu rute: {@code http(s)://host[:port]} za HTTP, {@code host:port} (IPv6 u uglatim
     * zagradama) za L4, sa shemom {@code tcp} ili {@code udp}.
     *
     * @throws IllegalArgumentException za neispravan upstream
     */
    public Upstream parsed() {
        if (kind == null || HTTP.equals(kind)) return parseUpstream(upstream);
        if (!isL4()) throw new IllegalArgumentException("Vrsta rute mora biti http, tcp ili udp: " + kind);
        return parseL4Upstream(kind, upstream);
    }

    /** L4 upstream {@code host:port} ({@code [ipv6]:port}); port je obavezan. */
    public static Upstream parseL4Upstream(String protocol, String upstream) {
        if (upstream == null || upstream.contains("/") || upstream.contains("@")) {
            throw new IllegalArgumentException("L4 upstream mora biti host:port: " + upstream);
        }
        Upstream u;
        try {
            u = parseUpstream("http://" + upstream);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("L4 upstream mora biti host:port (IPv6 u uglatim zagradama): "
                    + upstream);
        }
        if (u.port() == null) throw new IllegalArgumentException("L4 upstream mora imati port: " + upstream);
        return new Upstream(protocol, u.host(), u.port());
    }

    /** Je li {@code s} IPv4 ili IPv6 literal (bez DNS upita). */
    public static boolean isIpLiteral(String s) {
        return WgAddressing.isIpv4(s) || ipv6Bytes(s) != null;
    }

    public enum Via {
        DIRECT,
        WG;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** Korisnik i bcrypt hash lozinke ({@code caddy hash-password}). */
    public record BasicAuth(String user, String hash) {}

    /** Raščlanjen upstream; {@link #url()} je kanonski zapis koji ide u Caddyfile. */
    public record Upstream(String scheme, String host, Integer port) {
        public boolean https() {
            return scheme.equals("https");
        }

        /** IPv6 adresa (u URL-u u uglatim zagradama). */
        public boolean ipv6() {
            return host.contains(":");
        }

        public boolean ipv4() {
            return WgAddressing.isIpv4(host);
        }

        public String url() {
            return scheme + "://" + (ipv6() ? "[" + host + "]" : host) + (port == null ? "" : ":" + port);
        }

        /** Ime hosta (nije IP adresa): Caddy ide na adresu zakucanu pri spremanju ({@code resolved}). */
        public boolean hostname() {
            return !ipv4() && !ipv6();
        }

        public int effectivePort() {
            return port != null ? port : https() ? 443 : 80;
        }

        /** {@code Host} prema upstreamu: ime, s portom samo kad nije zadani za shemu. */
        public String hostHeader() {
            return host + (port != null && port != (https() ? 443 : 80) ? ":" + port : "");
        }

        /** Kanonski {@code host:port} (IPv6 u uglatim zagradama), zapis L4 upstreama u gitu. */
        public String hostPort() {
            return (ipv6() ? "[" + host + "]" : host) + ":" + effectivePort();
        }

        /**
         * Cilj za {@code proxy} caddy-l4: {@code <shema>/<adresa>:<port>}; ime hosta ide na zakucanu adresu
         * {@code ip} (DNS kasnije ne može preusmjeriti rutu).
         */
        public String l4Target(String ip) {
            String a = hostname() ? ip : host;
            String canonical = a.contains(":") ? "[" + canonicalIpv6(a) + "]" : a;
            return scheme + "/" + canonical + ":" + effectivePort();
        }

        /** URL na zakucanu adresu {@code ip} s izričitim portom. */
        public String pinnedUrl(String ip) {
            String canonical = ip.contains(":") ? canonicalIpv6(ip) : ip;
            return scheme + "://" + (ip.contains(":") ? "[" + canonical + "]" : canonical) + ":" + effectivePort();
        }
    }

    private static final Pattern UPSTREAM = Pattern.compile(
            "^(https?)://(\\[[0-9a-fA-F:.]{2,45}\\]|[A-Za-z0-9.-]{1,253})(?::(\\d{1,5}))?/?$");
    private static final Pattern LABEL = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$");
    /** Počinje slovom ili brojkom (ime s crticom na početku Caddy bi čitao kao brisanje zaglavlja). */
    private static final Pattern HEADER_NAME = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9-]{0,63}$");
    /** Vidljivi ASCII bez navodnika, kose crte i vitičastih zagrada (Caddy placeholderi, npr. {env.*}). */
    private static final Pattern HEADER_VALUE = Pattern.compile("^[\\x20-\\x7E&&[^\"\\\\{}]]{0,256}$");
    /** Placeholderi zahtjeva koji smiju biti cijela vrijednost zaglavlja; ništa iz okoline kontrolera ni Caddyja. */
    static final Set<String> HEADER_PLACEHOLDERS = Set.of("{host}", "{hostport}", "{upstream_hostport}",
            "{remote_host}");
    static final int MAX_HEADERS = 20;
    private static final Pattern BASIC_USER = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private static final Pattern BCRYPT = Pattern.compile("^\\$2[aby]\\$\\d{2}\\$[./A-Za-z0-9]{53}$");

    /** Kanonski upstream {@code http(s)://host[:port]} (bez puta, korisnika i upita). */
    public static Upstream parseUpstream(String upstream) {
        Matcher m = upstream == null ? null : UPSTREAM.matcher(upstream);
        if (m == null || !m.matches()) {
            throw new IllegalArgumentException("Upstream mora biti http(s)://host[:port], bez puta: " + upstream);
        }
        Integer port = null;
        if (m.group(3) != null) {
            port = Integer.parseInt(m.group(3));
            if (port < 1 || port > 65535) {
                throw new IllegalArgumentException("Port upstreama mora biti 1–65535: " + upstream);
            }
        }
        String host = m.group(2).toLowerCase(Locale.ROOT);
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
            if (!host.contains(":") || ipv6Bytes(host) == null) {
                throw new IllegalArgumentException("Neispravna IPv6 adresa upstreama: " + upstream);
            }
            host = canonicalIpv6(host);
        } else if (host.matches("^[0-9.]+$")) {
            if (!WgAddressing.isIpv4(host)) {
                throw new IllegalArgumentException("Neispravna IPv4 adresa upstreama: " + upstream);
            }
        } else {
            for (String label : host.split("\\.", -1)) {
                if (!LABEL.matcher(label).matches()) {
                    throw new IllegalArgumentException("Neispravno ime hosta upstreama: " + upstream);
                }
            }
        }
        return new Upstream(m.group(1), host, port);
    }

    /** 16 bajtova IPv6 literala (bez DNS upita) ili null. */
    static byte[] ipv6Bytes(String literal) {
        if (literal == null || !literal.matches("^[0-9a-fA-F:.]+$") || !literal.contains(":")) return null;
        try {
            byte[] b = InetAddress.getByName(literal).getAddress();
            return b.length == 16 ? b : null;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** Kanonski IPv6 zapis (RFC 5952): mala slova, bez vodećih nula, najdulji niz nula (≥ 2 grupe) kao {@code ::}. */
    static String canonicalIpv6(String literal) {
        byte[] b = ipv6Bytes(literal);
        if (b == null) throw new IllegalArgumentException("Neispravna IPv6 adresa: " + literal);
        int[] g = new int[8];
        for (int i = 0; i < 8; i++) g[i] = ((b[2 * i] & 0xff) << 8) | (b[2 * i + 1] & 0xff);
        int bestStart = -1;
        int bestLen = 0;
        for (int i = 0; i < 8; ) {
            if (g[i] != 0) {
                i++;
                continue;
            }
            int j = i;
            while (j < 8 && g[j] == 0) j++;
            if (j - i > bestLen) {
                bestStart = i;
                bestLen = j - i;
            }
            i = j;
        }
        if (bestLen < 2) bestStart = -1;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen - 1;
                continue;
            }
            if (sb.length() > 0 && sb.charAt(sb.length() - 1) != ':') sb.append(':');
            sb.append(Integer.toHexString(g[i]));
        }
        return sb.toString();
    }

    /** Wildcard-bazna, vlastita ili višerazinska domena rute; mala slova kao kod servisa. */
    static boolean isValidDomain(String domain) {
        return ComposeValidator.isValidDomain(domain);
    }

    static boolean isValidHeaderValue(String value) {
        return value != null && (HEADER_PLACEHOLDERS.contains(value) || HEADER_VALUE.matcher(value).matches());
    }

    /**
     * Kršenja koja ne ovise o repou (ime, domena, upstream, zaglavlja, basic auth, TLS). Renderer Caddyfilea ne
     * upisuje rutu koja ih ima, pa ni ruta gurnuta mimo kontrolera ne može ubaciti vlastite direktive.
     */
    public List<Violation> violations() {
        List<Violation> v = new ArrayList<>();
        if (!ServiceName.isValid(name)) {
            v.add(new Violation("ROUTE_NAME_INVALID", null,
                    "Ime rute: mala slova, brojke i crtice, 2–31 znak (" + name + ")"));
        }
        if (kind != null && !HTTP.equals(kind)) {
            l4Violations(v);
            return v;
        }
        if (listen != null || tls != null || sni != null) {
            v.add(new Violation("L4_FIELDS_ON_HTTP", null, "listen, tls i sni vrijede samo za tcp i udp rute"));
        }
        if (!isValidDomain(domain)) {
            v.add(new Violation("DOMAIN_INVALID", null,
                    "Domena nije ispravno ime hosta (mala slova, brojke, crtice i točke): " + domain));
        }
        Upstream u = null;
        try {
            // Caddyfile dobiva kanonski zapis iz raščlanjenih dijelova, pa nekanonski (ali ispravan) zapis ne smeta
            u = parseUpstream(upstream);
        } catch (IllegalArgumentException e) {
            v.add(new Violation("UPSTREAM_INVALID", null, e.getMessage()));
        }
        if (u != null && u.hostname() && !isIpLiteral(resolved)) {
            v.add(new Violation("UPSTREAM_NOT_PINNED", null, "Upstream " + upstream + " nema adresu provjerenu na"
                    + " gatewayu (resolved); spremi rutu iz GUI-ja da se ime razriješi i provjeri"));
        }
        if (via == null) {
            v.add(new Violation("VIA_INVALID", null, "Način pristupa mora biti direct ili wg"));
        } else if (via == Via.WG && !ServiceName.isValid(peer)) {
            v.add(new Violation("PEER_NOT_FOUND", null, "Ruta kroz WireGuard treba vanjski peer"));
        }
        if (tlsSkipVerify && u != null && !u.https()) {
            v.add(new Violation("TLS_SKIP_VERIFY_HTTP", null,
                    "Preskakanje provjere TLS certifikata ima smisla samo za https upstream"));
        }
        if (headers != null) {
            if (headers.size() > MAX_HEADERS) {
                v.add(new Violation("HEADER_INVALID", null, "Najviše " + MAX_HEADERS + " zaglavlja"));
            }
            headers.forEach((k, val) -> {
                if (k == null || !HEADER_NAME.matcher(k).matches()) {
                    v.add(new Violation("HEADER_INVALID", null,
                            "Ime zaglavlja: slova, brojke i crtice, na početku slovo ili brojka (" + k + ")"));
                } else if (k.equalsIgnoreCase("Host")) {
                    v.add(new Violation("HEADER_INVALID", null,
                            "Zaglavlje Host postavlja spaas (ime upstreama); ne može se mijenjati"));
                } else if (!isValidHeaderValue(val)) {
                    v.add(new Violation("HEADER_INVALID", null, "Vrijednost zaglavlja " + k + " smije imati samo"
                            + " vidljive znakove bez navodnika, kose crte i vitičastih zagrada, ili točno jedan od "
                            + String.join(", ", HEADER_PLACEHOLDERS.stream().sorted().toList())));
                }
            });
        }
        if (basicAuth != null && (basicAuth.user() == null || !BASIC_USER.matcher(basicAuth.user()).matches())) {
            v.add(new Violation("BASIC_AUTH_INVALID", null,
                    "Korisničko ime: slova, brojke, točka, crtica i podvlaka, do 64 znaka"));
        } else if (basicAuth != null && (basicAuth.hash() == null || !BCRYPT.matcher(basicAuth.hash()).matches())) {
            v.add(new Violation("BASIC_AUTH_INVALID", null, "Hash lozinke nije bcrypt hash (caddy hash-password)"));
        }
        return v;
    }

    /** Kršenja L4 rute (tcp/udp): port, TLS i SNI, upstream {@code host:port}, bez HTTP opcija i domene. */
    private void l4Violations(List<Violation> v) {
        if (!isL4()) {
            v.add(new Violation("ROUTE_KIND_INVALID", null, "Vrsta rute mora biti http, tcp ili udp: " + kind));
            return;
        }
        if (domain != null) {
            v.add(new Violation("L4_DOMAIN", null, "L4 ruta nema domenu; ime za TLS je sni"));
        }
        if (tlsSkipVerify || headers != null && !headers.isEmpty() || basicAuth != null) {
            v.add(new Violation("L4_HTTP_OPTION", null,
                    "Zaglavlja, basic auth i preskakanje provjere TLS-a vrijede samo za HTTP rute"));
        }
        if (listen == null) {
            v.add(new Violation("L4_PORT_INVALID", null, "Nedostaje port na gatewayu (listen)"));
        } else {
            v.addAll(net.slavus.spaas.caddy.L4Ports.entryViolations(listen, kind, tls, sni, null));
        }
        Upstream u;
        try {
            u = parsed();
        } catch (IllegalArgumentException e) {
            v.add(new Violation("UPSTREAM_INVALID", null, e.getMessage()));
            u = null;
        }
        if (u != null && FORBIDDEN_UPSTREAM_PORTS.contains(u.port())) {
            v.add(new Violation("UPSTREAM_FORBIDDEN", null, "Port " + u.port()
                    + " nije dopušten kao L4 upstream (Caddy admin API i kontroler)"));
        }
        if (u != null && u.hostname() && !isIpLiteral(resolved)) {
            v.add(new Violation("UPSTREAM_NOT_PINNED", null, "Upstream " + upstream + " nema adresu provjerenu na"
                    + " gatewayu (resolved); spremi rutu iz GUI-ja da se ime razriješi i provjeri"));
        }
        if (via == null) {
            v.add(new Violation("VIA_INVALID", null, "Način pristupa mora biti direct ili wg"));
        } else if (via == Via.WG && !ServiceName.isValid(peer)) {
            v.add(new Violation("PEER_NOT_FOUND", null, "Ruta kroz WireGuard treba vanjski peer"));
        }
    }

    /** Bcrypt hash u obliku koji daje {@code caddy hash-password}. */
    static boolean isBcrypt(String hash) {
        return hash != null && BCRYPT.matcher(hash).matches();
    }
}
