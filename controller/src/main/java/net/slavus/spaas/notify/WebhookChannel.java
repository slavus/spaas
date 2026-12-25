package net.slavus.spaas.notify;

import net.slavus.spaas.Mappers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import net.slavus.spaas.attention.AttentionItem;
import net.slavus.spaas.change.ValidationException;

/**
 * Webhook: POST JSON na URL iz {@code secrets/notify.age}.
 * <ul>
 *   <li>{@code generic}: {@code {cluster, event, items:[{key, kind, severity, subject, message, since, event}],
 *       sentAt}}; {@code text}: {@code {"text": "..."}} (Slack, Mattermost; Telegram s {@code chat_id} u URL-u);</li>
 *   <li>zaglavlja {@code X-Spaas-Event}, {@code X-Spaas-Timestamp} (epoch sekunde) i, uz tajnu,
 *       {@code X-Spaas-Signature: sha256=<hex HMAC-SHA256(tajna, timestamp + "." + tijelo)>}: potpis pokriva i
 *       vrijeme, pa primatelj može odbiti ponovljeni stari zahtjev (u oba formata);</li>
 *   <li>u formatu {@code text} su {@code &}, {@code <} i {@code >} zamijenjeni s {@code &amp;}, {@code &lt;} i
 *       {@code &gt;} (Slack i Mattermost bi inače poruke stavki čitali kao oznake i poveznice);</li>
 *   <li>veza ide na adresu koju je provjerio {@link NotifyGuard} ({@code RequestOptions.setServer}), a {@code Host} i
 *       SNI ostaju ime (provjera certifikata po imenu); ponovno razrješavanje ne može promijeniti cilj;</li>
 *   <li>bez praćenja preusmjeravanja, veza {@value #CONNECT_MS} ms, ukupno {@value #TOTAL_MS} ms; tijelo odgovora se
 *       ne čita, samo status.</li>
 * </ul>
 * Greška je samo klasa iznimke ili HTTP status: nikad URL (put može nositi token), tijelo odgovora ni tajna.
 */
public final class WebhookChannel implements Notifier.Channel {

    public static final String NAME = "webhook";
    static final int CONNECT_MS = 5_000;
    static final int TOTAL_MS = 10_000;
    static final int MAX_URL = NotifySecrets.MAX_VALUE;
    private static final ObjectMapper JSON = Mappers.json();

    /** Tijelo {@code generic} (redoslijed polja kao u ugovoru). */
    @com.fasterxml.jackson.annotation.JsonPropertyOrder({"cluster", "event", "items", "sentAt"})
    public record GenericBody(String cluster, String event, List<GenericItem> items, String sentAt) {}

    @com.fasterxml.jackson.annotation.JsonPropertyOrder({"key", "kind", "severity", "subject", "message", "since",
        "event"})
    public record GenericItem(String key, String kind, String severity, String subject, String message, String since,
            String event) {}

    public record TextBody(String text) {}

    /** Ispravan URL webhooka (bez tajnog dijela u porukama). */
    public record Target(String scheme, String host, int port, String pathAndQuery) {
        @Override
        public String toString() {
            return "Target[" + scheme + "://" + host + ":" + port + "]";
        }
    }

    private final String url;
    private final String secret;
    private final String format;
    private final String cluster;
    private final String guiUrl;
    private final List<String> allowHosts;
    private final String wgSubnet;
    private final Vertx vertx;
    private final NotifyGuard.Resolver resolver;
    private final int connectMs;
    private final int totalMs;
    /** Povjerenje za TLS; null = sustavni CA-ovi (samo test zadaje vlastiti CA). */
    io.vertx.core.net.TrustOptions trust;
    private final boolean allowLoopback;

    public WebhookChannel(String url, String secret, String format, String cluster, String guiUrl,
            List<String> allowHosts, String wgSubnet, Vertx vertx, NotifyGuard.Resolver resolver,
            boolean allowLoopback) {
        this(url, secret, format, cluster, guiUrl, allowHosts, wgSubnet, vertx, resolver, allowLoopback, CONNECT_MS,
                TOTAL_MS);
    }

