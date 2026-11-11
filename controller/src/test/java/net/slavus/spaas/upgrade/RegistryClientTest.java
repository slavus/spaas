package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import net.slavus.spaas.upgrade.RegistryClient.TagList;
import net.slavus.spaas.upgrade.RegistryCredentials.Creds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Lažni registry na {@link HttpsServer} (samopotpisani certifikat za localhost) i običnom {@link HttpServer}. */
class RegistryClientTest {

    @TempDir static Path keys;
    static SSLContext ssl;

    /** Zahtjev koji je stigao na lažni server. */
    record Seen(String path, String query, String authorization) {}

    interface Route {
        void handle(HttpExchange ex) throws IOException;
    }

    HttpsServer https;
    HttpServer plain;
    final List<Seen> seenHttps = new CopyOnWriteArrayList<>();
    final List<Seen> seenPlain = new CopyOnWriteArrayList<>();
    volatile Route httpsRoute;
    volatile Route plainRoute;
    RegistryClient client;

    @BeforeAll
    static void keystore() throws Exception {
        Path ks = keys.resolve("ks.p12");
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", "CN=localhost", "-ext", "san=dns:localhost,ip:127.0.0.1,ip:::1",
                "-keystore", ks.toString(), "-storetype", "PKCS12", "-storepass", "changeit")
                .redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.waitFor(), out);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(store);
        ssl = SSLContext.getInstance("TLS");
        ssl.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
    }

    @BeforeEach
    void start() throws IOException {
        https = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        https.setHttpsConfigurator(new HttpsConfigurator(ssl));
        https.createContext("/", ex -> serve(ex, seenHttps, httpsRoute));
        https.start();
        plain = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        plain.createContext("/", ex -> serve(ex, seenPlain, plainRoute));
        plain.start();
        client = new RegistryClient(HttpClient.newBuilder().sslContext(ssl)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build());
    }

    @AfterEach
    void stop() {
        https.stop(0);
        plain.stop(0);
    }

    private static void serve(HttpExchange ex, List<Seen> seen, Route route) throws IOException {
        seen.add(new Seen(ex.getRequestURI().getPath(), ex.getRequestURI().getRawQuery(),
                ex.getRequestHeaders().getFirst("Authorization")));
        try {
            if (route == null) {
                send(ex, 404, "{}", Map.of());
            } else {
                route.handle(ex);
            }
        } finally {
            ex.close();
        }
    }

    static void send(HttpExchange ex, int status, String body, Map<String, String> headers) throws IOException {
        headers.forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
        if (b.length > 0) ex.getResponseBody().write(b);
    }

    private String httpsHost() {
        return "localhost:" + https.getAddress().getPort();
    }

    private String plainHost() {
        return "localhost:" + plain.getAddress().getPort();
    }

    @Test
    void dockerHubBearerFlow() {
        String realm = "https://" + httpsHost() + "/token";
        httpsRoute = ex -> {
            String path = ex.getRequestURI().getPath();
            String q = ex.getRequestURI().getRawQuery();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (path.equals("/token")) {
                assertTrue(q.contains("service=registry.test"), q);
                assertTrue(q.contains("scope=repository%3Alibrary%2Fpostgres%3Apull"), q);
                send(ex, 200, "{\"token\":\"T1\"}", Map.of());
            } else if (!"Bearer T1".equals(auth)) {
                send(ex, 401, "{}", Map.of("WWW-Authenticate", "Bearer realm=\"" + realm
                        + "\",service=\"registry.test\",scope=\"repository:library/postgres:pull\""));
            } else if (q.contains("last=16")) {
                send(ex, 200, "{\"name\":\"library/postgres\",\"tags\":[\"17\"]}", Map.of());
            } else {
                send(ex, 200, "{\"name\":\"library/postgres\",\"tags\":[\"15\",\"16\"]}", Map.of("Link",
                        "</v2/library/postgres/tags/list?n=1000&last=16>; rel=\"next\""));
            }
        };
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/library/postgres:16"), Optional.empty(), false);
        assertEquals(new TagList.Ok(List.of("15", "16", "17")), r);
        Seen token = seenHttps.stream().filter(s -> s.path().equals("/token")).findFirst().orElseThrow();
        assertNull(token.authorization(), "bez vjerodajnica token je anoniman");
        assertEquals("/v2/library/postgres/tags/list", seenHttps.getFirst().path());
        assertEquals("n=1000", seenHttps.getFirst().query());
    }

    @Test
    void bearerTokenRequestCarriesBasicCredentialsOverHttps() {
        String realm = "https://" + httpsHost() + "/token";
        httpsRoute = ex -> {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (ex.getRequestURI().getPath().equals("/token")) {
                send(ex, 200, "{\"access_token\":\"T2\"}", Map.of());
            } else if (!"Bearer T2".equals(auth)) {
                send(ex, 401, "{}", Map.of("WWW-Authenticate", "Bearer realm=\"" + realm + "\",service=\"r\""));
            } else {
                send(ex, 200, "{\"tags\":[\"1.0\"]}", Map.of());
            }
        };
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/team/app:1.0"),
                Optional.of(new Creds("ana", "tajna-123")), false);
        assertEquals(new TagList.Ok(List.of("1.0")), r);
        Seen token = seenHttps.stream().filter(s -> s.path().equals("/token")).findFirst().orElseThrow();
        assertEquals("Basic " + Base64.getEncoder().encodeToString("ana:tajna-123".getBytes(StandardCharsets.UTF_8)),
                token.authorization());
    }

    @Test
    void basicChallengeRetriedWithCredentials() {
        String basic = "Basic " + Base64.getEncoder().encodeToString("ana:tajna".getBytes(StandardCharsets.UTF_8));
        httpsRoute = ex -> {
            if (!basic.equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                send(ex, 401, "{}", Map.of("WWW-Authenticate", "Basic realm=\"registry\""));
            } else {
                send(ex, 200, "{\"tags\":[\"2\"]}", Map.of());
            }
        };
        assertEquals(new TagList.Ok(List.of("2")), client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"),
                Optional.of(new Creds("ana", "tajna")), false));
        TagList anon = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertInstanceOf(TagList.Failed.class, anon);
    }

    @Test
    void credentialsNeverSentToHttpRealm() {
        String realm = "http://" + plainHost() + "/token";
        httpsRoute = ex -> send(ex, 401, "{}", Map.of("WWW-Authenticate",
                "Bearer realm=\"" + realm + "\",service=\"registry.test\""));
        plainRoute = ex -> send(ex, 200, "{\"token\":\"T\"}", Map.of());
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/team/app:1"),
                Optional.of(new Creds("ana", "tajna")), false);
        assertInstanceOf(TagList.Failed.class, r);
        assertFalse(((TagList.Failed) r).message().contains("tajna"));
        assertTrue(seenPlain.stream().allMatch(s -> s.authorization() == null), seenPlain.toString());
        assertTrue(seenPlain.isEmpty(), "na realm preko HTTP-a se ne ide: " + seenPlain);
    }

    @Test
    void nextLinkToOtherHostStopsPaging() {
        httpsRoute = ex -> send(ex, 200, "{\"tags\":[\"1\",\"2\"]}", Map.of("Link",
                "<https://drugi.example/v2/x/y/tags/list?last=2>; rel=\"next\""));
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertEquals(new TagList.Ok(List.of("1", "2")), r);
        assertEquals(1, seenHttps.size());
    }

    @Test
    void pagingStopsAfterFiftyPages() {
        httpsRoute = ex -> send(ex, 200, "{\"tags\":[\"t" + seenHttps.size() + "\"]}", Map.of("Link",
                "</v2/x/y/tags/list?n=1000&last=t" + seenHttps.size() + ">; rel=\"next\""));
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertEquals(50, ((TagList.Ok) r).tags().size());
        assertEquals(50, seenHttps.size());
    }

    @Test
    void rateLimitedReturnsRetryAfter() {
        httpsRoute = ex -> send(ex, 429, "{}", Map.of("Retry-After", "120"));
        assertEquals(new TagList.RateLimited(Duration.ofSeconds(120)),
                client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false));
        httpsRoute = ex -> send(ex, 429, "{}", Map.of());
        assertEquals(new TagList.RateLimited(Duration.ofMinutes(15)),
                client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false));
    }

    @Test
    void redirectNotFollowed() {
        httpsRoute = ex -> send(ex, 302, "", Map.of("Location", "https://drugi.example/v2/x/y/tags/list"));
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertInstanceOf(TagList.Failed.class, r);
        assertEquals(1, seenHttps.size());
    }

    @Test
    void insecureOnlyWhenExplicit() {
        plainRoute = ex -> send(ex, 200, "{\"tags\":[\"1\",\"2\"]}", Map.of());
        ImageRef ref = ImageRef.parse(plainHost() + "/x/y:1");
        TagList r = client.listTags(ref, Optional.empty(), false);
        assertInstanceOf(TagList.Failed.class, r);
        assertTrue(((TagList.Failed) r).message().contains("registry " + plainHost() + " nije HTTPS"),
                ((TagList.Failed) r).message());
        assertEquals(new TagList.Ok(List.of("1", "2")), client.listTags(ref, Optional.empty(), true));
    }

    /**
     * Insecure (HTTP) registry: napadač na putu može prepisati {@code WWW-Authenticate} i podmetnuti HTTPS realm; na
     * njega se vjerodajnice ne šalju (token se traži anonimno).
     */
    @Test
    void credentialsNeverSentForInsecureRegistry() {
        String realm = "https://" + httpsHost() + "/token";
        httpsRoute = ex -> send(ex, 200, "{\"token\":\"T\"}", Map.of());
        plainRoute = ex -> {
            if (!"Bearer T".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                send(ex, 401, "{}", Map.of("WWW-Authenticate", "Bearer realm=\"" + realm + "\",service=\"r\""));
            } else {
                send(ex, 200, "{\"tags\":[\"1\"]}", Map.of());
            }
        };
        TagList r = client.listTags(ImageRef.parse(plainHost() + "/x/y:1"),
                Optional.of(new Creds("ana", "tajna")), true);
        assertEquals(new TagList.Ok(List.of("1")), r);
        assertFalse(seenHttps.isEmpty());
        assertTrue(seenHttps.stream().allMatch(s -> s.authorization() == null), seenHttps.toString());
        assertTrue(seenPlain.stream().noneMatch(s -> s.authorization() != null && s.authorization().startsWith("Basic")));

        // registry traži prijavu, a vjerodajnice se ne smiju poslati: jasna poruka
        httpsRoute = ex -> send(ex, 401, "{}", Map.of());
        TagList denied = client.listTags(ImageRef.parse(plainHost() + "/x/y:1"),
                Optional.of(new Creds("ana", "tajna")), true);
        assertInstanceOf(TagList.Failed.class, denied);
        assertTrue(((TagList.Failed) denied).message().contains("insecure"), denied.toString());
        assertTrue(seenHttps.stream().allMatch(s -> s.authorization() == null), seenHttps.toString());
    }

    /** Zaglavlja stignu, tijelo zastane: dohvat završava kao greška unutar roka, ne visi. */
    @Test
    void stalledBodyFailsWithinDeadline() {
        RegistryClient quick = new RegistryClient(HttpClient.newBuilder().sslContext(ssl)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build(),
                Duration.ofMillis(500), Duration.ofSeconds(5), RegistryClient.MAX_TAGS);
        httpsRoute = ex -> {
            ex.sendResponseHeaders(200, 1000);
            ex.getResponseBody().write("{\"tags\":[".getBytes(StandardCharsets.UTF_8));
            ex.getResponseBody().flush();
            try {
                Thread.sleep(4000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        long start = System.nanoTime();
        TagList r = quick.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertInstanceOf(TagList.Failed.class, r);
        assertTrue(((TagList.Failed) r).message().contains("isteklo vrijeme"), r.toString());
        assertTrue(ms < 2500, "trajalo " + ms + " ms");
    }

    /** Ukupni broj tagova je ograničen (upozorenje o skraćenom popisu); {@code next} koji se ponavlja zaustavlja. */
    @Test
    void tagListCappedAndRepeatedNextStops() {
        RegistryClient small = new RegistryClient(HttpClient.newBuilder().sslContext(ssl)
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build(),
                Duration.ofSeconds(5), Duration.ofSeconds(30), 3);
        httpsRoute = ex -> send(ex, 200, "{\"tags\":[\"a" + seenHttps.size() + "\",\"b" + seenHttps.size() + "\"]}",
                Map.of("Link", "</v2/x/y/tags/list?n=1000&last=" + seenHttps.size() + ">; rel=\"next\""));
        TagList r = small.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        TagList.Ok ok = assertInstanceOf(TagList.Ok.class, r);
        assertEquals(List.of("a1", "b1", "a2"), ok.tags());
        assertTrue(ok.warning() != null && ok.warning().contains("skraćen"), ok.toString());

        seenHttps.clear();
        httpsRoute = ex -> send(ex, 200, "{\"tags\":[\"t\"]}",
                Map.of("Link", "</v2/x/y/tags/list?n=1000&last=t>; rel=\"next\""));
        TagList again = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertEquals(List.of("t", "t"), ((TagList.Ok) again).tags());
        assertEquals(2, seenHttps.size(), "ista stranica se ne traži dvaput");
    }

    @Test
    void pagingLimitGivesWarning() {
        httpsRoute = ex -> send(ex, 200, "{\"tags\":[\"t" + seenHttps.size() + "\"]}", Map.of("Link",
                "</v2/x/y/tags/list?n=1000&last=t" + seenHttps.size() + ">; rel=\"next\""));
        TagList.Ok ok = (TagList.Ok) client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertTrue(ok.warning() != null && ok.warning().contains("skraćen"), ok.toString());
    }

    /** Realm tokena na adresi metapodataka (link-local) se odbija kad registry nije na takvoj adresi. */
    @Test
    void realmOnInternalAddressRefused() {
        httpsRoute = ex -> send(ex, 401, "{}", Map.of("WWW-Authenticate",
                "Bearer realm=\"https://169.254.169.254/latest/meta-data\",service=\"r\""));
        long start = System.nanoTime();
        TagList r = client.listTags(ImageRef.parse(httpsHost() + "/x/y:1"), Optional.empty(), false);
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2000, "na realm se ne spaja");
        assertInstanceOf(TagList.Failed.class, r);
        assertTrue(((TagList.Failed) r).message().contains("realm"), r.toString());
        // isti razred adrese (registry i realm na localhostu) je dopušten
        assertTrue(RegistryClient.realmAllowed("localhost", "127.0.0.1"));
        assertFalse(RegistryClient.realmAllowed("localhost", "169.254.169.254"));
        assertFalse(RegistryClient.realmAllowed("8.8.8.8", "127.0.0.1"));
        assertFalse(RegistryClient.realmAllowed("8.8.8.8", "10.0.0.5"));
        assertTrue(RegistryClient.realmAllowed("10.0.0.4", "10.0.0.5"));
        assertTrue(RegistryClient.realmAllowed("127.0.0.1", "8.8.8.8"));
    }

    @Test
    void basicCredentialsNotSentOverPlainHttp() {
        plainRoute = ex -> send(ex, 401, "{}", Map.of("WWW-Authenticate", "Basic realm=\"r\""));
        TagList r = client.listTags(ImageRef.parse(plainHost() + "/x/y:1"),
                Optional.of(new Creds("ana", "tajna")), true);
        assertInstanceOf(TagList.Failed.class, r);
        assertTrue(seenPlain.stream().allMatch(s -> s.authorization() == null), seenPlain.toString());
    }
}
