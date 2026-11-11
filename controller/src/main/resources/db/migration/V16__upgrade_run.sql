-- Posao nadogradnje kontejnera (UpgradeService): red se upisuje na početku posla (running) i zatvara na kraju (done).
-- Red koji je running pri pokretanju kontrolera (pad usred posla) postaje interrupted i pažnja servisa
-- upgrade-interrupted, dok sljedeća nadogradnja tog servisa ne upiše novi red. detail: kontejner i tagovi, bez tajni.
CREATE TABLE upgrade_run (
    job TEXT PRIMARY KEY,
    service TEXT NOT NULL,
    started_at TEXT NOT NULL,
    state TEXT NOT NULL,
    detail TEXT,
    finished_at TEXT
);
CREATE INDEX upgrade_run_service ON upgrade_run (service, started_at);
