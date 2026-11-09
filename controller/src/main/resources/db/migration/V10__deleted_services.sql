-- Obrisani servisi čija se završna snimka čuva (ServiceRemoval): node i restic repozitorij (null bez offsite cilja),
-- vrijeme završne snimke (ISO) i datum do kojeg se čuva (YYYY-MM-DD, UTC, uključivo). Do tog datuma održavanje
-- restica (ResticMaintenance) održava i taj repozitorij, a nakon njega je servis spreman za trajno brisanje
-- (DeletedServicePurge). Redak nestaje trajnim brisanjem ili kad servis istog imena ponovno postoji u gitu. Bez tajni.
CREATE TABLE deleted_services (
    service TEXT PRIMARY KEY,
    node TEXT NOT NULL,
    repository TEXT,
    final_ts TEXT NOT NULL,
    keep_until TEXT NOT NULL,
    deleted_at TEXT NOT NULL
);
