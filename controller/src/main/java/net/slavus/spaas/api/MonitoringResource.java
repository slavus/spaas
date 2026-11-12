package net.slavus.spaas.api;

import io.vertx.core.http.HttpServerRequest;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.metrics.MonitoringConfig;
import net.slavus.spaas.metrics.MonitoringInvalidException;
import net.slavus.spaas.metrics.MonitoringYaml;
import net.slavus.spaas.notify.EmailChannel;
import net.slavus.spaas.notify.NotifyGuard;
import net.slavus.spaas.notify.NotifySecrets;
import net.slavus.spaas.notify.NotifyState;
import net.slavus.spaas.notify.Notifier;
import net.slavus.spaas.notify.WebhookChannel;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;

/**
 * Postavke → Nadzor ({@code cluster.settings}): pragovi i obavijesti u {@code cluster/monitoring.yml}, tajne (SMTP
 * lozinka, URL i tajna webhooka) u {@code secrets/notify.age}. Tajne se nikad ne vraćaju (samo jesu li postavljene i
 * host webhooka) i ne idu u audit ni log. Odredišta obavijesti prolaze {@link NotifyGuard} (SSRF) izvan RepoLocka;
 * spremanje je jedan commit pod jednim {@link RepoLock#run}. Način „prikaži kao“ je samo za čitanje (filtar).
 */
@Path("/api/monitoring")
@Produces(MediaType.APPLICATION_JSON)
public class MonitoringResource {

    private static final org.jboss.logging.Logger LOG = org.jboss.logging.Logger.getLogger(MonitoringResource.class);

    static final String AUDIT_SETTINGS = "postavke nadzora";
    static final String AUDIT_TEST = "probna obavijest";
    static final String COMMIT_MESSAGE = "nadzor: postavke";
    static final String THROTTLED = "NOTIFY_TEST_THROTTLED";
    static final String NOT_CONFIGURED = "NOTIFY_CHANNEL_NOT_CONFIGURED";
    static final String PASSWORD_REQUIRED = "NOTIFY_PASSWORD_REQUIRED";
    static final String SECRET_INVALID = "NOTIFY_SECRET_INVALID";

    /** Stanje tajni bez vrijednosti; {@code error} kad se {@code notify.age} ne može dešifrirati. */
    public record SecretsView(boolean smtpPassword, boolean webhookUrl, String webhookHost, boolean webhookSecret,
            String error) {}

    /** {@code error}: {@code monitoring.yml} nije ispravan (prikazane su zadane vrijednosti). */
    public record View(MonitoringConfig config, String error, SecretsView secrets) {}

    /** Tajne: null = zadrži, {@code ""} = obriši, inače nova vrijednost. */
    public record PutRequest(MonitoringConfig config, String smtpPassword, String webhookUrl, String webhookSecret) {
        @Override
        public String toString() {
            return "PutRequest";
        }
    }

    public record TestRequest(String channel) {}

    @Inject
    GitStore git;

    @Inject
    NotifySecrets secrets;

    @Inject
    NotifyState state;

    @Inject
    Notifier notifier;

    @Inject
    Access access;

    @Inject
    Audit audit;

    @Inject
    ProxySecret proxy;

