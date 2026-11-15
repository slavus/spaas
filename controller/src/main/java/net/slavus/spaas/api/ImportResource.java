package net.slavus.spaas.api;

import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.api.dto.ImportRequest;
import net.slavus.spaas.api.dto.ImportResponse;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.HostPorts;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeImporter;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.ImportResult;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.EnvFile;

/** Pregled uvoza zalijepljenog composea; ništa se ne zapisuje ni commita. */
@Path("/api/import")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ImportResource {

    @Inject
    GitStore git;

    @net.slavus.spaas.rbac.Requires(value = {net.slavus.spaas.rbac.Perm.SVC_CREATE,
            net.slavus.spaas.rbac.Perm.SVC_DEPLOY}, scope = net.slavus.spaas.rbac.Requires.Target.ANY_SERVICE)
    @POST
    public ImportResponse preview(ImportRequest req) {
        if (req == null || req.name() == null || req.compose() == null) {
            throw new IllegalArgumentException("Nedostaje ime ili compose");
        }
        ServiceName.validate(req.name());
        ImportResult r = preview(req, () -> ClusterState.load(git));
        return new ImportResponse(new String(r.compose(), StandardCharsets.UTF_8), r.env().entries(),
                r.exposedContainer(), r.exposedPort(), r.notes());
    }

    /**
     * Uvoz za ciljni node kao u {@code ChangeService} pri spremanju: na ne-edge nodeu u WireGuard načinu bez mreže
     * {@code edge}, a sa domenom objava na wg IP-u s prvim slobodnim host portom noda. Bez noda: uvoz za edge.
     */
    static ImportResult preview(ImportRequest req, Supplier<ClusterState> state) {
        NodeConfig node = null;
        ClusterState s = null;
        if (req.node() != null && !req.node().isBlank()) {
            s = state.get();
            node = s.nodes().get(req.node());
            if (node == null) {
                throw new IllegalArgumentException("Node ne postoji: " + req.node());
            }
        }
        boolean remote = node != null && ComposeValidator.isRemote(s.cluster(), node);
        boolean domain = req.domain() != null && !req.domain().isBlank();
        ComposeImporter.WgPublish wg = remote && domain && node.wgIp() != null
                ? new ComposeImporter.WgPublish(node.wgIp(), HostPorts.allocate(s, node.name())) : null;
        ImportResult r;
        try {
            r = ComposeImporter.importCompose(req.compose().getBytes(StandardCharsets.UTF_8), req.name(), wg,
                    (s != null ? s : state.get()).cluster().gatewayNetworkName());
            if (remote && wg == null) {
                r = new ImportResult(ComposeFile.parse(r.compose()).withoutEdgeNetwork().toYaml(), r.env(),
                        r.exposedContainer(), r.exposedPort(), r.notes());
            }
        } catch (EnvFile.InvalidEntryException e) {
            throw ValidationException.envInvalid(e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Compose nije ispravan: " + e.getMessage(), e);
        }
        if (domain) {
            // vlastita domena: upozorenje za DNS već u pregledu, prije spremanja
            ClusterState cs = s != null ? s : state.get();
            ServiceSpec probe = new ServiceSpec(req.name(), req.node(), null,
                    req.domain().strip().toLowerCase(java.util.Locale.ROOT), null, null, null, null);
            List<String> notes = new ArrayList<>(r.notes());
            ComposeValidator.warnings(probe, cs.cluster()).forEach(w -> notes.add(w.message()));
            r = new ImportResult(r.compose(), r.env(), r.exposedContainer(), r.exposedPort(), notes);
        }
        return r;
    }
}
