-- Obavijesti o stavkama pažnje (Notifier). Vremena su epoch sekunde. Tajne (URL webhooka, lozinka) ovdje nikad ne
-- idu, a error je klasa greške i status.
-- notify_state: što je viđeno (po ključu stavke): prvo viđenje, zadnja težina i poruka, od kad je nema.
CREATE TABLE notify_state (
    key TEXT PRIMARY KEY,
    kind TEXT,
    subject TEXT,
    severity TEXT,
    message TEXT,
    first_seen INTEGER,
    resolved_at INTEGER
);

-- notify_sent: što je koji kanal primio (deduplikacija, podsjetnik, eskalacija i riješeno po kanalu). Ključ
-- #snapshot označava da je kanal dobio zbirnu poruku stanja pri uključivanju.
CREATE TABLE notify_sent (
    channel TEXT NOT NULL,
    key TEXT NOT NULL,
    severity TEXT,
    last_sent INTEGER,
    PRIMARY KEY (channel, key)
);

-- notify_channel: kanal koji ne radi (broj neuspjeha zaredom, sljedeći pokušaj, kratak razlog), preživi restart.
CREATE TABLE notify_channel (
    channel TEXT PRIMARY KEY,
    failures INTEGER,
    next_at INTEGER,
    reason TEXT
);

-- notify_config: zadnji ispravan monitoring.yml (obavijesti rade dalje kad je datoteka u gitu neispravna).
CREATE TABLE notify_config (
    id INTEGER PRIMARY KEY,
    yaml BLOB
);

CREATE TABLE notify_log (
    id INTEGER PRIMARY KEY,
    ts INTEGER,
    channel TEXT,
    event TEXT,
    items INTEGER,
    ok INTEGER,
    error TEXT
);

CREATE INDEX notify_log_channel_ts ON notify_log(channel, ts);
