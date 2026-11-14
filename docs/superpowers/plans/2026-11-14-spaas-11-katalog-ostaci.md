# Plan 11: odluke i odgođene stavke

Katalog `catalog/`: 29 `stable` predložaka + 2 `draft` (gitea, opencloud) + ugrađeni garage.

## Draft
- gitea: korisnik je uređivao predložak (swap datoteka editora) cijelo vrijeme plana; nije diran ni testiran.
- opencloud: upload ide kroz javni URL aplikacije; u demu bez stvarnog DNS-a PUT vraća 500. Provjeriti sa stvarnim DNS-om.

## Odluke korisnika
- Samo potpuno otvoren softver; jedina open-core iznimka Gitea. Izbačeni Outline (BSL-1.1) i Metabase (open-core); File Browser (arhiviran) zamijenjen FileBrowser Quantumom.

## Moje odluke
- Restore i premještanje servisa pokreću `backup.post` hookove; hookovi iz starih snapshota se ponovno provjeravaju.
- Servis iz predloška s postInstallom izlaže se (domena, ruta) tek nakon uspješnog postInstalla; rezervacija domene, ponovno pokretanje (`POST /api/services/{name}/post-install`).
- Sigurne zadane postavke: bez trajnih admin ključeva (pocket-id, crow-ci), bez primjera klijenata (dex), `firstRunWarning` za aplikacije gdje prvi korisnik postaje admin.
- CI agenti, Beszel agent: ručni korak (host pristup zabranjen u katalogu); syncthing samo relay (discovery iza L4 gubi IP); blocky bez domene (API bez autentikacije).

## Odgođeno / provjeriti
- Forgejo admin pri instalaciji nemoguć bez lozinke u argv (forgejo nema env/stdin opciju) → firstRunWarning.
- Authelia: sha512-crypt (500 000 rundi) umjesto argon2 (argon2 traži lozinku u argv).
- Dex: passwordDB ostaje uključen dok se ne doda konektor (bez konektora ne starta).
- Immich: ML servis nije u predlošku; backup online (fotografije i baza u različitim trenucima).
- Paperless online backup; nakon restorea sanity checker i reindex.
- minMemoryMb mjeren bez opterećenja.
- Nestabilni testovi: NodeResourceTest, SshNodeExecutorStreamTest (povremeno).

## Verifikacija
CatalogTemplateE2EIT zelen za svih 29 stable; upgrade IT 3/3 (vaultwarden, miniflux, gatus); unit, vitest 620, svelte-check, site testovi zeleni; Lighthouse /catalog/ 1,00.
