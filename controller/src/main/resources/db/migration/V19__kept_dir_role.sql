-- Uloga direktorija u kept_dir (old-data: stari podaci, current-data: trenutni podaci koje je povratak stavio na
-- stranu, dump: dump nadogradnje) i inodeovi (dev:ino, odvojeni zarezom) koji u _data/<dir> znače da je nedovršen
-- posao riješen (provjera na nodeu prije puštanja servisa). Prazno: stari podaci, prihvaća se samo vlastiti inode.
ALTER TABLE kept_dir ADD COLUMN role TEXT;
ALTER TABLE kept_dir ADD COLUMN expect TEXT;
