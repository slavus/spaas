-- Otisak (SHA-256) lokalnih korisnika i keys/ u trenutku zadnjeg uspješnog backupa kontrolera: promjena napravljena
-- dok kontroler ne radi (ili prije prvog otkucaja rasporeda) prepozna se i nakon ponovnog pokretanja.
ALTER TABLE controller_backup ADD COLUMN fingerprint TEXT;
