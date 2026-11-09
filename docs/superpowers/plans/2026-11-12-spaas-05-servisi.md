# spaas plan 5: Servisi u GUI-ju do kraja — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Sve što odobreni mockup pokazuje na ekranima servisa radi s pravim podacima, osim nadogradnji i premještanja (plan 6). Plan pokriva:
- postavke servisa (domena, izloženi kontejner, limiti) i brisanje servisa
- predloške servisa: ugrađeni su samo Garage (S3) i OpenLDAP, a ostali dolaze iz kataloga s interneta (Git repozitorij koji se s vremenom proširuje i nadograđuje). Nextcloud, OpenCloud i Gitea pripremljeni su kao nacrti kataloga i dovršavaju se na kraju (odluka korisnika)
- čarobnjak za novi servis do kraja (korak Pregled, redoslijed instalacije iz spec 7)
- detalj servisa: bannere za drift i backup, uloge, limite, isječak Caddy rute, stablo na disku, `app.yml`, „Samo commitaj“
- `.env` karticu do kraja
- popis servisa s filterima i stanjima
- povijest s izvorom commita i poslovima u tijeku
- sitnice na stranici Backupi
- webhook za push u repo

**Architecture:**
- Sve promjene servisa idu kroz postojeći `ChangeService` (commit, push, primjena). Nema novih putova pisanja.
- Sve operacije koje zaustavljaju kontejnere uzimaju `NodeOps` (plan 4), uz redoslijed brava NodeOps → RepoLock.
- Predlošci su YAML datoteke ugrađene u kontroler. Admin ih može nadjačati u repou, u `templates/<ime>/`.

