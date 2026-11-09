-- Odstupanje noda od profila (ProfileDriftService): rezultat zadnje suhe probe skripte pripreme
-- (/etc/spaas/bootstrap.sh --check) po nodeu. in_sync je 1 (u skladu), 0 (odstupa) ili NULL (provjera nije uspjela,
-- npr. node nedostupan, razlog je u error). items_json su JSON stavke razlika {step, item, want, have, skipped} iz
-- zadnje uspjele provjere. Bez tajni.
CREATE TABLE node_profile_drift (
    node TEXT PRIMARY KEY,
    checked_at TEXT NOT NULL,
    in_sync INTEGER,
    items_json TEXT NOT NULL,
    error TEXT
);
