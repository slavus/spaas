-- Posao koji je upisao red (npr. pg-major:<ts> za novu glavnu verziju Postgresa): nakon pada kontrolera red čiji je
-- posao već commitan (trailer Spaas-Upgrade-Ts u gitu) dobiva rok i servis se pušta. Prazno: stari redovi i redovi
-- povratka (oni se usklađuju po Spaas-Rollback).
ALTER TABLE kept_dir ADD COLUMN op TEXT;
