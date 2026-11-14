# spaas plan 11: katalog predložaka — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Javni katalog `catalog/` dobiva 32 provjerena predloška (uz ugrađeni garage), svaki stvarno pokrenut na demo klasteru s domenom, backupom i povratkom, te stranicu kataloga na webu.

**Architecture:** Predlošci slijede postojeći format (`docs/guide/templates.md`: `template.yml` + `compose.yml`, pravila composea, ograničenja kataloga bez host pristupa, hookovi samo `docker compose exec …`). Novi IT `CatalogTemplateE2EIT` na infrastrukturi demo klastera (`dev/demo`, `DemoCluster`) za zadani popis id-ova: stvori servis iz predloška kroz API, čeka zdravlje, provjeri HTTPS kroz Caddy (`tls internal`), napravi backup, obriše podatke, vrati backup, provjeri da aplikacija radi, ukloni servis. `status: stable` dobiva samo predložak koji prođe IT; ostali ostaju `draft` s razlogom u `index.yml` komentaru i izvještaju. Rad ide u valovima po 6–7 predložaka; svaki val je zadatak.

**Tech Stack:** postojeći (Java 25/Quarkus kontroler, JUnit/Testcontainers E2E, Astro stranica). Za svaku aplikaciju aktualna dokumentacija kroz `ctx7` ili službene stranice (WebFetch) — nikad iz sjećanja.

**Spec:** odluke korisnika (memorija `spaas-user-decisions`, 2026-11-14): popis aplikacija ispod; samo potpuno otvoren softver uz izuzetak Gitee (open-core, korisnik ju je zadržao uz Forgejo); predlošci na engleskom.

## Global Constraints

- Popis (30; outline izbačen zbog BSL-1.1, metabase jer je open-core — iznimka je samo Gitea; odluke korisnika): nextcloud, opencloud, gitea (postojeći nacrti) + forgejo, vaultwarden, uptime-kuma, memos, microbin, lldap, authelia, pocket-id, dex, woodpecker, crow-ci, wakapi, atuin, filebrowser, syncthing-relay (relay + discovery), paperless-ngx, bookstack, vikunja, miniflux, readeck, immich, gatus, beszel, blocky, lemmy. (Ime id-a = ime direktorija, valjano ime servisa.)
- `catalog/templates/gitea/` je trenutno otvoren u korisnikovom editoru (`.template.yml.kate-swp`): ne mijenjati ga dok swap datoteka postoji; ako postoji kad val 1 dođe do gitee, preskočiti giteu i javiti.
- Slike: točan tag (nikad `latest`), službeni image projekta; verzija u `index.yml` = verzija aplikacije.
- Pravila composea i kataloga iz `docs/guide/templates.md` vrijede bez iznimke (bind mountovi pod `./_data`, bez objavljenih portova, `internal`/`edge` mreže, limiti, `spaas.backup` labela, bez host pristupa). Predložak koji treba host pristup (npr. Beszel agent) dijeli se: u katalog ide samo dio bez host pristupa, a ostatak se dokumentira kao ručni korak u `notes` — nikad iznimka u pravilima.
- Tajne samo kao `${secret:KEY}`; tajna u `postInstall` argv ⇒ `draft`. Prednost konfiguraciji kroz env/datoteke.
- `name`, `description`, `notes` na engleskom; kratko, bez marketinga (copy-lint stranice vrijedi za stranicu kataloga).
- `minMemoryMb` izmjeren u IT-u (vršna potrošnja + 25 %, zaokruženo).
- `index.yml`: sha256 za svaku datoteku (`CatalogDraftsTest` provjerava).
- Licenca i izvor (URL repoa) svake aplikacije u `index.yml` (novi opcionalni ključevi `license`, `source`, `homepage`; kontroler ih mora prihvatiti — dio Taska 1).
- Docker higijena: sve s labelom demo klastera, brisanje samo po labeli, nikad globalni prune; ne dirati `spaas-dev`, `portainer`, `raketko-*`. Memorija: maven `-Xmx768m`, jedan IT odjednom.
- Commitovi s trailerima iz `global-context.md`.

## Review Focus

1. Backup i povratak stvarno vraćaju podatke aplikacije (ne samo da naredba prođe): IT upisuje podatak kroz API/UI aplikacije prije backupa i čita ga nakon povratka.
2. Aplikacije koje rade OIDC/LDAP (authelia, pocket-id, dex, lldap) i ovise o `${domain}`: ispravni callback URL-ovi i issuer pod HTTPS-om kroz Caddy.
3. Aplikacije s prvim pokretanjem kroz web (`firstRunWarning`) — instalater ne smije ostati javno otvoren bez upozorenja.
4. Nadogradnja: predložak s verzijom N mora se moći nadograditi na N+1 kroz postojeći tok nadogradnje (bar za 3 predloška u IT-u).
5. Resursi na malom VPS-u: `minMemoryMb` i limiti realni; Immich i Lemmy posebno.

