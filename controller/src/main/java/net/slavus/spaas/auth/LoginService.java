package net.slavus.spaas.auth;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.LoginResult.NeedEnroll;
import net.slavus.spaas.auth.LoginResult.NeedTotp;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.auth.LoginResult.Refused;
import net.slavus.spaas.auth.LoginResult.Throttled;
import net.slavus.spaas.auth.LoginResult.Unavailable;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.rbac.Assignment;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Rbac;
import net.slavus.spaas.rbac.RbacConfig;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.rbac.RbacYaml;
import net.slavus.spaas.rbac.Scope;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Prijava: lokalni račun (argon2id) ili vanjski ({@link ExternalAuthenticator}), zatim TOTP u drugom koraku s
 * kratkotrajnom kartom ({@link LoginTickets}). Redoslijed: oblik unosa, throttle, lokalni račun (i
 * {@link #DUMMY_HASH} kad ne postoji), vanjski račun, onemogućen račun, uloge, TOTP. Postoji li račun i je li lokalan
 * ne otkriva se prije ispravne lozinke.
 */
@ApplicationScoped
public class LoginService {

    private static final Logger LOG = Logger.getLogger(LoginService.class);

    /** Hash za usporedbu kad korisnik ne postoji, da vrijeme odgovora ne otkriva postojanje računa. */
    static final String DUMMY_HASH = PasswordHasher.hash("nepostojeci-korisnik".toCharArray());
    static final String GENERIC_FAILURE = "Neispravno korisničko ime ili lozinka";
    static final String TICKET_EXPIRED = "Prijava je istekla, prijavi se ponovno";
    static final String WRONG_CODE = "Neispravan kod";
    static final String NO_ROLES = "Korisnik nema nijednu ulogu";
    static final String RBAC_INVALID = "Konfiguracija prava (cluster/rbac.yml) nije ispravna; prijava je moguća"
            + " samo računom breakglass";
    static final int MAX_USERNAME = 64;
    static final int MAX_PASSWORD = 1024;
    public static final int MIN_PASSWORD = 12;
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    /** Provjera lozinke prema hashu (u testu zamjenjiva, da se izbroji računanje argon2). */
    @FunctionalInterface
    interface PasswordVerifier {
        boolean verify(char[] password, String hash);
    }

    /**
     * Efektivna prava korisnika za prijavu. Baca {@link RbacInvalidException} kad {@code rbac.yml} nije ispravan ili
     * nije dostupan. Zamjenjuje ga {@code RbacService} (Task 6).
     */
    @FunctionalInterface
    interface GrantsSource {
        Grants grants(String username, String source, Set<String> groups);
    }

    public enum PasswordChange { OK, WRONG_PASSWORD, TOO_SHORT, TOO_LONG, NOT_LOCAL, THROTTLED }

    @Inject
    UserStore users;

    @Inject
    SessionStore sessions;

    @Inject
    Audit audit;

    @Inject
    TotpKey totpKey;

    @Inject
    LoginThrottle throttle;

    @Inject
    LoginTickets tickets;

    @Inject
    Breakglass breakglass;

    @Inject
    ExternalAuthenticator external;

    @Inject
    Instance<GitStore> git;

    @ConfigProperty(name = "spaas.auth.totp-required", defaultValue = "true")
    boolean totpRequired;

    @ConfigProperty(name = "spaas.auth.totp-issuer", defaultValue = "spaas")
    String issuer;

    Clock clock = Clock.systemUTC();
    PasswordVerifier verifier = PasswordHasher::verify;
    GrantsSource grantsSource;

    @PostConstruct
    void init() {
        grantsSource = this::gitGrants;
    }

    public LoginResult login(String username, char[] password, String ip) {
        String user = username == null ? "" : username.strip();
        if (!USERNAME.matcher(user).matches() || password == null || password.length > MAX_PASSWORD) {
            audit.record(auditName(user), "prijava odbijena", null, "neispravan unos", ip);
            return new Refused(GENERIC_FAILURE);
        }
        Optional<Duration> wait = throttle.blocked(user, ip);
        if (wait.isPresent()) {
            audit.record(user, "prijava odbijena", null, "privremeno blokirano (previše neuspjelih pokušaja)", ip);
            return new Throttled(wait.get());
        }

        Optional<UserStore.LocalUser> local = users.find(user);
        boolean passwordOk = verifier.verify(password, local.map(UserStore.LocalUser::passwordHash).orElse(DUMMY_HASH));
        Principal principal;
        String displayName;
        if (local.isPresent()) {
            if (!passwordOk) {
                return failed(user, ip, "pogrešna lozinka");
            }
            principal = new Principal(local.get().username(), Principal.LOCAL, Set.of(), null);
        } else if (Breakglass.USER.equals(user)) {
            // breakglass je samo lokalni račun: vanjski račun tog imena nikad ne dobiva njegova prava
            return failed(user, ip, "pogrešna lozinka");
        } else {
            Optional<ExternalAuthenticator.ExternalUser> ext;
            try {
                ext = external.authenticate(user, password);
            } catch (AuthUnavailableException e) {
                audit.record(user, "prijava odbijena", null, "vanjski izvor računa nije dostupan", ip);
                return new Unavailable(e.getMessage() == null || e.getMessage().isBlank()
                        ? "Prijava trenutno nije moguća" : e.getMessage());
            }
            if (ext.isEmpty()) {
                return failed(user, ip, "pogrešna lozinka");
            }
            principal = new Principal(ext.get().username(), Principal.LDAP, ext.get().groups(), null);
        }

        if (local.isPresent() && local.get().disabled()) {
            audit.record(user, "prijava odbijena", null, "račun je onemogućen", ip);
            return new Refused("Račun je onemogućen");
        }
        Optional<Refused> noAccess = checkGrants(principal, ip);
        if (noAccess.isPresent()) {
            return noAccess.get();
        }

        if (local.isPresent() && local.get().totpEnabled()) {
            return new NeedTotp(tickets.issue(LoginTickets.Kind.TOTP, principal, null).id());
        }
        if (local.isPresent() && totpRequired) {
            String secret = Totp.newSecret();
            LoginTickets.Ticket t = tickets.issue(LoginTickets.Kind.ENROLL, principal, secret);
            return new NeedEnroll(t.id(), secret, Totp.uri(issuer, principal.username(), secret));
        }
        return complete(principal, ip);
    }

    /** Drugi korak: TOTP kod za kartu iz {@link #login}. */
    public LoginResult totp(String ticket, String code, String ip) {
        Optional<LoginTickets.Ticket> t = tickets.peek(ticket, LoginTickets.Kind.TOTP);
        if (t.isEmpty()) {
            return new Refused(TICKET_EXPIRED);
        }
        String user = t.get().principal().username();
        Optional<Duration> wait = throttle.blocked(user, ip);
        if (wait.isPresent()) {
            tickets.remove(t.get().id());
            audit.record(user, "prijava odbijena", null, "privremeno blokirano (previše neuspjelih pokušaja)", ip);
            return new Throttled(wait.get());
        }
        Optional<UserStore.LocalUser> u = users.find(user);
        if (u.isEmpty() || u.get().disabled() || !u.get().totpEnabled()) {
            tickets.remove(t.get().id());
            return new Refused(TICKET_EXPIRED);
        }
        String secret = new String(totpKey.open(u.get().totpSecret()), StandardCharsets.US_ASCII);
        OptionalLong step = Totp.verify(secret, code, clock.instant(), u.get().totpLastStep());
        if (step.isEmpty() || !users.advanceTotpStep(user, step.getAsLong())) {
            return wrongCode(t.get(), ip);
        }
        if (!tickets.consume(t.get())) {
            return new Refused(TICKET_EXPIRED);
        }
        return complete(t.get().principal(), ip);
    }

    /** Drugi korak pri prvoj prijavi: potvrda nove TOTP tajne prvim kodom; tek tada se tajna upisuje. */
    public LoginResult enroll(String ticket, String code, String ip) {
        Optional<LoginTickets.Ticket> t = tickets.peek(ticket, LoginTickets.Kind.ENROLL);
        if (t.isEmpty()) {
            return new Refused(TICKET_EXPIRED);
        }
        String user = t.get().principal().username();
        Optional<Duration> wait = throttle.blocked(user, ip);
        if (wait.isPresent()) {
            tickets.remove(t.get().id());
            audit.record(user, "prijava odbijena", null, "privremeno blokirano (previše neuspjelih pokušaja)", ip);
            return new Throttled(wait.get());
        }
        Optional<UserStore.LocalUser> u = users.find(user);
        if (u.isEmpty() || u.get().disabled() || u.get().totpEnabled()) {
            tickets.remove(t.get().id());
            return new Refused(TICKET_EXPIRED);
        }
        OptionalLong step = Totp.verify(t.get().secret(), code, clock.instant(), 0);
        if (step.isEmpty()) {
            return wrongCode(t.get(), ip);
        }
        if (!tickets.consume(t.get())) {
            return new Refused(TICKET_EXPIRED);
        }
        users.enableTotp(user, totpKey.seal(t.get().secret().getBytes(StandardCharsets.US_ASCII)), step.getAsLong());
        audit.record(user, "TOTP upisan", null, null, ip);
        return complete(t.get().principal(), ip);
    }

    /**
     * Promjena vlastite lozinke (samo lokalni računi): stara lozinka, nova najmanje {@value #MIN_PASSWORD} znakova.
     * Opoziva ostale sesije korisnika; za breakglass briše početnu datoteku.
     */
    public PasswordChange changePassword(Principal p, char[] oldPassword, char[] newPassword, String currentToken,
            String ip) {
        if (!p.local()) {
            return PasswordChange.NOT_LOCAL;
        }
        String user = p.username();
        if (throttle.blocked(user, ip).isPresent()) {
            return PasswordChange.THROTTLED;
        }
        if (oldPassword == null || newPassword == null || oldPassword.length > MAX_PASSWORD) {
            return PasswordChange.WRONG_PASSWORD;
        }
        Optional<String> hash = users.passwordHash(user);
        if (hash.isEmpty() || !verifier.verify(oldPassword, hash.get())) {
            throttle.fail(user, ip);
            audit.record(user, "lozinka nije promijenjena", null, "pogrešna stara lozinka", ip);
            return PasswordChange.WRONG_PASSWORD;
        }
        if (newPassword.length < MIN_PASSWORD) {
            return PasswordChange.TOO_SHORT;
        }
        if (newPassword.length > MAX_PASSWORD) {
            return PasswordChange.TOO_LONG;
        }
        users.setPassword(user, newPassword);
        sessions.deleteOthers(user, currentToken);
        if (Breakglass.USER.equals(user)) {
            breakglass.passwordChanged();
        }
        audit.record(user, "lozinka promijenjena", null, null, ip);
        return PasswordChange.OK;
    }

    /** Efektivna prava principala (za breakglass uvijek {@link Rbac#breakglass()}). */
    public Grants grants(Principal p) {
        if (p.local() && Breakglass.USER.equals(p.username())) {
            return Rbac.breakglass();
        }
        return grantsSource.grants(p.username(), p.source(), p.groups());
    }

    private Optional<Refused> checkGrants(Principal p, String ip) {
        Grants g;
        try {
            g = grants(p);
        } catch (RbacInvalidException e) {
            audit.record(p.username(), "prijava odbijena", null, "rbac.yml nije ispravan", ip);
            return Optional.of(new Refused(RBAC_INVALID));
        }
        if (!g.any()) {
            audit.record(p.username(), "prijava odbijena", null, "nema nijednu ulogu", ip);
            return Optional.of(new Refused(NO_ROLES));
        }
        return Optional.empty();
    }

    private LoginResult complete(Principal p, String ip) {
        throttle.success(p.username(), ip);
        String token = sessions.create(p);
        if (p.local()) {
            users.touchLogin(p.username(), clock.instant());
        }
        if (p.local() && Breakglass.USER.equals(p.username())) {
            breakglass.used(clock.instant());
            audit.record(p.username(), "prijava breakglass", null, null, ip);
        } else {
            audit.record(p.username(), "prijava", null, p.source(), ip);
        }
        return new Ok(token);
    }

    private LoginResult failed(String user, String ip, String reason) {
        throttle.fail(user, ip);
        audit.record(user, "prijava odbijena", null, reason, ip);
        return new Refused(GENERIC_FAILURE);
    }

    private LoginResult wrongCode(LoginTickets.Ticket t, String ip) {
        String user = t.principal().username();
        tickets.failed(t);
        throttle.fail(user, ip);
        audit.record(user, "prijava odbijena", null, "neispravan TOTP kod", ip);
        return new Refused(WRONG_CODE);
    }

    /** Korisničko ime za audit neuspjele prijave: samo dopušteni znakovi, najviše 64. */
    private static String auditName(String user) {
        String cut = user.length() > MAX_USERNAME ? user.substring(0, MAX_USERNAME) : user;
        return cut.replaceAll("[^A-Za-z0-9._-]", "?");
    }

    /**
     * Prava iz {@code cluster/rbac.yml} u gitu (do Taska 6). Dok datoteke nema (prije {@code RbacBootstrap} iz
     * Taska 6, koji svakom postojećem lokalnom korisniku zapisuje {@code admin} na klasteru), lokalni korisnik dobiva
     * upravo tu dodjelu, kao i dosad, kad je svaki prijavljeni korisnik smio sve. Nedostupan repo je greška.
     */
    private Grants gitGrants(String user, String source, Set<String> groups) {
        GitStore g;
        Optional<byte[]> raw;
        try {
            g = git.get();
            raw = g.read(RepoPaths.rbacYml());
        } catch (RuntimeException e) {
            LOG.warnf("rbac.yml se ne može pročitati: %s", e.getMessage());
            throw new RbacInvalidException("rbac.yml se ne može pročitati");
        }
        RbacConfig cfg;
        if (raw.isPresent()) {
            cfg = RbacYaml.parse(raw.get());
        } else if (Principal.LOCAL.equals(source)) {
            cfg = new RbacConfig(RbacConfig.empty().roles(), List.of(new Assignment(user, "admin", Scope.CLUSTER)),
                    null);
        } else {
            cfg = RbacConfig.empty();
        }
        Map<String, ServiceSpec> services;
        try {
            services = ClusterState.load(g).services();
        } catch (RuntimeException e) {
            // bez servisa nema ni app.yml admins: manje prava, nikad više
            services = Map.of();
        }
        return Rbac.grants(user, groups, cfg, services);
    }
}
