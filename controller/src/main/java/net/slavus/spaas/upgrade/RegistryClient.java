package net.slavus.spaas.upgrade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;

/**
 * Popis tagova preko Registry HTTP API v2 ({@code GET /v2/<repo>/tags/list}), s prijavom tokenom (Bearer) ili Basic.
 * Samo HTTPS, osim registryja s izričitim {@code insecure}; vjerodajnice idu samo preko HTTPS-a (realm tokena i
 * Basic). Preusmjeravanja se ne prate, a stranice ({@code Link rel="next"}) samo na istom hostu. Poruke grešaka nikad
 * ne sadrže vjerodajnice ni token.
 */
@ApplicationScoped
public class RegistryClient {

    /** Rezultat dohvata tagova. */
    public sealed interface TagList {
        record Ok(List<String> tags) implements TagList {
            public Ok {
                tags = List.copyOf(tags);
            }
        }

        record RateLimited(Duration retryAfter) implements TagList {}

        record Failed(String message) implements TagList {}
    }

    static final int MAX_PAGES = 50;
    static final long MAX_BODY = 8L * 1024 * 1024;
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    static final Duration DEFAULT_RETRY = Duration.ofMinutes(15);

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern NEXT = Pattern.compile("<([^>]*)>\\s*;[^,]*rel=\"?next\"?", Pattern.CASE_INSENSITIVE);
    private static final Pattern PARAM = Pattern.compile("([A-Za-z_]+)=\"([^\"]*)\"");

    private final HttpClient http;

    public RegistryClient() {
        this(HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(CONNECT_TIMEOUT)
                .build());
    }

    RegistryClient(HttpClient http) {
        this.http = http;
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

    public TagList listTags(ImageRef ref, Optional<Creds> creds, boolean insecure) {
        String scheme = insecure ? "http" : "https";
        String host = ref.apiHost();
        URI first = URI.create(scheme + "://" + host + "/v2/" + ref.repository() + "/tags/list?n=1000");
        try {
            String auth = null;
            boolean authTried = false;
            List<String> tags = new ArrayList<>();
            URI next = first;
            for (int page = 0; page < MAX_PAGES && next != null; page++) {
                Reply r = get(next, auth, ref);
                if (r.status() == 401 && !authTried) {
                    authTried = true;
                    auth = authenticate(r, ref, creds, insecure);
                    r = get(next, auth, ref);
                }
                if (r.status() == 429) return rateLimited(r);
                if (r.status() == 401) {
                    return new TagList.Failed("prijava na registry " + host + " nije uspjela (401)"
                            + (creds.isPresent() ? "; provjeri korisnika i lozinku" : "; registry traži prijavu"));
                }
                if (r.status() == 404) {
                    return new TagList.Failed("repozitorij " + ref.repository() + " ne postoji na " + host + " (404)");
                }
                if (r.status() != 200) {
                    return new TagList.Failed("registry " + host + " je vratio HTTP " + r.status()
                            + (r.status() / 100 == 3 ? " (preusmjeravanje se ne prati)" : ""));
                }
                tags.addAll(parseTags(r.body(), host));
                next = nextPage(r, next);
            }
            return new TagList.Ok(tags);
        } catch (Stop s) {
            return s.result;
        }
    }

    private Reply get(URI uri, String authorization, ImageRef ref) throws Stop {
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(REQUEST_TIMEOUT).GET()
                .header("Accept", "application/json");
        if (authorization != null) b.header("Authorization", authorization);
        try {
            HttpResponse<InputStream> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] body;
            try (InputStream in = resp.body()) {
                body = in.readNBytes((int) MAX_BODY + 1);
            }
            if (body.length > MAX_BODY) {
                throw new Stop(new TagList.Failed("odgovor registryja " + uri.getHost() + " je veći od 8 MB"));
            }
            return new Reply(resp.statusCode(), resp.headers().map(), body);
        } catch (SSLException e) {
            throw new Stop(new TagList.Failed("registry " + authority(uri) + " nije HTTPS ili certifikat nije "
                    + "valjan (" + e.getMessage() + "); za HTTP registry treba insecure: true u cluster.yml"));
        } catch (HttpTimeoutException e) {
            throw new Stop(new TagList.Failed("registry " + authority(uri) + " ne odgovara (isteklo vrijeme)"));
        } catch (IOException e) {
            if (e.getCause() instanceof SSLException ssl) {
                throw new Stop(new TagList.Failed("registry " + authority(uri) + " nije HTTPS ili certifikat nije "
                        + "valjan (" + ssl.getMessage() + "); za HTTP registry treba insecure: true u cluster.yml"));
            }
            throw new Stop(new TagList.Failed("registry " + authority(uri) + " nedostupan: "
                    + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Stop(new TagList.Failed("dohvat tagova prekinut"));
        }
    }

    private static String authority(URI uri) {
        return uri.getPort() < 0 ? uri.getHost() : uri.getHost() + ":" + uri.getPort();
    }

    /** Vrijednost zaglavlja {@code Authorization} za ponovni pokušaj nakon 401. */
    private String authenticate(Reply r, ImageRef ref, Optional<Creds> creds, boolean insecure) throws Stop {
        String host = ref.apiHost();
        String challenge = r.header("WWW-Authenticate").orElse("").strip();
        String lower = challenge.toLowerCase(Locale.ROOT);
        if (lower.startsWith("basic")) {
            if (creds.isEmpty()) {
                throw new Stop(new TagList.Failed("registry " + host + " traži prijavu; dodaj vjerodajnice u "
                        + "Postavke → Registryji"));
            }
            if (insecure) {
                throw new Stop(new TagList.Failed("vjerodajnice se ne šalju preko HTTP-a (registry " + host
                        + " je insecure)"));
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
        StringBuilder q = new StringBuilder();
        if (params.containsKey("service")) q.append("service=").append(enc(params.get("service")));
        q.append(q.isEmpty() ? "" : "&").append("scope=").append(enc("repository:" + ref.repository() + ":pull"));
        String base = realmUri.toString();
        URI tokenUri = URI.create(base + (realmUri.getRawQuery() == null ? "?" : "&") + q);
        Reply t = get(tokenUri, creds.filter(c -> realmHttps).map(RegistryClient::basic).orElse(null), ref);
        if (t.status() == 429) throw new Stop(rateLimited(t));
        if (t.status() == 401 || t.status() == 403) {
            throw new Stop(new TagList.Failed("prijava na registry " + host + " nije uspjela (" + t.status() + ")"
                    + (creds.isPresent() ? "; provjeri korisnika i lozinku" : "")));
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
        } catch (IOException e) {
            throw new Stop(new TagList.Failed("registry " + host + " je vratio neispravan token"));
        }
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
                    if (t.isTextual()) out.add(t.asText());
                }
            }
            return out;
        } catch (IOException e) {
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
