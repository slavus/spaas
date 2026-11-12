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

    /**
     * @param head HEAD repoa (šalje se natrag kao {@code expectedHead})
     * @param error {@code monitoring.yml} nije ispravan (prikazane su zadane vrijednosti)
     * @param overrides nadjačanja po nodeu kako su zapisana (null polje prati globalni prag); {@code config.nodes} su
     *     ista nadjačanja spojena s globalnima
     */
    public record View(String head, MonitoringConfig config, String error, SecretsView secrets,
            Map<String, MonitoringYaml.NodeOverride> overrides) {}

    /**
     * Tajne: null = zadrži, {@code ""} = obriši, inače nova vrijednost. {@code overrides} (kad je zadan) su nadjačanja
     * po nodeu s null poljima koja prate globalni prag; inače se nadjačanja čitaju iz {@code config.nodes}.
     */
    public record PutRequest(MonitoringConfig config, String smtpPassword, String webhookUrl, String webhookSecret,
            String expectedHead, Map<String, MonitoringYaml.NodeOverride> overrides) {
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

    /** Loopback za host iz {@code allowHosts}: samo testovi. */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.notify.allow-loopback",
            defaultValue = "false")
    boolean allowLoopback;

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    public View get() {
        String head = git.head();
        Notifier.Settings s = Notifier.settings(git);
        SecretsView sv;
        try {
            NotifySecrets.Values v = secrets.read();
            sv = new SecretsView(v.smtpPassword() != null, v.webhookUrl() != null, webhookHost(v.webhookUrl()),
                    v.webhookSecret() != null, null);
        } catch (NotifySecrets.Unavailable e) {
            sv = new SecretsView(false, false, null, false, e.getMessage());
        }
        return new View(head, s.config(), s.configError(), sv,
                s.configError() == null ? MonitoringYaml.overrides(git.read(RepoPaths.monitoringYml())) : Map.of());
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
            next = MonitoringYaml.parse(yamlOf(req, req.config()));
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
        Optional<byte[]> cipherBefore = git.read(RepoPaths.notifySecret());
        NotifySecrets.Values before;
        try {
            before = secrets.read();
        } catch (NotifySecrets.Unavailable e) {
            // notify.age se ne može dešifrirati (npr. šifriran za drugi ključ): oporavak je samo upis svih tajni
            if (req.smtpPassword() == null || req.webhookUrl() == null || req.webhookSecret() == null) {
                throw invalid("NOTIFY_SECRETS_UNAVAILABLE", e.getMessage()
                        + "; upiši ponovno sve tri tajne (SMTP lozinku, URL i tajnu webhooka) ili ih obriši");
            }
            before = null;
        }
        NotifySecrets.Values merged = NotifySecrets.merge(before == null ? NotifySecrets.Values.NONE : before,
                update);
        MonitoringConfig.Notify n = next.notifications();
        MonitoringConfig.Notify oldNotify = cur.configError() == null ? cur.config().notifications() : null;
        MonitoringConfig.Email oldEmail = oldNotify == null ? null : oldNotify.email();
        boolean allowChanged = oldNotify == null || !oldNotify.allowHosts().equals(n.allowHosts());
        if (n.email() != null && req.smtpPassword() == null && before != null && before.smtpPassword() != null
                && smtpEndpointChanged(oldEmail, n.email())) {
            // spremljena lozinka ne ide automatski na drugi poslužitelj: tko mijenja SMTP, upisuje i lozinku
            throw invalid(PASSWORD_REQUIRED, "Promijenjen je SMTP poslužitelj: upiši SMTP lozinku ponovno");
        }
        // provjera odredišta (DNS) izvan RepoLocka, samo za promijenjeno odredište ili allowHosts (Notifier ga
        // ionako provjerava prije svakog slanja)
        if (n.email() != null && (allowChanged || smtpEndpointChanged(oldEmail, n.email()))) {
            EmailChannel.check(n.email(), n.allowHosts(), cur.wgSubnet(), resolver, allowLoopback);
        }
        if (merged.webhookUrl() != null && (allowChanged || before == null
                || !merged.webhookUrl().equals(before.webhookUrl()))) {
            WebhookChannel.Target t = WebhookChannel.parse(merged.webhookUrl());
            NotifyGuard.check(t.host(), t.port(), t.scheme(), n.allowHosts(), cur.wgSubnet(), resolver,
                    allowLoopback);
        }
        byte[] yaml = yamlOf(req, next);
        String author = actor();
        NotifySecrets.Values known = before;
        String commit = RepoLock.run(() -> {
            net.slavus.spaas.repo.SyncResult sync = git.fetchAndFastForward();
            if (sync.diverged()) {
                // lokalni commit koji remote nema (push pukao nakon commita) blokirao bi svako spremanje
                net.slavus.spaas.repo.SyncResult reset = git.resetToRemote();
                LOG.warnf("Lokalna grana se razišla s remoteom; odbačen lokalni commit %s, grana vraćena na %s",
                        reset.oldHead(), reset.newHead());
            }
            String head = git.head();
            if (req.expectedHead() != null && !req.expectedHead().equals(head)) {
                throw new ConflictException(head);
            }
            Optional<byte[]> cipherLocked = git.read(RepoPaths.notifySecret());
            if (!sameBytes(cipherBefore, cipherLocked)) {
                // tajne su se promijenile nakon provjere odredišta: provjera bi vrijedila za stari URL
                throw new ConflictException(head);
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            Set<String> deletes = new java.util.HashSet<>();
            Optional<byte[]> old = git.read(RepoPaths.monitoringYml());
            if (old.isEmpty() || !java.util.Arrays.equals(old.get(), yaml)) {
                writes.put(RepoPaths.monitoringYml(), yaml);
            }
            if (update.any() && (known == null || !merged.equals(known))) {
                Optional<byte[]> cipher = secrets.encrypt(merged, Recipients.read(git));
                if (cipher.isPresent()) {
                    writes.put(RepoPaths.notifySecret(), cipher.get());
                } else if (cipherLocked.isPresent()) {
                    deletes.add(RepoPaths.notifySecret());
                }
            }
            if (writes.isEmpty() && deletes.isEmpty()) return head;
            return CommitPush.run(CommitSource.GUI, git, head, writes, deletes, COMMIT_MESSAGE, author);
        });
        audit.record(author, AUDIT_SETTINGS, null, auditDetail(oldNotify, next, merged, update, before), ip(http));
        notifier.settingsChanged(changedChannels(oldNotify, n, before, merged));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commit", commit);
        return out;
    }

    /**
     * Probna poruka ({@code event: test}) kanalu {@code email} ili {@code webhook}: najviše jedna u 10 s po kanalu (429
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

    /** Zapis: s nadjačanjima iz zahtjeva (null polja prate globalno) ili, bez njih, iz {@code config.nodes}. */
    private static byte[] yamlOf(PutRequest req, MonitoringConfig c) {
        return req.overrides() == null ? MonitoringYaml.write(c) : MonitoringYaml.write(c, req.overrides());
    }

    private static boolean smtpEndpointChanged(MonitoringConfig.Email old, MonitoringConfig.Email next) {
        return old == null || !NotifyGuard.allowed(old.host(), List.of(next.host())) || old.port() != next.port()
                || !Objects.equals(old.security(), next.security())
                || !Objects.equals(old.user(), next.user());
    }

    /** Što je spremljeno, bez vrijednosti tajni; promjena allowHosts i SMTP bez TLS-a se navode. */
    static String auditDetail(MonitoringConfig.Notify old, MonitoringConfig c, NotifySecrets.Values merged,
            NotifySecrets.Update u, NotifySecrets.Values before) {
        NotifySecrets.Values b = before == null ? NotifySecrets.Values.NONE : before;
        List<String> changed = new ArrayList<>();
        if (u.smtpPassword() != null && (before == null || !Objects.equals(b.smtpPassword(), merged.smtpPassword()))) {
            changed.add(merged.smtpPassword() == null ? "SMTP lozinka obrisana" : "nova SMTP lozinka");
        }
        if (u.webhookUrl() != null && (before == null || !Objects.equals(b.webhookUrl(), merged.webhookUrl()))) {
            changed.add(merged.webhookUrl() == null ? "URL webhooka obrisan" : "novi URL webhooka");
        }
        if (u.webhookSecret() != null && (before == null
                || !Objects.equals(b.webhookSecret(), merged.webhookSecret()))) {
            changed.add(merged.webhookSecret() == null ? "tajna webhooka obrisana" : "nova tajna webhooka");
        }
        MonitoringConfig.Notify n = c.notifications();
        if (old == null || !old.allowHosts().equals(n.allowHosts())) {
            changed.add("allowHosts: " + (n.allowHosts().isEmpty() ? "-" : String.join(", ", n.allowHosts())));
        }
        if (n.email() != null && "none".equals(n.email().security())) {
            changed.add("SMTP bez TLS-a (security: none) na " + n.email().host());
        }
        return "obavijesti " + n.minSeverity() + ", e-pošta " + (n.email() != null ? "da" : "ne") + ", webhook "
                + (merged.webhookUrl() != null ? "da" : "ne") + (changed.isEmpty() ? "" : "; " + String.join(", ",
                        changed));
    }

    /** Kanali kojima su se promijenili odredište, tajna ili allowHosts (samo njima se briše odgoda i greška). */
    static Set<String> changedChannels(MonitoringConfig.Notify old, MonitoringConfig.Notify n,
            NotifySecrets.Values before, NotifySecrets.Values merged) {
        boolean all = old == null || before == null || !old.allowHosts().equals(n.allowHosts());
        Set<String> out = new java.util.TreeSet<>();
        if (all || !Objects.equals(old.email(), n.email())
                || !Objects.equals(before.smtpPassword(), merged.smtpPassword())) {
            out.add(EmailChannel.NAME);
        }
        if (all || !Objects.equals(old.webhook(), n.webhook())
                || !Objects.equals(before.webhookUrl(), merged.webhookUrl())
                || !Objects.equals(before.webhookSecret(), merged.webhookSecret())) {
            out.add(WebhookChannel.NAME);
        }
        return out;
    }

    private static boolean sameBytes(Optional<byte[]> a, Optional<byte[]> b) {
        return a.isPresent() == b.isPresent() && (a.isEmpty() || java.util.Arrays.equals(a.get(), b.get()));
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
