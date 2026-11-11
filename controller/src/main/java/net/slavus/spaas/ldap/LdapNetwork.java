package net.slavus.spaas.ldap;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.repo.GitStore;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Kontroler na mreži {@code spaas-ldap} edge noda dok {@code ldap.service} pokazuje na interni servis. Kontroler nije
 * servis klastera, pa ga ne spaja njegov compose: spaja ga primjena LDAP servisa ({@link ServiceDeployer}) i, jer
 * rekreiranje kontrolera (nadogradnja) briše tu vezu, ovaj bean pri pokretanju i nakon spremanja LDAP postavki.
 * Naredbe su idempotentne i ne diraju druge kontejnere.
 */
@ApplicationScoped
public class LdapNetwork {

    private static final Logger LOG = Logger.getLogger(LdapNetwork.class);

    @Inject
    LdapConfig config;

    @Inject
    Instance<GitStore> git;

    @Inject
    NodeExecutors executors;

    @ConfigProperty(name = "spaas.ldap.attach-on-start", defaultValue = "true")
    boolean attachOnStart;

    void onStart(@Observes StartupEvent e) {
        if (attachOnStart) {
            Thread.ofVirtual().name("spaas-ldap-network").start(() -> ensure().ifPresent(
                    err -> LOG.warnf("Kontroler nije spojen na mrežu spaas-ldap: %s", err)));
        }
    }

    /** Stvara mrežu i spaja kontroler kad je {@code ldap.service} postavljen; prazno kad je sve u redu ili ne treba. */
    public Optional<String> ensure() {
        try {
            Optional<LdapSettings> s = config.settings();
            if (s.isEmpty() || s.get().service() == null) {
                return Optional.empty();
            }
            String edge = ClusterState.load(git.get()).cluster().edgeNode();
            if (edge == null) {
                return Optional.of("edge node nije postavljen");
            }
            try (NodeExecutor ex = executors.forNode(edge)) {
                for (String cmd : new String[] {ServiceDeployer.LDAP_NETWORK_CREATE,
                        ServiceDeployer.CONTROLLER_ATTACH}) {
                    ExecResult r = ex.exec(cmd, Duration.ofSeconds(30));
                    if (!r.ok()) {
                        return Optional.of(r.stderr().isBlank() ? "izlazni kod " + r.exitCode() : r.stderr().strip());
                    }
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            return Optional.of(e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }
}
