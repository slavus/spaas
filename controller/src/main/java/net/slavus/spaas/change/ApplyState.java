package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import javax.sql.DataSource;

/**
 * Trajno stanje primjene u SQLiteu: što je s remotea stiglo a još nije primijenjeno ({@code pending_apply}) i
 * koji servis posjeduje rutu za domenu ({@code domain_owner}), te servisi s commitom koji je namjerno samo commitan
 * („Samo commitaj“, {@code commit_only}). Preživljava restart kontrolera.
 */
@ApplicationScoped
public class ApplyState {

    /** Redak u {@code pending_apply} za Caddy; nije valjano ime servisa. */
    static final String CADDY = "__caddy__";
    /** Redak za vatrozid edgea: skripta edgea s novim L4 portovima čeka primjenu nakon Caddyja. */
    static final String EDGE_FIREWALL = "__edge_firewall__";

    private final DataSource ds;

    @Inject
    public ApplyState(DataSource ds) {
        this.ds = ds;
    }

    /** Servisi čija primjena još nije uspjela (bez Caddyja). */
    public Set<String> pendingServices() {
        Set<String> out = new TreeSet<>();
        query("SELECT service FROM pending_apply", rs -> out.add(rs.getString(1)));
        out.remove(CADDY);
        out.remove(EDGE_FIREWALL);
        out.remove(EDGE_FIREWALL_WAIT);
        out.removeIf(r -> r.startsWith(DEFERRED) || r.startsWith(CADDY_CLEANUP));
        return out;
    }

    /** Prefiks retka: rute iz nedovršenog uključivanja treba ukloniti s korisnikova Caddyja (kontejner iza prefiksa). */
    static final String CADDY_CLEANUP = "__caddy_cleanup__";

    /**
     * Uključivanje korisnikova Caddyja {@code container} je počelo pisati rute, a commit još nije prošao; preživljava
     * restart kontrolera, pa se rute uklone i kad je posao prekinut.
     */
    public void addCaddyCleanup(String container) {
        insertPending(CADDY_CLEANUP + container);
    }

    public void removeCaddyCleanup(String container) {
        removePending(CADDY_CLEANUP + container);
    }

    /** Kontejneri s rutama iz nedovršenog uključivanja. */
    public Set<String> caddyCleanups() {
        Set<String> out = new TreeSet<>();
        query("SELECT service FROM pending_apply", rs -> {
            String s = rs.getString(1);
            if (s.startsWith(CADDY_CLEANUP)) out.add(s.substring(CADDY_CLEANUP.length()));
        });
        return out;
    }

    /** Prefiks redaka za promjene s remotea koje nisu servisi (rbac, ključevi korisnika, vanjski WireGuard). */
    static final String DEFERRED = "__deferred_";

    /** Vrste odgođenih promjena s remotea koje nisu servisi ({@link #addDeferred}). */
    public enum Deferred { RBAC, USER_KEYS, WG_EXTERNAL }

    /**
     * Promjena s remotea koja nije servis stigla je dok watcher nije smio primjenjivati (restart na čekanju, noviji
     * format repoa); preživljava restart kontrolera.
     */
    public void addDeferred(Deferred kind) {
        insertPending(DEFERRED + kind.name());
    }

    /** Odgođene promjene koje nisu servisi; vraća ih i briše (primjenjuje ih prvi krug koji smije primjenjivati). */
    public Set<Deferred> takeDeferred() {
        Set<Deferred> out = java.util.EnumSet.noneOf(Deferred.class);
        for (Deferred d : Deferred.values()) {
            boolean[] found = {false};
            query("SELECT 1 FROM pending_apply WHERE service = ?", rs -> found[0] = true, DEFERRED + d.name());
            if (found[0]) {
                out.add(d);
                removePending(DEFERRED + d.name());
            }
        }
        return out;
    }

    /** Vatrozid edgea (L4 portovi u {@code l4Allow}) čeka primjenu skripte edgea; preživljava restart. */
    public boolean edgeFirewallPending() {
        boolean[] found = {false};
        query("SELECT 1 FROM pending_apply WHERE service = '" + EDGE_FIREWALL + "'", rs -> found[0] = true);
        return found[0];
    }

    public void setEdgeFirewallPending(boolean pending) {
        if (pending) {
            insertPending(EDGE_FIREWALL);
        } else {
            removePending(EDGE_FIREWALL);
            removePending(EDGE_FIREWALL_WAIT);
        }
    }

    /** Redak: vatrozid edgea čeka da Caddy primijeni commit (spremljen kao „Samo commitaj“). */
    static final String EDGE_FIREWALL_WAIT = "__edge_firewall_wait__";

    /**
     * „Samo commitaj“ s novim {@code l4Allow}: vatrozid edgea čeka, ali tek nakon sljedeće uspješne primjene Caddyja
     * ({@link #caddyApplied}), da ne zatvori port koji Caddy još poslužuje.
     */
    public void setEdgeFirewallPendingAfterCaddy() {
        insertPending(EDGE_FIREWALL);
        insertPending(EDGE_FIREWALL_WAIT);
    }

    /** Vatrozid edgea čeka, a Caddy je primijenio git: watcher ga smije primijeniti. */
    public boolean edgeFirewallReady() {
        boolean[] waiting = {false};
        query("SELECT 1 FROM pending_apply WHERE service = '" + EDGE_FIREWALL_WAIT + "'", rs -> waiting[0] = true);
        return edgeFirewallPending() && !waiting[0] && !caddyPending();
    }

    /** Nakon uspješne primjene Caddyja: vlasnici domena ({@link #replaceDomainOwners}) i vatrozid više ne čeka Caddy. */
    public void caddyApplied(Map<String, String> owners) {
        replaceDomainOwners(owners);
        removePending(EDGE_FIREWALL_WAIT);
    }

