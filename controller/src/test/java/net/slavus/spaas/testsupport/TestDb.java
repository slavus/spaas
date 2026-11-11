package net.slavus.spaas.testsupport;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.sqlite.SQLiteDataSource;

/** SQLite baza sa shemom iz Flyway migracija, kao u aplikaciji. */
public final class TestDb {

    private TestDb() {}

    public static SQLiteDataSource create(Path file) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + file);
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            for (String m : List.of("V1__init.sql", "V2__apply_state.sql", "V3__backup.sql",
                    "V4__restic_maintenance.sql", "V5__backup_verify.sql", "V6__node_hardening.sql",
                    "V7__nodes.sql", "V8__os_updates.sql", "V9__os_reboot_plans.sql", "V10__deleted_services.sql",
                    "V11__backup_snapshot_reason.sql", "V12__commit_only.sql",
                    "V13__backup_snapshot_ts_index.sql", "V14__registry_tags.sql", "V15__snapshot_images.sql",
                    "V16__upgrade_run.sql", "V17__kept_dir.sql", "V18__kept_dir_inode.sql", "V19__kept_dir_role.sql",
                    "V20__move_run.sql", "V21__drift_kinds.sql", "V22__caddy_applied.sql",
                    "V23__drift_blocked.sql", "V24__kept_dir_op.sql")) {
                String ddl;
                try (InputStream in = TestDb.class.getResourceAsStream("/db/migration/" + m)) {
                    ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                for (String sql : ddl.split(";")) {
                    if (!sql.isBlank()) {
                        st.execute(sql);
                    }
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return ds;
    }
}
