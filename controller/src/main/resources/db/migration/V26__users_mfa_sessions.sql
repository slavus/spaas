-- Lokalni računi: TOTP (tajna šifrirana AES-256-GCM ključem <keys-dir>/totp.key: nonce i šifrat), zadnji
-- prihvaćeni korak (zaštita od ponovne upotrebe koda), onemogućen račun, SSH ključ (Task 12).
ALTER TABLE users ADD COLUMN display_name TEXT;
ALTER TABLE users ADD COLUMN totp_secret BLOB;
ALTER TABLE users ADD COLUMN totp_enabled INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN totp_last_step INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN disabled INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN last_login TEXT;
ALTER TABLE users ADD COLUMN password_changed_at TEXT;
ALTER TABLE users ADD COLUMN ssh_key TEXT;

-- Sesije s principalom: izvor računa, LDAP grupe (JSON), „prikaži kao“ (Task 5) i neaktivnost (last_seen).
ALTER TABLE sessions ADD COLUMN created_at TEXT;
ALTER TABLE sessions ADD COLUMN last_seen TEXT;
ALTER TABLE sessions ADD COLUMN source TEXT NOT NULL DEFAULT 'local';
ALTER TABLE sessions ADD COLUMN groups TEXT NOT NULL DEFAULT '[]';
ALTER TABLE sessions ADD COLUMN view_as TEXT;
-- postojeće sesije (svi su bili lokalni korisnici) ostaju valjane do svog isteka, a neaktivnost se broji od sada
UPDATE sessions SET created_at = strftime('%Y-%m-%dT%H:%M:%SZ', 'now'),
    last_seen = strftime('%Y-%m-%dT%H:%M:%SZ', 'now');
CREATE INDEX sessions_username ON sessions(username);

-- Zastavice prijave, npr. breakglass-used (vrijeme zadnje prijave breakglassom dok je admin ne označi pregledanom).
CREATE TABLE auth_flag (
    name TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