    /** Razrješavanje za provjeru odredišta (u testu zamjenjivo). */
    NotifyGuard.Resolver resolver = NotifyGuard.DNS;

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public View get() {
        Notifier.Settings s = Notifier.settings(git);
        SecretsView sv;
        try {
            NotifySecrets.Values v = secrets.read();
            sv = new SecretsView(v.smtpPassword() != null, v.webhookUrl() != null, webhookHost(v.webhookUrl()),
                    v.webhookSecret() != null, null);
        } catch (NotifySecrets.Unavailable e) {
            sv = new SecretsView(false, false, null, false, e.getMessage());
        }
        return new View(s.config(), s.configError(), sv);
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, Object> put(PutRequest req, @Context HttpServerRequest http) {
        if (req == null || req.config() == null) {
            throw invalid(MonitoringInvalidException.CODE, "Nedostaju postavke nadzora");
        }
        MonitoringConfig next;
        try {
            // ista pravila kao za datoteku u gitu (zapis pa strogo čitanje)
            next = MonitoringYaml.parse(MonitoringYaml.write(req.config()));
        } catch (MonitoringInvalidException e) {
            throw invalid(MonitoringInvalidException.CODE, e.getMessage());
        }
        NotifySecrets.Update update = new NotifySecrets.Update(req.smtpPassword(), req.webhookUrl(),
                req.webhookSecret());
        for (String v : new String[] {req.smtpPassword(), req.webhookUrl(), req.webhookSecret()}) {
            String problem = NotifySecrets.problem(v);
            if (problem != null) {
                throw invalid(SECRET_INVALID, "Tajna obavijesti nije ispravna: " + problem);
            }
        }
        Notifier.Settings cur = Notifier.settings(git);
        NotifySecrets.Values before;
        try {
            before = secrets.read();
        } catch (NotifySecrets.Unavailable e) {
            throw invalid("NOTIFY_SECRETS_UNAVAILABLE", e.getMessage());
        }
        NotifySecrets.Values merged = NotifySecrets.merge(before, update);
        MonitoringConfig.Notify n = next.notifications();
        MonitoringConfig.Email oldEmail = cur.configError() == null ? cur.config().notifications().email() : null;
        if (n.email() != null && req.smtpPassword() == null && before.smtpPassword() != null
                && smtpEndpointChanged(oldEmail, n.email())) {
            // spremljena lozinka ne ide automatski na drugi poslužitelj: tko mijenja SMTP, upisuje i lozinku
            throw invalid(PASSWORD_REQUIRED, "Promijenjen je SMTP poslužitelj: upiši SMTP lozinku ponovno");
        }
        // provjera odredišta (DNS) izvan RepoLocka
        if (n.email() != null) {
            EmailChannel.check(n.email(), n.allowHosts(), cur.wgSubnet(), resolver);
        }
        if (merged.webhookUrl() != null) {
            WebhookChannel.Target t = WebhookChannel.parse(merged.webhookUrl());
            NotifyGuard.check(t.host(), t.port(), t.scheme(), n.allowHosts(), cur.wgSubnet(), resolver);
        }
        byte[] yaml = MonitoringYaml.write(next);
        String author = actor();
        String commit = RepoLock.run(() -> {
            net.slavus.spaas.repo.SyncResult sync = git.fetchAndFastForward();
            if (sync.diverged()) {
                // lokalni commit koji remote nema (push pukao nakon commita) blokirao bi svako spremanje
                net.slavus.spaas.repo.SyncResult reset = git.resetToRemote();
                LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                        reset.oldHead(), reset.newHead());
            }
            String head = git.head();
            NotifySecrets.Values locked = secrets.read();
            if (!locked.equals(before)) {
                // tajne su se promijenile nakon provjere odredišta: provjera bi vrijedila za stari URL
                throw new ConflictException(head);
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            Set<String> deletes = new java.util.HashSet<>();
            Optional<byte[]> old = git.read(RepoPaths.monitoringYml());
            if (old.isEmpty() || !java.util.Arrays.equals(old.get(), yaml)) {
                writes.put(RepoPaths.monitoringYml(), yaml);
            }
            if (update.any() && !merged.equals(locked)) {
                Optional<byte[]> cipher = secrets.encrypt(merged, Recipients.read(git));
                if (cipher.isPresent()) {
                    writes.put(RepoPaths.notifySecret(), cipher.get());
                } else if (git.read(RepoPaths.notifySecret()).isPresent()) {
                    deletes.add(RepoPaths.notifySecret());
                }
            }
            if (writes.isEmpty() && deletes.isEmpty()) return head;
            return CommitPush.run(CommitSource.GUI, git, head, writes, deletes, COMMIT_MESSAGE, author);
        });
        audit.record(author, AUDIT_SETTINGS, null, auditDetail(next, merged, update, before), ip(http));
        notifier.settingsChanged();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commit", commit);
        return out;
    }

    /**
     * Probna poruka ({@code event: test}) kanalu {@code email} ili {@code webhook}: najviše jedna u 10 s (429
     * {@value #THROTTLED}). Odgovor {@code {ok, error}}; {@code error} je klasa greške ili SMTP/HTTP status.
     */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/test")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response test(TestRequest req, @Context HttpServerRequest http) {
        String channel = req == null ? null : req.channel();
        if (!EmailChannel.NAME.equals(channel) && !WebhookChannel.NAME.equals(channel)) {
            return error(422, "NOTIFY_CHANNEL_INVALID", "Kanal mora biti email ili webhook");
        }
        Notifier.TestResult r;
        try {
            r = notifier.test(channel);
        } catch (Notifier.TestThrottled e) {
            return Response.status(429).type(MediaType.APPLICATION_JSON)
                    .header("Retry-After", Math.max(1, (e.retryAfter().toMillis() + 999) / 1000))
                    .entity(Map.of("code", THROTTLED, "error", "Probna obavijest najviše jednom u 10 sekundi"))
                    .build();
        } catch (NotifySecrets.Unavailable e) {
            return error(422, "NOTIFY_SECRETS_UNAVAILABLE", e.getMessage());
        }
        if (r == null) {
            return error(422, NOT_CONFIGURED, "Kanal " + channel + " nije postavljen");
        }
        audit.record(actor(), AUDIT_TEST, channel, r.ok() ? "uspjeh" : "neuspjeh (" + r.error() + ")", ip(http));
        return Response.ok(r).build();
    }

