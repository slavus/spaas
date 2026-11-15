package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.slavus.spaas.api.dto.ContainerInfo;
import net.slavus.spaas.api.dto.SaveRequest;
import net.slavus.spaas.api.dto.SaveResponse;
import net.slavus.spaas.api.dto.ServiceDetail;
import net.slavus.spaas.api.dto.ServiceSummary;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupStatusService;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.deploy.ContainerStatusCache;
import net.slavus.spaas.deploy.ServiceActions;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeResult;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.InitialCredentials;
import net.slavus.spaas.change.ServiceCreation;
import net.slavus.spaas.change.ServiceRemoval;
import net.slavus.spaas.change.ServiceSettings;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.drift.Drift;
import net.slavus.spaas.drift.DriftService;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.EnvHistory;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.sync.RepoWatcher;
import net.slavus.spaas.upgrade.UpgradeCheckService;
import net.slavus.spaas.rbac.Access;
import net.slavus.spaas.rbac.AnyUser;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.rbac.Role;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.rbac.ServiceRef;

import static net.slavus.spaas.rbac.Perm.NODE_MANAGE;
import static net.slavus.spaas.rbac.Perm.SVC_CONTROL;
import static net.slavus.spaas.rbac.Perm.SVC_CREATE;
import static net.slavus.spaas.rbac.Perm.SVC_DELETE;
import static net.slavus.spaas.rbac.Perm.SVC_DEPLOY;
import static net.slavus.spaas.rbac.Perm.SVC_ENV;
import static net.slavus.spaas.rbac.Perm.SVC_LOGS;
import static net.slavus.spaas.rbac.Perm.SVC_VIEW;
import static net.slavus.spaas.rbac.Requires.Target.ANY_SERVICE;
import static net.slavus.spaas.rbac.Requires.Target.CLUSTER;
import static net.slavus.spaas.rbac.Requires.Target.SERVICE;

