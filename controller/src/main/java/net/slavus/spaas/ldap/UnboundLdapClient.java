package net.slavus.spaas.ldap;

import com.unboundid.ldap.sdk.ExtendedResult;
import com.unboundid.ldap.sdk.Filter;
import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPConnectionOptions;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.LDAPSearchException;
import com.unboundid.ldap.sdk.LDAPURL;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchRequest;
import com.unboundid.ldap.sdk.SearchResult;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;
import com.unboundid.ldap.sdk.SimpleBindRequest;
import com.unboundid.ldap.sdk.extensions.StartTLSExtendedRequest;
import com.unboundid.util.ssl.SSLUtil;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import net.slavus.spaas.rbac.LdapSettings;
import org.jboss.logging.Logger;

/**
 * {@link LdapClient} nad UnboundID LDAP SDK-om (čista Java, bez JNDI-ja i refleksije).
 *
 * <p>Pravila:
 * <ul>
 *   <li>{@code ldaps://} uvijek; {@code ldap://} samo uz StartTLS ({@link #urlProblem}). Nešifrirani
 *       {@code ldap://} dopušta samo {@code spaas.ldap.allow-plain} (razvoj i testovi, u produkciji isključeno).</li>
 *   <li>TLS provjerava lanac (CA iz {@code caCertPem} ili sistemski truststore) i ime hosta; „vjeruj svima“ ne
 *       postoji.</li>
 *   <li>Uspostava veze (TCP, TLS rukovanje, StartTLS i servisni bind) ima {@value #CONNECT_MS} ms po koraku, a
 *       pretraga i bind korisnika {@value #OPERATION_MS} ms, pa nedostupan ili nijem poslužitelj ne drži prijavu.</li>
 *   <li>Ime korisnika ulazi u filtar samo kroz {@link Filter#createEqualityFilter} (escape).</li>
 * </ul>
 */
@ApplicationScoped
public class UnboundLdapClient implements LdapClient {

    private static final Logger LOG = Logger.getLogger(UnboundLdapClient.class);

    static final int CONNECT_MS = 5_000;
    static final long OPERATION_MS = 10_000;
    /** Najviše grupa po korisniku i korisnika u testu veze. */
    static final int MAX_RESULTS = 1_000;
    /** Najviše upozorenja „nema grupe“ u testu veze. */
    static final int MAX_WARNINGS = 5;

    /** Rok cijele prijave ili upita jednog korisnika (svi koraci zajedno). */
    static final long CALL_DEADLINE_MS = 15_000;
    /** Rok cijele sinkronizacije (svi korisnici) i testa veze. */
    static final long SYNC_DEADLINE_MS = 5 * 60_000;
    static final long TEST_DEADLINE_MS = 30_000;

    int connectMs = CONNECT_MS;
    long operationMs = OPERATION_MS;
    long callDeadlineMs = CALL_DEADLINE_MS;
    long syncDeadlineMs = SYNC_DEADLINE_MS;

    /** Nešifrirani {@code ldap://} bez StartTLS-a: samo razvoj ({@code %dev}, {@code %stack}) i testovi. */
    @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.ldap.allow-plain", defaultValue = "false")
    boolean allowPlain;

    /**
     * Zašto se na {@code s.url()} ne smije spojiti, ili null: shema {@code ldap://} ili {@code ldaps://}, host, a
     * nešifrirani {@code ldap://} samo uz StartTLS (ili uz {@code allowPlain}, samo za razvoj i testove).
     */
    public static String urlProblem(LdapSettings s, boolean allowPlain) {
        String url = s.url();
        if (url == null || url.isBlank()) {
            return "LDAP URL nije postavljen";
        }
        LDAPURL parsed;
        try {
            parsed = new LDAPURL(url.strip());
        } catch (LDAPException e) {
            return "LDAP URL nije ispravan: " + url;
        }
        if (parsed.getHost() == null || parsed.getHost().isBlank()) {
            return "LDAP URL nema host: " + url;
        }
        if ("ldap".equals(parsed.getScheme()) && !s.startTls() && !allowPlain) {
            return "Nešifrirani ldap:// nije dopušten: koristi ldaps:// ili uključi StartTLS";
        }
        return null;
    }

