-- Poznati LDAP korisnici (barem jednom prijavljeni): predmemorija za sinkronizaciju, popis korisnika i „prikaži kao“.
-- Bez lozinki. groups je JSON popis DN-ova grupa, disabled = 1 kad ga sinkronizacija više ne nađe u LDAP-u.
CREATE TABLE ldap_user (
    username TEXT PRIMARY KEY,
    dn TEXT NOT NULL,
    display_name TEXT,
    mail TEXT,
    groups TEXT NOT NULL DEFAULT '[]',
    last_sync TEXT,
    last_login TEXT,
    disabled INTEGER NOT NULL DEFAULT 0
);
