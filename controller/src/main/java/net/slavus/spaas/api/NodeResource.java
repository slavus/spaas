package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.adopt.DiscoveryReport;
import net.slavus.spaas.adopt.HostKeyProber;
import net.slavus.spaas.adopt.NodeService;
import net.slavus.spaas.api.dto.AddNodeRequest;
import net.slavus.spaas.api.dto.NodeSummary;
import net.slavus.spaas.api.dto.ProbeRequest;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.backup.BackupInstallJobs;
import net.slavus.spaas.backup.BackupTargetService;
import net.slavus.spaas.osupdate.NodeUpdateJob;
import net.slavus.spaas.osupdate.OsUpdateStatusService;
import net.slavus.spaas.provision.DistroProbe;
import net.slavus.spaas.provision.NodeSecurity;
import net.slavus.spaas.provision.ProfileDriftService;
import net.slavus.spaas.provision.ProfileService;
import net.slavus.spaas.provision.ProvisionService;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;

@Path("/api/nodes")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class NodeResource {

    @Inject
    NodeService nodes;

    @Inject
    HostKeyProber prober;

    @Inject
    BackupTargetService backup;

    @Inject
    BackupInstallJobs installJobs;

    @Inject
    ProvisionService provision;

    @Inject
    ProfileDriftService drift;

    @Inject
    ProfileService profiles;

    @Inject
    NodeSecurity security;

    @Inject
    OsUpdateStatusService osStatus;

    @Inject
    NodeUpdateJob osUpdates;

    @Inject
    net.slavus.spaas.node.NodeOps nodeOps;

    /** Nodeovi iz gita uz stanje profila i ažuriranja iz baze kontrolera (bez SSH-a). */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    public List<NodeSummary> list() {
        Map<String, String> busy = nodeOps.all();
        Map<String, net.slavus.spaas.metrics.MetricsCollector.NodeHealth> health = metricsHealth();
        return nodes.list().stream().map(n -> n.withStatus(profileState(n.name()), updates(n.name()),
                busy.get(n.name())).withAgentLastPush(agentLastPush(health.get(n.name())))).toList();
    }

    @Inject
    jakarta.enterprise.inject.Instance<net.slavus.spaas.metrics.MetricsCollector> collector;

    private Map<String, net.slavus.spaas.metrics.MetricsCollector.NodeHealth> metricsHealth() {
        try {
            return collector.isResolvable() ? collector.get().health() : Map.of();
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String agentLastPush(net.slavus.spaas.metrics.MetricsCollector.NodeHealth h) {
        return h == null || h.agentLastPush() == null ? null : h.agentLastPush().toString();
    }

    /** Neispravan zapis u bazi ne ruši popis: stanje je tada nepoznato. */
    private String profileState(String node) {
        try {
            return drift.status(node).state();
        } catch (RuntimeException e) {
            return ProfileDriftService.UNKNOWN;
        }
    }

    private NodeSummary.Updates updates(String node) {
        try {
            return NodeSummary.Updates.of(osStatus.status(node).status());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Otisak host ključa (bez prijave). Uz potvrđeni otisak ({@code hostKey}) i prijava ključem spaas-control:
     * {@code access}, a kad je pristup moguć i {@code os, version, family, supported, cpu, memMb, diskGb,
     * dockerVersion} (i {@code message} za nepodržanu distribuciju).
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/probe")
    public Response probe(ProbeRequest req) {
        if (req == null || req.address() == null || req.address().isBlank()) {
            throw new IllegalArgumentException("Nedostaje adresa");
        }
        int port = req.port() == null ? 22 : req.port();
        String fingerprint;
        try {
            fingerprint = prober.probe(req.address(), port);
        } catch (RuntimeException e) {
            return Response.status(502)
                    .entity(Map.of("error", "Povezivanje na " + req.address() + ":" + port + " nije uspjelo: "
                            + e.getMessage()))
                    .build();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fingerprint", fingerprint);
        if (req.hostKey() != null && !req.hostKey().isBlank()) {
            if (!req.hostKey().strip().equals(fingerprint)) {
                throw new IllegalArgumentException("Otisak host ključa ne odgovara: očekivano " + req.hostKey()
                        + ", dobiveno " + fingerprint);
            }
            ProvisionService.ProbeInfo info = provision.probe(req.address(), port, fingerprint, req.basePath());
            out.put("access", info.access());
            if (info.accessError() != null) out.put("accessError", info.accessError());
            DistroProbe.Result p = info.probe();
            if (p != null) {
                out.put("os", p.os());
                out.put("version", p.version());
                out.put("family", p.family());
                out.put("supported", p.supported());
                if (p.message() != null) out.put("message", p.message());
                out.put("cpu", p.cpu());
                out.put("memMb", p.memMb());
                out.put("diskGb", p.diskGb());
                out.put("dockerVersion", p.dockerVersion());
            }
        }
        return Response.ok(out).build();
    }

    /**
     * Dodavanje noda. {@code mode: provision}: čarobnjak za novi node, odmah vraća {@code {jobId}} posla pripreme.
     * Inače ({@code existing}, zadano): već pripremljen node, {@code {commit, jobId}} gdje je posao instalacija
     * {@code spaas-node}.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    public Response add(AddNodeRequest req, @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        if (req != null && req.provision()) {
            var warnings = provision.warnings(req);
            String job = provision.start(req, author);
            return Response.ok(warnings.isEmpty() ? Map.of("jobId", job) : Map.of("jobId", job, "warnings", warnings))
                    .build();
        }
        if (req != null) req.clearPassword(); // postojeći node: lozinka se ne koristi
        if (req != null && req.agentMode()) {
            // postojeći node još nema wg IP: agent način se uključuje naknadno (PUT /api/nodes/<n>/mode)
            throw new net.slavus.spaas.change.ValidationException(List.of(new net.slavus.spaas.compose.Violation(
                    "NO_WG_IP", null, "Postojeći node dobiva agent način nakon WireGuarda (Način rada na nodeu)")));
        }
        String commit = nodes.add(req, author);
        return Response.ok(Map.of("commit", commit, "jobId", installJobs.node(req.name(), author))).build();
    }

    /** Generirana skripta pripreme za odabrane profile: {@code {script}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/preview")
    public Map<String, String> preview(ProvisionService.PreviewRequest req) {
        return Map.of("script", provision.preview(req));
    }

    @Inject
    net.slavus.spaas.repo.GitStore git;

    @Inject
    net.slavus.spaas.auth.Audit audit;

    static final String AUDIT_INSTALL = "ponovna instalacija spaas-node";

    /**
     * Ponovna instalacija {@code spaas-node} (kolektor metrika, skripte i raspored backupa) kao posao: {@code {jobId}}.
     * Za node bez kolektora ({@code no-collector}); 404 za nepoznat node, 409 {@code NODE_BUSY} dok na nodeu radi
     * druga operacija.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/install")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> install(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        net.slavus.spaas.repo.ServiceName.validate(name);
        if (!net.slavus.spaas.change.ClusterState.load(git).nodes().containsKey(name)) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        // posao drži node do kraja; ponovljeni klik dok radi dobiva isti posao (ne 409 ni drugu instalaciju)
        synchronized (installing) {
            String running = installing.get(name);
            if (running != null && nodeOps.busy(name).filter(INSTALL_HOLDER::equals).isPresent()) {
                return Map.of("jobId", running);
            }
            if (!nodeOps.tryClaim(name, INSTALL_HOLDER)) {
                throw new net.slavus.spaas.node.NodeBusyException(name, nodeOps.busy(name).orElse(INSTALL_HOLDER));
            }
            String author = user(ctx);
            String job;
            try {
                job = installJobs.node(name, author, nodeOps, () -> {
                    synchronized (installing) {
                        installing.remove(name);
                        nodeOps.release(name);
                    }
                });
            } catch (RuntimeException e) {
                nodeOps.release(name);
                throw e;
            }
            installing.put(name, job);
            audit.record(author, AUDIT_INSTALL, name);
            return Map.of("jobId", job);
        }
    }

    static final String AUDIT_INSTALL_ALL = "ponovna instalacija spaas-node na svim nodeovima";
    /** Ključ posla instalacije na svim nodeovima u {@link #installing} (nije ispravno ime noda). */
    static final String ALL_NODES = "*";

    /**
     * Ponovna instalacija {@code spaas-node} (kolektor metrika, skripte i raspored backupa) na svim nodeovima, jedan po
     * jedan, kao jedan posao: {@code {jobId}}. Svaki node se zauzima samo za svoju instalaciju; zauzet node se preskače
     * (korak posla kaže zašto). Ponovljeni klik dok posao radi dobiva isti posao.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/install-all")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> installAll(@Context ContainerRequestContext ctx) {
        synchronized (installing) {
            String running = installing.get(ALL_NODES);
            if (running != null) {
                return Map.of("jobId", running);
            }
            java.util.List<String> nodes = java.util.List.copyOf(
                    net.slavus.spaas.change.ClusterState.load(git).nodes().keySet());
            String author = user(ctx);
            String job = installJobs.installEach(nodes, author, nodeOps, INSTALL_HOLDER, () -> {
                synchronized (installing) {
                    installing.remove(ALL_NODES);
                }
            });
            // done (kraj posla) čeka ovu bravu, pa unos uvijek uklanja tek nakon što je upisan
            installing.put(ALL_NODES, job);
            audit.record(author, AUDIT_INSTALL_ALL, nodes.size() + " nodeova");
            return Map.of("jobId", job);
        }
    }

    static final String INSTALL_HOLDER = "ponovna instalacija spaas-node";
    /** Node → posao ponovne instalacije koji upravo radi. */
    private static final Map<String, String> installing = new java.util.HashMap<>();

    /** Nastavak neuspjele pripreme od zapisanog koraka: {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/provision")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> resume(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", provision.resume(name, String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY))));
    }

    public record SchedulableRequest(Boolean value) {}

    /** Cordon: node (ne) prima nove servise; {@code {commit}}. Postojeći servisi se ne diraju. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{name}/schedulable")
    public Map<String, String> setSchedulable(@PathParam("name") String name, SchedulableRequest req,
            @Context ContainerRequestContext ctx) {
        if (req == null || req.value() == null) {
            throw new IllegalArgumentException("Nedostaje vrijednost (true ili false)");
        }
        return Map.of("commit", nodes.setSchedulable(name, req.value(), user(ctx)));
    }

    public record ModeRequest(String mode, String expectedHead) {}

    @Inject
    net.slavus.spaas.adopt.NodeModeService modes;

    /**
     * Način rada noda ({@code ssh|agent}): jedan commit ({@code nodes/<n>.yml} i ključ agenta) i posao koji ga
     * primijeni na nodeu: {@code {commit, jobId, warnings}}. 409 kad se HEAD pomaknuo ili je node zauzet; 422
     * {@code AGENT_NOT_ON_EDGE}, {@code NO_WG_IP}; upozorenje {@code AGENT_PORT_PUBLIC}.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{name}/mode")
    public net.slavus.spaas.adopt.NodeModeService.Result setMode(@PathParam("name") String name, ModeRequest req,
            @Context ContainerRequestContext ctx) {
        if (req == null || req.mode() == null) {
            throw new IllegalArgumentException("Nedostaje način rada (ssh ili agent)");
        }
        return modes.setMode(name, req.mode(), req.expectedHead(), user(ctx));
    }

    public record BasePathRequest(String basePath) {}

    /** Promjena osnovne putanje noda; 422 dok na nodeu ima upravljanih servisa. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @PATCH
    @Path("/{name}")
    public Response update(@PathParam("name") String name, BasePathRequest req, @Context ContainerRequestContext ctx) {
        if (req == null || req.basePath() == null) {
            throw new IllegalArgumentException("Nedostaje osnovna putanja");
        }
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        String commit = nodes.updateBasePath(name, req.basePath(), author);
        // SPAAS_BASE u .env spaas-nodea prati novu osnovnu putanju
        return Response.ok(Map.of("commit", commit, "jobId", installJobs.node(name, author))).build();
    }

    /** Uklanjanje noda: {@code {commit}}, uz {@code warning} ako peer nije maknut s edgea; 422 za edge i servise. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/{name}")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> remove(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        NodeService.RemoveResult r = nodes.remove(name, author);
        return r.warning() == null ? Map.of("commit", r.commit())
                : Map.of("commit", r.commit(), "warning", r.warning());
    }

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/discovery")
    public DiscoveryReport discovery(@PathParam("name") String name) {
        return nodes.discover(name);
    }

    /** Samo imena ključeva vjerodajnica backup cilja za node; vrijednosti se nikad ne vraćaju. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/backup-credentials")
    public Map<String, List<String>> nodeCredentials(@PathParam("name") String name) {
        return Map.of("keys", backup.nodeCredentialKeys(name));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{name}/backup-credentials")
    public Map<String, Object> putNodeCredentials(@PathParam("name") String name, BackupResource.CredentialsRequest req,
            @Context ContainerRequestContext ctx) {
        String author = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        String commit = backup.putNodeCredentials(name, req == null ? null : req.env(), author);
        // nove vjerodajnice u /etc/spaas/restic/node.env, u poslu
        return Map.of("commit", commit, "keys", backup.nodeCredentialKeys(name), "jobId", installJobs.node(name, author));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }

    // ---- profil noda (Task 8) ----

    /** Zadnja provjera profila: {@code {inSync, checkedAt, items, error}}; inSync null znači nepoznato. */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/profile")
    public ProfileDriftService.Status profile(@PathParam("name") String name) {
        drift.requireNode(name);
        return drift.status(name);
    }

    /** Suha proba skripte profila na nodeu: {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/profile/check")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> profileCheck(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", drift.startCheck(name, user(ctx)));
    }

    /** Ponovna primjena profila (node iz čarobnjaka; sshd preko SshdHardening): {@code {jobId}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/profile/apply")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> profileApply(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", drift.startApply(name, user(ctx)));
    }

    /** Profili, dodatni paketi i hook noda; isti commit regenerira {@code bootstrap/<n>.sh}: {@code {commit}}. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/{name}/profiles")
    public Map<String, String> setProfiles(@PathParam("name") String name, ProfileService.NodeProfiles req,
            @Context ContainerRequestContext ctx) {
        return Map.of("commit", profiles.setNodeProfiles(name, req, user(ctx)));
    }

    // ---- sigurnost noda (Task 8) ----

    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/security")
    public NodeSecurity.Status security(@PathParam("name") String name) {
        return security.status(name);
    }

    /** Jailovi i blokirane adrese: {@code {jails:[{name, banned:[ip]}]}}. */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/fail2ban")
    public Map<String, List<NodeSecurity.Jail>> fail2ban(@PathParam("name") String name) {
        return Map.of("jails", security.fail2ban(name));
    }

    public record UnbanRequest(String jail, String ip) {}

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/fail2ban/unban")
    public Response unban(@PathParam("name") String name, UnbanRequest req, @Context ContainerRequestContext ctx) {
        if (req == null) throw new IllegalArgumentException("Nedostaje tijelo zahtjeva");
        security.unban(name, req.jail(), req.ip(), user(ctx));
        return Response.noContent().build();
    }

    /** Sadržaj {@code /etc/fail2ban/jail.d/spaas.local}, samo za čitanje. */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/fail2ban/config")
    public NodeSecurity.Fail2banConfig fail2banConfig(@PathParam("name") String name) {
        return security.fail2banConfig(name);
    }

    // ---- ažuriranja OS-a (Task 9) ----

    /**
     * Zadnje stanje ažuriranja: {@code {status, error, errorAt, plannedReboot}}; status null dok provjere nije bilo.
     */
    @Requires(value = Perm.NODE_VIEW, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/{name}/os-updates")
    public OsUpdateStatusService.View osUpdates(@PathParam("name") String name) {
        osStatus.requireNode(name);
        return osStatus.status(name);
    }

    /** Nova provjera ažuriranja (samo čitanje na nodeu; 422 dok na nodeu radi druga operacija): {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/os-updates/check")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> osUpdatesCheck(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", osStatus.startCheck(name, user(ctx)));
    }

    /**
     * Ažuriranje noda {@code {backup, reboot: if-needed|never|window, dockerRestart}}: {@code {jobId}}. Zadano za
     * preuzeti server: backup i politika never; za node iz čarobnjaka: bez backupa, if-needed.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/update")
    public Map<String, String> update(@PathParam("name") String name, NodeUpdateJob.UpdateRequest req,
            @Context ContainerRequestContext ctx) {
        return Map.of("jobId", osUpdates.startUpdate(name, req, user(ctx)));
    }

    /** Samo restart, uz čekanje SSH-a i WG-a i health check: {@code {jobId}}. */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/{name}/reboot")
    @Consumes(MediaType.WILDCARD) // bez tijela: GUI ne šalje Content-Type
    public Map<String, String> reboot(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", osUpdates.startReboot(name, user(ctx)));
    }

    /**
     * Postupno ažuriranje {@code {nodes, backup, reboot, parallel: 1|2|4, dockerRestart}}: {@code {jobId}}. Prvo
     * nodeovi bez servisa, pa sa servisima, edge zadnji i sam; staje na prvom neuspjehu.
     */
    @Requires(value = Perm.NODE_MANAGE, scope = Requires.Target.CLUSTER)
    @POST
    @Path("/update")
    public Map<String, String> rollingUpdate(NodeUpdateJob.RollingRequest req, @Context ContainerRequestContext ctx) {
        return Map.of("jobId", osUpdates.startRolling(req, user(ctx)));
    }
}