    @Override
    public Optional<LdapUser> authenticate(LdapSettings s, String bindPassword, String username, char[] password)
            throws LdapUnavailableException {
        // prazna lozinka bi bila neautenticirani bind (RFC 4513 5.1.2), koji mnogi poslužitelji prihvaćaju
        if (password == null || password.length == 0 || username == null || username.isEmpty()) {
            return Optional.empty();
        }
        try (Session session = open(s, bindPassword, callDeadlineMs)) {
            Optional<SearchResultEntry> entry = findUser(session, s, username);
            if (entry.isEmpty() || !uidMatches(s, entry.get(), username)) {
                return Optional.empty();
            }
            if (!bindAs(session, entry.get().getDN(), password)) {
                return Optional.empty();
            }
            // grupe čita servisni račun (korisnik često ne smije čitati grupe)
            serviceBind(session, s, bindPassword);
            return Optional.of(toUser(session, s, entry.get(), username));
        } catch (MultipleMatches e) {
            return Optional.empty();
        }
    }

    @Override
    public Optional<LdapUser> lookup(LdapSettings s, String bindPassword, String username)
            throws LdapUnavailableException {
        try (Session session = open(s, bindPassword, callDeadlineMs)) {
            Optional<SearchResultEntry> entry = findUser(session, s, username);
            return entry.isEmpty() || !uidMatches(s, entry.get(), username) ? Optional.empty()
                    : Optional.of(toUser(session, s, entry.get(), username));
        } catch (MultipleMatches e) {
            return Optional.empty();
        }
    }

    @Override
    public List<LdapUser> lookupAll(LdapSettings s, String bindPassword, Collection<String> usernames)
            throws LdapUnavailableException {
        List<LdapUser> out = new ArrayList<>();
        if (usernames.isEmpty()) {
            return out;
        }
        try (Session session = open(s, bindPassword, syncDeadlineMs)) {
            for (String u : usernames) {
                try {
                    Optional<SearchResultEntry> entry = findUser(session, s, u);
                    if (entry.isPresent() && uidMatches(s, entry.get(), u)) {
                        out.add(toUser(session, s, entry.get(), u));
                    }
                } catch (MultipleMatches e) {
                    // ni prijava ne prolazi s dva računa istog imena
                }
            }
        }
        return out;
    }

    @Override
    public List<String> testConnection(LdapSettings s, String bindPassword) {
        List<String> lines = new ArrayList<>();
        Session session;
        try {
            session = connect(s, TEST_DEADLINE_MS);
        } catch (LdapUnavailableException e) {
            lines.add("greška " + e.getMessage());
            return lines;
        }
        try (session) {
            lines.add("ok " + describeConnection(session));
            serviceBind(session, s, bindPassword);
            lines.add("ok bind kao " + s.bindDn());
            lines.addAll(countUsers(session, s));
        } catch (LdapUnavailableException e) {
            lines.add("greška " + e.getMessage());
        }
        return lines;
    }

