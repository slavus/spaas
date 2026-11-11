-- Audit samo za dodavanje i kroz INSERT: novi red ne smije zauzeti postojeći ili raniji id. INSERT OR REPLACE bi
-- inače obrisao red mimo okidača audit_no_delete (bez recursive_triggers REPLACE ne pokreće DELETE okidače).
-- Id koji dodjeljuje SQLite je u BEFORE INSERT okidaču -1, pa se ne provjerava.
CREATE TRIGGER audit_insert_order BEFORE INSERT ON audit
WHEN NEW.id IS NOT NULL AND NEW.id <> -1 AND NEW.id <= (SELECT COALESCE(MAX(id), 0) FROM audit)
BEGIN
    SELECT RAISE(ABORT, 'audit je samo za dodavanje');
END;
