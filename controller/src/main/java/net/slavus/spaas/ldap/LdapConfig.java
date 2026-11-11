package net.slavus.spaas.ldap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Optional;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.RbacState;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Trenutne LDAP postavke za kontroler: {@code ldap:} iz {@code cluster/rbac.yml} (HEAD), adresa razriješena kroz
 * {@link LdapEndpoint} i bind lozinka iz {@code secrets/ldap.age} ({@code BIND_PASSWORD=}). Lozinka se drži samo u
 * memoriji i nikad ne ide u log, audit ni API.
 */
@ApplicationScoped
public class LdapConfig {

    /** Ključ bind lozinke u {@code secrets/ldap.age}. */
    public static final String BIND_PASSWORD = "BIND_PASSWORD";

    /** Postavke s razriješenom adresom i bind lozinka (null kad nije postavljena). */
    public record Active(LdapSettings settings, String bindPassword) {
        @Override
        public String toString() {
            return "Active[" + settings.url() + "]";
        }
    }

    @Inject
    RbacState rbac;

    @Inject
    Instance<GitStore> git;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    final AgeCrypto crypto = new JaggedAgeCrypto();

    private record Decrypted(byte[] sha256, String password) {}

    private volatile Decrypted cache;

    /** Postavke iz {@code rbac.yml}; prazno dok {@code rbac.yml} nije ispravan. */
    public Optional<LdapSettings> settings() {
        return rbac.ldap();
    }

    /**
     * Uključen LDAP spreman za spajanje; prazno kad je isključen (ili {@code rbac.yml} nije ispravan).
     *
     * @throws LdapUnavailableException interni servis nema adresu ili se bind lozinka ne može dešifrirati
     */
    public Optional<Active> active() throws LdapUnavailableException {
        String head;
        try {
            head = git.get().head();
        } catch (RuntimeException e) {
            head = null;
        }
        Cached c = activeCache;
        if (head != null && c != null && head.equals(c.head())) {
            return c.active();
        }
        Optional<LdapSettings> s = settings();
        Optional<Active> out = s.isEmpty() || !s.get().enabled() ? Optional.empty()
                : Optional.of(resolve(s.get(), bindPassword().orElse(null)));
        if (head != null) {
            // samo uspješno razriješeno (greške se ne pamte); sve ovisi o HEAD-u (rbac.yml, ldap.age, servisi)
            activeCache = new Cached(head, out);
        }
        return out;
    }

    private record Cached(String head, Optional<Active> active) {}

    private volatile Cached activeCache;

    /** Postavke {@code s} s adresom za spajanje (interni servis iz trenutnog stanja klastera). */
    public Active resolve(LdapSettings s, String bindPassword) throws LdapUnavailableException {
        String url;
        if (s.service() == null) {
            url = s.url();
        } else {
            ClusterState state;
            try {
                state = ClusterState.load(git.get());
            } catch (RuntimeException e) {
                throw new LdapUnavailableException("Stanje klastera se ne može pročitati");
            }
            url = LdapEndpoint.resolve(s, state);
        }
        return new Active(LdapEndpoint.withUrl(s, url), bindPassword);
    }

    /**
     * Druga adresa ili povjerenje (URL, interni servis, CA, StartTLS): spremljena bind lozinka ne ide na nju bez
     * ponovnog upisa, a postojeće LDAP sesije se opozivaju.
     */
    public static boolean endpointChanged(LdapSettings old, LdapSettings next) {
        return !java.util.Objects.equals(trim(old.url()), trim(next.url()))
                || !java.util.Objects.equals(old.service(), next.service())
                || !java.util.Objects.equals(trim(old.caCertPem()), trim(next.caCertPem()))
                || old.startTls() != next.startTls();
    }

    private static String trim(String v) {
        return v == null || v.isBlank() ? null : v.strip();
    }

    /** Ima li {@code secrets/ldap.age} bind lozinku (bez dešifriranja, za GET postavki). */
    public boolean hasPassword() {
        try {
            return git.get().read(RepoPaths.ldapSecret()).isPresent();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Bind lozinka iz {@code secrets/ldap.age} u HEAD-u; dešifrira se samo kad se šifrat promijeni. */
    public Optional<String> bindPassword() throws LdapUnavailableException {
        Optional<byte[]> cipher;
        try {
            cipher = git.get().read(RepoPaths.ldapSecret());
        } catch (RuntimeException e) {
            throw new LdapUnavailableException("secrets/ldap.age se ne može pročitati");
        }
        if (cipher.isEmpty()) {
            return Optional.empty();
        }
        byte[] digest = sha256(cipher.get());
        Decrypted d = cache;
        if (d != null && MessageDigest.isEqual(d.sha256(), digest)) {
            return Optional.ofNullable(d.password());
        }
        String password;
        try {
            byte[] plain = crypto.decrypt(cipher.get(), AgeKeys.load(Path.of(keysDir, "age.key")));
            password = EnvFile.parse(plain).entries().stream().filter(e -> BIND_PASSWORD.equals(e.key()))
                    .map(EnvEntry::value).findFirst().orElse(null);
        } catch (RuntimeException e) {
            // poruka iznimke dešifriranja ne sadrži tajnu, ali se ne prosljeđuje (samo opis)
            throw new LdapUnavailableException("Bind lozinka LDAP-a (secrets/ldap.age) se ne može dešifrirati");
        }
        cache = new Decrypted(digest, password);
        return Optional.ofNullable(password);
    }

    /** Zapis {@code secrets/ldap.age} ({@code .env} oblik) za commit; šifrira se primateljima klastera. */
    public static byte[] encryptPassword(AgeCrypto crypto, String password, java.util.List<String> recipients) {
        EnvFile env = new EnvFile(java.util.List.of()).with(BIND_PASSWORD, password);
        return crypto.encrypt(env.serialize(), recipients);
    }

    private static byte[] sha256(byte[] b) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(b);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
