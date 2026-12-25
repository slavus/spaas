package net.slavus.spaas.upgrade;

import net.slavus.spaas.Mappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;

/**
 * Popis tagova preko Registry HTTP API v2 ({@code GET /v2/<repo>/tags/list}), s prijavom tokenom (Bearer) ili Basic.
 * Samo HTTPS, osim registryja s izričitim {@code insecure}; vjerodajnice idu samo preko HTTPS-a (realm tokena i
 * Basic) i nikad insecure registryju. Svaka razmjena ima rok za cijeli odgovor, a repozitorij ukupni rok; realm na
 * unutarnjoj adresi se odbija kad registry nije na adresi istog razreda. Preusmjeravanja se ne prate, a stranice ({@code Link rel="next"}) samo na istom hostu. Poruke grešaka nikad
 * ne sadrže vjerodajnice ni token.
 */
@ApplicationScoped
public class RegistryClient {

    /** Rezultat dohvata tagova. */
    public sealed interface TagList {
        /** {@code warning}: popis je skraćen (ograničenje stranica ili tagova); null kad je potpun. */
        record Ok(List<String> tags, String warning) implements TagList {
            public Ok {
                tags = List.copyOf(tags);
            }

            public Ok(List<String> tags) {
                this(tags, null);
            }
        }

        record RateLimited(Duration retryAfter) implements TagList {}

        record Failed(String message) implements TagList {}
    }

    static final int MAX_PAGES = 50;
    static final int MAX_TAGS = 50_000;
    static final int MAX_TAG_LENGTH = 128;
    static final long MAX_BODY = 8L * 1024 * 1024;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /** Cijela razmjena (zaglavlja i tijelo), ne samo do zaglavlja. */
    static final Duration EXCHANGE_TIMEOUT = Duration.ofSeconds(30);
    /** Svi zahtjevi jednog repozitorija (prijava i sve stranice). */
    static final Duration LIST_BUDGET = Duration.ofMinutes(3);
    static final Duration DEFAULT_RETRY = Duration.ofMinutes(15);

    private static final ObjectMapper JSON = Mappers.json();
    private static final Pattern NEXT = Pattern.compile("<([^>]*)>\\s*;[^,]*rel=\"?next\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PARAM = Pattern.compile("([A-Za-z_]+)=\"([^\"]*)\"");

    private final HttpClient http;
    private final Duration exchangeTimeout;
    private final Duration listBudget;
    private final int maxTags;

    public RegistryClient() {
        this(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(CONNECT_TIMEOUT)
                .build());
    }

    RegistryClient(HttpClient http) {
        this(http, EXCHANGE_TIMEOUT, LIST_BUDGET, MAX_TAGS);
    }

    RegistryClient(HttpClient http, Duration exchangeTimeout, Duration listBudget, int maxTags) {
        this.http = http;
        this.exchangeTimeout = exchangeTimeout;
        this.listBudget = listBudget;
        this.maxTags = maxTags;
    }

    /** Odgovor s ograničenim tijelom. */
    private record Reply(int status, Map<String, List<String>> headers, byte[] body) {
        Optional<String> header(String name) {
            for (var e : headers.entrySet()) {
                if (e.getKey().equalsIgnoreCase(name) && !e.getValue().isEmpty()) return Optional.of(e.getValue().getFirst());
            }
            return Optional.empty();
        }
    }

    /** Greška koja prekida dohvat; poruka je za korisnika. */
    private static final class Stop extends Exception {
        final TagList result;

        Stop(TagList result) {
            super(null, null, false, false);
            this.result = result;
        }
    }