    @Override
    public java.util.Set<String> confirmMissing(LdapSettings s, String bindPassword,
            java.util.Map<String, String> dnByUser) throws LdapUnavailableException {
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        if (dnByUser.isEmpty()) {
            return missing;
        }
        Filter filter;
        try {
            filter = Filter.create(s.userFilter());
        } catch (LDAPException e) {
            throw new LdapUnavailableException("Filtar korisnika nije ispravan: " + s.userFilter());
        }
        try (Session session = open(s, bindPassword, syncDeadlineMs)) {
            for (var e : dnByUser.entrySet()) {
                // BASE pretraga na zapamćeni DN: nestao (NO_SUCH_OBJECT) ili više ne odgovara filtru (npr. onemogućen
                // račun u AD-u); svaka druga greška ruši cijelu sinkronizaciju
                SearchRequest req = new SearchRequest(e.getValue(), SearchScope.BASE, filter,
                        SearchRequest.NO_ATTRIBUTES);
                req.setSizeLimit(1);
                req.setResponseTimeoutMillis(session.ms(operationMs));
                try {
                    if (session.conn().search(req).getEntryCount() == 0) {
                        missing.add(e.getKey());
                    }
                } catch (LDAPSearchException ex) {
                    if (ex.getResultCode() == ResultCode.NO_SUCH_OBJECT) {
                        missing.add(e.getKey());
                    } else {
                        throw new LdapUnavailableException("Provjera korisnika nije uspjela: " + reason(ex), ex,
                                connectionProblem(ex.getResultCode()));
                    }
                }
            }
        }
        return missing;
    }

    /** Atribut imena zapisa sadrži upisano ime (bez obzira na slova); inače zapis nije taj korisnik. */
    private static boolean uidMatches(LdapSettings s, SearchResultEntry e, String typed) {
        String[] uids = e.getAttributeValues(s.uidAttr());
        if (uids == null || Arrays.stream(uids).noneMatch(typed::equalsIgnoreCase)) {
            LOG.warnf("LDAP: zapis %s nema %s jednak upisanom imenu; odbija se.", e.getDN(), s.uidAttr());
            return false;
        }
        return true;
    }

    /** Veza i servisni bind. */
    private Session open(LdapSettings s, String bindPassword, long deadlineMs) throws LdapUnavailableException {
        Session session = connect(s, deadlineMs);
        try {
            serviceBind(session, s, bindPassword);
            return session;
        } catch (LdapUnavailableException | RuntimeException e) {
            session.close();
            throw e;
        }
    }

    /** TCP (i TLS) veza, uz StartTLS kad je zadan; bez binda. */
    Session connect(LdapSettings s, long deadlineMs) throws LdapUnavailableException {
        long deadline = System.nanoTime() + deadlineMs * 1_000_000;
        String problem = urlProblem(s, allowPlain);
        if (problem != null) {
            throw new LdapUnavailableException(problem);
        }
        LDAPURL url;
        try {
            url = new LDAPURL(s.url().strip());
        } catch (LDAPException e) {
            throw new LdapUnavailableException("LDAP URL nije ispravan");
        }
        boolean ldaps = "ldaps".equals(url.getScheme());
        LDAPConnectionOptions o = new LDAPConnectionOptions();
        o.setConnectTimeoutMillis((int) Math.min(connectMs, deadlineMs));
        o.setResponseTimeoutMillis(operationMs);
        o.setUseSynchronousMode(true);
        o.setFollowReferrals(false);
        o.setAbandonOnTimeout(false);
        // ime hosta provjerava JSSE (TlsSocketFactory); SDK-ov verifier za IP adresu prihvaća i certifikat tuđeg imena
        String where = url.getHost() + ":" + url.getPort();
        LDAPConnection conn = null;
        try {
            if (ldaps) {
                SSLContext ctx = sslContext(s);
                conn = new LDAPConnection(new TlsSocketFactory(ctx.getSocketFactory(), connectMs), o,
                        url.getHost(), url.getPort());
            } else {
                conn = new LDAPConnection(o, url.getHost(), url.getPort());
                if (s.startTls()) {
                    StartTLSExtendedRequest req = new StartTLSExtendedRequest(
                            new TlsSocketFactory(sslContext(s).getSocketFactory(), connectMs));
                    req.setResponseTimeoutMillis(Math.min(connectMs, deadlineMs));
                    ExtendedResult r = conn.processExtendedOperation(req);
                    if (r.getResultCode() != ResultCode.SUCCESS) {
                        throw new LdapUnavailableException("StartTLS nije uspio (" + where + "): "
                                + r.getResultCode().getName());
                    }
                    if (conn.getSSLSession() == null) {
                        throw new LdapUnavailableException("StartTLS nije uspostavio TLS (" + where + ")");
                    }
                }
            }
            return new Session(conn, !ldaps && s.startTls(), deadline);
        } catch (LDAPException e) {
            close(conn);
            LOG.warnf("LDAP veza s %s nije uspjela: %s", where, e.getResultCode().getName());
            throw new LdapUnavailableException("LDAP nije dostupan (" + where + "): " + reason(e), e,
                    connectionProblem(e.getResultCode()) || e.getResultCode() == ResultCode.CONNECT_ERROR);
        } catch (LdapUnavailableException e) {
            close(conn);
            throw e;
        } catch (RuntimeException e) {
            close(conn);
            throw new LdapUnavailableException("LDAP veza s " + where + " nije uspjela", e, true);
        }
    }

