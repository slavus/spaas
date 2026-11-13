-- Postavke korisnika koje nisu u gitu: zasad jezik sučelja (kod iz Languages.SUPPORTED). Lokalni i LDAP korisnici
-- dijele tablicu (ime je jedinstveno među izvorima). updated_at je ISO-8601 trenutak zadnje izmjene.
CREATE TABLE user_prefs (
    username TEXT PRIMARY KEY,
    lang TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