    WebhookChannel(String url, String secret, String format, String cluster, String guiUrl, List<String> allowHosts,
            String wgSubnet, Vertx vertx, NotifyGuard.Resolver resolver, boolean allowLoopback, int connectMs,
            int totalMs) {
        this.allowLoopback = allowLoopback;
        this.url = url;
        this.secret = secret;
        this.format = format == null ? "generic" : format;
        this.cluster = cluster;
        this.guiUrl = guiUrl;
        this.allowHosts = allowHosts == null ? List.of() : allowHosts;
        this.wgSubnet = wgSubnet;
        this.vertx = vertx;
        this.resolver = resolver;
        this.connectMs = connectMs;
        this.totalMs = totalMs;
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * Dijelovi URL-a webhooka: {@code http} ili {@code https}, host, bez korisnika i lozinke ({@code user@}), jedan
     * redak.
     *
     * @throws ValidationException 422 {@code NOTIFY_WEBHOOK_INVALID} (poruka bez URL-a)
     */
    public static Target parse(String url) {
        if (url == null || url.isBlank() || url.length() > MAX_URL || url.chars().anyMatch(c -> c <= 0x20 || c == 0x7f)) {
            throw invalid("URL webhooka nije ispravan (prazan, predugačak ili s razmakom)");
        }
        URI u;
        try {
            u = new URI(url);
        } catch (URISyntaxException e) {
            throw invalid("URL webhooka nije ispravan");
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals(NotifyGuard.HTTPS) && !scheme.equals(NotifyGuard.HTTP)) {
            throw invalid("URL webhooka mora počinjati s https:// (http:// samo za host iz notify.allowHosts)");
        }
        if (u.getRawUserInfo() != null) {
            throw invalid("URL webhooka ne smije sadržavati korisnika ni lozinku (korisnik@)");
        }
        String host = u.getHost();
        if (host == null || host.isBlank()) {
            throw invalid("URL webhooka nema host");
        }
        int port = u.getPort() == -1 ? (scheme.equals(NotifyGuard.HTTPS) ? 443 : 80) : u.getPort();
        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        String query = u.getRawQuery() == null ? "" : "?" + u.getRawQuery();
        String h = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        return new Target(scheme, h.toLowerCase(Locale.ROOT), port, path + query);
    }

    @Override
    public void send(Message m) throws Notifier.SendFailed {
        Target t;
        InetAddress address;
        try {
            t = parse(url);
            address = NotifyGuard.check(t.host(), t.port(), t.scheme(), allowHosts, wgSubnet, resolver,
                    allowLoopback);
        } catch (ValidationException e) {
            throw new Notifier.SendFailed(e.violations().get(0).code());
        }
        byte[] body = body(m);
        boolean tls = t.scheme().equals(NotifyGuard.HTTPS);
        HttpClientOptions options = new HttpClientOptions().setConnectTimeout(connectMs).setKeepAlive(false)
                .setMaxRedirects(0).setVerifyHost(true).setTrustAll(false).setForceSni(true);
        if (trust != null) {
            options.setTrustOptions(trust);
        }
        RequestOptions req = new RequestOptions().setMethod(HttpMethod.POST)
                .setServer(SocketAddress.inetSocketAddress(t.port(), address.getHostAddress()))
                .setHost(t.host()).setPort(t.port()).setSsl(tls).setURI(t.pathAndQuery())
                .setFollowRedirects(false).setTimeout(totalMs)
                .putHeader("Content-Type", "application/json")
                .putHeader("User-Agent", "spaas")
                .putHeader("X-Spaas-Event", m.event());
        String ts = Long.toString(m.sentAt().getEpochSecond());
        req.putHeader("X-Spaas-Timestamp", ts);
        if (secret != null && !secret.isEmpty()) {
            req.putHeader("X-Spaas-Signature", "sha256=" + signature(secret, ts, body));
        }
        // jedna veza po slanju (Vert.x 5: veličina poola je u PoolOptions)
        HttpClient client = vertx.createHttpClient(options, new PoolOptions().setHttp1MaxSize(1));
        int status;
        try {
            // samo status: tijelo odgovora se ne čita (klijent se zatvara odmah, veza se prekida)
            status = client.request(req).compose(r -> r.send(Buffer.buffer(body))).map(r -> r.statusCode())
                    .toCompletionStage().toCompletableFuture().get(totalMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new Notifier.SendFailed("TimeoutException");
        } catch (ExecutionException e) {
            throw new Notifier.SendFailed(Notifier.SendFailed.className(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Notifier.SendFailed("InterruptedException");
        } finally {
            client.close();
        }
        if (status < 200 || status >= 300) {
            throw new Notifier.SendFailed("HTTP " + status);
        }
    }

    /** Tijelo zahtjeva prema formatu. */
    byte[] body(Message m) {
        try {
            if ("text".equals(format)) {
                return JSON.writeValueAsBytes(new TextBody(escape(m.subject() + "\n" + m.text(guiUrl))));
            }
            List<GenericItem> items = m.items().stream().map((AttentionItem i) -> new GenericItem(i.key(), i.kind(),
                    i.severity(), i.subject(), i.message(), i.since() == null ? null : i.since().toString(),
                    m.eventOf(i))).toList();
            return JSON.writeValueAsBytes(new GenericBody(cluster, m.event(), items, m.sentAt().toString()));
        } catch (JacksonException e) {
            throw new IllegalStateException("Tijelo webhooka se ne može zapisati", e);
        }
    }

    /** {@code hex(HMAC-SHA256(tajna, timestamp + "." + tijelo))}. */
    public static String signature(String secret, String timestamp, byte[] body) {
        byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] signed = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, signed, 0, prefix.length);
        System.arraycopy(body, 0, signed, prefix.length, body.length);
        return hmacHex(secret, signed);
    }

    /** Oznake Slacka i Mattermosta ({@code <!channel>}, {@code <url|tekst>}) iz poruke stavke ne vrijede. */
    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** {@code hex(HMAC-SHA256(tajna, podaci))}. */
    public static String hmacHex(String secret, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 nije dostupan", e);
        }
    }

    private static ValidationException invalid(String message) {
        return new ValidationException(List.of(new net.slavus.spaas.compose.Violation("NOTIFY_WEBHOOK_INVALID", null,
                message)));
    }
}
