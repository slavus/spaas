package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import net.slavus.spaas.auth.SessionFilter;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.rbac.Perm;
import net.slavus.spaas.rbac.Requires;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.tls.CertDeliveryService;
import net.slavus.spaas.tls.CertDeliveryStore;
import net.slavus.spaas.tls.TlsRequest;
import net.slavus.spaas.tls.TlsRequests;

/**
 * Kartica TLS servisa: zahtjevi iz labela {@code spaas.tls.*} uz stanje isporuke ({@code cert_delivery}) i „isporuči
 * sada“. Odgovor nikad ne nosi ključ, sadržaj certifikata, sažetak ni lozinku PKCS12.
 */
@Path("/api/services/{name}/tls")
@Produces(MediaType.APPLICATION_JSON)
public class ServiceTlsResource {

    /**
     * Jedan zahtjev (kontejner s labelom): imena, format, node zadnje isporuke, izdavatelj i istek para koji Caddy
     * poslužuje, vrijeme zadnje isporuke, zadnja greška isporuke i reloada/restarta; null dok isporuke nije bilo.
     */
    public record Cert(String container, List<String> names, String format, String node, String issuer,
            Instant notAfter, Instant deliveredAt, String error, String reloadError) {}

    public record View(List<Cert> certs) {}

    @Inject
    GitStore git;

    @Inject
    CertDeliveryStore store;

    @Inject
    CertDeliveryService delivery;

    @Inject
    JobService jobs;

    @Requires(value = Perm.SVC_VIEW, scope = Requires.Target.SERVICE)
    @GET
    public View get(@PathParam("name") String name) {
        ServiceName.validate(name);
        List<TlsRequest> requests = requests(name);
        Map<String, CertDeliveryStore.Row> rows = store.forService(name).stream()
                .collect(Collectors.toMap(CertDeliveryStore.Row::name, Function.identity(), (a, b) -> a));
        return new View(requests.stream().map(r -> {
            CertDeliveryStore.Row row = rows.get(r.names().get(0));
            String format = r.format().name().toLowerCase(Locale.ROOT);
            return row == null
                    ? new Cert(r.container(), r.names(), format, null, null, null, null, null, null)
                    : new Cert(r.container(), r.names(), format, row.node(), row.issuer(), row.notAfter(),
                            row.deliveredAt(), row.error(), row.reloadError());
        }).toList());
    }

    /**
     * Posao „isporuka certifikata“: provjera i isporuka odmah (inače svakih 10 min); greška isporuke ovog servisa
     * ruši korak. U načinu „prikaži kao“ 403 (filtar odbija POST).
     */
    @Requires(value = Perm.SVC_DEPLOY, scope = Requires.Target.SERVICE)
    @POST
    @Path("/deliver")
    public Map<String, String> deliver(@PathParam("name") String name, @Context ContainerRequestContext ctx) {
        ServiceName.validate(name);
        requests(name);
        String user = String.valueOf(ctx.getProperty(SessionFilter.USER_PROPERTY));
        return Map.of("jobId", jobs.start("Isporuka certifikata " + name, user, name, job -> {
            JobStep step = job.step("Isporuka certifikata");
            delivery.check();
            List<String> errors = store.forService(name).stream()
                    .flatMap(r -> java.util.stream.Stream.of(r.error(), r.reloadError()))
                    .filter(e -> e != null && !e.isBlank()).toList();
            if (errors.isEmpty()) step.ok(null);
            else step.fail(String.join("; ", errors));
        }));
    }

    private List<TlsRequest> requests(String name) {
        ClusterState st = ClusterState.load(git);
        if (!st.services().containsKey(name)) throw new NotFoundException("Servis ne postoji: " + name);
        byte[] compose = st.compose(name);
        if (compose == null) return List.of();
        return TlsRequests.parse(ComposeFile.parse(compose)).stream().filter(r -> !r.names().isEmpty()).toList();
    }
}
