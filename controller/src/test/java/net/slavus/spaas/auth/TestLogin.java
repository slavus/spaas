package net.slavus.spaas.auth;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.rbac.Assignment;
import net.slavus.spaas.rbac.LdapSettings;
import net.slavus.spaas.rbac.Rbac;
import net.slavus.spaas.rbac.RbacConfig;
import net.slavus.spaas.rbac.Scope;

/** {@link LoginService} s ovisnostima izvan Quarkusa (SQLite iz {@code TestDb}, pomični sat), za testove. */
final class TestLogin {

    /** Sat koji test pomiče. */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-11T10:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    final MutableClock clock = new MutableClock();
    final DataSource ds;
    final UserStore users = new UserStore();
    final SessionStore sessions = new SessionStore();
    final Audit audit;
    final LoginService login = new LoginService();
    final TotpKey totpKey;
    /** Korisnici s ulogom admin na klasteru (ostali nemaju nijednu ulogu). */
    final java.util.Set<String> admins = new java.util.HashSet<>();
    /** Kad nije null, izračun prava baca ovu grešku (neispravan rbac.yml). */
    RuntimeException rbacError;
    ExternalAuthenticator external = (u, p) -> Optional.empty();
    int hasherCalls;
    int externalCalls;
    final Breakglass breakglass = new Breakglass();

    TestLogin(DataSource ds, Path keysDir) {
        this.ds = ds;
        users.ds = ds;
        users.adminPassword = Optional.empty();
        sessions.ds = ds;
        sessions.clock = clock;
        audit = TestAudit.of(ds);
        totpKey = new TotpKey(keysDir.resolve("totp.key"));
        breakglass.users = users;
        breakglass.flags = new AuthFlags(ds);
        breakglass.audit = audit;
        breakglass.keysDir = keysDir.toString();
        breakglass.envPassword = Optional.empty();
        login.breakglass = breakglass;
        login.users = users;
        login.sessions = sessions;
        login.audit = audit;
        login.totpKey = totpKey;
        login.throttle = new LoginThrottle(clock);
        login.tickets = new LoginTickets(clock);
        login.clock = clock;
        login.totpRequired = false;
        login.issuer = "spaas";
        login.external = (u, p) -> {
            externalCalls++;
            return external.authenticate(u, p);
        };
        login.verifier = (pw, hash) -> {
            hasherCalls++;
            return PasswordHasher.verify(pw, hash);
        };
        login.grantsSource = (user, source, groups) -> {
            if (rbacError != null) {
                throw rbacError;
            }
            List<Assignment> a = admins.contains(user) ? List.of(new Assignment(user, "admin", Scope.CLUSTER))
                    : List.of();
            return Rbac.grants(user, groups, new RbacConfig(RbacConfig.empty().roles(), a, LdapSettings.defaults()),
                    Map.of());
        };
    }

    /** Lokalni korisnik s ulogom admin. */
    void admin(String user, String password) {
        users.create(user, password.toCharArray());
        admins.add(user);
    }

    String currentCode(String secret) {
        return Totp.code(secret, clock.instant().getEpochSecond() / Totp.PERIOD_SECONDS);
    }

    Set<String> auditActions(String user) {
        java.util.Set<String> out = new java.util.HashSet<>();
        audit.query(user, null, null, null, 200).entries().forEach(e -> out.add(e.action()));
        return out;
    }
}
