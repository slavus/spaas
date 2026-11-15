-- Čekanje prvog certifikata (plan 12): kontejneri servisa koji se ne pokreću dok certifikat ne stigne. Red postoji
-- dok posao čekanja radi, pa se nakon restarta kontrolera čekanje nastavlja s istim rokom (started_at + 10 min).
CREATE TABLE cert_wait (
    service TEXT PRIMARY KEY,
    node TEXT NOT NULL,
    containers TEXT NOT NULL,
    started_at TEXT NOT NULL
);