**Tech Stack:** kao u planovima 1–4 (Java 25, Quarkus, SvelteKit, JGit, SQLite).

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`:
- odjeljak 7 (model servisa, predlošci, instalacija)
- odjeljak 10 (tok promjena, webhook, „samo commitaj“)
- odjeljak 14 (GUI za `.env`)
- odjeljak 17 (Servisi, Detalj servisa, Novi servis)

**Ulaz:**
- `docs/superpowers/plans/2026-11-11-spaas-plan-5-9-roadmap.md`, odjeljak „Plan 5“ (stavke #N iz usporedbe s mockupom)
- `docs/superpowers/plans/2026-11-11-spaas-04-nodeovi-ostaci.md`
- mockup `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`, funkcije:
  - `vServices`/`drawSvcs`
  - `vSvc`, `svcOverview`, `svcCompose`, `svcEnv`, `svcSettings`
  - `vNew` i `TPL`
  - `vHistory`/`histList`
  - `vBackups`

## Postupak (odluka korisnika)

Lakši postupak: implementacija s testovima (TDD) za svaki zadatak. Zaseban review dobivaju samo rizični zadaci: brisanje (2), katalog s interneta (3b), webhook (10), vanjske rute i WG (11), L4 rute (11b) i Caddyfile (12). Ostali zadaci (1, 3, 4–9) idu na jedan zajednički review po skupini, s jednim krugom ispravaka. E2E (13) i završni review cijelog plana ostaju.

## Global Constraints

- **Ograničenja iz planova 1–4 vrijede i dalje:**
  - Java 25
  - tekst na hrvatskom kroz `hr.json`
  - nema tajni u gitu u čistom tekstu
  - Edit/Write umjesto heredoca i skripti za izmjene
  - TDD sa zabilježenim RED
  - strogi host ključevi
  - nikad ne srušiti postojeće servise na preuzetom serveru
- **Brave:** svaka operacija koja zaustavlja ili briše kontejnere uzima `NodeOps` noda servisa (`claimWaiting` izvan RepoLocka; `409 NODE_BUSY` kad je zauzet).
- **Klizači** samo za vrijednosti koje se stvarno mogu mijenjati. Limiti CPU-a idu od 0,1 do broja jezgri noda, memorije od 64 MB do RAM-a noda.
- **Preuzeti servisi koji nisu usklađeni** (`adoption.state = unmanaged`) nemaju Postavke ni brisanje. Imaju samo „otpusti“, koji miče servis iz gita, a izvorni projekt ostavlja da radi.
- **Brisanje:**
  - prije brisanja uvijek ide završni backup, koji se čuva 30 dana
  - podaci u `_data` se ne brišu dok taj backup ne uspije
  - potvrda upisom imena servisa
- **Predlošci:**
  - tajne se generiraju na kontroleru (32 znaka, `SecureRandom`, abeceda `[A-Za-z0-9]`) i idu u `.env.age`
  - nijedna tajna nije u YAML-u predloška
- **Webhook:** tajna u `secrets/webhook.age`, provjera HMAC-SHA256 (GitHub, Gitea i GitLab formati). Bez tajne webhook je isključen.

## Review Focus

1. **Brisanje servisa kojem završni backup ne uspije:** ništa se ne briše, a GUI kaže zašto. Test je u Tasku 2, `deleteKeepsEverythingWhenFinalBackupFails`.
2. **Promjena domene ili izloženog kontejnera:** stara ruta nestaje iz Caddyfilea u istom commitu, a `domain_owner` se ažurira. Domena koju drži drugi servis odbija se s 422 `DOMAIN_DUPLICATE`. Test je u Tasku 1.
3. **Uvoz zalijepljenog `.env`** s duplim ključevima, praznim linijama, navodnicima, `export` prefiksom ili `\r\n`: ništa se ne gubi tiho, a duplikati i linije koje se ne mogu parsirati prikazuju se prije spremanja. Test je u Tasku 6.
4. **Predložak instaliran na node koji nema dovoljno RAM-a za limite predloška:** upozorenje u čarobnjaku. Na edge node ide samo uz `allowServicesOnEdge`. Test je u Tasku 4.
5. **Webhook:** poziv s krivim potpisom ili bez potpisa ne pokreće ništa i vraća 401. Ispravan poziv pokreće isti tok kao polling i ne pokreće drugi sync paralelno. Test je u Tasku 10.

---

### Task 1: Postavke servisa

**Files:**
- Create: `controller/src/main/webui/src/lib/services/ServiceSettings.svelte`
- Modify:
  - `api/ServiceResource.java`
  - `change/ChangeService.java` (ako je potrebno)
  - `routes/services/[name]/+page.svelte` (kartica Postavke)
  - `src/lib/api.ts`, `hr.json`
- Test: `ServiceSettingsTest` (Java), `src/lib/services/settings.test.ts`

**Interfaces:**
- `PUT /api/services/{n}/settings {domain, expose: {container, port}, limits: {<container>: {cpus, memoryMb}}, expectedHead}` vraća `SaveResponse`.
  - Na kontroleru se mijenjaju `app.yml` i `deploy.resources.limits` u `compose.yml`. Komentari i redoslijed se čuvaju (isti alat kao labele backupa u planu 3).
  - Primjena ide kroz `ChangeService.save`.
- Validacija:
  - domena ispod bazne domene ili vlastita (odluka korisnika: vlastite domene dopuštene; `DOMAIN_OUTSIDE_BASE` postaje upozorenje, a ne greška. GUI upozorava da DNS domene mora pokazivati na edge i da Caddy za nju izdaje certifikat preko HTTP-01/TLS-ALPN, ne preko wildcarda)
  - kontejner postoji
  - port 1–65535
  - limiti u rasponu
- [ ] **Step 1: Testovi:**
  - `changingDomainMovesCaddyRouteInOneCommit`
  - `domainOwnedByOtherServiceRejected`
  - `limitsWrittenToComposePreservingComments`
  - `unmanagedServiceHasNoSettings`
  - `slidersBoundedByNodeResources` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: postavke servisa (domena, izloženi kontejner, limiti)`.

### Task 2: Brisanje i otpuštanje servisa

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/change/ServiceRemoval.java`
- Modify: `api/ServiceResource.java`, `backup/BackupStatusService.java` (oznaka završnog backupa), GUI postavke
- Test: `ServiceRemovalTest`

**Interfaces:**
- `DELETE /api/services/{n} {confirmName}` vraća `{jobId}`. Posao drži NodeOps i ima korake:
  1. završni backup (snimka s povodom `final`, oznaka `keepUntil = now + 30 d`, izuzeta iz lokalne retencije i iz resticovog `forget` do tog datuma)
  2. `compose down` (bez `-v`)
  3. commit koji briše `services/<n>/` iz gita, rutu iz Caddyfilea i `domain_owner`
  4. Caddy reload
  5. `_data` se premješta u `/backups/<n>/final-<ts>-data/` i ne briše se
- Ako završni backup ne uspije, posao staje prije koraka 2.
- `POST /api/services/{n}/release` vrijedi samo za `unmanaged`: miče servis iz gita, a izvorni projekt ostaje netaknut.
- [ ] **Step 1: Testovi:**
  - `deleteKeepsEverythingWhenFinalBackupFails`
  - `deleteRemovesRouteAndGitButKeepsData`
  - `finalSnapshotSurvivesRetention`
  - `confirmNameRequired`
  - `releaseLeavesOriginalProjectRunning`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: brisanje servisa sa završnim backupom i otpuštanje preuzetog`.

