-- „Samo commitaj“: servis ima commit koji namjerno nije primijenjen na nodeu (commitano, nije primijenjeno).
-- Briše se kad se servis primijeni (spremanje s primjenom, „Pregazi“, primjena s remotea) ili obriše.
CREATE TABLE commit_only (
    service TEXT PRIMARY KEY,
    commit_id TEXT NOT NULL,
    marked_at TEXT NOT NULL
);
