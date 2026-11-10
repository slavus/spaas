-- Povod snimke (schedule, manual, final, safety, verify) i način backupa (online, app-stop, full-stop) iz manifest.json.
-- Null za snimke starijih manifesta i za neuspjele pokušaje.
ALTER TABLE backup_snapshot ADD COLUMN reason TEXT;
ALTER TABLE backup_snapshot ADD COLUMN mode TEXT;