### Task 3: Predlošci servisa

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/templates/{Template,TemplateStore,TemplateRenderer}.java`
  - `controller/src/main/resources/templates/{gitea,n8n,nextcloud,wordpress,uptime-kuma,garage,postgres}/{template.yml,compose.yml}`
- Test: `TemplateStoreTest`, `TemplateRendererTest`

**Interfaces:**
- `template.yml` sadrži:
  - `name`, `description`
  - `expose {container, port}`
  - `backup {mode, pre, post}`
  - `secrets: [KEY…]` (generiraju se)
  - `env: {KEY: value}` (s `${secret:KEY}` referencama)
  - `minMemoryMb`
- `compose.yml` je po pravilima iz spec 7: labele `spaas.backup`, `_data`, mreže `internal` i `edge`, limiti.
- `TemplateRenderer.render(Template, name, domain) -> {compose, env, appSpec}`
- `GET /api/templates`, `GET /api/templates/{id}`
- Predložak iz `templates/<id>/` u repou nadjačava ugrađeni.
- Imageovi su na fiksnim tagovima (ne `latest`).
- [ ] **Step 1: Testovi:**
  - `everyBuiltinTemplatePassesComposeValidator`
  - `secretsGeneratedNeverInTemplateFiles`
  - `repoTemplateOverridesBuiltin`
  - `noLatestTags`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: predlošci servisa`.

### Task 3b: Katalog predložaka s interneta

Odluka korisnika: predlošci dolaze iz kataloga koji se učitava s interneta i s vremenom proširuje i nadograđuje. Sjeme kataloga je `catalog/` u ovom repou; kasnije postaje zaseban javni Git repozitorij.

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/templates/{CatalogSource,CatalogService,CatalogIndex}.java`
  - `src/routes/settings/catalog/+page.svelte`
- Modify: `repo/ClusterConfig.java` (`catalogs`), `templates/TemplateStore.java` (izvori: ugrađeni → katalozi → `templates/` u repou klastera), `api/TemplateResource.java`
- Test: `CatalogServiceTest`, `src/lib/catalog.test.ts`

**Interfaces:**
- **Izvori** su u `cluster.yml`: `catalogs: [{name, url, ref}]`.
  - `url` je HTTPS Git repozitorij. `ref` je tag ili commit, nikad grana bez pina.
  - Zadani izvor je javni spaas katalog. Dok se ne objavi, nema zadanog izvora.
- **Dohvat:** JGit read-only clone ili fetch u stanje kontrolera (`<state>/catalogs/<name>`), samo HTTPS. Provjerava se `index.yml`:
  - verzija formata
  - unosi `{id, version, status: stable|draft, path, sha256}`
  - sha256 svake datoteke predloška
- **Instalacija predloška iz kataloga:** predložak se kopira (vendora) u repo klastera kao `templates/<id>/` u commitu s porukom `katalog <name>@<ref>: <id> <version>`. Git klastera ostaje izvor istine, a servis nikad ne ovisi o dostupnosti kataloga.
- **Nadogradnja predloška:** „Osvježi katalog“ pokazuje nove verzije i diff `template.yml`/`compose.yml` prema verziji u repou. Primjena je novi commit uz potvrdu. Postojeće servise to ne dira; njih mijenja tok nadogradnje iz plana 6.
- **`draft` predlošci** prikazuju se kao „u pripremi“ i ne mogu se instalirati bez izričitog „koristi nacrt“.
- **Sigurnost:**
  - svaki predložak iz kataloga prolazi istu strogu validaciju i `ComposeValidator` kao ugrađeni
  - neispravan unos se odbija i prikazuje, ne preskače se tiho
  - promjena `url`/`ref` je commit uz audit
- **GUI, Postavke → Katalog:** izvori, „osvježi“, popis predložaka sa statusom i verzijom, diff nadogradnje.
- [ ] **Step 1: Testovi:**
  - `indexChecksumMismatchRejected`
  - `vendoredTemplateIsCommittedAndPinned`
  - `draftNotInstallableWithoutExplicitFlag`
  - `updateShowsDiffAndRequiresConfirm`
  - `invalidCatalogTemplateReportedNotSkipped`
  - `onlyHttpsSources`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: katalog predložaka s interneta`.

### Task 4: Čarobnjak za novi servis do kraja

