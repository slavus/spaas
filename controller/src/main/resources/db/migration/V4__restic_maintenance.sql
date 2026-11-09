-- Održavanje restic repozitorija s edge noda: kind je check (tjedno) ili prune (mjesečno), ts ISO UTC,
-- ok 1/0, output skraćeni izlaz restica (bez tajni).
CREATE TABLE restic_maintenance (
    service TEXT NOT NULL,
    kind TEXT NOT NULL,
    ts TEXT NOT NULL,
    ok INTEGER NOT NULL,
    output TEXT,
    PRIMARY KEY (service, kind, ts)
);
