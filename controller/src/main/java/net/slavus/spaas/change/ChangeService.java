package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Tok promjene servisa: provjera → commit → push → (primjena). Pozivi se serijaliziraju jer dijele radnu kopiju.
 * Brisanje servisa nije dio plana 1.
 */
@ApplicationScoped
public class ChangeService {

    static final String RECIPIENTS = "cluster/recipients.txt";
    static final String AUDIT_ACTION = "servis spremljen";

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final ServiceDeployer deployer;
    private final CaddyApplier caddy;

    @Inject
    public ChangeService(GitStore git, NodeExecutors executors, Audit audit,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, audit, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")),
                new ServiceDeployer(), new CaddyApplier());
    }

    public ChangeService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto,
            Supplier<String> identity, ServiceDeployer deployer, CaddyApplier caddy) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.crypto = crypto;
        this.identity = identity;
        this.deployer = deployer;
        this.caddy = caddy;
    }

    public synchronized ChangeResult save(ChangeRequest r) {
        // 1. ime prije ičega što dira disk, pa sinkronizacija s remoteom
        String svc = r.service();
        ServiceName.validate(svc);
        if (r.spec() == null || r.compose() == null) {
            throw new IllegalArgumentException("Nedostaje app.yml ili compose.yml za servis " + svc);
        }
        git.fetchAndFastForward();

        // 2. konflikt
        String oldHead = git.head();
        if (oldHead == null ? r.expectedHead() != null : !oldHead.equals(r.expectedHead())) {
            throw new ConflictException(oldHead);
        }

        ClusterState state = ClusterState.load(git);
        ServiceSpec spec = r.spec();
        NodeConfig node = preCheck(svc, spec, state);

        // 3. env
        EnvFile oldEnv = state.envCipher(svc) == null
                ? new EnvFile(List.of())
                : state.env(svc, crypto, identity.get());
        EnvFile env = mergeEnv(oldEnv, r.env());

        // 4. pravila
        List<Violation> violations;
        try {
            violations = ComposeValidator.validate(ComposeFile.parse(r.compose()), spec, state.cluster(), node);
        } catch (RuntimeException e) {
            violations = List.of(new Violation("COMPOSE_INVALID", null, "Compose nije ispravan: " + e.getMessage()));
        }
        if (!violations.isEmpty()) {
            throw new ValidationException(violations);
        }

        // 5. datoteke
        byte[] appYml = RepoYaml.write(spec);
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.composeYml(svc), r.compose());
        writes.put(RepoPaths.appYml(svc), appYml);
        if (state.envCipher(svc) == null || !env.changedKeys(oldEnv).isEmpty()) {
            writes.put(RepoPaths.envAge(svc), crypto.encrypt(env.serialize(), recipients()));
        }
        Map<String, ServiceSpec> services = new HashMap<>(state.services());
        services.put(svc, spec);
        byte[] caddyfile = CaddyfileRenderer.render(state.cluster(), new ArrayList<>(services.values()),
                state.nodes(), git.read(RepoPaths.caddyfile()).orElse(null));
        writes.put(RepoPaths.caddyfile(), caddyfile);

        // 6. commit i push; kod odbijanja lokalni commit se poništava
        String message = r.message() == null || r.message().isBlank() ? svc + ": izmjena" : r.message();
        String commit;
        try {
            commit = git.commit(writes, Set.of(), message, r.author());
            git.push();
        } catch (PushRejectedException e) {
            git.resetHard(oldHead);
            throw new ConflictException(remoteHeadAfterReset(oldHead));
        } catch (RuntimeException e) {
            git.resetHard(oldHead);
            throw e;
        }

        // 7. primjena
        boolean applied = false;
        String applyError = null;
        if (r.apply()) {
            applyError = apply(spec, node, state, r.compose(), appYml, env, caddyfile);
            applied = applyError == null;
        }

        // 8. audit
        audit.record(r.author(), AUDIT_ACTION, svc);
        return new ChangeResult(commit, applied, applyError);
    }

    /** Pravila koja ComposeValidator ne pokriva jer ovise o repou; vraća node servisa. */
    private static NodeConfig preCheck(String svc, ServiceSpec spec, ClusterState state) {
        List<Violation> v = new ArrayList<>();
        if (!svc.equals(spec.name())) {
            v.add(new Violation("NAME_MISMATCH", null,
                    "Ime u app.yml (" + spec.name() + ") ne odgovara servisu " + svc));
        }
        NodeConfig node = spec.node() == null ? null : state.nodes().get(spec.node());
        if (node == null) {
            v.add(new Violation("NODE_NOT_FOUND", null, "Node ne postoji u nodes/: " + spec.node()));
        } else if (node.name().equals(state.cluster().edgeNode()) && !state.cluster().allowServicesOnEdge()) {
            v.add(new Violation("EDGE_SERVICES_DISABLED", null,
                    "Servisi na edge nodeu nisu dopušteni (allowServicesOnEdge: false)"));
        }
        if (spec.domain() != null && spec.expose() == null) {
            v.add(new Violation("EXPOSE_MISSING", null, "Servis s domenom mora imati expose (kontejner i port)"));
        }
        if (!v.isEmpty()) {
            throw new ValidationException(v);
        }
        return node;
    }

    private static EnvFile mergeEnv(EnvFile old, List<EnvEntry> requested) {
        if (requested == null) return old;
        Map<String, String> oldValues = new HashMap<>();
        old.entries().forEach(e -> oldValues.put(e.key(), e.value()));
        EnvFile out = new EnvFile(List.of());
        for (EnvEntry e : requested) {
            String value = e.value();
            if (value == null) {
                value = oldValues.get(e.key());
                if (value == null) {
                    throw new ValidationException(List.of(new Violation("ENV_VALUE_MISSING", null,
                            "Varijabla " + e.key() + " nema vrijednost ni staru vrijednost")));
                }
            }
            out = out.with(e.key(), value);
        }
        return out;
    }

    private List<String> recipients() {
        byte[] bytes = git.read(RECIPIENTS)
                .orElseThrow(() -> new IllegalStateException("U repou nedostaje " + RECIPIENTS));
        List<String> out = new String(bytes, StandardCharsets.UTF_8).lines()
                .map(String::strip)
                .filter(l -> !l.isEmpty() && !l.startsWith("#"))
                .toList();
        if (out.isEmpty()) {
            throw new IllegalStateException("U " + RECIPIENTS + " nema nijednog primatelja");
        }
        return out;
    }

    /** Nakon odbijenog pusha pokušava dohvatiti novi remote HEAD da ga klijent dobije u odgovoru. */
    private String remoteHeadAfterReset(String oldHead) {
        try {
            git.fetchAndFastForward();
            return git.head();
        } catch (RuntimeException e) {
            return oldHead;
        }
    }

    /** Vraća null kad je sve primijenjeno, inače poruku greške. */
    private String apply(ServiceSpec spec, NodeConfig node, ClusterState state, byte[] compose, byte[] appYml,
            EnvFile env, byte[] caddyfile) {
        DeployResult deployed;
        try (NodeExecutor ex = executors.forNode(spec.node())) {
            deployed = deployer.deploy(ex, node.basePath(), spec, compose, appYml, env);
        } catch (RuntimeException e) {
            return "Primjena na " + node.name() + " nije uspjela: " + e.getMessage();
        }
        if (!deployed.ok()) {
            return deployed.error();
        }

        ClusterConfig c = state.cluster();
        NodeConfig edge = state.nodes().get(c.edgeNode());
        if (edge == null) {
            return "Edge node ne postoji u nodes/: " + c.edgeNode();
        }
        DeployResult reloaded;
        try (NodeExecutor ex = executors.forNode(c.edgeNode())) {
            reloaded = caddy.apply(ex, edge.basePath(), caddyfile);
        } catch (RuntimeException e) {
            return "Primjena Caddyfilea na " + edge.name() + " nije uspjela: " + e.getMessage();
        }
        return reloaded.ok() ? null : reloaded.error();
    }
}
