package net.slavus.spaas.ldap;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.ChangeRequest;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.RbacChanged;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.ServiceSpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Prijelazi LDAP postavki i mreža {@code spaas-ldap} na edge nodeu, iz kojeg god izvora dođe promjena (GUI, git push,
 * popravak rbac.yml) i pri pokretanju:
 * <ul>
 *   <li>LDAP isključen ili promijenjena adresa/povjerenje (zadnje stanje je u bazi, pa vrijedi i promjena dok kontroler
 *       nije radio): LDAP sesije se opozivaju.</li>
 *   <li>promijenjen {@code ldap.service}: posao ponovno sprema bivši i novi cilj (compose gubi ili dobiva mrežu
 *       {@code spaas-ldap}) i primjenjuje ih.</li>
 *   <li>na mreži {@code spaas-ldap} ostaju samo kontroler i izloženi kontejner trenutnog {@code ldap.service}; svi ostali
 *       se odspajaju (runtime, neovisno o composeu). Kontroler se spaja na mrežu, jer ga njegov compose ne spaja.</li>
 * </ul>
 * Neuspjelo usklađivanje mreže ponavlja se s rastućim razmakom i daje pažnju {@value #ATTENTION}.
 */
@ApplicationScoped
public class LdapNetwork {

    private static final Logger LOG = Logger.getLogger(LdapNetwork.class);

    public static final String ATTENTION = "ldap-network-failed";
    static final String FLAG_ENDPOINT = "ldap-endpoint";
    static final String FLAG_SERVICE = "ldap-service";
    static final String CONTROLLER = "spaas-controller-1";
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    @Inject
    LdapConfig config;

    @Inject
    Instance<GitStore> git;

    @Inject
    NodeExecutors executors;

    @Inject
    AuthFlags flags;

    @Inject
    Instance<SessionStore> sessions;

    @Inject
    Instance<ChangeService> changes;

    @Inject
    JobService jobs;

    /** Docker na edgeu (mreža, odspajanje, ponovno spremanje cilja); u testovima isključeno. */
    @ConfigProperty(name = "spaas.ldap.network-sync", defaultValue = "true")
    boolean networkSync = true;

    Duration firstBackoff = Duration.ofSeconds(10);
    /** Zamjenjivo u testovima (bez CDI-ja). */
    java.util.function.Supplier<SessionStore> sessionStore = () -> sessions.get();
    java.util.function.Supplier<GitStore> gitStore = () -> git.get();
    private volatile String lastError;

    void onStart(@Observes StartupEvent e) {
        Thread.ofVirtual().name("spaas-ldap-network").start(() -> {
            transition(Audit.SYSTEM_USER);
            ensureWithRetry();
        });
    }

    /** Sinkrono (opoziv sesija i zastavice u bazi, bez istodobnog upisa s nitima zahtjeva); SSH ide u pozadini. */
    void onRbacChanged(@Observes RbacChanged e) {
        try {
            transition(Audit.SYSTEM_USER);
        } catch (RuntimeException ex) {
            LOG.warnf("LDAP prijelaz nakon promjene rbac.yml nije uspio: %s", ex.getMessage());
        }
    }

    /**
     * Usporedba s posljednjim zapamćenim stanjem: opoziv LDAP sesija, premještanje mreže (posao) i usklađivanje mreže.
     * Vraća id posla premještanja ili prazno.
     */
    public synchronized Optional<String> transition(String author) {
        Optional<LdapSettings> s;
        try {
            s = config.settings();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        String endpoint = s.map(LdapNetwork::fingerprint).orElse("0");
        String service = s.map(LdapSettings::service).map(LdapSettings.InternalLdap::service).orElse("");
        Optional<String> prevEndpoint = flags.get(FLAG_ENDPOINT);
        Optional<String> prevService = flags.get(FLAG_SERVICE);
        if (prevEndpoint.isPresent() && prevEndpoint.get().startsWith("1|") && !prevEndpoint.get().equals(endpoint)) {
            sessionStore.get().deleteSource(Principal.LDAP);
            LOG.info("LDAP je isključen ili mu se promijenila adresa: LDAP sesije su opozvane.");
        }
        if (!prevEndpoint.equals(Optional.of(endpoint))) {
            flags.set(FLAG_ENDPOINT, endpoint);
        }
        Optional<String> job = Optional.empty();
        if (prevService.isPresent() && !prevService.get().equals(service) && networkSync) {
            String old = prevService.get().isEmpty() ? null : prevService.get();
            String now = service.isEmpty() ? null : service;
            job = Optional.of(jobs.start("LDAP: mreža " + ComposeValidator.LDAP_NETWORK, author, j -> {
                var step = j.step("Ponovno spremanje servisa");
                List<String> warnings = relocate(old, now, author);
                if (warnings.isEmpty()) {
                    step.ok(String.join(", ", java.util.stream.Stream.of(old, now).filter(Objects::nonNull).toList()));
                } else {
                    step.fail(String.join("; ", warnings));
                }
                var net = j.step("Mreža " + ComposeValidator.LDAP_NETWORK);
                ensure().ifPresentOrElse(net::fail, () -> net.ok("usklađena"));
            }));
        } else if (networkSync) {
            Thread.ofVirtual().name("spaas-ldap-network").start(() -> ensure().ifPresent(
                    err -> LOG.warnf("Mreža spaas-ldap nije usklađena: %s", err)));
        }
        if (!prevService.equals(Optional.of(service))) {
            flags.set(FLAG_SERVICE, service);
        }
        return job;
    }

    /** Zapis adrese i povjerenja: uključenost, URL, interni servis, CA (sažetak) i StartTLS. */
    static String fingerprint(LdapSettings s) {
        String ca = s.caCertPem() == null || s.caCertPem().isBlank() ? "" : sha256(s.caCertPem().strip());
        return (s.enabled() ? "1" : "0") + "|" + Objects.toString(s.url() == null ? null : s.url().strip(), "") + "|"
                + (s.service() == null ? "" : s.service().service() + "/" + s.service().container() + "/"
                        + s.service().port()) + "|" + ca + "|" + s.startTls();
    }

    /**
     * Ponovno spremanje servisa čije se članstvo u mreži spaas-ldap mijenja ({@link ChangeService} je dodaje samo
     * servisu iz {@code ldap.service}); vraća greške (prazno kad je sve u redu).
     */
    List<String> relocate(String oldService, String newService, String author) {
        List<String> warnings = new ArrayList<>();
        Set<String> affected = new LinkedHashSet<>();
        if (oldService != null) affected.add(oldService);
        if (newService != null) affected.add(newService);
        for (String svc : affected) {
            try {
                GitStore g = gitStore.get();
                g.fetchAndFastForward();
                ClusterState st = ClusterState.load(g);
                ServiceSpec spec = st.services().get(svc);
                byte[] compose = st.compose(svc);
                if (spec == null || compose == null || spec.expose() == null || !spec.isManaged()) {
                    continue;
                }
                boolean has = ComposeFile.parse(compose).networks(spec.expose().container())
                        .contains(ComposeValidator.LDAP_NETWORK);
                boolean want = svc.equals(newService) && spec.internalOnly()
                        && Objects.equals(spec.node(), st.cluster().edgeNode());
                if (has == want) {
                    continue;
                }
                changes.get().save(new ChangeRequest(svc, compose, spec, null, svc + ": mreža "
                        + ComposeValidator.LDAP_NETWORK + (want ? "" : " uklonjena") + " (LDAP postavke)", true,
                        g.head(), author));
            } catch (RuntimeException e) {
                warnings.add(svc + ": " + (e.getMessage() == null ? e.toString() : e.getMessage()));
            }
        }
        return warnings;
    }

    /**
     * Na edgeu: uz {@code ldap.service} mreža (provjereno {@code --internal}) i kontroler na njoj; u svakom slučaju se
     * s mreže odspaja svaki kontejner osim kontrolera i izloženog kontejnera trenutnog cilja. Prazno kad je sve u redu.
     */
    public Optional<String> ensure() {
        if (!networkSync) {
            return Optional.empty();
        }
        Optional<String> err;
        try {
            Optional<LdapSettings> s = config.settings();
            String target = s.map(LdapSettings::service).map(t -> t.service() + "-" + t.container() + "-1")
                    .orElse(null);
            String edge = ClusterState.load(gitStore.get()).cluster().edgeNode();
            if (edge == null) {
                err = Optional.of("edge node nije postavljen");
            } else {
                err = Optional.empty();
                try (NodeExecutor ex = executors.forNode(edge)) {
                    for (String cmd : commands(target)) {
                        ExecResult r = ex.exec(cmd, Duration.ofSeconds(30));
                        if (!r.ok()) {
                            err = Optional.of(r.stderr() == null || r.stderr().isBlank() ? "izlazni kod " + r.exitCode()
                                    : r.stderr().strip());
                            break;
                        }
                    }
                }
            }
        } catch (RuntimeException e) {
            err = Optional.of(e.getMessage() == null ? e.toString() : e.getMessage());
        }
        lastError = err.orElse(null);
        return err;
    }

    /** Naredbe na edgeu za cilj {@code target} ({@code <svc>-<kontejner>-1}) ili bez cilja (null). */
    static List<String> commands(String target) {
        List<String> out = new ArrayList<>();
        if (target != null) {
            out.add(ServiceDeployer.LDAP_NETWORK_CREATE);
            out.add(ServiceDeployer.CONTROLLER_ATTACH);
        }
        out.add(ServiceDeployer.ldapNetworkCleanup(target));
        return out;
    }

    /** Ponavlja {@link #ensure} s rastućim razmakom dok ne uspije (pažnja dok ne uspije). */
    void ensureWithRetry() {
        Duration wait = firstBackoff;
        while (networkSync) {
            Optional<String> err = ensure();
            if (err.isEmpty()) {
                return;
            }
            LOG.warnf("Mreža spaas-ldap nije usklađena (novi pokušaj za %d s): %s", wait.toSeconds(), err.get());
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            wait = wait.multipliedBy(2).compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : wait.multipliedBy(2);
        }
    }

    /** Pažnja {@value #ATTENTION} dok usklađivanje mreže ne uspije. */
    public List<Attention> attention() {
        String e = lastError;
        return e == null ? List.of() : List.of(new Attention(ATTENTION, "warn", "Mreža spaas-ldap (interni LDAP) na"
                + " edge nodeu nije usklađena: " + e + ". LDAP prijava možda ne radi."));
    }

    private static String sha256(String v) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(v.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
