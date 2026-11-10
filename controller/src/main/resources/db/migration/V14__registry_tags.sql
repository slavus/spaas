-- Predmemorija tagova iz registryja (UpgradeCheckService), po repozitoriju imagea (registry/repository).
-- tags je JSON popis zadnjeg uspjelog dohvata (fetched_at), a neuspio dohvat čuva tagove i upisuje error.
-- next_try: nakon 429 se ne pokušava prije tog trenutka (Retry-After). tried_at: zadnji pokušaj, za ograničenje
-- ručnog osvježavanja. Bez tajni.
CREATE TABLE registry_tags (
    repo TEXT PRIMARY KEY,
    fetched_at TEXT,
    tags TEXT,
    error TEXT,
    next_try TEXT,
    tried_at TEXT
);
