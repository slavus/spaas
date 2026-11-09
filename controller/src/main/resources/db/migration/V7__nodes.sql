-- Odstupanje noda od profila (ProfileDriftService): rezultat zadnje suhe probe skripte pripreme
-- (/etc/spaas/bootstrap.sh --check) po nodeu. state je in-sync, drift, script-pending (stanje je u skladu, ali cijela
-- skripta iz gita još nije primijenjena) ili unknown (provjera nije uspjela, npr. node nedostupan, razlog je u error).
-- items_json su JSON stavke razlika {step, item, want, have, skipped, accepted} iz zadnje uspjele provjere. Bez tajni.
CREATE TABLE node_profile_drift (
    node TEXT PRIMARY KEY,
    checked_at TEXT NOT NULL,
    state TEXT NOT NULL,
    items_json TEXT NOT NULL,
    error TEXT
);
