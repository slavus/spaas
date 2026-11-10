-- Stari direktoriji koje je spaas sam napravio i čuva do roka (KeptDirs): Postgres prije nove glavne verzije
-- (<base>/<svc>/_old/<ime>), dump nadogradnje (/backups/<svc>/upgrade-<ts>) i izvorni direktorij premještenog
-- servisa (<base>/.spaas-moved/<svc>-<ts>). Zakazano čišćenje briše samo upisane putanje koje odgovaraju strogom
-- uzorku i nisu simboličke veze, inače red ostaje s problemom (pažnja kept-dir-invalid). Polje keep_until: UTC datum.
CREATE TABLE kept_dir (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    service TEXT NOT NULL,
    node TEXT NOT NULL,
    path TEXT NOT NULL,
    reason TEXT NOT NULL,
    keep_until TEXT NOT NULL,
    created_at TEXT NOT NULL,
    problem TEXT,
    UNIQUE (node, path)
);
CREATE INDEX kept_dir_service ON kept_dir (service);