    /**
     * Svi tagovi repozitorija. Za {@code insecure} registry vjerodajnice se nikad ne šalju (ni na HTTPS realm koji je
     * napadač na putu mogao podmetnuti u {@code WWW-Authenticate}); token se tada traži anonimno.
     */
    public TagList listTags(ImageRef ref, Optional<Creds> creds, boolean insecure) {
        String scheme = insecure ? "http" : "https";
        String host = ref.apiHost();
        URI first = URI.create(scheme + "://" + host + "/v2/" + ref.repository() + "/tags/list?n=1000");
        Optional<Creds> usable = insecure ? Optional.empty() : creds;
        boolean withheld = insecure && creds.isPresent();
        Instant deadline = Instant.now().plus(listBudget);
        try {
            String auth = null;
            boolean authTried = false;
            List<String> tags = new ArrayList<>();
            Set<URI> seen = new HashSet<>();
            URI next = first;
            int page = 0;
            for (; page < MAX_PAGES && next != null && seen.add(next); page++) {
                Reply r = get(next, auth, deadline);
                if (r.status() == 401 && !authTried) {
                    authTried = true;
                    auth = authenticate(r, ref, first, usable, withheld, deadline);
                    r = get(next, auth, deadline);
                }
                if (r.status() == 429) return rateLimited(r);
                if (r.status() == 401) {
                    return new TagList.Failed("prijava na registry " + host + " nije uspjela (401)"
                            + loginHint(usable, withheld));
                }
                if (r.status() == 404) {
                    return new TagList.Failed("repozitorij " + ref.repository() + " ne postoji na " + host + " (404)");
                }
                if (r.status() != 200) {
                    return new TagList.Failed("registry " + host + " je vratio HTTP " + r.status()
                            + (r.status() / 100 == 3 ? " (preusmjeravanje se ne prati)" : ""));
                }
                for (String t : parseTags(r.body(), host)) {
                    if (tags.size() >= maxTags) {
                        return new TagList.Ok(tags, "popis tagova je skraćen na " + maxTags + " tagova");
                    }
                    tags.add(t);
                }
                next = nextPage(r, next);
            }
            if (next != null && page >= MAX_PAGES) {
                return new TagList.Ok(tags, "popis tagova je skraćen na " + MAX_PAGES + " stranica");
            }
            return new TagList.Ok(tags);
        } catch (Stop s) {
            return s.result;
        }
    }

    private static String loginHint(Optional<Creds> usable, boolean withheld) {
        if (withheld) return "; vjerodajnice se ne šalju registryju označenom kao insecure (HTTP)";
        return usable.isPresent() ? "; provjeri korisnika i lozinku" : "; registry traži prijavu";
    }

