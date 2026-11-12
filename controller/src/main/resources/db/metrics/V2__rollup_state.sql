-- Stanje sažimanja u bazi (ne u heapu): dirty_from je najraniji ts upisan od zadnjeg rollupa. Upis ga snižava u
-- svojoj transakciji, a rollup ga čita i pomiče u svojoj; BEGIN IMMEDIATE ih serijalizira, pa se nijedan odsječak ne
-- izgubi, a nakon restarta kontrolera rollup ne čita ponovno sve sirove retke. 0 = sve (prvi rollup).
CREATE TABLE meta (
    key   TEXT PRIMARY KEY,
    value INTEGER NOT NULL
);

INSERT INTO meta (key, value) VALUES ('dirty_from', 0);

-- Brojanje aktivnih serija za granicu kardinalnosti (zadnja 24 h) i brisanje starih serija.
CREATE INDEX series_kind_last ON series (kind, last_ts);