---

### Task 1: Okvir: IT za predloške, ključevi `license`/`source`/`homepage`

**Files:** Create `controller/src/test/java/net/slavus/spaas/e2e/CatalogTemplateE2EIT.java` (parametriziran popisom id-ova iz system propertyja `spaas.it.templates`, zadano sve `draft` iz `index.yml`), `controller/src/test/java/net/slavus/spaas/e2e/templates/<id>.probe.yml` (po predlošku: HTTP putanja i očekivani status/tekst, upis i čitanje podatka za backup provjeru — preko HTTP API-ja aplikacije ili `docker compose exec`). Modify `CatalogIndex` (novi opcionalni ključevi), `docs/guide/templates.md`, `CatalogDraftsTest`.
- [ ] Testovi: `indexAcceptsLicenseSourceHomepage`, `unknownKeyStillRejected`; IT nad postojećim `nextcloud` nacrtom prolazi do kraja (ili jasno pada s razlogom).
- [ ] Commit: `test(katalog): E2E okvir za predloške, licenca i izvor u indexu`.

### Task 2: Val 1 — nextcloud, opencloud, gitea, forgejo, vaultwarden, uptime-kuma, memos, microbin
- [ ] Za svaki: dokumentacija → compose + template → probe → IT zelen → `stable` + sha256; inače `draft` s razlogom.
- [ ] Commit po predlošku: `feat(katalog): <id>`.

### Task 3: Val 2 — identitet: lldap, authelia, pocket-id, dex
- [ ] Kao Task 2, plus: IT spaja spaas na lldap kao vanjski LDAP (postojeće postavke LDAP-a) i prijavljuje LDAP korisnika; authelia/pocket-id/dex: OIDC discovery dostupan na `https://${domain}/.well-known/openid-configuration` s ispravnim issuerom.

### Task 4: Val 3 — razvoj i alati: woodpecker, crow-ci, wakapi, atuin, filebrowser, syncthing-relay
- [ ] Kao Task 2. Woodpecker/Crow: server + agent bez host pristupa (agent koristi Docker kroz `docker.sock` ⇒ to je host pristup: agent ide u `notes` kao ručni korak ili se predložak ograničava na server; odluka u izvještaju). Syncthing relay/discovery: portovi kroz L4 rute (opisati u `notes`).

### Task 5: Val 4 — dokumenti i rad: paperless-ngx, bookstack, (outline uklonjen), vikunja, miniflux, readeck
- [ ] Kao Task 2. Outline: S3 preko garagea na istom klasteru (notes: korak povezivanja), OIDC preko jednog od providera iz vala 2 u notes.

### Task 6: Val 5 — teže i infrastruktura: immich, gatus, beszel, blocky, lemmy
- [ ] Kao Task 2. Blocky: DNS kroz L4 rutu 53/udp+tcp (notes + upozorenje o otvorenom resolveru). Beszel: hub u katalogu, agent ručno (notes). Immich: ML servis opcionalan (zasebni compose profil nije dopušten ⇒ dokumentirati ili isključiti).
- [ ] IT nadogradnje za 3 predloška (vaultwarden, memos, miniflux): N → N+1 kroz tok nadogradnje.

### Task 7: Stranica kataloga i dokumentacija
**Files:** `site/src/pages/catalog.astro` (generirano iz `catalog/index.yml` + `template.yml`: ime, opis, licenca, izvor, min RAM, status), nav poveznica, `docs/guide/templates.md` (popis i kako dodati katalog), README sekcija.
- [ ] Testovi: `catalogPageListsEveryEntry`, `statusAndLicenseShown`, copy-lint; Lighthouse ≥ 0,98 na `/catalog/`.

---

## Završna provjera i spajanje
- [ ] `CatalogTemplateE2EIT` nad svim `stable` predlošcima u jednom prolazu; `CatalogDraftsTest`, puni unit; site test/build/Lighthouse.
- [ ] Završni review + sigurnosna provjera (posebno: nijedan katalog predložak ne dobiva host pristup, tajne ne u argv, nema `latest`).
- [ ] `docs/superpowers/plans/2026-11-14-spaas-11-katalog-ostaci.md` (koji su `draft` i zašto), merge na `main`, izvješće korisniku.

## Postupak
Lakši SDD: implementer po valu; review po valu (valovi su izolirani po direktorijima, pa mogu ići i paralelno nakon Taska 1, najviše 2 vala istovremeno zbog Dockera i memorije — samo jedan IT odjednom na stroju, ostali čekaju).
