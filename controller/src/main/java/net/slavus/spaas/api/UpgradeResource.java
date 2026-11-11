package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.upgrade.RegistryCredentials;
import net.slavus.spaas.upgrade.UpgradeCheckService;
import net.slavus.spaas.upgrade.UpgradePlan;
import net.slavus.spaas.upgrade.UpgradeService;

/**
 * Nove verzije imageova servisa (samo iz predmemorije; osvježavanje ide u pozadini) i registryji s vjerodajnicama.
 * Lozinka registryja se samo upisuje, nikad ne vraća.
 */
@Path("/api")
@Produces(MediaType.APPLICATION_JSON)
public class UpgradeResource {

    @Inject
    UpgradeCheckService checks;

    @Inject
    RegistryCredentials registries;

    @Inject
    UpgradeService upgrades;

    @Inject
    net.slavus.spaas.upgrade.UpgradeRuns runs;

    @Inject
    net.slavus.spaas.upgrade.KeptDirs keptDirs;

    /** Tijelo nadogradnje kontejnera; {@code backupBefore} je zadano true. */
    public record UpgradeRequest(String container, String tag, Boolean backupBefore, String expectedHead) {}

    /** Tijelo {@code PUT /api/registries/{host}}: prazna lozinka zadržava postojeću. */
    public record RegistryRequest(String username, String password, boolean insecure) {
        @Override
        public String toString() {
            return "RegistryRequest[username=" + username + ", password=***, insecure=" + insecure + "]";
        }
    }

    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    @GET
    @Path("/services/{name}/upgrades")
    public UpgradeCheckService.Options options(@PathParam("name") String name) {
        return checks.options(name);
    }

    /** Pokreće dohvat tagova u pozadini: 202; prečesto 429 {@code REFRESH_TOO_SOON}. */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @POST
    @Path("/services/{name}/upgrades/refresh")
    public Response refresh(@PathParam("name") String name) {
        checks.refreshService(name);
        return Response.accepted(Map.of("refreshing", true)).type(MediaType.APPLICATION_JSON).build();
    }

    /** Pregled nadogradnje kontejnera bez promjene; 422 za nedopušten zahtjev. */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @POST
    @Path("/services/{name}/upgrade/plan")
    @Consumes(MediaType.APPLICATION_JSON)
    public UpgradePlan plan(@PathParam("name") String name, UpgradeRequest req) {
        UpgradeRequest r = req == null ? new UpgradeRequest(null, null, null, null) : req;
        return upgrades.plan(name, r.container(), r.tag(), r.backupBefore() == null || r.backupBefore());
    }

    /**
     * Pokreće posao nadogradnje: {@code {jobId}}. 422 (SERVICE_UNMANAGED, CONTAINER_UNKNOWN, TAG_NOT_OFFERED,
     * BACKUP_RUNNING...), 409 kad se repo pomaknuo od {@code expectedHead}, NODE_BUSY ili SERVICE_BUSY.
     */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @POST
    @Path("/services/{name}/upgrade")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> upgrade(@PathParam("name") String name, UpgradeRequest req,
            @Context ContainerRequestContext ctx) {
        UpgradeRequest r = req == null ? new UpgradeRequest(null, null, null, null) : req;
        return Map.of("jobId", upgrades.start(name, r.container(), r.tag(),
                r.backupBefore() == null || r.backupBefore(), r.expectedHead(), user(ctx)));
    }

    /**
     * Korisnik je pregledao servis: pažnja prekinute ili neuspjele nadogradnje nestaje (204). Nedovršenu novu glavnu
     * verziju Postgresa ne dira (za nju je {@code DELETE …/upgrade/pg-major}).
     */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @DELETE
    @Path("/services/{name}/upgrade/attention")
    public Response dismiss(@PathParam("name") String name) {
        net.slavus.spaas.repo.ServiceName.validate(name);
        runs.dismiss(name);
        return Response.noContent().build();
    }

    /**
     * Potvrda (ime servisa u {@code confirm}) da je nedovršena nova glavna verzija Postgresa riješena: kontroler na
     * nodeu provjerava da je upisani direktorij opet u {@code _data} ili da stari više ne postoji, pa pušta servis
     * (204); inače 409 {@code PG_MAJOR_UNRESOLVED}.
     */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @DELETE
    @Path("/services/{name}/upgrade/pg-major")
    public Response releasePgMajor(@PathParam("name") String name,
            @jakarta.ws.rs.QueryParam("confirm") String confirm) {
        keptDirs.releasePgMajor(name, confirm);
        return Response.noContent().build();
    }

    /**
     * Pažnja starih direktorija servisa (vrsta {@code kept-dir}) nestaje za direktorije kojih na nodeu više nema
     * (admin ih je uklonio ručno); {@code present} su putanje koje još postoje (pažnja za njih ostaje).
     */
    @Requires(value = Perm.SVC_UPGRADE, scope = Requires.Target.SERVICE)
    @DELETE
    @Path("/services/{name}/upgrade/kept-dirs")
    public net.slavus.spaas.upgrade.KeptDirs.Dismissed dismissKeptDirs(@PathParam("name") String name) {
        net.slavus.spaas.repo.ServiceName.validate(name);
        return keptDirs.dismissGone(name);
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @GET
    @Path("/registries")
    public List<RegistryCredentials.RegistryView> list() {
        return registries.list();
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @PUT
    @Path("/registries/{host}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Map<String, String> put(@PathParam("host") String host, RegistryRequest req,
            @Context ContainerRequestContext ctx) {
        RegistryRequest r = req == null ? new RegistryRequest(null, null, false) : req;
        String commit = registries.put(host, new RegistryCredentials.Creds(r.username(), r.password()), r.insecure(),
                user(ctx));
        return Map.of("commit", commit);
    }

    /** Uklanja samo vjerodajnice (zapis registryja ostaje); 404 kad ih nema. */
    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/registries/{host}/credentials")
    public Map<String, String> deleteCredentials(@PathParam("host") String host, @Context ContainerRequestContext ctx) {
        return Map.of("commit", registries.deleteCredentials(host, user(ctx)));
    }

    @Requires(value = Perm.CLUSTER_SETTINGS, scope = Requires.Target.CLUSTER)
    @DELETE
    @Path("/registries/{host}")
    public Map<String, String> delete(@PathParam("host") String host, @Context ContainerRequestContext ctx) {
        return Map.of("commit", registries.delete(host, user(ctx)));
    }

    private static String user(ContainerRequestContext ctx) {
        return String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
    }
}
