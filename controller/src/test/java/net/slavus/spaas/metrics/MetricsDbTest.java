package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsDbTest {

    @TempDir
    Path tmp;

    @Test
    void corruptDatabaseIsMovedAsideAndRecreated() throws Exception {
        Path db = tmp.resolve("metrics.db");
        // zaglavlje nije SQLite (npr. disk pun usred zapisa ili prepisana datoteka)
        Files.write(db, "ovo nije sqlite baza".repeat(500).getBytes());
        Files.writeString(tmp.resolve("metrics.db-wal"), "x");

        Path moved = MetricsDb.quarantineIfCorrupt(db);

        assertNotNull(moved);
        assertFalse(Files.exists(db));
        assertTrue(Files.exists(moved));
        assertTrue(moved.getFileName().toString().startsWith("metrics.db.pokvarena-"), moved.toString());
        // -wal uz pokvarenu bazu ne ostaje uz novu (premješten ili ga je SQLite odbacio pri provjeri)
        assertFalse(Files.exists(tmp.resolve("metrics.db-wal")));
        // nova baza se stvara normalno (Flyway)
        DataSource ds = MetricsDb.file(db);
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT count(*) FROM series")) {
            assertTrue(rs.next());
        }
    }

    @Test
    void healthyOrMissingDatabaseIsLeftAlone() throws Exception {
        Path db = tmp.resolve("metrics.db");
        assertNull(MetricsDb.quarantineIfCorrupt(db));
        DataSource ds = MetricsDb.file(db);
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();

        assertNull(MetricsDb.quarantineIfCorrupt(db));
        assertTrue(Files.exists(db));
    }

    @Test
    void fiveMinuteTablesHaveNoTsIndex() throws Exception {
        DataSource ds = MetricsDb.file(tmp.resolve("m.db"));
        Flyway.configure().dataSource(ds).locations("classpath:db/metrics").load().migrate();
        List<String> idx = new ArrayList<>();
        try (Connection c = ds.getConnection(); Statement st = c.createStatement();
                ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index' ORDER BY name")) {
            while (rs.next()) idx.add(rs.getString(1));
        }
        assertTrue(idx.stream().noneMatch(n -> n.endsWith("_5m_ts")), idx.toString());
        assertTrue(idx.containsAll(List.of("node_raw_ts", "ctr_raw_ts", "host_raw_ts")), idx.toString());
        assertEquals(0, idx.stream().filter(n -> n.equals("host_5m_ts")).count());
    }
}