    /**
     * Jedna razmjena s rokom za cijeli odgovor (i tijelo): zastoj usred tijela ne drži dohvat zauvijek. Rok je
     * manji od {@link #exchangeTimeout} i onoga što je ostalo do {@code deadline}.
     */
    private Reply get(URI uri, String authorization, Instant deadline) throws Stop {
        Duration left = Duration.between(Instant.now(), deadline);
        if (left.isNegative() || left.isZero()) throw new Stop(timedOut(uri));
        Duration limit = left.compareTo(exchangeTimeout) < 0 ? left : exchangeTimeout;
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(limit).GET()
                .header("Accept", "application/json");
        if (authorization != null) b.header("Authorization", authorization);
        CompletableFuture<HttpResponse<byte[]>> f = http.sendAsync(b.build(),
                HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BODY));
        try {
            HttpResponse<byte[]> resp = f.get(limit.toMillis(), TimeUnit.MILLISECONDS);
            return new Reply(resp.statusCode(), resp.headers().map(), resp.body());
        } catch (TimeoutException e) {
            f.cancel(true);
            throw new Stop(timedOut(uri));
        } catch (ExecutionException e) {
            throw new Stop(failure(uri, e.getCause()));
        } catch (InterruptedException e) {
            f.cancel(true);
            Thread.currentThread().interrupt();
            throw new Stop(new TagList.Failed("dohvat tagova prekinut"));
        }
    }

    private static TagList.Failed timedOut(URI uri) {
        return new TagList.Failed("registry " + authority(uri) + " ne odgovara (isteklo vrijeme)");
    }

    private static TagList.Failed failure(URI uri, Throwable e) {
        SSLException ssl = e instanceof SSLException s ? s : e != null && e.getCause() instanceof SSLException s ? s
                : null;
        if (ssl != null) {
            return new TagList.Failed("registry " + authority(uri) + " nije HTTPS ili certifikat nije "
                    + "valjan (" + ssl.getMessage() + "); za HTTP registry treba insecure: true u cluster.yml");
        }
        if (e instanceof HttpTimeoutException) return timedOut(uri);
        String msg = e == null ? null : e.getMessage();
        if (e instanceof IOException && msg != null && msg.toLowerCase(Locale.ROOT).contains("capacity")) {
            return new TagList.Failed("odgovor registryja " + uri.getHost() + " je veći od 8 MB");
        }
        return new TagList.Failed("registry " + authority(uri) + " nedostupan: "
                + (msg == null ? e == null ? "nepoznata greška" : e.getClass().getSimpleName() : msg));
    }

    private static String authority(URI uri) {
        return uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
    }

    /** Vrijednost zaglavlja {@code Authorization} za ponovni pokušaj nakon 401. */
    private String authenticate(Reply r, ImageRef ref, URI registry, Optional<Creds> creds, boolean withheld,
            Instant deadline) throws Stop {
        String host = ref.apiHost();
        boolean insecure = "http".equalsIgnoreCase(registry.getScheme());
        String challenge = r.header("WWW-Authenticate").orElse("").strip();
        String lower = challenge.toLowerCase(Locale.ROOT);
        if (lower.startsWith("basic")) {
            if (withheld || (insecure && creds.isPresent())) {
                throw new Stop(new TagList.Failed("vjerodajnice se ne šalju preko HTTP-a (registry " + host
                        + " je insecure)"));
            }
            if (creds.isEmpty()) {
                throw new Stop(new TagList.Failed("registry " + host + " traži prijavu; dodaj vjerodajnice u "
                        + "Postavke → Registryji"));
            }
            return basic(creds.get());
        }
        if (!lower.startsWith("bearer")) {
            throw new Stop(new TagList.Failed("registry " + host + " traži nepoznat način prijave"));
        }
        Map<String, String> params = new LinkedHashMap<>();
        Matcher m = PARAM.matcher(challenge.substring("bearer".length()));
        while (m.find()) params.put(m.group(1).toLowerCase(Locale.ROOT), m.group(2));
        String realm = params.get("realm");
        URI realmUri;
        try {
            realmUri = realm == null ? null : URI.create(realm);
        } catch (IllegalArgumentException e) {
            realmUri = null;
        }
        if (realmUri == null || realmUri.getHost() == null) {
            throw new Stop(new TagList.Failed("registry " + host + " nije naveo ispravan realm tokena"));
        }
        boolean realmHttps = "https".equalsIgnoreCase(realmUri.getScheme());
        if (!realmHttps) {
            if (creds.isPresent()) {
                throw new Stop(new TagList.Failed("realm tokena registryja " + host + " nije HTTPS; vjerodajnice se "
                        + "šalju samo preko HTTPS-a"));
            }
            if (!insecure || !"http".equalsIgnoreCase(realmUri.getScheme())) {
                throw new Stop(new TagList.Failed("realm tokena registryja " + host + " nije HTTPS"));
            }
        }
        if (!realmAllowed(registry.getHost(), realmUri.getHost())) {
            throw new Stop(new TagList.Failed("realm tokena registryja " + host + " (" + realmUri.getHost()
                    + ") nije dopušten: unutarnja adresa na kojoj registry nije ili host koji se ne razrješava"));
        }
        StringBuilder q = new StringBuilder();
        if (params.containsKey("service")) q.append("service=").append(enc(params.get("service")));
        q.append(q.isEmpty() ? "" : "&").append("scope=").append(enc("repository:" + ref.repository() + ":pull"));
        String base = realmUri.toString();
        URI tokenUri = URI.create(base + (realmUri.getRawQuery() == null ? "?" : "&") + q);
        // creds je ovdje prazan za insecure registry (listTags), pa HTTPS realm iz HTTP odgovora ne dobiva ništa
        Reply t = get(tokenUri, creds.filter(c -> realmHttps).map(RegistryClient::basic).orElse(null), deadline);
        if (t.status() == 429) throw new Stop(rateLimited(t));
        if (t.status() == 401 || t.status() == 403) {
            throw new Stop(new TagList.Failed("prijava na registry " + host + " nije uspjela (" + t.status() + ")"
                    + (withheld || creds.isPresent() ? loginHint(creds, withheld) : "")));
        }
        if (t.status() != 200) {
            throw new Stop(new TagList.Failed("dohvat tokena za registry " + host + " je vratio HTTP " + t.status()));
        }
        try {
            JsonNode n = JSON.readTree(t.body());
            String token = n.path("token").asText("");
            if (token.isEmpty()) token = n.path("access_token").asText("");
            if (token.isEmpty() || token.contains("\n") || token.contains("\r")) {
                throw new Stop(new TagList.Failed("registry " + host + " nije vratio token"));
            }
            return "Bearer " + token;
        } catch (tools.jackson.core.JacksonException e) {
            throw new Stop(new TagList.Failed("registry " + host + " je vratio neispravan token"));
        }
    }

    /** Razred adrese za realm tokena; {@code FORBIDDEN} nikad (0.0.0.0, multicast). */
    private enum Reach { PUBLIC, PRIVATE, LINK_LOCAL, LOOPBACK, FORBIDDEN }

    private static Reach reach(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isMulticastAddress()) return Reach.FORBIDDEN;
        if (a.isLoopbackAddress()) return Reach.LOOPBACK;
        if (a.isLinkLocalAddress()) return Reach.LINK_LOCAL; // i 169.254.169.254 (metapodaci oblaka)
        byte[] b = a.getAddress();
        if (a.isSiteLocalAddress()) return Reach.PRIVATE;
        if (a instanceof Inet6Address && (b[0] & 0xfe) == 0xfc) return Reach.PRIVATE; // fc00::/7
        if (a instanceof Inet4Address && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) return Reach.PRIVATE; // CGNAT
        return Reach.PUBLIC;
    }

    private static Set<Reach> reaches(String host) {
        Set<Reach> out = EnumSet.noneOf(Reach.class);
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) out.add(reach(a));
        } catch (UnknownHostException | SecurityException e) {
            return Set.of();
        }
        return out;
    }

    /**
     * Smije li se tražiti token na {@code realmHost}: javna adresa uvijek; loopback, link-local (metapodaci) i privatne
     * samo kad je i registry na adresi istog razreda. Inače bi registry (ili napadač na putu) mogao natjerati kontroler
     * na zahtjev prema unutarnjoj mreži. Host koji se ne razriješi se odbija.
     */
    static boolean realmAllowed(String registryHost, String realmHost) {
        Set<Reach> realm = reaches(realmHost);
        if (realm.isEmpty() || realm.contains(Reach.FORBIDDEN)) return false;
        Set<Reach> registry = reaches(registryHost);
        for (Reach r : realm) {
            if (r != Reach.PUBLIC && !registry.contains(r)) return false;
        }
        return true;
    }

    private static String basic(Creds c) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (c.username() + ":" + c.password()).getBytes(StandardCharsets.UTF_8));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    private static TagList rateLimited(Reply r) {
        return new TagList.RateLimited(r.header("Retry-After").map(RegistryClient::retryAfter).orElse(DEFAULT_RETRY));
    }

    /** {@code Retry-After} u sekundama ili kao HTTP datum; nečitljivo ili neodređeno je 15 min. */
    static Duration retryAfter(String value) {
        String v = value.strip();
        try {
            long s = Long.parseLong(v);
            if (s >= 0 && s <= Duration.ofDays(1).toSeconds()) return Duration.ofSeconds(s);
            return DEFAULT_RETRY;
        } catch (NumberFormatException e) {
            try {
                Duration d = Duration.between(Instant.now(),
                        ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant());
                return d.isNegative() ? Duration.ZERO : d.compareTo(Duration.ofDays(1)) > 0 ? DEFAULT_RETRY : d;
            } catch (DateTimeParseException ex) {
                return DEFAULT_RETRY;
            }
        }
    }

    private static List<String> parseTags(byte[] body, String host) throws Stop {
        try {
            JsonNode tags = JSON.readTree(body).path("tags");
            List<String> out = new ArrayList<>();
            if (tags.isArray()) {
                for (JsonNode t : tags) {
                    if (t.isTextual() && t.asString("").length() <= MAX_TAG_LENGTH) out.add(t.asString(""));
                }
            }
            return out;
        } catch (tools.jackson.core.JacksonException e) {
            throw new Stop(new TagList.Failed("registry " + host + " je vratio neispravan popis tagova"));
        }
    }

    /** Sljedeća stranica iz {@code Link}; samo na istom hostu i shemi, inače null (stop). */
    private static URI nextPage(Reply r, URI current) {
        Optional<String> link = r.header("Link");
        if (link.isEmpty()) return null;
        Matcher m = NEXT.matcher(link.get());
        if (!m.find()) return null;
        try {
            URI next = current.resolve(m.group(1));
            if (!next.getScheme().equalsIgnoreCase(current.getScheme())
                    || !authority(next).equalsIgnoreCase(authority(current))
                    || !next.getPath().equals(current.getPath())) {
                return null;
            }
            return next;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
