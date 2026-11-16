-- Backup kontrolera (spaas.db i keys/) na cilj backupa klastera: jedan red (id = 1) sa zadnjim pokušajem i uspjehom.
-- error_code je kod greške (CONTROLLER_BACKUP_*), error_detail kratak redigiran opis (bez tajni).
CREATE TABLE controller_backup (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    last_attempt TEXT,
    last_success TEXT,
    snapshot_id TEXT,
    error_code TEXT,
    error_detail TEXT,
    trigger TEXT
);
