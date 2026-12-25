package net.slavus.spaas.upgrade;

import net.slavus.spaas.Mappers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import net.slavus.spaas.upgrade.RegistryClient.TagList;

/**
 * Predmemorija tagova ({@code registry_tags}) po {@link ImageRef#cacheKey()}. Neuspio dohvat čuva zadnje poznate
 * tagove i upisuje grešku; nakon 429 {@code next_try} kaže kad se smije ponovno pokušati.
 */
@ApplicationScoped
public class TagCache {

    private static final ObjectMapper JSON = Mappers.json();
    private static final int MAX_ERROR = 500;

    /** {@code fetchedAt}: zadnji uspjeli dohvat (null dok ga nema), {@code triedAt}: zadnji pokušaj. */
    public record Entry(String repo, Instant fetchedAt, List<String> tags, String error, Instant nextTry,
            Instant triedAt) {}

    private final DataSource ds;

    @Inject
    public TagCache(DataSource ds) {
        this.ds = ds;
    }

    public Optional<Entry> get(String cacheKey) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT repo, fetched_at, tags, error, next_try, tried_at"
                        + " FROM registry_tags WHERE repo = ?")) {
            ps.setString(1, cacheKey);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(entry(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje predmemorije tagova nije uspjelo", e);
        }
    }

    /** Svi zapisi (za popis servisa jednim upitom). */
    public Map<String, Entry> all() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT repo, fetched_at, tags, error, next_try, tried_at"
                        + " FROM registry_tags");
                ResultSet rs = ps.executeQuery()) {
            Map<String, Entry> out = new HashMap<>();
            while (rs.next()) {
                Entry e = entry(rs);
                out.put(e.repo(), e);
            }
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje predmemorije tagova nije uspjelo", e);
        }
    }

    /**
     * Zadnji uspjeli dohvat po repozitoriju (bez tagova), za pamćenje kandidata: ključ se mijenja tek kad stigne novi
     * popis. Repozitoriji bez uspjelog dohvata nisu u mapi (nemaju tagova).
     */
    public Map<String, Instant> stamps() {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT repo, fetched_at FROM registry_tags"
                        + " WHERE fetched_at IS NOT NULL");
                ResultSet rs = ps.executeQuery()) {
            Map<String, Instant> out = new HashMap<>();
            while (rs.next()) out.put(rs.getString(1), instant(rs.getString(2)));
            return out;
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje predmemorije tagova nije uspjelo", e);
        }
    }

    /** Briše retke repozitorija koji nisu u {@code keep} (imagei koje više nijedan servis ne koristi). */
    public int retain(Set<String> keep) {
        int removed = 0;
        try (Connection c = ds.getConnection();
                PreparedStatement list = c.prepareStatement("SELECT repo FROM registry_tags");
                PreparedStatement del = c.prepareStatement("DELETE FROM registry_tags WHERE repo = ?")) {
            List<String> gone = new ArrayList<>();
            try (ResultSet rs = list.executeQuery()) {
                while (rs.next()) {
                    if (!keep.contains(rs.getString(1))) gone.add(rs.getString(1));
                }
            }
            for (String repo : gone) {
                del.setString(1, repo);
                removed += del.executeUpdate();
            }
            return removed;
        } catch (SQLException e) {
            throw new IllegalStateException("Čišćenje predmemorije tagova nije uspjelo", e);
        }
    }

    public void store(String cacheKey, TagList r, Instant now) {
        Instant t = now.truncatedTo(ChronoUnit.SECONDS);
        Entry old = get(cacheKey).orElse(new Entry(cacheKey, null, List.of(), null, null, null));
        Entry next = switch (r) {
            // skraćeni popis je uspjeh, ali upozorenje ostaje vidljivo kao poruka registryja
            case TagList.Ok ok -> new Entry(cacheKey, t, ok.tags(), ok.warning() == null ? null : clip(ok.warning()),
                    null, t);
            case TagList.RateLimited rl -> new Entry(cacheKey, old.fetchedAt(), old.tags(),
                    "registry ograničava broj zahtjeva (429); sljedeći pokušaj nakon "
                            + t.plus(rl.retryAfter()).truncatedTo(ChronoUnit.SECONDS),
                    t.plus(rl.retryAfter()).truncatedTo(ChronoUnit.SECONDS), t);
            case TagList.Failed f -> new Entry(cacheKey, old.fetchedAt(), old.tags(), clip(f.message()), null, t);
        };
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO registry_tags"
                        + "(repo, fetched_at, tags, error, next_try, tried_at) VALUES (?,?,?,?,?,?)")) {
            ps.setString(1, cacheKey);
            ps.setString(2, str(next.fetchedAt()));
            ps.setString(3, JSON.writeValueAsString(next.tags()));
            ps.setString(4, next.error());
            ps.setString(5, str(next.nextTry()));
            ps.setString(6, str(next.triedAt()));
            ps.executeUpdate();
        } catch (SQLException | tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("Zapis u predmemoriju tagova nije uspio", e);
        }
    }

    private static String clip(String s) {
        if (s == null) return "nepoznata greška";
        return s.length() > MAX_ERROR ? s.substring(0, MAX_ERROR) + "…" : s;
    }

    private static Entry entry(ResultSet rs) throws SQLException {
        List<String> tags;
        try {
            String raw = rs.getString("tags");
            tags = raw == null ? List.of() : JSON.readValue(raw, new TypeReference<List<String>>() {});
        } catch (tools.jackson.core.JacksonException e) {
            tags = List.of();
        }
        return new Entry(rs.getString("repo"), instant(rs.getString("fetched_at")), List.copyOf(tags),
                rs.getString("error"), instant(rs.getString("next_try")), instant(rs.getString("tried_at")));
    }

    private static String str(Instant i) {
        return i == null ? null : i.toString();
    }

    private static Instant instant(String s) {
        return s == null ? null : Instant.parse(s);
    }
}
