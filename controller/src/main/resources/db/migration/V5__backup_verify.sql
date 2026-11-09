-- Tjedna provjera vraćanja (VerifyService): ts je početak pokušaja (ISO UTC), snapshot_ts provjerena snimka
-- (ISO UTC, null ako je nije bilo), status ok, failed ili skipped (nema lokalne snimke), output sažetak (bez tajni).
-- Zadnji redak sa statusom failed je upozorenje servisa, a čuva se zadnjih nekoliko redaka po servisu.
CREATE TABLE backup_verify (
    service TEXT NOT NULL,
    ts TEXT NOT NULL,
    snapshot_ts TEXT,
    status TEXT NOT NULL,
    output TEXT,
    PRIMARY KEY (service, ts)
);