**Files:**
- Modify:
  - `routes/new/+page.svelte` (galerija predložaka, kvačica „Izloži“, provjera duplog imena, korak Pregled)
  - `api/ServiceResource.java` (preview)
  - `deploy/ServiceDeployer.java` (redoslijed instalacije)
- Test: `ServiceDeployerTest` (proširenje), `routes/new/page.test.ts`

**Interfaces:**
- `POST /api/services/preview {template|compose, name, node, domain, expose}` vraća `{compose, envKeys, caddyDiff, backupSteps, installSteps, warnings}`. Ništa se ne commita.
- **Instalacija po spec 7:**
  1. `mkdir` `_data/<dir>` s vlasnikom iz labele `spaas.owner` (npr. `999` za postgres)
  2. `compose pull`
  3. prvo kontejneri baza (strategija postgres, mariadb ili redis), uz čekanje healthy do 180 s
  4. zatim ostali kontejneri
  5. health check
  6. Caddy reload
  7. provjera HTTPS-a (`curl -sk --resolve` s edgea)
  8. prvi backup (posao, ne blokira odgovor)
- Upozorenja: nedovoljno RAM-a na nodeu (`minMemoryMb` i zbroj limita), edge bez `allowServicesOnEdge`, node u pripremi ili s „ne smještaj nove“.
- [ ] **Step 1: Testovi:**
  - `databasesStartFirstAndMustBeHealthy`
  - `firstBackupStartedAfterInstall`
  - `previewDoesNotCommit`
  - `lowRamWarning`
  - `duplicateNameCheckedBeforeSubmit` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Snimke zaslona spremi u direktorij izvještaja.
- [ ] **Step 6:** Commit: `feat(gui): čarobnjak za novi servis s predlošcima i pregledom`.

### Task 5: Detalj servisa: Pregled i Compose

**Files:**
- Modify: `routes/services/[name]/+page.svelte`, `api/ServiceResource.java` (`ServiceDetail` proširenje), `src/lib/api.ts`, `hr.json`
- Create: `src/lib/services/{DriftBanner,BackupBanner,CaddySnippet,DiskTree}.svelte`
- Test: `ServiceResourceTest` (proširenje), `src/lib/services/detail.test.ts`

**Interfaces:**
- `ServiceDetail` dobiva:
  - `caddySnippet`: blok servisa iz Caddyfilea
  - `diskTree`: popis putanja `compose.yml`, `app.yml`, `.env`, `_data/<dir>` iz composea, bez veličina
  - `lastBackup {status, error, ts}`
  - `drift {diff}`
- **Banner za drift:** diff i akcije „Prihvati u git“ i „Pregazi“, kroz postojeći DriftResource.
- **Banner za neuspjeli backup:** poruka greške i poveznica na karticu Backup.
- **Tablica kontejnera:** uloga (ista funkcija kao topologija), limiti iz composea i strategija.
- **Zaglavlje:** gumb „Backup sada“ i poveznica na node.
- **Kartica Compose:** `app.yml` desno, samo za čitanje, i kvačica „Samo commitaj (bez primjene)“, koja šalje `apply: false`.
- [ ] **Step 1: Testovi:**
  - `detailContainsCaddySnippetAndDiskTree`
  - `driftBannerActionsCallDriftApi`
  - `commitOnlySendsApplyFalse`
  - `backupNowInHeader`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat(gui): pregled servisa (banneri, Caddy ruta, disk, app.yml, samo commitaj)`.

### Task 6: Kartica .env do kraja

**Files:**
- Modify: `routes/services/[name]/+page.svelte` (`.env` dio), `src/lib/serviceDrafts.ts`, `api/ServiceResource.java`, `secrets/EnvFile.java`
- Create: `src/lib/services/EnvEditor.svelte`
- Test: `EnvFileTest` (proširenje), `src/lib/services/env.test.ts`

**Interfaces:**
- **Tablica:**
  - kvačica „tajna“ po retku: ručno, zadana vrijednost iz imena ključa
  - gumb „generiraj“: 32 znaka, `crypto.getRandomValues`
  - zasebno „dodaj tajnu“ i „dodaj varijablu“
  - stupac „Promijenjeno“
- **Promijenjeno:** `GET /api/services/{n}/env-history` vraća `{key: lastChangedCommitTime}`. Računa se iz povijesti gita usporedbom dešifriranih verzija na kontroleru. U odgovoru su samo ključevi i vremena, nikad vrijednosti.
- **Tekstni način:** uređivanje kao `.env` tekst, s prijelazom tablica ↔ tekst bez gubitka.
- **Uvoz zalijepljenog `.env`:** pregled prije spremanja pokazuje nove, promijenjene i duple ključeve te linije koje se ne mogu parsirati.
- Tajne se nikad ne prikazuju. Prikaz tajne uz pravo dolazi u planu 7.
- [ ] **Step 1: Testovi:**
  - `importHandlesExportQuotesCrlfAndDuplicates`
  - `textModeRoundTripPreservesComments`
  - `envHistoryReturnsTimesNeverValues`
  - `generatedSecretIs32AlphaNum`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat(gui): .env kartica — tajne, generiranje, tekstni način, uvoz`.

