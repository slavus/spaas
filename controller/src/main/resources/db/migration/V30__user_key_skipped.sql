-- Node bez bloka spaas (ništa nije upisano): pažnja user-key-skipped umjesto tihog "ok".
ALTER TABLE user_key_node ADD COLUMN skipped INTEGER NOT NULL DEFAULT 0;
