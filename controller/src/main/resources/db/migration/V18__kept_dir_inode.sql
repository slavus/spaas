-- Uređaj i inode direktorija (stat -c %d:%i) u trenutku upisa: povratak nove glavne verzije Postgresa vraća samo
-- direktorij s istim inodeom (preimenovan, nikad kopiran). Red s razlogom pg-major-running upisuje se prije
-- premještanja podataka i drži servis zauzetim dok se posao ne dovrši ili dok korisnik ne odbaci pažnju.
ALTER TABLE kept_dir ADD COLUMN inode TEXT;