### Task 7: Popis servisa

**Files:**
- Modify: `routes/services/+page.svelte`, `src/lib/ServicesTable.svelte`, `api/dto/ServiceSummary.java`, `api/ServiceResource.java`
- Test: `src/lib/services/list.test.ts`, `ServiceResourceTest`

**Interfaces:**
- `ServiceSummary` dobiva:
  - `backupMode`
  - `backupState` (`ok | running | failed | none`, i postotak dok backup traje ako je poznat)
  - `running {up, total}`, iz keša statusa kontejnera; bez SSH-a u zahtjevu, osvježava se u pozadini svakih 60 s uz NodeOps-neutralno čitanje
- **Filteri:** node, stanje (treba pažnju, interni, zaustavljen, backup nije uspio), pretraga po imenu, imageu i domeni, „očisti filter“.
- **Stupac kontejnera:** vrsta baze, npr. `db (postgres)`.
- **Zaglavlje:** meta (n servisa, n kontejnera) i gumb „Novi servis“.
- [ ] **Step 1: Testovi:**
  - `filtersCombine`
  - `stoppedStateShown`
  - `listMakesNoPerServiceRequests`
  - `searchMatchesImageAndDomain`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat(gui): popis servisa s filterima i stanjima`.

### Task 8: Povijest

**Files:**
- Modify: `api/HistoryResource.java`, `repo/CommitInfo.java`, `change/CommitPush.java` (trailer izvora), `routes/history/+page.svelte`, `routes/+page.svelte` (sažeta povijest)
- Test: `HistoryResourceTest`, `src/lib/history.test.ts`

**Interfaces:**
- **Izvor commita** dolazi iz traileru `Spaas-Source: gui|drift|job`. Commit bez traileru je `git push`.
- **`CommitInfo` dobiva** `source` i `service` (izveden iz putanja).
- **Poslovi u tijeku:** `GET /api/history` vraća i `running: [{jobId, title, startedAt}]` iz `JobService`.
- **GUI:**
  - oznaka izvora
  - gumb „Otvori servis“
  - poslovi u tijeku na vrhu vremenske crte
  - akcije za drift u sažetom popisu na Pregledu
- [ ] **Step 1: Testovi:**
  - `guiCommitHasSourceTrailer`
  - `pushedCommitIsGitPush`
  - `runningJobsListed`
  - `compactHistoryDriftActions`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: povijest s izvorom commita i poslovima u tijeku`.

### Task 9: Backupi: sitnice

**Files:**
- Modify: `backup/BackupPlanner.java` (povod u manifestu), `backup/BackupStatusService.java`, `routes/backups/+page.svelte`, `lib/backup/BackupTab.svelte`, `routes/settings/backup/+page.svelte`
- Test: proširenja postojećih backup testova

**Interfaces:**
- `manifest.json` dobiva `reason: schedule|manual|final|safety|verify`. Skripta ga prima kroz varijablu `SPAAS_REASON`, a zadana vrijednost je `schedule`.
- **Kartica Backup:** tablica snimki dobiva stupce „Povod“ i „Način“.
- **Stranica Backupi:**
  - meta „zadnja 24 h: N uspješnih, M neuspješnih“
  - postotak backupa u tijeku, ako ga skripta javlja kroz `progress.json`; inače samo „u tijeku“
  - redak „generički“ u tablici strategija
- **Postavke cilja:** opcija „isključeno“, koja miče `backup` iz `cluster.yml`. Lokalni backupi i dalje rade, bez offsitea.
- [ ] **Step 1: Testovi:**
  - `manifestCarriesReason`
  - `last24hCounts`
  - `targetOffKeepsLocalBackups`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat(backup): povod snimke, sažetak 24 h, isključen cilj`.

### Task 10: Webhook za push u repo

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/sync/WebhookResource.java`
- Modify: `sync/RepoWatcher.java` (pokretanje sinkronizacije izvan rasporeda), Postavke (tajna i URL)
- Test: `WebhookResourceTest`

