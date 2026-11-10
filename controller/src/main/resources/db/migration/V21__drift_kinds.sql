-- Vrste drifta: servis na nodeu (service), Caddyfile na edgeu (caddy) i node prema profilu (node). Ključ je
-- (kind, subject), files su odjeljci diffa (jedan po retku), accept_blocked razlog zašto se drift ne može prihvatiti.
CREATE TABLE drift_kinds (
    kind TEXT NOT NULL DEFAULT 'service',
    subject TEXT NOT NULL,
    node TEXT,
    detected_at TEXT,
    diff TEXT,
    files TEXT,
    accept_blocked TEXT,
    PRIMARY KEY (kind, subject)
);
INSERT OR IGNORE INTO drift_kinds (kind, subject, node, detected_at, diff)
    SELECT 'service', service, node, detected_at, diff FROM drift WHERE service IS NOT NULL;
DROP TABLE drift;
ALTER TABLE drift_kinds RENAME TO drift;
