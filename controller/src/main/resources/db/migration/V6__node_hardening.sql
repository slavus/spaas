-- Postupno ojačavanje preuzetog servera (NodeHardening): stanje koraka po nodeu. state je todo, done ili skipped,
-- backup je direktorij kopije na nodeu (/etc/spaas/adopt-backup/<ts>-<korak>) iz kojega ide povratak, detail je
-- sažetak za GUI, a data JSON koraka (revizija vatrozida: popis portova, deny: dopušteni portovi). Bez tajni.
CREATE TABLE node_hardening (
    node TEXT NOT NULL,
    step TEXT NOT NULL,
    state TEXT NOT NULL,
    backup TEXT,
    detail TEXT,
    data TEXT,
    updated_at TEXT NOT NULL,
    updated_by TEXT,
    PRIMARY KEY (node, step)
);
