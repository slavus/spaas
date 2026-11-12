package net.slavus.spaas.ldap;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import net.slavus.spaas.auth.AuthFlags;
import net.slavus.spaas.auth.Principal;
import net.slavus.spaas.auth.SessionStore;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.RbacChanged;
import org.jboss.logging.Logger;

/**
 * Promjena LDAP postavki iz bilo kojeg izvora (GUI, git push, popravak rbac.yml) i pri pokretanju: kad je LDAP bio
 * uključen, a sada je isključen ili mu je promijenjena adresa ili povjerenje (URL, CA, StartTLS), LDAP sesije se
 * opozivaju. Zadnje stanje je u bazi ({@value #FLAG_ENDPOINT}), pa vrijedi i promjena dok kontroler nije radio.
 */
@ApplicationScoped
public class LdapChanges {

    private static final Logger LOG = Logger.getLogger(LdapChanges.class);

    static final String FLAG_ENDPOINT = "ldap-endpoint";

    @Inject
    LdapConfig config;

    @Inject
    AuthFlags flags;

    @Inject
    Instance<SessionStore> sessions;

    /** Zamjenjivo u testovima (bez CDI-ja). */
    java.util.function.Supplier<SessionStore> sessionStore = () -> sessions.get();

    void onStart(@Observes StartupEvent e) {
        check();
    }

    /** Sinkrono u niti koja je promijenila rbac.yml (bez istodobnog upisa u bazu s drugim nitima). */
    void onRbacChanged(@Observes RbacChanged e) {
        check();
    }

    /** Usporedba sa zapamćenim stanjem; true kad su LDAP sesije opozvane. */
    public synchronized boolean check() {
        try {
            net.slavus.spaas.rbac.RbacState.LdapView view = config.settingsView();
            if (!view.stable()) {
                // prolazna greška čitanja rbac.yml: ni opoziv ni novo zapamćeno stanje
                return false;
            }
            Optional<LdapSettings> s = view.settings();
            String endpoint = s.map(LdapChanges::fingerprint).orElse("0");
            Optional<String> prev = flags.get(FLAG_ENDPOINT);
            boolean revoke = prev.isPresent() && prev.get().startsWith("1|") && !prev.get().equals(endpoint);
            if (revoke) {
                sessionStore.get().deleteSource(Principal.LDAP);
                LOG.info("LDAP je isključen ili mu se promijenila adresa: LDAP sesije su opozvane.");
            }
            if (!prev.equals(Optional.of(endpoint))) {
                flags.set(FLAG_ENDPOINT, endpoint);
            }
            return revoke;
        } catch (RuntimeException ex) {
            LOG.warnf("Promjena LDAP postavki nije obrađena: %s", ex.getMessage());
            return false;
        }
    }

    /** Zapis adrese i povjerenja: uključenost, URL, CA (sažetak) i StartTLS. */
    static String fingerprint(LdapSettings s) {
        String ca = s.caCertPem() == null || s.caCertPem().isBlank() ? "" : sha256(s.caCertPem().strip());
        return (s.enabled() ? "1" : "0") + "|" + Objects.toString(s.url() == null ? null : s.url().strip(), "") + "|"
                + ca + "|" + s.startTls();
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
