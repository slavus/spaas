package net.slavus.spaas.caddy;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import java.util.Arrays;
import java.util.Optional;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.sync.RepoWatcher;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Pri pokretanju (jednom, u pozadini): ako tajne proxyja ({@link ProxySecret}) na edgeu nema ili se razlikuje (npr.
 * instalacija prije nje, ili zamijenjen {@code proxy.secret}), Caddyfile se ponovno primjenjuje redovnim putem —
 * oznaka „Caddy čeka primjenu“ ({@link ApplyState#setCaddyPending}) i krug {@link RepoWatcher}-a, koji primjenjuje
 * kroz {@link CaddyApplier} uz bravu Caddyja i NodeOps edgea. {@link CaddyApplier} pritom zapisuje tajnu. Do tada
 * Caddy ne šalje tajnu, pa kontroler vidi sve klijente kao adresu Caddyja (i throttle po adresi pogađa sve).
 * Neuspjeh ne ruši pokretanje: primjena ostaje na čekanju, a greška je u pažnji repoa ({@code repoError}).
 */
@ApplicationScoped
public class ProxySecretSync {

    private static final Logger LOG = Logger.getLogger(ProxySecretSync.class);

    public enum Outcome { NO_SECRET, NOT_SPAAS_CADDY, UP_TO_DATE, PENDING }

    @Inject
    GitStore git;

    @Inject
    NodeExecutors executors;

    @Inject
    ApplyState applyState;

    @Inject
    RepoWatcher watcher;

    @ConfigProperty(name = "spaas.caddy.proxy-secret-sync", defaultValue = "true")
    boolean enabled;

    /** Nakon {@link ProxySecret} (koji tajnu učitava na isti događaj). */
    void onStart(@Observes @Priority(Interceptor.Priority.APPLICATION + 900) StartupEvent ev) {
        if (!enabled) {
            return;
        }
        Thread.ofVirtual().name("spaas-proxy-secret-sync").start(() -> {
            try {
                Outcome o = check();
                LOG.infof("Tajna proxyja na gatewayu: %s", o);
            } catch (RuntimeException e) {
                LOG.warnf(e, "Provjera tajne proxyja na gatewayu nije uspjela");
            }
        });
    }

    Outcome check() {
        Optional<byte[]> secret = ProxySecret.forCaddy();
        if (secret.isEmpty()) {
            return Outcome.NO_SECRET;
        }
        NodeExecutor edge;
        String root;
        CaddyTarget external;
        try {
            ClusterState state = ClusterState.load(git);
            NodeConfig node = state.nodes().get(state.cluster().edgeNode());
            if (node == null) {
                return Outcome.NOT_SPAAS_CADDY;
            }
            edge = executors.forNode(node.name());
            root = node.basePath() + "/" + state.cluster().caddyDir();
            external = state.cluster().externalCaddy() ? state.cluster().caddyTarget() : null;
        } catch (RuntimeException e) {
            LOG.warnf("Stanje klastera za provjeru tajne proxyja nije dostupno: %s", e.getMessage());
            return Outcome.NOT_SPAAS_CADDY;
        }
        Runnable pending = () -> {
            applyState.setCaddyPending(true);
            watcher.syncSoon();
        };
        return external != null ? checkExternal(edge, external, secret.get(), pending)
                : check(edge, root, secret.get(), pending);
    }

    /** Kao {@link #check(NodeExecutor, String, byte[], Runnable)} za korisnikov Caddy ({@code caddy.mode: external}). */
    static Outcome checkExternal(NodeExecutor edge, CaddyTarget target, byte[] secret, Runnable markPending) {
        try {
            if (Arrays.equals(ExternalCaddyFiles.secret(edge, target).orElse(null), secret)) return Outcome.UP_TO_DATE;
        } catch (RuntimeException e) {
            LOG.warnf("Tajna proxyja na gatewayu se ne može pročitati (%s); rute se ponovno primjenjuju",
                    e.getMessage());
        }
        markPending.run();
        return Outcome.PENDING;
    }

    /**
     * Treba li ponovna primjena: spaas Caddy na edgeu bez iste tajne. Edge koji se ne može pročitati također ide na
     * primjenu (ona se ponavlja i javlja grešku), a korisnikov Caddy (nije preuzet) se ne dira.
     */
    static Outcome check(NodeExecutor edge, String root, byte[] secret, Runnable markPending) {
        try {
            byte[] compose = edge.read(root + "/compose.yml").orElse(null);
            if (!CaddyApplier.isSpaasCaddy(compose)) {
                return Outcome.NOT_SPAAS_CADDY;
            }
            Optional<byte[]> onEdge = edge.read(root + "/" + ProxySecret.EDGE_FILE);
            if (onEdge.isPresent() && Arrays.equals(onEdge.get(), secret)) {
                return Outcome.UP_TO_DATE;
            }
        } catch (RuntimeException e) {
            LOG.warnf("Tajna proxyja na gatewayu se ne može pročitati (%s); Caddyfile se ponovno primjenjuje",
                    e.getMessage());
        }
        markPending.run();
        return Outcome.PENDING;
    }
}