**Interfaces:**
- `POST /api/webhook/git` ne prolazi kroz `SessionFilter`. Provjera potpisa ovisi o pošiljatelju:
  - `X-Hub-Signature-256` (GitHub, Gitea): HMAC-SHA256 tijela
  - `X-Gitlab-Token`: usporedba u konstantnom vremenu
- **Tajna:** u `secrets/webhook.age`, postavlja se iz GUI-ja i prikazuje samo jednom.
- **Ispravan poziv** pokreće `RepoWatcher.syncNow()`. Ako sinkronizacija već radi, označi se da treba još jednom, bez paralelnog pokretanja.
- **Ograničenje:** najviše 1 poziv u sekundi, ostali dobivaju 429.
- [ ] **Step 1: Testovi:**
  - `invalidSignatureRejected`
  - `missingSecretDisablesWebhook`
  - `validCallTriggersSingleSync`
  - `rateLimited`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat(sync): webhook za push u repo`.

### Task 11: Vanjske rute i WireGuard peerovi izvan klastera

Odluka korisnika: kroz Caddy treba moći propustiti promet i do servisa koji nisu pod upravljanjem spaasa (vanjski server, uređaj, stari VPS), po želji preko WireGuarda.

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/routes/{ExternalRoute,ExternalRouteService}.java`
  - `wg/ExternalPeer.java`
  - `api/RouteResource.java`
  - `src/routes/routes/+page.svelte` (nav „Rute“)
- Modify: `caddy/CaddyfileRenderer.java` (generirani dio), `wg/WireguardService.java` (peerovi izvan klastera na edgeu), `change/ChangeChecks.java` (domene)
- Test: `ExternalRouteServiceTest`, `CaddyfileRendererTest`, `WireguardServiceTest` (proširenja), `src/lib/routes.test.ts`

**Interfaces:**
- **Vanjska ruta** se sprema u git kao `routes/<ime>.yml`:
  `{name, domain, upstream: "http(s)://host:port", tlsSkipVerify: false, via: direct|wg, peer?: <ime vanjskog peera>, headers?: {...}, basicAuth?: false}`
  - Caddy blok se generira u generirani dio Caddyfilea.
  - Domena je upisana u `domain_owner` kao `route:<ime>`, pa sudar sa servisom ili ručnim blokom daje 422.
- **Vanjski WireGuard peer** se sprema kao `wireguard/external/<ime>.yml`:
  `{name, publicKey, ip (iz wgSubnet, WgAddressing.allocate), allowedIps: [<ip>/32 i po želji dodatne podmreže iza peera>], endpoint?, keepalive?}`
  - Edge dobiva peer kroz `syncEdge` (isti `syncconf` bez pada tunela).
  - GUI generira `wg0.conf` za vanjski uređaj s edgeom kao jedinim peerom i prikazuje ga jednom. Privatni ključ se generira u pregledniku (WebCrypto X25519) i nikad ne ide na kontroler; na kontroler ide samo javni ključ.
  - Dodatne podmreže ne smiju se preklapati s `wgSubnet` ni s Docker mrežama na edgeu.
- **Upstream preko WireGuarda** mora biti adresa unutar `allowedIps` peera.
- **API:**
  - `GET/PUT/DELETE /api/routes/{ime}`
  - `GET/PUT/DELETE /api/wg/external/{ime}`
  - provjera dosega: `POST /api/routes/{ime}/probe` radi `curl -sk -o /dev/null -w %{http_code}` s edgea
