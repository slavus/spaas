-- Ažuriranja OS-a (OsUpdateService): zadnje uspjelo stanje noda kao JSON (OsUpdateStatus: broj dostupnih i
-- sigurnosnih ažuriranja, treba li restart, kernel, zadnji restart, repozitoriji, paketi), osvježava se svakih 6 h i
-- na zahtjev. error i error_at su greška zadnje provjere (NULL ako je uspjela), a neuspjela provjera ne briše
-- status_json. Bez tajni.
CREATE TABLE node_os_status (
    node TEXT PRIMARY KEY,
    checked_at TEXT,
    status_json TEXT,
    error TEXT,
    error_at TEXT
);
