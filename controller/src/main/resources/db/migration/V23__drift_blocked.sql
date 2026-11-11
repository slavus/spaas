-- Odjeljci drifta koji se pojedinačno ne mogu prihvatiti u git (drift noda: sigurnosne postavke i generirane
-- datoteke), jedan po retku kao odjeljak, tabulator, razlog. NULL kad takvih nema.
ALTER TABLE drift ADD COLUMN blocked TEXT;