    private void serviceBind(Session session, LdapSettings s, String bindPassword)
            throws LdapUnavailableException {
        if (s.bindDn() == null || s.bindDn().isBlank() || bindPassword == null || bindPassword.isEmpty()) {
            throw new LdapUnavailableException("Bind DN i lozinka servisnog računa nisu postavljeni");
        }
        SimpleBindRequest req = new SimpleBindRequest(s.bindDn(), bindPassword);
        req.setResponseTimeoutMillis(session.ms(connectMs));
        try {
            session.conn().bind(req);
        } catch (LDAPException e) {
            if (connectionProblem(e.getResultCode())) {
                throw new LdapUnavailableException("LDAP nije dostupan: " + reason(e), e, true);
            }
            LOG.warnf("Servisni bind kao %s nije uspio: %s", s.bindDn(), e.getResultCode().getName());
            throw new LdapUnavailableException("Servisni bind nije uspio (provjeri bind DN i lozinku): "
                    + e.getResultCode().getName());
        }
    }

    /** Bind kao korisnik; false za pogrešnu lozinku (i zaključan ili onemogućen račun). */
    private boolean bindAs(Session session, String dn, char[] password) throws LdapUnavailableException {
        ByteBuffer encoded = StandardCharsets.UTF_8.encode(CharBuffer.wrap(password));
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        if (encoded.hasArray()) {
            Arrays.fill(encoded.array(), (byte) 0);
        }
        try {
            SimpleBindRequest req = new SimpleBindRequest(dn, bytes);
            req.setResponseTimeoutMillis(session.ms(operationMs));
            session.conn().bind(req);
            return true;
        } catch (LDAPException e) {
            if (connectionProblem(e.getResultCode())) {
                throw new LdapUnavailableException("LDAP nije dostupan: " + reason(e), e, true);
            }
            return false;
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    /** Korisnik po imenu: točno jedan rezultat, inače prazno ili {@link MultipleMatches}. */
    private Optional<SearchResultEntry> findUser(Session session, LdapSettings s, String username)
            throws LdapUnavailableException, MultipleMatches {
        Filter filter;
        try {
            filter = Filter.createANDFilter(Filter.create(s.userFilter()),
                    Filter.createEqualityFilter(s.uidAttr(), username));
        } catch (LDAPException e) {
            throw new LdapUnavailableException("Filtar korisnika nije ispravan: " + s.userFilter());
        }
        List<String> attrs = new ArrayList<>(List.of(s.uidAttr(), s.nameAttr(), s.mailAttr()));
        if (blank(s.groupBase())) {
            attrs.add(s.memberAttr());
        }
        SearchRequest req = new SearchRequest(base(s.userBase()), SearchScope.SUB, filter,
                attrs.toArray(String[]::new));
        req.setSizeLimit(2);
        req.setTimeLimitSeconds((int) Math.max(1, operationMs / 1000));
        req.setResponseTimeoutMillis(session.ms(operationMs));
        List<SearchResultEntry> entries;
        try {
            entries = session.conn().search(req).getSearchEntries();
        } catch (LDAPSearchException e) {
            if (e.getResultCode() == ResultCode.SIZE_LIMIT_EXCEEDED) {
                entries = e.getSearchEntries();
            } else if (e.getResultCode() == ResultCode.NO_SUCH_OBJECT) {
                return Optional.empty();
            } else {
                throw new LdapUnavailableException("Pretraga korisnika nije uspjela: " + reason(e), e,
                        connectionProblem(e.getResultCode()));
            }
        }
        if (entries.size() > 1) {
            LOG.warnf("LDAP: više korisnika odgovara imenu %s; prijava se odbija.", username);
            throw new MultipleMatches();
        }
        return entries.isEmpty() ? Optional.empty() : Optional.of(entries.get(0));
    }

    private LdapUser toUser(Session session, LdapSettings s, SearchResultEntry e, String typed)
            throws LdapUnavailableException {
        // pozivatelj je provjerio uidMatches: ime je vrijednost atributa jednaka upisanom
        String name = Arrays.stream(e.getAttributeValues(s.uidAttr())).filter(typed::equalsIgnoreCase).findFirst()
                .orElse(typed);
        Set<String> groups = new LinkedHashSet<>();
        if (blank(s.groupBase())) {
            String[] memberOf = e.getAttributeValues(s.memberAttr());
            if (memberOf != null) {
                groups.addAll(Arrays.asList(memberOf));
            }
        } else {
            SearchRequest req = new SearchRequest(s.groupBase(), SearchScope.SUB,
                    Filter.createEqualityFilter(s.memberAttr(), e.getDN()), SearchRequest.NO_ATTRIBUTES);
            req.setSizeLimit(MAX_RESULTS);
            req.setTimeLimitSeconds((int) Math.max(1, operationMs / 1000));
            req.setResponseTimeoutMillis(session.ms(operationMs));
            List<SearchResultEntry> found;
            // djelomičan ili prazan popis zbog greške ne smije se spremiti kao grupe korisnika (u ldap_user, pa i
            // prava i SSH ključevi na nodeovima): svaka greška pretrage grupa je greška LDAP-a
            try {
                found = session.conn().search(req).getSearchEntries();
            } catch (LDAPSearchException ex) {
                String why = ex.getResultCode() == ResultCode.SIZE_LIMIT_EXCEEDED
                        ? "korisnik je u više od " + MAX_RESULTS + " grupa (popis bi bio nepotpun)"
                        : ex.getResultCode() == ResultCode.NO_SUCH_OBJECT ? "groupBase ne postoji u LDAP-u"
                                : reason(ex);
                throw new LdapUnavailableException("Pretraga grupa nije uspjela: " + why, ex,
                        connectionProblem(ex.getResultCode()));
            }
            found.forEach(g -> groups.add(g.getDN()));
        }
        return new LdapUser(e.getDN(), name.toLowerCase(Locale.ROOT), e.getAttributeValue(s.nameAttr()),
                e.getAttributeValue(s.mailAttr()), groups);
    }

    private String describeConnection(Session session) {
        SSLSession ssl = session.conn().getSSLSession();
        if (ssl == null) {
            return "veza ldap bez TLS-a (dopušteno samo za razvoj i testove: spaas.ldap.allow-plain)";
        }
        StringBuilder sb = new StringBuilder("veza ").append(session.startTls() ? "ldap + StartTLS" : "ldaps")
                .append(", ").append(ssl.getProtocol());
        try {
            Certificate[] chain = ssl.getPeerCertificates();
            if (chain.length > 0 && chain[0] instanceof X509Certificate x) {
                sb.append(", certifikat valjan do ")
                        .append(x.getNotAfter().toInstant().atZone(ZoneOffset.UTC).toLocalDate());
            }
        } catch (javax.net.ssl.SSLPeerUnverifiedException e) {
            // nema lanca; veza je ipak provjerena pri rukovanju
        }
        return sb.toString();
    }

    private List<String> countUsers(Session session, LdapSettings s) throws LdapUnavailableException {
        List<String> out = new ArrayList<>();
        Filter filter;
        try {
            filter = Filter.create(s.userFilter());
        } catch (LDAPException e) {
            throw new LdapUnavailableException("Filtar korisnika nije ispravan: " + s.userFilter());
        }
        boolean memberOf = blank(s.groupBase());
        SearchRequest req = new SearchRequest(base(s.userBase()), SearchScope.SUB, filter,
                memberOf ? new String[] {s.uidAttr(), s.memberAttr()} : new String[] {s.uidAttr()});
        req.setSizeLimit(MAX_RESULTS);
        req.setResponseTimeoutMillis(session.ms(operationMs));
        List<SearchResultEntry> users;
        boolean more = false;
        try {
            SearchResult r = session.conn().search(req);
            users = r.getSearchEntries();
        } catch (LDAPSearchException e) {
            if (e.getResultCode() != ResultCode.SIZE_LIMIT_EXCEEDED) {
                throw new LdapUnavailableException("Pretraga korisnika nije uspjela: " + reason(e), e,
                        connectionProblem(e.getResultCode()));
            }
            users = e.getSearchEntries();
            more = true;
        }
        String count = (more ? "više od " : "") + users.size();
        if (!memberOf) {
            int groups = countGroups(session, s);
            out.add("ok pronađeno " + count + " korisnika, " + (groups > MAX_RESULTS ? "više od " + MAX_RESULTS
                    : String.valueOf(groups)) + " grupa");
            return out;
        }
        Set<String> distinct = new LinkedHashSet<>();
        List<String> noGroup = new ArrayList<>();
        for (SearchResultEntry u : users) {
            String[] g = u.getAttributeValues(s.memberAttr());
            if (g == null || g.length == 0) {
                noGroup.add(u.getAttributeValue(s.uidAttr()));
            } else {
                distinct.addAll(Arrays.asList(g));
            }
        }
        out.add("ok pronađeno " + count + " korisnika, " + distinct.size() + " grupa");
        noGroup.stream().filter(n -> n != null).limit(MAX_WARNINGS)
                .forEach(n -> out.add("! " + n + ": nema grupe, prijava ovisi o izravnoj dodjeli"));
        return out;
    }

    private int countGroups(Session session, LdapSettings s) throws LdapUnavailableException {
        SearchRequest req = new SearchRequest(s.groupBase(), SearchScope.SUB, Filter.createPresenceFilter(
                s.memberAttr()), SearchRequest.NO_ATTRIBUTES);
        req.setSizeLimit(MAX_RESULTS);
        req.setResponseTimeoutMillis(session.ms(operationMs));
        try {
            return session.conn().search(req).getEntryCount();
        } catch (LDAPSearchException e) {
            if (e.getResultCode() == ResultCode.SIZE_LIMIT_EXCEEDED) {
                return MAX_RESULTS + 1;
            }
            if (e.getResultCode() == ResultCode.NO_SUCH_OBJECT) {
                return 0;
            }
            throw new LdapUnavailableException("Pretraga grupa nije uspjela: " + reason(e), e,
                        connectionProblem(e.getResultCode()));
        }
    }

    /** CA iz {@code caCertPem} (jedan ili više PEM certifikata) ili sistemski truststore. */
    static SSLContext sslContext(LdapSettings s) throws LdapUnavailableException {
        try {
            TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            if (blank(s.caCertPem())) {
                tmf.init((KeyStore) null);
            } else {
                KeyStore ks = KeyStore.getInstance("PKCS12");
                ks.load(null, null);
                Collection<? extends Certificate> certs = CertificateFactory.getInstance("X.509")
                        .generateCertificates(new ByteArrayInputStream(s.caCertPem().getBytes(StandardCharsets.US_ASCII)));
                if (certs.isEmpty()) {
                    throw new LdapUnavailableException("caCertPem ne sadrži nijedan certifikat");
                }
                int i = 0;
                for (Certificate c : certs) {
                    ks.setCertificateEntry("ca" + i++, c);
                }
                tmf.init(ks);
            }
            TrustManager[] tms = tmf.getTrustManagers();
            return new SSLUtil(tms).createSSLContext();
        } catch (GeneralSecurityException | IOException e) {
            throw new LdapUnavailableException("CA certifikat LDAP-a (caCertPem) nije ispravan", e);
        }
    }

    /** Greška veze (poslužitelj nije dostupan, timeout, prekid), za razliku od odbijene operacije. */
    static boolean connectionProblem(ResultCode rc) {
        return !ResultCode.isConnectionUsable(rc) || rc == ResultCode.TIMEOUT || rc == ResultCode.BUSY
                || rc == ResultCode.UNAVAILABLE || rc == ResultCode.CONNECT_ERROR || rc == ResultCode.SERVER_DOWN;
    }

    private static String reason(LDAPException e) {
        ResultCode rc = e.getResultCode();
        if (rc == ResultCode.TIMEOUT) {
            return "nema odgovora na vrijeme";
        }
        if (rc == ResultCode.CONNECT_ERROR) {
            return "spajanje nije uspjelo (adresa, port ili TLS certifikat)";
        }
        if (rc == ResultCode.SERVER_DOWN) {
            return "veza je prekinuta";
        }
        return rc.getName();
    }

    private static String base(String b) {
        return b == null ? "" : b;
    }

    private static boolean blank(String v) {
        return v == null || v.isBlank();
    }

    private static void close(LDAPConnection c) {
        if (c != null) {
            c.close();
        }
    }

    /** Više korisnika s istim imenom: nitko se ne prijavljuje. */
    private static final class MultipleMatches extends Exception {
        MultipleMatches() {
            super(null, null, false, false);
        }
    }

    /**
     * Otvorena veza; {@code startTls} je true kad je TLS uspostavljen StartTLS-om. {@code deadline} ({@link
     * System#nanoTime}) je rok cijelog poziva: svaka operacija dobiva najviše preostalo vrijeme.
     */
    record Session(LDAPConnection conn, boolean startTls, long deadline) implements AutoCloseable {
        /** Timeout operacije: {@code def} ili preostalo vrijeme do roka, ako je manje. */
        long ms(long def) throws LdapUnavailableException {
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0) {
                throw new LdapUnavailableException("LDAP ne odgovara na vrijeme", null, true);
            }
            return Math.min(def, left);
        }

        @Override
        public void close() {
            conn.close();
        }
    }

    /**
     * TLS utičnice: SO_TIMEOUT prije spajanja (poslužitelj koji primi vezu i šuti inače drži TLS rukovanje bez kraja)
     * i provjera imena hosta u JSSE-u ({@code HTTPS}: RFC 6125/2818, zamjenski znak samo kao krajnje lijevi dio, IP
     * adresa mora biti u SAN-u kao IP), za ldaps i za StartTLS.
     */
    static final class TlsSocketFactory extends SSLSocketFactory {
        private final SSLSocketFactory delegate;
        private final int timeoutMs;

        TlsSocketFactory(SSLSocketFactory delegate, int timeoutMs) {
            this.delegate = delegate;
            this.timeoutMs = timeoutMs;
        }

        private Socket timed(Socket s) throws IOException {
            s.setSoTimeout(timeoutMs);
            if (s instanceof SSLSocket ssl) {
                SSLParameters p = ssl.getSSLParameters();
                p.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(p);
            }
            return s;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return timed(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
            return timed(delegate.createSocket(s, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return timed(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
            return timed(delegate.createSocket(host, port, local, localPort));
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return timed(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort)
                throws IOException {
            return timed(delegate.createSocket(host, port, local, localPort));
        }
    }
}
