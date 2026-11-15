-- Isporuka certifikata iz Caddyja aplikacijama (plan 12). Jedan red po (servis, prvo ime zahtjeva). hash je sažetak
-- para koji aplikacija koristi (nakon uspješnog reloada/restarta ili prvog starta), not_after i issuer su zadnjeg
-- para koji Caddy poslužuje, error je zadnja greška isporuke, reload_error zadnja greška reloada/restarta.
CREATE TABLE cert_delivery (
    service TEXT NOT NULL,
    name TEXT NOT NULL,
    node TEXT NOT NULL,
    hash TEXT,
    not_after TEXT,
    issuer TEXT,
    delivered_at TEXT,
    error TEXT,
    reload_error TEXT,
    PRIMARY KEY (service, name)
);
