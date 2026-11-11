-- Sažetak Caddyfilea i conf datoteka zadnje uspješne primjene na edge (Caddyfile, conf/<rel>): osnovica drifta
-- Caddyja, preživljava restart kontrolera.
CREATE TABLE caddy_applied (
    path TEXT PRIMARY KEY,
    sha256 TEXT NOT NULL,
    applied_at TEXT
);
