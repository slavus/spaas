-- Sažetak zadnja 24 h (GET /api/backups/last24h) čita samo snimke od zadanog trenutka, ne cijelu tablicu.
CREATE INDEX backup_snapshot_ts ON backup_snapshot(ts);
