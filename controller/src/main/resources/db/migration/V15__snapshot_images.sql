-- Image s tagom po kontejneru u trenutku snimke (imageRefs iz manifesta), kao JSON objekt kontejner -> image.
-- NULL kod starih snimki. Za oznaku "prije nadogradnje" i vraćanje na stari tag. Bez tajni.
ALTER TABLE backup_snapshot ADD COLUMN images TEXT;