- [ ] **Step 1: Testovi:**
  - `externalRouteRendersCaddyBlock`
  - `routeDomainCollidesWithServiceRejected`
  - `wgUpstreamMustBeInsidePeerAllowedIps`
  - `externalPeerAddedWithoutRestartingInterface`
  - `peerSubnetOverlapRejected`
  - `privateKeyNeverSentToController` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: vanjske rute i WireGuard peerovi izvan klastera`.

### Task 11b: L4 rute (TCP/UDP) kroz Caddy

Odluka korisnika: Caddy treba propuštati i ne-HTTP protokole (npr. LDAP/LDAPS za OpenLDAP, SSH za Git, baze, MQTT, igre). Za to treba vlastiti build Caddyja s L4 modulom.

**Files:**
- Modify:
  - `images/caddy/Dockerfile`: `xcaddy build` dodaje `--with github.com/mholt/caddy-l4@<pinana verzija>`. Verzija se provjerava u dokumentaciji ili repou (ctx7 / GitHub) i bilježi u komentaru kao DNS plugin.
  - `SpaasImages` (tag `spaas/caddy:<verzija>`), `deploy/edge/caddy/compose.yml`, `adopt/CaddyTakeover` (isti image)
  - `caddy/CaddyfileRenderer.java`: globalni blok `layer4 { … }` u generiranom dijelu
  - `routes/ExternalRoute*` (Task 11): vrsta rute `http|tcp|udp`
  - `app.yml` servisa: `l4: [{port, protocol, container, containerPort, tls: passthrough|terminate|none, sni?}]`
- Create: `caddy/L4Ports.java` (dodjela i provjera portova na edgeu)
- Test: `CaddyfileRendererTest` (L4), `L4PortsTest`, `NodeImageIT`-ekvivalent za Caddy (`caddy list-modules` sadrži `layer4`)

**Interfaces:**
- **L4 ruta:** `{listen: <port>/<tcp|udp>, upstream, tls}`.
  - **`upstream`:**
    - servis na edgeu: `<kontejner>:<port>` preko mreže `edge`
    - servis na drugom nodeu: `<wgIp>:<hostPort>`; L4 port kontejnera objavljuje se na wg IP-u kao HTTP expose (HostPorts)
    - vanjska ruta: `host:port`, po želji preko WireGuarda (Task 11)
  - **`tls`:**
    - `none`: čisti TCP/UDP
    - `terminate`: Caddy drži certifikat za `sni` domenu i prosljeđuje čisti TCP, npr. LDAPS 636 → LDAP 389
    - `passthrough`: SNI usmjeravanje bez dešifriranja, više servisa na istom portu po `sni`
- **Portovi na edgeu:**
  - spaas Caddy compose objavljuje svaki L4 port (`ports`), uz 80/443
  - vatrozid edgea dobiva te portove (`firewallAllow` edgea, commit u istom potezu)
  - za preuzeti edge s `firewallPolicy: deferred` nema promjene vatrozida; GUI to napominje
- **Validacija:**
  - port 1–65535 i nije 22, sshd port, 80, 443, 2019 ni 51820
  - jedinstven po protokolu na edgeu, osim `passthrough` s različitim `sni` na istom portu
  - sudar s portom koji na edgeu već sluša drugi proces (audit iz plana 4) → upozorenje
- **Primjena:**
  - promjena L4 portova mijenja compose Caddyja; `up -d` rekreira Caddy kontejner, pa je kratak prekid i za HTTP
  - GUI to kaže prije spremanja; reload bez rekreacije ide kad se mijenja samo ruta, a ne skup portova
- **Nadogradnja imagea:** novi tag `spaas/caddy`, gradi se na edgeu kao `spaas/node` (posao, ne u HTTP zahtjevu).
- [ ] **Step 1: Testovi:**
  - `layer4BlockRenderedForTcpAndUdp`
  - `ldapsTerminateRoutesToLdap389`
  - `passthroughSharesPortBySni`
  - `reservedPortsRejected`
  - `l4PortPublishedOnCaddyAndAllowedInEdgeFirewall`
  - `caddyImageHasLayer4Module` (IT)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: L4 rute (TCP/UDP) kroz Caddy`.

### Task 12: Upravljanje postojećom Caddy konfiguracijom

Odluka korisnika: Caddy koji već ima svoju konfiguraciju (preuzeti server; ručni dio Caddyfilea ispod `# --- ručno ---`) treba se moći uređivati i postupno preuzeti iz GUI-ja.

**Files:**
- Create:
  - `controller/src/main/java/net/slavus/spaas/caddy/{CaddyfileBlocks,ManualCaddyService}.java`
  - `src/routes/settings/caddy/+page.svelte`
- Modify: `caddy/CaddyApplier.java` (provjera `caddy validate` prije primjene, već postoji; koristi se i ovdje), `adopt/ManualCaddyfile.java` (zajednički parser blokova)
- Test: `CaddyfileBlocksTest`, `ManualCaddyServiceTest`, `src/lib/caddy.test.ts`

**Interfaces:**
- **Parser blokova ručnog dijela** prepoznaje:
  - globalne opcije
  - snippete `(ime)`
  - site blokove s adresama
  - `import`
  - komentare

  Rezultat je `List<Block(kind, addresses, text, startLine, endLine)>`. Tekst se nikad ne preformatira: uređuje se po bloku, a ostatak ostaje bajt-identičan.
