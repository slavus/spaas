-- Obavijesti o stavkama pažnje (Notifier): stanje po ključu stavke (deduplikacija, podsjetnik, riješeno) i zapis
-- slanja. Vremena su epoch sekunde. Tajne (URL webhooka, lozinka) ovdje nikad ne idu, a error je klasa greške i status.
CREATE TABLE notify_state (
    key TEXT PRIMARY KEY,
    kind TEXT,
    subject TEXT,
    severity TEXT,
    message TEXT,
    first_seen INTEGER,
    last_sent INTEGER,
    resolved_at INTEGER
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