    /** Zadnjih 100 slanja (najnovija prva). */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/log")
    public List<NotifyState.LogRow> log() {
        return state.log();
    }

    private static boolean smtpEndpointChanged(MonitoringConfig.Email old, MonitoringConfig.Email next) {
        return old == null || !NotifyGuard.allowed(old.host(), List.of(next.host())) || old.port() != next.port()
                || !Objects.equals(old.security(), next.security())
                || !Objects.equals(old.user(), next.user());
    }

    /** Što je spremljeno, bez vrijednosti tajni. */
    private static String auditDetail(MonitoringConfig c, NotifySecrets.Values merged, NotifySecrets.Update u,
            NotifySecrets.Values before) {
        List<String> changed = new ArrayList<>();
        if (u.smtpPassword() != null && !Objects.equals(before.smtpPassword(), merged.smtpPassword())) {
            changed.add(merged.smtpPassword() == null ? "SMTP lozinka obrisana" : "nova SMTP lozinka");
        }
        if (u.webhookUrl() != null && !Objects.equals(before.webhookUrl(), merged.webhookUrl())) {
            changed.add(merged.webhookUrl() == null ? "URL webhooka obrisan" : "novi URL webhooka");
        }
        if (u.webhookSecret() != null && !Objects.equals(before.webhookSecret(), merged.webhookSecret())) {
            changed.add(merged.webhookSecret() == null ? "tajna webhooka obrisana" : "nova tajna webhooka");
        }
        MonitoringConfig.Notify n = c.notifications();
        return "obavijesti " + n.minSeverity() + ", e-pošta " + (n.email() != null ? "da" : "ne") + ", webhook "
                + (merged.webhookUrl() != null ? "da" : "ne") + (changed.isEmpty() ? "" : "; " + String.join(", ",
                        changed));
    }

    private static String webhookHost(String url) {
        if (url == null) return null;
        try {
            return WebhookChannel.parse(url).host();
        } catch (ValidationException e) {
            return null;
        }
    }

    private String actor() {
        Principal p = access.principal();
        return p == null ? null : p.username();
    }

    private String ip(HttpServerRequest http) {
        return proxy.clientIp(http);
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    private static Response error(int status, String code, String message) {
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .entity(Map.of("code", code, "error", message)).build();
    }
}
