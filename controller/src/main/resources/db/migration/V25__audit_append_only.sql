-- Audit samo za dodavanje: IP i detalj, lanac sažetaka (prev_hash, hash) i okidači koji odbijaju UPDATE i DELETE.
-- Jedina dopuštena izmjena je jednokratni upis lanca u stari red bez njega (Audit.backfillChain), bez promjene
-- ostalih stupaca.
ALTER TABLE audit ADD COLUMN ip TEXT;
ALTER TABLE audit ADD COLUMN detail TEXT;
ALTER TABLE audit ADD COLUMN prev_hash TEXT;
ALTER TABLE audit ADD COLUMN hash TEXT;

CREATE INDEX audit_ts ON audit(ts);
CREATE INDEX audit_username ON audit(username);
CREATE INDEX audit_action ON audit(action);

CREATE TRIGGER audit_no_update BEFORE UPDATE ON audit
WHEN OLD.hash IS NOT NULL OR NEW.hash IS NULL OR NEW.prev_hash IS NULL
    OR NEW.id IS NOT OLD.id OR NEW.ts IS NOT OLD.ts OR NEW.username IS NOT OLD.username
    OR NEW.action IS NOT OLD.action OR NEW.object IS NOT OLD.object OR NEW.detail IS NOT OLD.detail
    OR NEW.ip IS NOT OLD.ip
BEGIN
    SELECT RAISE(ABORT, 'audit je samo za dodavanje');
END;

CREATE TRIGGER audit_no_delete BEFORE DELETE ON audit
BEGIN
    SELECT RAISE(ABORT, 'audit je samo za dodavanje');
END;
