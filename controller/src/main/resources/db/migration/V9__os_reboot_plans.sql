-- Restart u prozoru (politika window, NodeUpdateJob): nadogradnja ide odmah, a restart nodeova koji ga trebaju je
-- plan koji zakazivač pokreće na početku prozora i koji preživi restart kontrolera. batches_json su serije nodeova
-- redom (postupno ažuriranje: bez servisa, sa servisima, edge zadnji i sam). state je pending, running, done,
-- failed ili expired (prozor je istekao prije restarta svih nodeova). progress_json je {done: [nodeovi], baselines:
-- {node: {servis: [kontejneri koji su radili prije restarta]}}}, da se nakon restarta kontrolera posao nastavi.
-- job_id je zadnji posao koji izvodi plan, origin_job posao nadogradnje. Bez tajni.
CREATE TABLE os_reboot_plans (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batches_json TEXT NOT NULL,
    window_start TEXT NOT NULL,
    window_end TEXT NOT NULL,
    user_name TEXT NOT NULL,
    origin_job TEXT,
    state TEXT NOT NULL,
    job_id TEXT,
    progress_json TEXT NOT NULL,
    message TEXT,
    created_at TEXT NOT NULL
);
