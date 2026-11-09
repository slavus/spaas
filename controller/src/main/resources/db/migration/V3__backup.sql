-- Snimke backupa po servisu, sinkronizirane s noda (ts je ISO UTC iz manifest.json / last.json).
-- location: local, offsite ili both, verified: 1 nakon uspješne provjere vraćanjem.
CREATE TABLE backup_snapshot (
    service TEXT NOT NULL,
    ts TEXT NOT NULL,
    status TEXT NOT NULL,
    size_bytes INTEGER,
    duration_sec INTEGER,
    "commit" TEXT,
    location TEXT NOT NULL,
    verified INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (service, ts)
);

-- Zadnja greška instalacije backupa po servisu (ili node:<ime>), uspješna instalacija briše redak.
CREATE TABLE backup_install_error (
    service TEXT PRIMARY KEY,
    error TEXT NOT NULL,
    at TEXT NOT NULL
);
