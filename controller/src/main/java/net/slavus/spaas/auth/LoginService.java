package net.slavus.spaas.auth;

import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.LoginResult.NeedEnroll;
import net.slavus.spaas.auth.LoginResult.NeedTotp;
import net.slavus.spaas.auth.LoginResult.Ok;
import net.slavus.spaas.auth.LoginResult.Refused;
import net.slavus.spaas.auth.LoginResult.Throttled;
import net.slavus.spaas.auth.LoginResult.Unavailable;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Rbac;
import net.slavus.spaas.rbac.RbacInvalidException;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Prijava: lokalni račun (argon2id) ili vanjski ({@link ExternalAuthenticator}), zatim TOTP u drugom koraku s
 * kratkotrajnom kartom ({@link LoginTickets}). Redoslijed: oblik unosa, throttle, lokalni račun (i
 * {@link #DUMMY_HASH} kad ne postoji), vanjski račun, onemogućen račun, uloge, TOTP. Postoji li račun i je li lokalan
 * ne otkriva se prije ispravne lozinke.
 *
 * <p>Neautenticirani zahtjevi ne smiju bez granice trošiti argon2 ni audit: argon2 računa najviše
 * {@value #MAX_CONCURRENT_HASHES} prijava istodobno, a blokiran pokušaj i neispravan unos bilježe se u audit najviše
 * jednom po adresi u prozoru throttlea (pogrešne lozinke ograničava throttle po adresi).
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
    static final String BUSY = "Previše istodobnih prijava, pokušaj ponovno za nekoliko sekundi";
    static final String TOTP_UNAVAILABLE = "Provjera TOTP koda trenutno nije moguća; obavijesti administratora";
    static final String THROTTLED_DETAIL = "privremeno blokirano (previše neuspjelih pokušaja)";
    static final int MAX_USERNAME = 64;
    public static final int MAX_PASSWORD = 1024;
    public static final int MIN_PASSWORD = 12;
    /** Argon2id s 19 MiB po računanju: istodobna računanja su ograničena (memorija kontrolera). */
    static final int MAX_CONCURRENT_HASHES = 4;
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

    public enum PasswordChange { OK, WRONG_PASSWORD, TOO_SHORT, TOO_LONG, NOT_LOCAL, THROTTLED, BUSY }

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

    @ConfigProperty(name = "spaas.auth.totp-required", defaultValue = "true")
    boolean totpRequired;

    @ConfigProperty(name = "spaas.auth.totp-issuer", defaultValue = "spaas")
    String issuer;

    Clock clock = Clock.systemUTC();
    PasswordVerifier verifier = PasswordHasher::verify;
    GrantsSource grantsSource;
    final Semaphore hashing = new Semaphore(MAX_CONCURRENT_HASHES, true);
    /** Koliko prijava čeka slobodno argon2 računanje prije 503. */
    Duration hashWait = Duration.ofSeconds(10);

    @Inject
    Instance<net.slavus.spaas.rbac.RbacState> rbacState;

    @PostConstruct
    void init() {
        // isti izvor kao provjera prava na endpointima (AuthorizationFilter), da prijava i pristup ne odstupaju
        grantsSource = (user, source, groups) -> rbacState.get().grants(user, source, groups);
    }

    public LoginResult login(String username, char[] password, String ip) {
        String user = username == null ? "" : username.strip();
        if (!USERNAME.matcher(user).matches() || password == null || password.length > MAX_PASSWORD) {
            if (throttle.firstNotice("neispravan-unos", ip)) {
                audit.record(auditName(user), "prijava odbijena", null, "neispravan unos", ip);
            }
            return new Refused(GENERIC_FAILURE);
        }
        Optional<Duration> wait = throttle.blocked(user, ip);
        if (wait.isPresent()) {
            return throttled(user, ip, wait.get());
        }

        // lokalni račun bez obzira na velika i mala slova: ime koje odgovara lokalnom računu nikad ne ide u LDAP (inače
        // bi LDAP račun „ADMIN“ preuzeo prava, poslove i ključ lokalnog „admin“)
        Optional<UserStore.LocalUser> local = users.find(user);
        if (local.isEmpty()) {
            local = users.findNameIgnoreCase(user).flatMap(users::find);
        }
        Optional<Boolean> passwordOk = verify(password,
                local.map(UserStore.LocalUser::passwordHash).orElse(DUMMY_HASH));
        if (passwordOk.isEmpty()) {
            return new Unavailable(BUSY);
        }
        Principal principal;
        String externalState = null;
        if (local.isPresent()) {
            if (!passwordOk.get()) {
                LoginResult refused = failed(user, ip, "pogrešna lozinka");
                // dok vanjski izvor (LDAP) ne radi, nepoznato ime dobiva 503: isti odgovor i za lokalno ime
                Optional<String> outage = external.outage();
                return outage.isPresent() ? new Unavailable(outage.get()) : refused;
            }
            principal = new Principal(local.get().username(), Principal.LOCAL, Set.of(), null);
        } else if (Breakglass.isName(user)) {
            // breakglass je samo lokalni račun (bez obzira na velika i mala slova): vanjski račun tog imena nikad
            // ne dobiva njegova prava
            LoginResult refused = failed(user, ip, "pogrešna lozinka");
            Optional<String> outage = external.outage();
            return outage.isPresent() ? new Unavailable(outage.get()) : refused;
        } else {
            Optional<ExternalAuthenticator.ExternalUser> ext;
            externalState = external.stateToken();
            try {
                ext = external.authenticate(user, password);
            } catch (AuthUnavailableException e) {
                // ispad izvora nije pogrešna lozinka: ne broji se u throttle (korisnici ne ostaju blokirani nakon
                // oporavka, a adresa s mnogo korisnika iza NAT-a ne blokira se); u audit najviše jednom po adresi
                if (throttle.firstNotice("izvor-nedostupan", ip)) {
                    audit.record(user, "prijava odbijena", null, "vanjski izvor računa nije dostupan", ip);
                }
                return new Unavailable(e.getMessage() == null || e.getMessage().isBlank()
                        ? "Prijava trenutno nije moguća" : e.getMessage());
            }
            if (ext.isEmpty()) {
                return failed(user, ip, "pogrešna lozinka");
            }
            String returned = ext.get().username();
            // vanjski izvor ne smije podmetnuti drugo ime (npr. breakglass ili tuđi račun) od upisanog
            if (returned == null || !USERNAME.matcher(returned).matches() || !returned.equalsIgnoreCase(user)
                    || Breakglass.isName(returned) || users.findNameIgnoreCase(returned).isPresent()) {
                LOG.warnf("Vanjski izvor računa za '%s' vratio je drugo ili neispravno ime; prijava odbijena.", user);
                return failed(user, ip, "vanjski izvor vratio drugo ime");
            }
            principal = new Principal(returned, Principal.LDAP, ext.get().groups(), null);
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
            return new NeedTotp(tickets.issue(LoginTickets.Kind.TOTP, principal, null, ip).id());
        }
        if (local.isPresent() && totpRequired) {
            String secret = Totp.newSecret();
            LoginTickets.Ticket t = tickets.issue(LoginTickets.Kind.ENROLL, principal, secret, ip);
            return new NeedEnroll(t.id(), secret, Totp.uri(issuer, principal.username(), secret));
        }
        if (externalState != null) {
            return completeExternal(principal, ip, externalState);
        }
        return complete(principal, ip);
    }

    /**
     * Vanjski račun: sesija vrijedi samo ako se postavke izvora (adresa, povjerenje) nisu promijenile od provjere
     * lozinke. Provjera ide nakon upisa sesije, pa promjena s opozivom LDAP sesija u međuvremenu ne propušta ovu.
     */
    private LoginResult completeExternal(Principal p, String ip, String state) {
        LoginResult r = complete(p, ip);
        if (r instanceof Ok ok && !state.equals(external.stateToken())) {
            sessions.delete(ok.token());
            LOG.infof("Postavke vanjskog izvora promijenile su se tijekom prijave %s; sesija je opozvana.", p.username());
            return new Unavailable("Postavke LDAP-a su se upravo promijenile; prijavi se ponovno");
        }
        return r;
    }

    /** Drugi korak: TOTP kod za kartu iz {@link #login}. */
    public LoginResult totp(String ticket, String code, String ip) {
        Optional<LoginTickets.Ticket> t = tickets.peek(ticket, LoginTickets.Kind.TOTP, ip);
        if (t.isEmpty()) {
            return new Refused(TICKET_EXPIRED);
        }
        String user = t.get().principal().username();
        Optional<LoginResult> blocked = secondStepBlocked(t.get(), ip);
        if (blocked.isPresent()) {
            return blocked.get();
        }
        Optional<UserStore.LocalUser> u = users.find(user);
        if (u.isEmpty() || u.get().disabled() || !u.get().totpEnabled()) {
            tickets.remove(t.get().id());
            return new Refused(TICKET_EXPIRED);
        }
        String secret;
        try {
            secret = new String(totpKey.open(u.get().totpSecret()), StandardCharsets.US_ASCII);
        } catch (RuntimeException e) {
            LOG.errorf("TOTP tajna korisnika %s se ne može dešifrirati (nedostaje ili je zamijenjen %s/%s): %s",
                    user, "<keys-dir>", TotpKey.FILE, e.getMessage());
            return new Unavailable(TOTP_UNAVAILABLE);
        }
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
        Optional<LoginTickets.Ticket> t = tickets.peek(ticket, LoginTickets.Kind.ENROLL, ip);
        if (t.isEmpty()) {
            return new Refused(TICKET_EXPIRED);
        }
        String user = t.get().principal().username();
        Optional<LoginResult> blocked = secondStepBlocked(t.get(), ip);
        if (blocked.isPresent()) {
            return blocked.get();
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
        byte[] sealed;
        try {
            sealed = totpKey.seal(t.get().secret().getBytes(StandardCharsets.US_ASCII));
        } catch (RuntimeException e) {
            LOG.errorf("TOTP tajna se ne može šifrirati (%s/%s): %s", "<keys-dir>", TotpKey.FILE, e.getMessage());
            return new Unavailable(TOTP_UNAVAILABLE);
        }
        if (!users.enableTotp(user, sealed, step.getAsLong())) {
            // istodobni upis drugom kartom: postojeća tajna ostaje, ova prijava ne prolazi
            return new Refused(TICKET_EXPIRED);
        }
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
        Optional<Boolean> ok = hash.isEmpty() ? Optional.of(false) : verify(oldPassword, hash.get());
        if (ok.isEmpty()) {
            return PasswordChange.BUSY;
        }
        if (!ok.get()) {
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

    /** Efektivna prava principala (za lokalni breakglass uvijek {@link Rbac#breakglass()}). */
    public Grants grants(Principal p) {
        if (p.local() && Breakglass.USER.equals(p.username())) {
            return Rbac.breakglass();
        }
        return grantsSource.grants(p.username(), p.source(), p.groups());
    }

    /** Argon2 uz ograničenje istodobnosti; prazno kad je kontroler prezauzet. */
    private Optional<Boolean> verify(char[] password, String hash) {
        boolean acquired;
        try {
            acquired = hashing.tryAcquire(hashWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            acquired = false;
        }
        if (!acquired) {
            return Optional.empty();
        }
        try {
            return Optional.of(verifier.verify(password, hash));
        } finally {
            hashing.release();
        }
    }

    /** Throttle drugog koraka: par i adresa, pa broj pogrešnih kodova korisnika s bilo koje adrese. */
    private Optional<LoginResult> secondStepBlocked(LoginTickets.Ticket t, String ip) {
        String user = t.principal().username();
        Optional<Duration> wait = throttle.blocked(user, ip);
        if (wait.isEmpty()) {
            wait = throttle.totpBlocked(user);
        }
        if (wait.isEmpty()) {
            return Optional.empty();
        }
        tickets.remove(t.id());
        return Optional.of(throttled(user, ip, wait.get()));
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

    /** Blokiran pokušaj: u audit samo prvi put u prozoru s te adrese (bez obzira na ime). */
    private LoginResult throttled(String user, String ip, Duration wait) {
        if (throttle.firstNotice("blokirano", ip)) {
            audit.record(user, "prijava odbijena", null, THROTTLED_DETAIL, ip);
        }
        return new Throttled(wait);
    }

    private LoginResult failed(String user, String ip, String reason) {
        throttle.fail(user, ip);
        audit.record(user, "prijava odbijena", null, reason, ip);
        breakglassFailure(user);
        return new Refused(GENERIC_FAILURE);
    }

    private LoginResult wrongCode(LoginTickets.Ticket t, String ip) {
        String user = t.principal().username();
        tickets.failed(t);
        throttle.fail(user, ip);
        throttle.totpFail(user);
        audit.record(user, "prijava odbijena", null, "neispravan TOTP kod", ip);
        breakglassFailure(user);
        return new Refused(WRONG_CODE);
    }

    /** Niz neuspjeha breakglassa s bilo koje adrese diže pažnju (do pregleda). */
    private void breakglassFailure(String user) {
        if (Breakglass.isName(user) && throttle.breakglassFail()) {
            breakglass.attacked(clock.instant());
            LOG.warn("Niz neuspjelih prijava računom breakglass.");
        }
    }

    /** Korisničko ime za audit neuspjele prijave: samo dopušteni znakovi, najviše 64. */
    private static String auditName(String user) {
        String cut = user.length() > MAX_USERNAME ? user.substring(0, MAX_USERNAME) : user;
        return cut.replaceAll("[^A-Za-z0-9._-]", "?");
    }
}
