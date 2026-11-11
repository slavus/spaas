-- Posao premještanja servisa na drugi node (ServiceMove): red se upisuje prije ikakve promjene (running) i prati fazu
-- (started, stopped: izvor je možda zaustavljen, target: djelomični <base>/<svc> na cilju je stvorio ovaj posao,
-- committed: commit s novim nodeom postoji, cleanup: gašenje i premještanje izvora). Red koji je running pri
-- pokretanju kontrolera postaje interrupted: izvor se ponovno pokreće ako commit nije pushan, a servis ima pažnju.
CREATE TABLE move_run (
    job TEXT PRIMARY KEY,
    service TEXT NOT NULL,
    source TEXT NOT NULL,
    target TEXT NOT NULL,
    started_at TEXT NOT NULL,
    phase TEXT NOT NULL,
    state TEXT NOT NULL,
    detail TEXT,
    finished_at TEXT
);
CREATE INDEX move_run_service ON move_run (service, started_at);
