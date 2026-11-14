package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;
import net.slavus.spaas.repo.ServiceSpec;
import org.jboss.logging.Logger;

/**
 * Tablica {@code post_install_pending}: servis iz predloška s {@code postInstall} čija HTTPS ruta još nije uključena.
 * Ruta (domena i izloženi kontejner u {@code app.yml}) ulazi u git tek nakon uspješnog postInstalla, da zadana
 * prijava aplikacije nikad ne bude javna; do tada servis ima pažnju {@link #KIND} s ponovnim pokretanjem.
 */
@ApplicationScoped
public class PostInstallPending {

    /** Vrsta pažnje: servis nije izložen dok postInstall ne uspije. */
    public static final String KIND = "post-install-pending";

    /** Jedan red: predložak, ruta koja čeka i zadnja greška. */
    public record Entry(String service, String template, String domain, ServiceSpec.Expose expose, String detail) {}

    private static final Logger LOG = Logger.getLogger(PostInstallPending.class);

    private final DataSource ds;

    @Inject
    public PostInstallPending(DataSource ds) {
        this.ds = ds;
    }

    /** Ruta čeka postInstall (zamjenjuje stari red istog servisa); baca kad zapis ne uspije. */
    public void put(String service, String template, String domain, ServiceSpec.Expose expose) {
        update("INSERT OR REPLACE INTO post_install_pending (service, template, domain, container, port, detail,"
                + " created_at) VALUES (?, ?, ?, ?, ?, NULL, ?)", service, template, domain, expose.container(),
                expose.port(), Instant.now().toString());
    }

    /** Zadnja greška postInstalla ili uključivanja rute. */
    public void failed(String service, String detail) {
        update("UPDATE post_install_pending SET detail = ? WHERE service = ?", detail, service);
    }

    /** Ruta je uključena (ili servis obrisan): pažnja nestaje. */
    public void remove(String service) {
        update("DELETE FROM post_install_pending WHERE service = ?", service);
    }

    public Optional<Entry> get(String service) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("SELECT service, template,"
                + " domain, container, port, detail FROM post_install_pending WHERE service = ?")) {
            ps.setString(1, service);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new Entry(rs.getString(1), rs.getString(2), rs.getString(3),
                        new ServiceSpec.Expose(rs.getString(4), rs.getInt(5)), rs.getString(6)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje post_install_pending nije uspjelo", e);
        }
    }

    /** Servis čija ruta na {@code domain} čeka postInstall. */
    public Optional<String> ownerOf(String domain) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT service FROM post_install_pending WHERE domain = ?")) {
            ps.setString(1, domain);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Čitanje post_install_pending nije uspjelo", e);
        }
    }

    /** Pažnja servisa; greška baze se samo bilježi. */
    public List<Attention> issues(String service) {
        try {
            return get(service).map(e -> List.of(new Attention(KIND, "error", "Servis nije izložen na " + e.domain()
                    + ": ruta se uključuje tek kad naredbe nakon instalacije (postInstall) uspiju. Ispravi uzrok i"
                    + " ponovno pokreni postInstall" + (e.detail() == null || e.detail().isBlank() ? ""
                            : " (zadnja greška: " + e.detail() + ")")))).orElse(List.of());
        } catch (RuntimeException e) {
            LOG.warnf("Čitanje post_install_pending za %s nije uspjelo: %s", service, e.getMessage());
            return List.of();
        }
    }

    private void update(String sql, Object... args) {
        try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Zapis post_install_pending nije uspio", e);
        }
    }
}
