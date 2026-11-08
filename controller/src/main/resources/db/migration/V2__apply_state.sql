CREATE TABLE pending_apply (
    service TEXT PRIMARY KEY,
    added_at TEXT NOT NULL
);

CREATE TABLE domain_owner (
    domain TEXT PRIMARY KEY,
    service TEXT NOT NULL
);
