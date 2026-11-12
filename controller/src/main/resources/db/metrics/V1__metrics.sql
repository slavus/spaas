-- Baza metrika (metrics.db, datasource "metrics"); odvojena od spaas.db, pa se može obrisati bez gubitka stanja.
-- ts je u sekundama (UTC epoch). cpu noda je % svih jezgri, cpu kontejnera % jedne jezgre (kao docker stats).
-- e5 je broj 5xx odgovora u sekundi, p95_ms je null kad u intervalu nije bilo zahtjeva.
-- Ključ serije: node = ime noda; ctr = <node>/<ime kontejnera>; host = domena (nepoznate su "_other").
CREATE TABLE series (
    id        INTEGER PRIMARY KEY,
    kind      TEXT    NOT NULL CHECK (kind IN ('node', 'ctr', 'host')),
    key       TEXT    NOT NULL,
    node      TEXT,
    service   TEXT,
    container TEXT,
    last_ts   INTEGER NOT NULL,
    UNIQUE (kind, key)
);

CREATE INDEX series_service ON series (service) WHERE kind = 'ctr';

CREATE TABLE node_raw (
    sid        INTEGER NOT NULL,
    ts         INTEGER NOT NULL,
    cpu        REAL,
    mem_used   INTEGER,
    mem_total  INTEGER,
    disk_used  INTEGER,
    disk_total INTEGER,
    rx_bps     REAL,
    tx_bps     REAL,
    load1      REAL,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

CREATE TABLE node_5m (
    sid        INTEGER NOT NULL,
    ts         INTEGER NOT NULL,
    cpu        REAL,
    mem_used   INTEGER,
    mem_total  INTEGER,
    disk_used  INTEGER,
    disk_total INTEGER,
    rx_bps     REAL,
    tx_bps     REAL,
    load1      REAL,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

CREATE TABLE ctr_raw (
    sid INTEGER NOT NULL,
    ts  INTEGER NOT NULL,
    cpu REAL,
    mem INTEGER,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

CREATE TABLE ctr_5m (
    sid INTEGER NOT NULL,
    ts  INTEGER NOT NULL,
    cpu REAL,
    mem INTEGER,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

CREATE TABLE host_raw (
    sid    INTEGER NOT NULL,
    ts     INTEGER NOT NULL,
    rps    REAL,
    e5     REAL,
    p95_ms REAL,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

CREATE TABLE host_5m (
    sid    INTEGER NOT NULL,
    ts     INTEGER NOT NULL,
    rps    REAL,
    e5     REAL,
    p95_ms REAL,
    PRIMARY KEY (sid, ts)
) WITHOUT ROWID;

-- Brisanje starih redaka (rollup) ide po ts preko svih serija.
CREATE INDEX node_raw_ts ON node_raw (ts);
CREATE INDEX node_5m_ts ON node_5m (ts);
CREATE INDEX ctr_raw_ts ON ctr_raw (ts);
CREATE INDEX ctr_5m_ts ON ctr_5m (ts);
CREATE INDEX host_raw_ts ON host_raw (ts);
CREATE INDEX host_5m_ts ON host_5m (ts);

-- Zauzeće diska po servisu na nodeu (kind: data = _data, backups = lokalne kopije).
CREATE TABLE du (
    node    TEXT    NOT NULL,
    kind    TEXT    NOT NULL CHECK (kind IN ('data', 'backups')),
    service TEXT    NOT NULL,
    bytes   INTEGER NOT NULL,
    ts      INTEGER NOT NULL,
    PRIMARY KEY (node, kind, service)
);

-- Zadnji pročitani uzorak po nodeu (kolektor potvrđuje starije).
CREATE TABLE cursor (
    node    TEXT PRIMARY KEY,
    last_ts INTEGER NOT NULL
);