    public boolean caddyPending() {
        boolean[] found = {false};
        query("SELECT 1 FROM pending_apply WHERE service = '" + CADDY + "'", rs -> found[0] = true);
        return found[0];
    }

    public void addPending(Collection<String> services, boolean caddy) {
        for (String s : services) {
            insertPending(s);
        }
        if (caddy) {
            insertPending(CADDY);
        }
    }

    public void removePending(String service) {
        update("DELETE FROM pending_apply WHERE service = ?", service);
    }

    public void setCaddyPending(boolean pending) {
        if (pending) {
            insertPending(CADDY);
        } else {
            removePending(CADDY);
        }
    }

    /** „Samo commitaj“: commit servisa namjerno nije primijenjen (zamjenjuje stariju oznaku istog servisa). */
    public void markCommitOnly(String service, String commit) {
        update("INSERT OR REPLACE INTO commit_only(service, commit_id, marked_at) VALUES (?, ?, ?)", service, commit,
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
    }

    /** Commit koji je samo commitan i još nije primijenjen; prazno kad ga nema. */
    public java.util.Optional<String> commitOnly(String service) {
        String[] found = {null};
        query("SELECT commit_id FROM commit_only WHERE service = ?", rs -> found[0] = rs.getString(1), service);
        return java.util.Optional.ofNullable(found[0]);
    }

    /** Servisi s commitom koji još nije primijenjen. */
    public Set<String> commitOnlyServices() {
        Set<String> out = new TreeSet<>();
        query("SELECT service FROM commit_only", rs -> out.add(rs.getString(1)));
        return out;
    }

    /** Servis je primijenjen (ili obrisan): oznaka „commitano, nije primijenjeno“ više ne vrijedi. */
    public void clearCommitOnly(String service) {
        update("DELETE FROM commit_only WHERE service = ?", service);
    }

    /**
     * Domena (mala slova) → servis čija HTTPS ruta čeka uspješan postInstall ({@link PostInstallPending}); domena još
     * nije u gitu, ali je rezervirana za taj servis.
     */
    public Map<String, String> waitingDomains() {
        Map<String, String> out = new LinkedHashMap<>();
        query("SELECT domain, service FROM post_install_pending",
                rs -> out.put(rs.getString(1).toLowerCase(java.util.Locale.ROOT), rs.getString(2)));
        return out;
    }

    /** Servis je obrisan: ruta koja je čekala postInstall više ne vrijedi. */
    public void forgetPostInstall(String service) {
        update("DELETE FROM post_install_pending WHERE service = ?", service);
    }

    /** Domena (mala slova) → servis koji je zadnji uspješno primijenio rutu za nju. */
    public Map<String, String> domainOwners() {
        Map<String, String> out = new LinkedHashMap<>();
        query("SELECT domain, service FROM domain_owner", rs -> out.put(rs.getString(1), rs.getString(2)));
        return out;
    }

    /** Nakon uspješne primjene Caddyja: vlasnici su točno servisi čija je ruta u primijenjenom Caddyfileu. */
    public void replaceDomainOwners(Map<String, String> owners) {
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement del = c.prepareStatement("DELETE FROM domain_owner");
                    PreparedStatement ins = c.prepareStatement(
                            "INSERT INTO domain_owner(domain, service) VALUES (?,?)")) {
                del.executeUpdate();
                for (Map.Entry<String, String> e : owners.entrySet()) {
                    ins.setString(1, e.getKey().toLowerCase(java.util.Locale.ROOT));
                    ins.setString(2, e.getValue());
                    ins.executeUpdate();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis vlasnika domena nije uspio", e);
        }
    }

    /**
     * sha256 bajtova zadnje uspješne primjene Caddyja na edge, po putanji ispod direktorija Caddyja ({@code Caddyfile},
     * {@code conf/<rel>}); osnovica drifta Caddyja. Prazno kad nije poznata (prije prve primjene ovog kontrolera).
     */
    public java.util.Optional<Map<String, String>> caddyAppliedSha() {
        Map<String, String> out = new java.util.TreeMap<>();
        query("SELECT path, sha256 FROM caddy_applied", rs -> out.put(rs.getString(1), rs.getString(2)));
        return out.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(Map.copyOf(out));
    }

    /**
     * Zamjenjuje sažetak primijenjenog Caddyfilea ({@link net.slavus.spaas.deploy.DeployResult#applied()}); null ili
     * prazno briše osnovicu (drift se tada uspoređuje s iscrtavanjem iz gita).
     */
    public void setCaddyAppliedSha(Map<String, String> applied) {
        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        try (Connection c = ds.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement del = c.prepareStatement("DELETE FROM caddy_applied");
                    PreparedStatement ins = c.prepareStatement(
                            "INSERT INTO caddy_applied(path, sha256, applied_at) VALUES (?,?,?)")) {
                del.executeUpdate();
                if (applied != null) {
                    for (Map.Entry<String, String> e : applied.entrySet()) {
                        ins.setString(1, e.getKey());
                        ins.setString(2, e.getValue());
                        ins.setString(3, at);
                        ins.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis sažetka primijenjenog Caddyfilea nije uspio", e);
        }
    }

    private void insertPending(String service) {
        update("INSERT OR IGNORE INTO pending_apply(service, added_at) VALUES (?, ?)", service,
                Instant.now().truncatedTo(ChronoUnit.SECONDS).toString());
    }

    private void update(String sql, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis stanja primjene nije uspio", e);
        }
    }

    private interface RowHandler {
        void accept(ResultSet rs) throws SQLException;
    }

    private void query(String sql, RowHandler h, String... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                ps.setString(i + 1, args[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    h.accept(rs);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje stanja primjene nije uspjelo", e);
        }
    }
}