@jakarta.ws.rs.Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class ServiceResource {

    private static final String BACKUP_LABEL = "spaas.backup";
    /** izvor bind mounta {@code ./_data/<dir>[/...]:...}; prva razina je direktorij u stablu */
    private static final Pattern DATA_MOUNT = Pattern.compile("^\\./_data/([^/:]+)");
    /** koliko se zadnjih commitova .env.age čita za stupac „Promijenjeno“ */
    static final int ENV_HISTORY_DEPTH = 200;

    /** povijest .env-a s pamćenjem po HEAD-u; zajednička za sve instance resursa (git i ključ su isti) */
    private static EnvHistory envHistory;

    @Inject
    GitStore git;

    @Inject
    net.slavus.spaas.logs.LogStreams logStreams;

    @Inject
    ChangeService changes;

    @Inject
    ServiceSettings settings;

    @Inject
    ServiceCreation creation;

    @Inject
    InitialCredentials initialCredentials;

    @Inject
    ApplyState applyState;

    @Inject
    ServiceRemoval removal;

    @Inject
    DriftService drift;

    @Inject
    RepoWatcher watcher;

    @Inject
    ApplyStatus applyStatus;

    @Inject
    ServiceActions actions;

    @Inject
    ContainerStatusCache containerStatus;

    @Inject
    Audit audit;

    @Inject
    BackupStatusService backupStatus;

    @Inject
    UpgradeCheckService upgradeChecks;

    @Inject
    net.slavus.spaas.change.ServiceBusy busy;

    @Inject
    net.slavus.spaas.upgrade.UpgradeService upgrades;

    @Inject
    net.slavus.spaas.upgrade.UpgradeRuns upgradeRuns;

    @Inject
    net.slavus.spaas.jobs.JobService jobs;

    @Inject
    net.slavus.spaas.change.ServiceMove move;

    @Inject
    net.slavus.spaas.change.MoveRuns moveRuns;

    @Inject
    AgeIdentity ageIdentity;

    /** Pažnja klastera (breakglass, LDAP, ključevi korisnika, rotacija ključa) i pažnja servisa. */
    @Inject
    net.slavus.spaas.attention.AttentionFeed attentionFeed;

    @Inject
    net.slavus.spaas.attention.ServiceAttention serviceAttention;

    @Inject
    Access access;

    @Inject
    net.slavus.spaas.auth.ProxySecret proxy;

    @Inject
    RbacState rbac;

    @Inject
    net.slavus.spaas.system.SpaasVersion version;

    @AnyUser
    @GET
    @jakarta.ws.rs.Path("/head")
    public Map<String, String> head() {
        return Map.of("head", String.valueOf(git.head()));
    }

    /** Pravo na klasteru; neispravan rbac.yml znači bez prava (stanje se i dalje vraća). */
    private boolean canCluster(Perm p) {
        try {
            return access.canCluster(p);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Pravo na barem jednom servisu ili opsegu; neispravan rbac.yml znači bez prava. */
    private boolean canAnyService(Perm p) {
        try {
            return access.grants().canAnyService(p);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Stanje za zaglavlje GUI-ja. Greške repoa i drifta te nodeovi samo uz {@code node.view} na klasteru, pažnja
     * klastera samo uz {@code users.manage}, vrijeme zadnjeg uspješnog dohvata repoa ({@code syncedAt}) uz
     * {@code node.view} ili {@code svc.view} na bilo čemu; mreža, runtime i verzija svima. U načinu „prikaži kao“
     * po pravima gledanog korisnika.
     */
    @AnyUser
    @GET
    @jakarta.ws.rs.Path("/status")
    public Map<String, Object> status() {
        boolean nodeView = canCluster(Perm.NODE_VIEW);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("head", git.head());
        out.put("repoError", nodeView ? watcher.lastError() : null);
        out.put("driftError", nodeView ? drift.lastError() : null);
        // pažnja klastera (početna lozinka, upotreba i napadi na breakglass, LDAP sinkronizacija): samo za one koji upravljaju korisnicima
        out.put("clusterAttention", canCluster(Perm.USERS_MANAGE) ? attentionFeed.clusterAttention() : List.of());
        // „sync prije …“ u zaglavlju: uz node.view ili svc.view na bilo čemu
        out.put("syncedAt", nodeView || canAnyService(Perm.SVC_VIEW)
                ? watcher.lastSyncAt().map(Object::toString).orElse(null) : null);
        out.put("runtime", "docker");
        out.put("version", version.current());
        // za zaglavlje GUI-ja i čarobnjak novog servisa; nedostupan repo ne smije srušiti stanje
        try {
            ClusterState state = ClusterState.load(git);
            out.put("cluster", state.cluster().name());
            out.put("baseDomain", state.cluster().baseDomain());
            out.put("nodes", nodeView ? state.nodes().keySet().stream().sorted().toList() : List.of());
            // smještaj novog servisa: gateway se nudi samo uz allowServicesOnEdge
            out.put("edgeNode", nodeView ? state.cluster().edgeNode() : null);
            // novi naziv (gateway) uz stari ključ edgeNode, koji ostaje zbog kompatibilnosti API-ja
            out.put("gatewayNode", nodeView ? state.cluster().edgeNode() : null);
            out.put("basePath", nodeView ? state.cluster().basePath() : null);
            out.put("gatewayNetwork", nodeView ? state.cluster().gatewayNetworkName() : null);
            out.put("allowServicesOnEdge", state.cluster().allowServicesOnEdge());
            out.put("network", state.cluster().network().yamlValue());
        } catch (RuntimeException e) {
            out.put("cluster", null);
            out.put("baseDomain", null);
            out.put("nodes", List.of());
            out.put("edgeNode", null);
            out.put("gatewayNode", null);
            out.put("basePath", null);
            out.put("gatewayNetwork", null);
            out.put("allowServicesOnEdge", false);
            out.put("network", null);
        }
        return out;
    }

    @AnyUser
    @GET
    @jakarta.ws.rs.Path("/services")
    public List<ServiceSummary> list(@QueryParam("team") String team) {
        ClusterState state = ClusterState.load(git);
        Set<String> drifted = drift.list().stream().map(Drift::service).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Set<String> pending = watcher.pendingServices();
        Set<String> commitOnly = applyState.commitOnlyServices();
        // samo iz predmemorije tagova; popis nikad ne čeka na registry
        Map<String, UpgradeCheckService.UpgradeHint> upgradeHints = upgradeChecks.hints(state);
        List<ServiceSummary> out = new ArrayList<>();
        state.services().forEach((name, spec) -> {
            if (!access.canView(name)) {
                return;
            }
            Map<String, String> labels = spec.labels() == null ? Map.of() : spec.labels();
            if (team != null && !team.isBlank() && !team.strip().equals(labels.get(ServiceCreation.TEAM_LABEL))) {
                return;
            }
            // „Samo commitaj“: razlika prema nodeu je namjerna, pa ima prednost pred driftom
            String s = commitOnly.contains(name) ? "not-applied"
                    : drifted.contains(name) ? "drift"
                    : applyStatus.failed(name) || pending.contains(name) ? "apply-failed" : "ok";
            BackupStatusService.BackupState backup = spec.isManaged() ? backupStatus.state(name)
                    : new BackupStatusService.BackupState("none", null);
            out.add(new ServiceSummary(name, spec.node(), spec.domain(), s, containers(state.compose(name)),
                    serviceAttention.issues(name, spec),
                    spec.expose() == null ? null : spec.expose().container(),
                    spec.adoption() == null ? "managed" : spec.adoption().state().yamlValue(),
                    spec.backup() == null ? null : spec.backup().mode(), backup.state(), backup.percent(),
                    containerStatus.running(name), upgradeHints.get(name), busy.reason(name).orElse(null), labels));
        });
        return out;
    }

    @Requires(value = SVC_VIEW, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}")
    public ServiceDetail get(@PathParam("name") String name) {
        ServiceName.validate(name);
        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = state.services().get(name);
        if (spec == null) {
            throw new NotFoundException();
        }
        byte[] compose = state.compose(name);
        EnvFile envFile = state.env(name, new net.slavus.spaas.secrets.KeyringAgeCrypto(ageIdentity), ageIdentity.current());
        // bez prava čitanja tajni u komentarima se maskiraju i doslovne vrijednosti tajni
        boolean maskValues = !access.grants().can(Perm.SVC_SECRETS, access.ref(name));
        List<EnvEntry> env = envFile.entries().stream()
                .map(e -> new EnvEntry(e.key(), e.secret() ? null : e.value(), e.secret(),
                        EnvFile.maskComment(e.comment(), envFile, maskValues)))
                .toList();
        Map<String, String> sources = new java.util.LinkedHashMap<>();
        if (spec.adoption() != null && spec.adoption().composeFiles() != null) {
            for (String f : spec.adoption().composeFiles()) {
                byte[] b = state.adoptedFile(name, f);
                if (state.adoptedSourceEncrypted(name, f)) {
                    // tajne se ne vraćaju kroz API, kao ni vrijednosti tajni iz .env-a
                    sources.put(f, "# Datoteka sadrži doslovne tajne i u gitu je šifrirana (source/" + f
                            + ".age); sadržaj se ne prikazuje.\n");
                } else if (b != null) {
                    sources.put(f, new String(b, StandardCharsets.UTF_8));
                }
            }
        }
        boolean managed = spec.isManaged();
        return new ServiceDetail(spec, compose == null ? "" : new String(compose, StandardCharsets.UTF_8), env,
                git.head(), sources, managed ? snippet(state, spec) : null,
                managed ? diskTree(compose) : List.of(), managed ? backupStatus.lastBackup(name) : null,
                drift.find(Drift.SERVICE, name)
                        .map(d -> new ServiceDetail.DriftInfo(d.diff(), d.files(), d.acceptBlocked())).orElse(null),
                state.appYml(name) == null ? null : new String(state.appYml(name), StandardCharsets.UTF_8),
                EnvFile.maskComment(envFile.footer(), envFile, maskValues), applyState.commitOnly(name).orElse(null),
                busy.reason(name).orElse(null), upgrades.activeJob(name).flatMap(jobs::get)
                        .map(j -> new ServiceDetail.ActiveJob(j.id(), j.title())).orElse(null),
                upgradeRuns.last(name).map(l -> new ServiceDetail.LastUpgrade(l.job(), l.state())).orElse(null));
    }

    /**
     * Kartica .env, stupac „Promijenjeno“: {@code {KLJUČ: {time, author}}} zadnje promjene vrijednosti, iz povijesti
     * gita (dešifrira se na kontroleru). Nikad vrijednosti ni njihovi sažeci; ključ bez promjene u zadnjih
     * {@value #ENV_HISTORY_DEPTH} commitova .env.age nema unos.
     */
    @Requires(value = SVC_VIEW, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/env-history")
    public Map<String, EnvHistory.KeyChange> envHistory(@PathParam("name") String name) {
        ServiceName.validate(name);
        if (!ClusterState.load(git).services().containsKey(name)) {
            throw new NotFoundException();
        }
        return envHistory().forService(name);
    }

    private EnvHistory envHistory() {
        synchronized (ServiceResource.class) {
            if (envHistory == null) {
                JaggedAgeCrypto crypto = new JaggedAgeCrypto();
                // povijest gita: stari commitovi mogu biti šifrirani umirovljenim ključem
                envHistory = new EnvHistory(git, cipher -> crypto.decryptAny(cipher, ageIdentity.all()),
                        ENV_HISTORY_DEPTH);
            }
            return envHistory;
        }
    }

    /**
     * Dio Caddyfilea servisa: HTTP ruta i L4 slušatelji (u globalnom bloku {@code layer4}); null kad servis nema
     * nijedno.
     */
    private static String snippet(net.slavus.spaas.change.ClusterState state, ServiceSpec spec) {
        String http = CaddyfileRenderer.snippet(state.cluster(), spec, state.nodes());
        String l4 = CaddyfileRenderer.l4Snippet(state.cluster(), spec, state.nodes());
        if (l4 == null) return http;
        String block = "# globalni blok, layer4 { … }\n" + l4;
        return http == null ? block : http + "\n" + block;
    }

    /** Putanje u direktoriju servisa: datoteke u gitu i podaci ({@code _data/<dir>}) iz bind mountova composea. */
    private static List<String> diskTree(byte[] compose) {
        List<String> out = new ArrayList<>(List.of("compose.yml", "app.yml", ".env"));
        if (compose == null) {
            return out;
        }
        try {
            ComposeFile f = ComposeFile.parse(compose);
            for (String c : f.containers()) {
                for (String v : f.volumes(c)) {
                    Matcher m = DATA_MOUNT.matcher(v);
                    if (m.find() && !out.contains("_data/" + m.group(1))) {
                        out.add("_data/" + m.group(1));
                    }
                }
            }
        } catch (RuntimeException e) {
            // neispravan compose: stablo ostaje samo s datotekama servisa
        }
        return out;
    }

    /** Spremanje servisa: provjere po poljima ({@link #checkSaveFields}); dovoljno je {@code svc.deploy} ili .env. */
    @Requires(value = {SVC_DEPLOY, SVC_ENV}, scope = SERVICE)
    @PUT
    @jakarta.ws.rs.Path("/services/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public SaveResponse save(@PathParam("name") String name, SaveRequest req, @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        if (req == null || req.spec() == null || req.compose() == null) {
            throw new IllegalArgumentException("Nedostaje spec ili compose");
        }
        if (req.create()) {
            // jedan put stvaranja: čarobnjak (lozinke, posao nakon instalacije, provjere predloška)
            throw new ValidationException(List.of(new Violation("USE_POST_SERVICES", null, "Novi servis se stvara"
                    + " kroz POST /api/services; PUT /api/services/{ime} s create:true nije podržan.")));
        }
        checkSaveFields(name, req);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        ChangeResult r = changes.save(new ChangeRequest(name, req.compose().getBytes(StandardCharsets.UTF_8),
                req.spec(), req.env(), req.message(), req.apply(), req.expectedHead(), author, false, false,
                req.envFooter()));
        if (req.apply()) {
            applyStatus.record(name, r.applied());
        }
        return SaveResponse.of(r);
    }

    static final String SECRET_FLAG_NEEDS_SECRETS = "SECRET_FLAG_NEEDS_SECRETS";
    static final String TEAM_CHANGE_FORBIDDEN = "TEAM_CHANGE_FORBIDDEN";
    static final String LABEL_CHANGE_FORBIDDEN = "LABEL_CHANGE_FORBIDDEN";
    static final String ADMINS_CHANGE_FORBIDDEN = "ADMINS_CHANGE_FORBIDDEN";

    /**
     * Prava po poljima spremanja:
     * <ul>
     *   <li>compose ili {@code spec} (i primjena bez promjene .env-a): {@code svc.deploy}</li>
     *   <li>bilo kakva promjena .env-a (varijabla, vrijednost, komentar, footer): {@code svc.env}</li>
     *   <li>skidanje oznake tajne s postojeće tajne: {@code svc.secrets} (403 {@value #SECRET_FLAG_NEEDS_SECRETS})</li>
     *   <li>promjena oznaka (tim): {@code svc.access} na servisu i {@code svc.create} na servisu s novim oznakama</li>
     *   <li>promjena {@code admins} (daje ulogu owner): {@code svc.access} i sva prava uloge owner na servisu</li>
     * </ul>
     */
    private void checkSaveFields(String name, SaveRequest req) {
        ClusterState state = ClusterState.load(git);
        ServiceSpec existing = state.services().get(name);
        if (existing == null) {
            // jedan put stvaranja (čarobnjak, provjera prava po timu): PUT samo mijenja postojeći servis
            throw new ValidationException(List.of(new Violation("USE_POST_SERVICES", null, "Servis " + name
                    + " ne postoji; novi servis se stvara kroz POST /api/services.")));
        }
        if (!java.util.Objects.equals(req.spec().node(), existing.node())) {
            // premještanje ima vlastiti posao (podaci, zastoj) i pravo node.manage
            throw new ValidationException(List.of(new Violation("USE_MOVE", null, "Node servisa se ne mijenja"
                    + " spremanjem; servis se premješta kroz Premjesti (POST /api/services/" + name + "/move).")));
        }
        Grants g = access.grants();
        ServiceRef ref = access.ref(name);
        // L4 rute i hostPort su javni portovi edgea: kao vatrozid i mreža, pravo klastera
        if (!existing.l4Entries().equals(req.spec().l4Entries())
                || !java.util.Objects.equals(existing.hostPort(), req.spec().hostPort())) {
            access.requireCluster(Perm.CLUSTER_SETTINGS);
        }

        boolean envChanged = false;
        if (req.env() != null) {
            EnvFile oldEnv = state.env(name, new net.slavus.spaas.secrets.KeyringAgeCrypto(ageIdentity), ageIdentity.current());
            Set<String> oldSecrets = oldEnv.entries().stream().filter(EnvEntry::secret).map(EnvEntry::key)
                    .collect(Collectors.toSet());
            boolean unflags = req.env().stream()
                    .anyMatch(e -> e != null && !e.secret() && oldSecrets.contains(e.key()));
            if (unflags && !g.can(Perm.SVC_SECRETS, ref)) {
                throw access.deny(SECRET_FLAG_NEEDS_SECRETS, Perm.SVC_SECRETS,
                        "Skidanje oznake tajne traži pravo: " + Perm.SVC_SECRETS.label());
            }
            EnvFile merged = net.slavus.spaas.change.ChangeService.mergeEnv(oldEnv, req.env(), req.envFooter());
            envChanged = !java.util.Arrays.equals(merged.serialize(), oldEnv.serialize());
            // tajna koja u novom .env-u više ne bi bila tajna (obrisana varijabla s ručnom oznakom, skinuta oznaka):
            // zakomentirana stara vrijednost tada se više ne bi maskirala, pa i to traži svc.secrets
            boolean exposes = oldEnv.entries().stream().map(EnvEntry::key)
                    .anyMatch(k -> oldEnv.isSecret(k) && !merged.isSecret(k));
            if (exposes && !g.can(Perm.SVC_SECRETS, ref)) {
                throw access.deny(SECRET_FLAG_NEEDS_SECRETS, Perm.SVC_SECRETS,
                        "Brisanje tajne ili skidanje njene oznake traži pravo: " + Perm.SVC_SECRETS.label());
            }
        }
        byte[] oldCompose = state.compose(name);
        boolean composeChanged = oldCompose == null
                || !java.util.Arrays.equals(oldCompose, req.compose().getBytes(StandardCharsets.UTF_8));
        boolean specChanged = !normalized(existing).equals(normalized(req.spec()));
        if (envChanged) {
            access.require(SVC_ENV, ref);
        }
        if (composeChanged || specChanged || (req.apply() && !envChanged)) {
            access.require(SVC_DEPLOY, ref);
        }

        checkLabelChange(name, existing.labels(), req.spec().labels(), g, ref);

        Set<String> oldAdmins = existing.admins() == null ? Set.of() : Set.copyOf(existing.admins());
        Set<String> newAdmins = req.spec().admins() == null ? Set.of() : Set.copyOf(req.spec().admins());
        if (!oldAdmins.equals(newAdmins)) {
            Set<Perm> mine = g.on(ref);
            Set<Perm> owner = rbac.role(Role.OWNER).map(Role::perms).orElse(Set.of());
            if (!mine.contains(Perm.SVC_ACCESS) || !mine.containsAll(owner)) {
                throw access.deny(ADMINS_CHANGE_FORBIDDEN, Perm.SVC_ACCESS, "Promjena admins (uloga vlasnika"
                        + " servisa) traži pravo dodjele pristupa i sva prava vlasnika na servisu");
            }
        }
    }

    /**
     * Promjena oznaka (tim) servisa: {@code svc.access} na servisu, {@code svc.create} na servisu s novim oznakama
     * (samo iz opsega klastera ili oznake) i nove oznake ne smiju korisniku dati prava koja na servisu još nema. Isto
     * pravilo za {@code PUT /services/{n}} i karticu Postavke.
     */
    private void checkLabelChange(String name, Map<String, String> before, Map<String, String> after, Grants g,
            ServiceRef ref) {
        Map<String, String> oldLabels = before == null ? Map.of() : before;
        Map<String, String> newLabels = after == null ? Map.of() : after;
        if (!oldLabels.equals(newLabels)) {
            boolean team = !java.util.Objects.equals(oldLabels.get(ServiceCreation.TEAM_LABEL),
                    newLabels.get(ServiceCreation.TEAM_LABEL));
            String code = team ? TEAM_CHANGE_FORBIDDEN : LABEL_CHANGE_FORBIDDEN;
            ServiceRef next = new ServiceRef(name, newLabels);
            // svc.create na novim oznakama samo iz klastera ili opsega oznake (ne iz dodjele na ime servisa)
            Perm missing = !g.can(Perm.SVC_ACCESS, ref) ? Perm.SVC_ACCESS
                    : !g.canByClusterOrLabel(SVC_CREATE, next) ? SVC_CREATE : null;
            if (missing != null) {
                throw access.deny(code, missing, (team ? "Promjena tima" : "Promjena oznaka") + " traži pravo"
                        + " dodjele pristupa servisu i pravo kreiranja servisa s novim oznakama (nedostaje: "
                        + missing.label() + ")");
            }
            // nove oznake ne smiju korisniku dati prava koja na servisu još nema (svc.create na postojećem servisu
            // ne znači ništa, pa se ne broji)
            Set<Perm> gained = java.util.EnumSet.noneOf(Perm.class);
            gained.addAll(g.on(next));
            gained.removeAll(g.on(ref));
            gained.remove(SVC_CREATE);
            if (!gained.isEmpty()) {
                throw access.deny(code, gained.iterator().next(), (team ? "Promjena tima" : "Promjena oznaka")
                        + " bi ti dala nova prava na servisu: " + gained.stream().map(Perm::id)
                        .collect(Collectors.joining(", ")));
            }
        }
    }

    /** {@code spec} za usporedbu: null i prazne oznake, admini i L4 rute su isto. */
    private static ServiceSpec normalized(ServiceSpec s) {
        return new ServiceSpec(s.name(), s.node(), s.labels() == null ? Map.of() : s.labels(), s.domain(), s.expose(),
                s.hostPort(), s.backup(), s.admins() == null ? List.of() : s.admins(), s.adoption(),
                s.l4() == null || s.l4().isEmpty() ? null : s.l4());
    }

    /**
     * Korak Pregled čarobnjaka: {@code {template|compose, name, node, domain, expose}} →
     * {@code {compose, envKeys, caddyDiff, backupSteps, installSteps, warnings}}. Ništa se ne commita; tajne predloška
     * se ne vraćaju. {@code compose} je pregledani compose iz {@code /api/import}.
     */
    @Requires(value = SVC_CREATE, scope = ANY_SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services/preview")
    @Consumes(MediaType.APPLICATION_JSON)
    public ServiceCreation.Preview preview(ServiceCreation.Request req) {
        return creation.preview(req);
    }

    /**
     * Stvaranje servisa iz čarobnjaka (predložak ili compose): odgovor stiže nakon commita i primjene, s generiranim
     * lozinkama administratora i {@code jobId} posla koji zatim provjerava HTTPS, izvodi {@code postInstall} i prvi
     * backup. Lozinke se još jednom mogu preuzeti kroz {@code GET /services/{n}/initial-credentials}. 422
     * SERVICE_EXISTS, TEMPLATE_DRAFT (nacrt bez „koristi nacrt“) i ostala kršenja pravila; 409 kad se HEAD pomaknuo.
     */
    @Requires(value = SVC_CREATE, scope = ANY_SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services")
    @Consumes(MediaType.APPLICATION_JSON)
    public ServiceCreation.Created create(ServiceCreation.Request req, @Context ContainerRequestContext ctx) {
        if (req == null) {
            throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        }
        // svc.create mora pokrivati novi servis kroz klaster ili oznaku koju zahtjev postavlja (tim); dodjela na ime
        // servisa koji još ne postoji nije dovoljna
        if (!access.grants().canByClusterOrLabel(SVC_CREATE, new ServiceRef(req.name() == null ? ""
                : req.name().strip(), ServiceCreation.labels(req)))) {
            throw access.denied(SVC_CREATE);
        }
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        ServiceCreation.Created r = creation.create(req, author);
        if (req.apply()) {
            applyStatus.record(req.name().strip(), r.applied());
        } else {
            applyStatus.forget(req.name().strip());
        }
        return r;
    }

    /**
     * Početne lozinke novog servisa ako se odgovor na stvaranje izgubio: samo za korisnika koji je stvorio servis,
     * jednom i najviše 15 minuta nakon stvaranja; zatim 404.
     */
    @Requires(value = SVC_VIEW, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/initial-credentials")
    public Map<String, List<EnvEntry>> initialCredentials(@PathParam("name") String name,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        if (access.principal() != null && access.principal().viewAs() != null) {
            // GET, ali troši jednokratne lozinke i otkriva tajne: „prikaži kao“ je samo za gledanje
            throw access.deny(net.slavus.spaas.rbac.ForbiddenException.VIEW_AS_READ_ONLY, null,
                    "U načinu „prikaži kao“ početne lozinke nisu dostupne");
        }
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        List<EnvEntry> found = initialCredentials.take(name, author)
                .orElseThrow(() -> new NotFoundException("Početne lozinke servisa " + name
                        + " više nisu dostupne (preuzete, istekle ili restart kontrolera); nalaze se u .env.age"));
        audit.record(author, "početne lozinke preuzete", name);
        return Map.of("credentials", found);
    }

    /**
     * Kartica Postavke: domena, izloženi kontejner i limiti; mijenjaju se {@code app.yml} i limiti u composeu (komentari
     * ostaju), a spremanje je uvijek s primjenom. Neusklađen preuzeti servis: 422 {@code SERVICE_UNMANAGED}.
     * {@code domain} izostavljen (null) ostavlja domenu, prazan tekst je uklanja.
     */
    @Requires(value = SVC_DEPLOY, scope = SERVICE)
    @PUT
    @jakarta.ws.rs.Path("/services/{name}/settings")
    @Consumes(MediaType.APPLICATION_JSON)
    public SaveResponse saveSettings(@PathParam("name") String name, ServiceSettings.Request req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        if (req != null && req.l4() != null
                && ServiceSettings.changesL4(req, ClusterState.load(git).services().get(name))) {
            // L4 rute su javni portovi edgea: pravo klastera, kao i u PUT /services/{n}
            access.requireCluster(Perm.CLUSTER_SETTINGS);
        }
        if (req != null && req.team() != null) {
            // tim je opseg dodjela: isto pravilo kao promjena oznaka u PUT /services/{n}
            ServiceSpec existing = ClusterState.load(git).services().get(name);
            if (existing != null) {
                Map<String, String> next = ServiceSettings.labelsWithTeam(existing.labels(), req.team());
                checkLabelChange(name, existing.labels(), next, access.grants(), access.ref(name));
            }
        }
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        ChangeResult r = settings.save(name, req, author);
        applyStatus.record(name, r.applied());
        return SaveResponse.of(r);
    }

    /** Tijelo „prikaži tajnu“: ključ tajne u .env-u servisa. */
    public record RevealRequest(String key) {}

    static final String REVEAL_ACTION = "prikazao tajnu";
    static final String SECRET_NOT_FOUND = "SECRET_NOT_FOUND";
    static final String REVEAL_RATE_LIMITED = "REVEAL_RATE_LIMITED";
    /** Najviše 20 prikaza tajni po korisniku u 10 minuta (svi servisi zajedno). */
    static final RevealLimiter REVEALS = new RevealLimiter(20, java.time.Duration.ofMinutes(10));

    /**
     * Ponovno pokreće naredbe predloška nakon instalacije ({@code postInstall}) za servis čija HTTPS ruta čeka
     * njihov uspjeh; uspjeh uključuje rutu. Vraća id posla; 422 POST_INSTALL_NOT_PENDING kad nijedna ruta servisa ne čeka postInstall (ili je domena
     * već postavljena), 422 POST_INSTALL_RUNNING dok postInstall servisa već radi.
     */
    @Requires(value = SVC_DEPLOY, scope = SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/post-install")
    public Map<String, String> rerunPostInstall(@PathParam("name") String name,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", creation.rerunPostInstall(name, author));
    }

    /**
     * „Prikaži“ tajnu .env-a ({@code svc.secrets}): jedina iznimka od pravila da API ne vraća vrijednosti tajni.
     * Ključ koji nije tajna ili ne postoji daje 404 {@value #SECRET_NOT_FOUND}; u načinu „prikaži kao“ 403
     * {@code VIEW_AS_READ_ONLY}; prečesto 429 {@value #REVEAL_RATE_LIMITED}. Svaki prikaz je u auditu (tko, servis,
     * ključ; nikad vrijednost), a odgovor se ne sprema u predmemoriju preglednika ni posrednika.
     */
    @Requires(value = Perm.SVC_SECRETS, scope = SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/env/reveal")
    @Consumes(MediaType.APPLICATION_JSON)
    public jakarta.ws.rs.core.Response revealEnv(@PathParam("name") String name, RevealRequest req,
            @Context io.vertx.core.http.HttpServerRequest http) {
        ServiceName.validate(name);
        net.slavus.spaas.auth.Principal p = access.principal();
        if (p == null || p.viewAs() != null) {
            // filtar to već odbija (POST); ovdje još jednom, jer otkriva tajnu
            throw access.deny(net.slavus.spaas.rbac.ForbiddenException.VIEW_AS_READ_ONLY, null,
                    "U načinu „prikaži kao“ tajne se ne prikazuju");
        }
        java.util.Optional<java.time.Duration> wait = REVEALS.tryAcquire(p.username(), System.nanoTime());
        if (wait.isPresent()) {
            return jakarta.ws.rs.core.Response.status(429).type(MediaType.APPLICATION_JSON)
                    .header("Retry-After", Math.max(1, (wait.get().toMillis() + 999) / 1000))
                    .entity(Map.of("code", REVEAL_RATE_LIMITED, "error",
                            "Previše prikaza tajni; pokušaj ponovno za nekoliko minuta"))
                    .build();
        }
        ClusterState state = ClusterState.load(git);
        if (!state.services().containsKey(name)) {
            throw new NotFoundException();
        }
        String key = req == null ? null : req.key();
        EnvFile env = state.env(name, new net.slavus.spaas.secrets.KeyringAgeCrypto(ageIdentity), ageIdentity.current());
        EnvEntry entry = key == null ? null : env.entries().stream()
                .filter(e -> e.secret() && e.key().equals(key)).findFirst().orElse(null);
        if (entry == null) {
            return jakarta.ws.rs.core.Response.status(404).type(MediaType.APPLICATION_JSON)
                    .header("Cache-Control", "no-store")
                    .entity(Map.of("code", SECRET_NOT_FOUND, "error", "Tajna s tim ključem ne postoji u .env-u"))
                    .build();
        }
        audit.record(p.username(), REVEAL_ACTION, name + "/.env, ključ " + entry.key(), null, proxy.clientIp(http));
        return jakarta.ws.rs.core.Response.ok(Map.of("value", entry.value() == null ? "" : entry.value()))
                .type(MediaType.APPLICATION_JSON)
                .header("Cache-Control", "no-store, max-age=0")
                .header("Pragma", "no-cache")
                .build();
    }

    /**
     * Klizni prozor po korisniku za „prikaži tajnu“: najviše {@code limit} prikaza u {@code window}; inače koliko još
     * treba čekati. Pamti najviše {@value #MAX_USERS} korisnika (stariji zapisi se brišu).
     */
    static final class RevealLimiter {
        static final int MAX_USERS = 10_000;
        private final int limit;
        private final long windowNanos;
        private final java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<Long>> seen =
                new java.util.concurrent.ConcurrentHashMap<>();

        RevealLimiter(int limit, java.time.Duration window) {
            this.limit = limit;
            this.windowNanos = window.toNanos();
        }

        java.util.Optional<java.time.Duration> tryAcquire(String user, long now) {
            if (seen.size() >= MAX_USERS) {
                seen.entrySet().removeIf(e -> {
                    synchronized (e.getValue()) {
                        return e.getValue().isEmpty() || now - e.getValue().peekLast() >= windowNanos;
                    }
                });
            }
            java.util.ArrayDeque<Long> q = seen.computeIfAbsent(String.valueOf(user), k -> new java.util.ArrayDeque<>());
            synchronized (q) {
                while (!q.isEmpty() && now - q.peekFirst() >= windowNanos) {
                    q.pollFirst();
                }
                if (q.size() >= limit) {
                    return java.util.Optional.of(java.time.Duration.ofNanos(windowNanos - (now - q.peekFirst())));
                }
                q.addLast(now);
                return java.util.Optional.empty();
            }
        }
    }

    /** Potvrda brisanja: točno ime servisa. */
    public record DeleteRequest(String confirmName) {}

    /**
     * Brisanje usklađenog servisa kao posao ({@link ServiceRemoval}): završni backup (čuva se 30 dana), {@code down}
     * bez {@code -v}, commit bez {@code services/<n>/} i rute, Caddy reload, {@code _data} premješten u
     * {@code /backups/<n>/}. 200 {@code {jobId}}; 422 CONFIRM_MISMATCH ili SERVICE_UNMANAGED, 409 dok je servis ili
     * node zauzet.
     */
    @Requires(value = SVC_DELETE, scope = SERVICE)
    @DELETE
    @jakarta.ws.rs.Path("/services/{name}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> delete(@PathParam("name") String name, DeleteRequest req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", removal.delete(name, req == null ? null : req.confirmName(), author));
    }

    /** Tijelo premještanja: ciljni node i ime servisa kao potvrda. */
    public record MoveRequest(String node, String confirmName) {}

    /**
     * Pregled premještanja: veličina podataka, procjena zastoja, ostali nodeovi sa slobodnim RAM-om. Kao i samo
     * premještanje traži {@code node.manage} na klasteru (popis nodeova), uz vidljivost servisa.
     */
    @Requires(value = NODE_MANAGE, scope = CLUSTER)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/move")
    public net.slavus.spaas.change.ServiceMove.MoveOptions moveOptions(@PathParam("name") String name) {
        access.require(SVC_VIEW, name);
        return move.options(name);
    }

    /**
     * Premještanje na drugi node kao posao: 200 {@code {jobId}}; 422 SERVICE_UNMANAGED, MOVE_SAME_NODE,
     * MOVE_NEEDS_OFFSITE, DATA_DIR_NOT_EMPTY, CONFIRM_MISMATCH, SERVICE_NOT_IN_SYNC ili pravila ciljnog noda; 409 dok
     * je servis ili jedan od nodeova zauzet.
     */
    @Requires(value = NODE_MANAGE, scope = CLUSTER)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/move")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> move(@PathParam("name") String name, MoveRequest req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        MoveRequest r = req == null ? new MoveRequest(null, null) : req;
        return Map.of("jobId", move.start(name, r.node(), r.confirmName(), author));
    }

    /**
     * Administrator potvrđuje (upisom imena) da je premještanje koje čeka razrješenje (nepoznato stanje commita,
     * usklađivanje, cilj koji se nije ugasio) riješeno ručno: čuvar i prikvačena ruta nestaju (204); 422
     * CONFIRM_MISMATCH ili MOVE_NOTHING_TO_RESOLVE, 409 dok posao drži servis ili node.
     */
    @Requires(value = NODE_MANAGE, scope = CLUSTER)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/move/resolve")
    @Consumes(MediaType.APPLICATION_JSON)
    public jakarta.ws.rs.core.Response resolveMove(@PathParam("name") String name, DeleteRequest req,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        move.resolveManually(name, req == null ? null : req.confirmName(), author);
        audit.record(author, "premještanje riješeno ručno", name);
        return jakarta.ws.rs.core.Response.noContent().build();
    }

    /** Korisnik je pregledao servis: pažnja prekinutog ili neuspjelog premještanja nestaje (204). */
    @Requires(value = NODE_MANAGE, scope = CLUSTER)
    @DELETE
    @jakarta.ws.rs.Path("/services/{name}/move/attention")
    public jakarta.ws.rs.core.Response dismissMove(@PathParam("name") String name) {
        ServiceName.validate(name);
        moveRuns.dismiss(name);
        return jakarta.ws.rs.core.Response.noContent().build();
    }

    /**
     * Otpuštanje preuzetog servisa koji nije usklađen: miče ga iz gita, izvorni projekt na nodeu radi dalje.
     * 200 {@code {commit}}; 422 SERVICE_MANAGED ili SERVICE_CONVERTING.
     */
    @Requires(value = SVC_DELETE, scope = SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/release")
    @Consumes(MediaType.WILDCARD)
    public Map<String, String> release(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("commit", removal.release(name, author));
    }

    /** restart, stop ili start; neuspjela naredba je i dalje 200 s {@code ok: false} i izlazom naredbe. */
    @Requires(value = SVC_CONTROL, scope = SERVICE)
    @POST
    @jakarta.ws.rs.Path("/services/{name}/actions/{action}")
    public Map<String, Object> action(@PathParam("name") String name, @PathParam("action") String action,
            @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        ServiceActions.Result r = switch (action) {
            case "restart" -> actions.restart(name);
            case "stop" -> actions.stop(name);
            case "start" -> actions.start(name);
            default -> throw new NotFoundException();
        };
        audit.record(String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY)), action, name);
        return Map.of("ok", r.ok(), "output", r.output());
    }

    /** Stanje kontejnera servisa na nodeu (radi, zaustavljen, zdravlje). */
    @Requires(value = SVC_VIEW, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/containers")
    public List<ServiceActions.ContainerState> containerStates(@PathParam("name") String name) {
        ServiceName.validate(name);
        return actions.status(name);
    }

    @Requires(value = SVC_LOGS, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/logs")
    public Map<String, String> logs(@PathParam("name") String name,
            @QueryParam("tail") @DefaultValue("" + ServiceActions.DEFAULT_TAIL) int tail) {
        ServiceName.validate(name);
        return Map.of("text", actions.logs(name, tail));
    }

    /**
     * Praćenje logova uživo (SSE, {@link net.slavus.spaas.logs.LogEvent}): {@code container} je compose servis iz
     * composea (inače 404), {@code tail} 0–1000, {@code q} tekst koji redak mora sadržavati. Prava se ponovno
     * provjeravaju dok tok traje; u načinu „prikaži kao“ vrijede prava gledanog korisnika. 429
     * {@value net.slavus.spaas.logs.LogStreams#LIMIT_CODE} kad je otvoreno previše tokova.
     */
    @Requires(value = SVC_LOGS, scope = SERVICE)
    @GET
    @jakarta.ws.rs.Path("/services/{name}/logs/stream")
    @Produces(MediaType.SERVER_SENT_EVENTS)
    @org.jboss.resteasy.reactive.RestStreamElementType(MediaType.APPLICATION_JSON)
    @io.smallrye.common.annotation.Blocking
    public io.smallrye.mutiny.Multi<net.slavus.spaas.logs.LogEvent> logStream(@PathParam("name") String name,
            @QueryParam("container") String container,
            @QueryParam("tail") @DefaultValue("" + net.slavus.spaas.logs.LogStreams.DEFAULT_TAIL) int tail,
            @QueryParam("q") String q, @Context ContainerRequestContext ctx,
            @Context io.vertx.core.http.HttpServerRequest http) {
        ServiceName.validate(name);
        if (SessionFilter.fromOtherSite(ctx)) {
            // stranica servisa na poddomeni (isti „site“) ne smije otvoriti tok logova s korisnikovim cookiejem
            throw new jakarta.ws.rs.WebApplicationException(jakarta.ws.rs.core.Response.status(403)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", "Zahtjev s druge stranice je odbijen", "code", "CROSS_SITE")).build());
        }
        jakarta.ws.rs.core.Cookie cookie = ctx.getCookies().get(SessionFilter.COOKIE);
        net.slavus.spaas.auth.Principal p =
                (net.slavus.spaas.auth.Principal) ctx.getProperty(net.slavus.spaas.auth.Principal.PROPERTY);
        return logStreams.open(new net.slavus.spaas.logs.LogStreams.Request(cookie == null ? null : cookie.getValue(),
                p, name, container, tail, q, proxy.clientIp(http)));
    }

    private static List<ContainerInfo> containers(byte[] compose) {
        if (compose == null) {
            return List.of();
        }
        try {
            ComposeFile f = ComposeFile.parse(compose);
            List<ContainerInfo> out = new ArrayList<>();
            for (String c : f.containers()) {
                String label = f.labels(c).get(BACKUP_LABEL);
                String detected = BackupKind.detect(f.image(c), !f.volumes(c).isEmpty()).label();
                out.add(new ContainerInfo(c, f.image(c), label != null ? label : detected, detected, f.cpusLimit(c),
                        f.memoryLimitMb(c)));
            }
            return out;
        } catch (RuntimeException e) {
            return List.of();
        }
    }
}
