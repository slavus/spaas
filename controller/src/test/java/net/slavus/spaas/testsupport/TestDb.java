package net.slavus.spaas.testsupport;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.sqlite.SQLiteDataSource;

/** SQLite baza sa shemom iz Flyway migracija, kao u aplikaciji. */
public final class TestDb {

    private TestDb() {}

    public static SQLiteDataSource create(Path file) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + file);
        // kao u aplikaciji (application.properties: additional-jdbc-properties)
        ds.setBusyTimeout(10_000);
        try (var c = ds.getConnection(); var st = c.createStatement()) {
            for (String m : List.of("V1__init.sql", "V2__apply_state.sql", "V3__backup.sql",
                    "V4__restic_maintenance.sql", "V5__backup_verify.sql", "V6__node_hardening.sql",
                    "V7__nodes.sql", "V8__os_updates.sql", "V9__os_reboot_plans.sql", "V10__deleted_services.sql",
                    "V11__backup_snapshot_reason.sql", "V12__commit_only.sql",
                    "V13__backup_snapshot_ts_index.sql", "V14__registry_tags.sql", "V15__snapshot_images.sql",
                    "V16__upgrade_run.sql", "V17__kept_dir.sql", "V18__kept_dir_inode.sql", "V19__kept_dir_role.sql",
                    "V20__move_run.sql", "V21__drift_kinds.sql", "V22__caddy_applied.sql",
                    "V23__drift_blocked.sql", "V24__kept_dir_op.sql", "V25__audit_append_only.sql",
                    "V26__users_mfa_sessions.sql", "V27__audit_insert_order.sql", "V28__ldap_users.sql",
                    "V29__user_key_state.sql", "V30__user_key_skipped.sql", "V31__ldap_external_only.sql",
                    "V32__notify.sql", "V33__apply_failed.sql", "V34__user_prefs.sql", "V35__post_install_pending.sql",
                    "V36__cert_delivery.sql", "V37__cert_wait.sql", "V38__controller_backup.sql",
                    "V39__controller_backup_fingerprint.sql")) {
                String ddl;
                try (InputStream in = TestDb.class.getResourceAsStream("/db/migration/" + m)) {
                    ddl = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
                for (String sql : statements(ddl)) {
                    st.execute(sql);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return ds;
    }

    /** Naredbe migracije odvojene s {@code ;}; tijelo okidača ({@code BEGIN … END;}) ostaje u jednoj naredbi. */
    static List<String> statements(String ddl) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String part : ddl.split(";")) {
            cur.append(part);
            String text = cur.toString().strip();
            String upper = text.replaceAll("(?m)^\\s*--.*$", "").strip().toUpperCase(Locale.ROOT);
            if (upper.startsWith("CREATE TRIGGER") && !upper.endsWith("END")) {
                cur.append(';');
                continue;
            }
            if (!upper.isEmpty()) {
                out.add(text);
            }
            cur.setLength(0);
        }
        return out;
    }
}
