package net.slavus.spaas.backup;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.jboss.logging.Logger;

/**
 * Privremena kopija stanja kontrolera za backup: {@code VACUUM INTO} baze ({@value #DB}, konzistentna kopija jednim
 * čitanjem, pisanje u bazu ne čeka) i kopija {@code keys/} ({@value #KEYS}, bez symlinkova) u privatnom direktoriju
 * {@code <state>/}{@value #PREFIX}{@code <nasumično>} (0700, datoteke 0600). {@link #close()} ga briše; ostatke
 * prekinutog izvođenja briše {@link #removeStale}.
 */
public final class ControllerSnapshot implements AutoCloseable {

    static final String PREFIX = "controller-backup.";
    static final String DB = "spaas.db";
    static final String KEYS = "keys";

    private static final Logger LOG = Logger.getLogger(ControllerSnapshot.class);

    private final Path dir;

    private ControllerSnapshot(Path dir) {
        this.dir = dir;
    }

    public Path dir() {
        return dir;
    }

    /**
     * @throws IllegalStateException kopija nije uspjela (direktorij je tada već obrisan)
     */
    public static ControllerSnapshot create(DataSource ds, Path stateDir, Path keysDir) {
        byte[] rnd = new byte[12];
        new SecureRandom().nextBytes(rnd);
        Path dir = stateDir.resolve(PREFIX + HexFormat.of().formatHex(rnd));
        try {
            Files.createDirectories(stateDir);
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
        } catch (IOException e) {
            throw new IllegalStateException("Privremeni direktorij backupa kontrolera nije stvoren: " + e.getMessage(),
                    e);
        }
        ControllerSnapshot snap = new ControllerSnapshot(dir);
        try {
            Path db = dir.resolve(DB);
            try (Connection c = ds.getConnection(); PreparedStatement ps = c.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, db.toAbsolutePath().toString());
                ps.execute();
            }
            Files.setPosixFilePermissions(db, PosixFilePermissions.fromString("rw-------"));
            Path keys = dir.resolve(KEYS);
            Files.createDirectory(keys, PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            if (Files.isDirectory(keysDir)) {
                try (Stream<Path> s = Files.walk(keysDir)) {
                    for (Path p : s.toList()) {
                        if (p.equals(keysDir) || Files.isSymbolicLink(p)) {
                            continue;
                        }
                        Path t = keys.resolve(keysDir.relativize(p).toString());
                        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                            Files.createDirectories(t);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rwx------"));
                        } else if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(p, t, StandardCopyOption.COPY_ATTRIBUTES);
                            Files.setPosixFilePermissions(t, PosixFilePermissions.fromString("rw-------"));
                        }
                    }
                }
            }
            return snap;
        } catch (IOException | SQLException | RuntimeException e) {
            snap.close();
            throw new IllegalStateException("Kopija stanja kontrolera nije uspjela: " + e.getMessage(), e);
        }
    }

    /** Briše ostatke prekinutih backupa ({@value #PREFIX}*) pod {@code stateDir}. */
    public static void removeStale(Path stateDir) {
        if (!Files.isDirectory(stateDir)) {
            return;
        }
        try (Stream<Path> s = Files.list(stateDir)) {
            s.filter(p -> p.getFileName().toString().startsWith(PREFIX) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    .forEach(ControllerSnapshot::deleteTree);
        } catch (IOException e) {
            LOG.warnf("Pregled ostataka backupa kontrolera nije uspio: %s", e.getMessage());
        }
    }

    @Override
    public void close() {
        deleteTree(dir);
    }

    private static void deleteTree(Path root) {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            LOG.warnf("Privremena kopija backupa kontrolera nije obrisana: %s", root);
        }
    }
}