- **API:**
  - `GET /api/caddy/manual` vraća `{blocks, text, generatedPreview}`
  - `PUT /api/caddy/manual {text, expectedHead}`: cijeli ručni dio. Prije commita radi `caddy validate` na edgeu nad cijelim Caddyfileom (privremena datoteka u Caddy kontejneru). Neispravan → 422 s porukom Caddyja, ništa se ne commita.
  - `PUT /api/caddy/manual/blocks/{index} {text}`
- **Pretvaranje bloka:** `POST /api/caddy/manual/blocks/{index}/convert {to: route|service}`.
  - Jednostavan `reverse_proxy` blok postaje vanjska ruta (Task 11) ili se veže na postojeći servis (njegova domena i `expose`).
  - Blok se miče iz ručnog dijela u istom commitu.
  - Složen blok (matcheri, više `handle`, `php_fastcgi`, …) se ne pretvara, nego se objasni zašto.
- **GUI, Postavke → Caddy:**
  - popis blokova s oznakom vrste
  - editor po bloku i za cijeli ručni dio
  - pregled generiranog dijela (samo za čitanje)
  - gumb „pretvori u rutu“ ili „veži na servis“
  - povijest promjena Caddyfilea (iz Povijesti, filtrirano)
- **Datoteke koje Caddyfile uvozi** (`caddy/conf/*`, plan 2) mogu se uređivati na isti način, s istom provjerom.
- [ ] **Step 1: Testovi:**
  - `blocksParsedAndUneditedTextByteIdentical`
  - `invalidManualPartRejectedWithCaddyMessage`
  - `simpleReverseProxyConvertsToRoute`
  - `complexBlockRefusesConversionWithReason`
  - `convertMovesBlockInOneCommit`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** Commit: `feat: upravljanje postojećom Caddy konfiguracijom`.

### Task 13: E2E servisi u GUI-ju

**Files:** `controller/src/test/java/net/slavus/spaas/e2e/ServiceLifecycleE2EIT.java`

- [ ] **Step 1: Test** na jednom dind edge nodeu (kao `SingleNodeE2EIT`):
  1. predložak `garage` (ugrađeni): čarobnjak, instalacija po redu, S3 endpoint radi kroz HTTPS, prvi backup postoji; predložak iz lokalnog test-kataloga (Git repo u testu) se vendora i instalira
  2. postavke: nova domena (stara ruta nestaje, nova radi) i limit memorije (u `docker inspect`)
  3. `.env` uvoz s duplikatom: pregled ga prikazuje
  4. brisanje uz namjerno srušen restic cilj: ništa nije obrisano; nakon popravka cilja brisanje uspije, `_data` je premješten, a završna snimka postoji
  5. webhook s ispravnim potpisom nakon ručnog pusha: servis primijenjen
  6. vanjska ruta prema kontejneru izvan spaasa (običan `docker run` na drugoj mreži), pa preko vanjskog WG peera (drugi dind kontejner s `wg-quick` i konfiguracijom koju je generirao GUI tok); HTTPS kroz Caddy radi
  7. ručni dio Caddyfilea: neispravna izmjena se odbija s porukom Caddyja; jednostavan `reverse_proxy` blok se pretvara u vanjsku rutu i i dalje radi
  8. vlastita domena izvan bazne: prihvaćena uz upozorenje
  9. L4: OpenLDAP (ugrađeni predložak) dostupan izvana kao LDAPS na edgeu (`tls terminate`, `ldapsearch -H ldaps://…` prolazi); TCP ruta prema vanjskom kontejneru radi
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=ServiceLifecycleE2EIT`. Očekivano: PASS.
- [ ] **Step 3:** Commit: `test(e2e): životni ciklus servisa`.

---

## Samoprovjera

- **Roadmap plan 5, stavke 1–11:** Taskovi 1–10 (stavka 11, webhook, je Task 10).
- **Mockup:**
  - `svcSettings`: Taskovi 1 i 2
  - `vNew`, `TPL`: Taskovi 3 i 4
  - `svcOverview`, `svcCompose`: Task 5
  - `svcEnv`: Task 6
  - `vServices`: Task 7
  - `vHistory`: Task 8
  - `vBackups`: Task 9
- **Spec 7** (predlošci, redoslijed instalacije): Taskovi 3 i 4. **Spec 10** (webhook, samo commitaj): Taskovi 5 i 10. **Spec 14** (GUI za `.env`, bez prikaza vrijednosti): Task 6.
- **Nije u planu 5:**
  - nadogradnje, premještanje i drift za `.env`, Caddyfile i nodeove (plan 6)
  - prikaz tajne uz pravo, timovi i RBAC (plan 7)
  - metrike, veličine na disku i logovi uživo (plan 8)
