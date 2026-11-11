-- SSH ključevi korisnika na nodeovima (UserSshKeys): skup ključeva upisan na sve nodeove i ishod zadnjeg upisa po
-- nodeu. Ključevi su u gitu (cluster/user-keys/<korisnik>.pub), ovdje su samo otisci.
CREATE TABLE user_key_state (
    username    TEXT PRIMARY KEY,
    fingerprint TEXT NOT NULL,
    deployed_at TEXT NOT NULL
);

-- users: korisnik:otisak po retku (zadnji uspješno upisani skup), pending: korisnici čiji ključ treba ukloniti, a
-- upis nije uspio (pažnja noda user-key-pending).
CREATE TABLE user_key_node (
    node    TEXT PRIMARY KEY,
    users   TEXT NOT NULL,
    ok      INTEGER NOT NULL,
    pending TEXT,
    error   TEXT,
    at      TEXT NOT NULL
);
