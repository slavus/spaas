# spaas plan 6: Nadogradnje, premještanje, drift do kraja — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Nadogradnja pojedinog kontejnera na novi tag iz registryja (s backupom prije, koracima uživo i automatskim povratkom kad ne uspije), nova glavna verzija Postgresa kroz dump i restore, veza snimke i commita s akcijom „Vrati na stanje prije“ u Povijesti, signal „X dostupan“ na svim mjestima iz mockupa, premještanje servisa na drugi node i drift za `.env`, Caddyfile i nodeove u istom toku „prihvati ili pregazi“.

**Architecture:**
- Novi paket `upgrade` (registry, usporedba tagova, posao nadogradnje, Postgres major, povratak). Premještanje je `change/ServiceMove`. Drift ostaje u paketu `drift`, s novim vrstama `caddy` i `node` uz postojeću `service`.
- Sve što zaustavlja ili rekreira kontejnere je posao (`JobService.start`) koji drži `NodeOps` noda (premještanje oba noda) i `ServiceBusy` servisa cijelo vrijeme. Commit ide na kraju, pod `RepoLock`, kroz `CommitPush.run` ili `ChangeService.save` (vlasnik brava ne čeka sam sebe: `NodeOps.asOwner`, `ServiceBusy.asOwner`).
- Tagovi se dohvaćaju s kontrolera preko Registry HTTP API v2 (`GET /v2/<name>/tags/list`, JDK `HttpClient`, bez nove biblioteke) i čuvaju u SQLiteu. Zahtjevi GUI-ja nikad ne idu na registry, nego čitaju predmemoriju.
- Snimka i commit su povezani trailerima commita (`Spaas-Backup`, `Spaas-Upgrade`), pa veza živi u gitu, a ne samo u bazi kontrolera.

**Tech Stack:** kao u planovima 1–5 (Java 25, Quarkus, SvelteKit sa Svelte 5, JGit, SQLite/Flyway, Apache MINA SSHD). Za registry služi `java.net.http.HttpClient` iz JDK-a.

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`:
- odjeljak 10 (tok promjena i drift, „prihvati u git“ i „pregazi“, točka 4 za nodeove)
- odjeljak 11 (snimka, manifest, vraćanje, „nadogradnja čeka backup“)
- odjeljak 12 (nadogradnje servisa, povratak, Postgres nova glavna verzija)
- odjeljak 13 (odstupanje noda od profila)
- odjeljak 17 (Detalj servisa: Nadogradnja, Postavke: premještanje; Povijest: vraćanje)

**Ulaz:**
- `docs/superpowers/plans/2026-11-11-spaas-plan-5-9-roadmap.md`, odjeljak „Plan 6“, stavke 1–6 (mockup #14, #27, #30, #49, #50, #51, #55, #96)
- mockup `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`, funkcije:
  - `svcUpgrade`, `upSteps`, `upPrev`, `runUpgrade` (kartica Nadogradnja, koraci, diff, Postgres upozorenje)
  - `stateChip`, `attention` (oznaka „X dostupan“, „nadogradnja u tijeku“, „N servisa ima noviju verziju“, filter `upd`)
  - `vHistory`, `histList` (backup uz commit, „Vrati na stanje prije“, drift s akcijama)
  - `svcSettings` (okvir „node“: slobodni RAM, procjena zastoja, „premjesti“)
  - `BACKUPS` (`kind: 'prije nadogradnje'`, `tag`)
- odgođene stavke koje ovaj plan preuzima:
  - plan 1, Task 11: RepoLock se drži za vrijeme SSH poziva provjere drifta; diff bez tijela kad se razlikuje samo CRLF ili zadnji prijelom retka (Task 10)
  - plan 3: „nadogradnja čeka backup“; vraćanje na drugi node nakratko pokreće aplikaciju na praznom `_data` (premještanje to ne smije, Task 9)
  - plan 4: vraćanje na drugi node (`RestoreService.plan(..., copyNode)`, `RestorePlan.crossNode()`, `RestoreSteps.fetchResticWithTempCreds`) je temelj premještanja
  - plan 5: „Pregazivanje drifta renderira Caddyfile iz gita, ne primjenjuje točne commitane bajtove“ i „`EdgeCaddyState` je u RAM-u“ (Task 11 pamti sažetak primijenjenog Caddyfilea u SQLiteu); „novi servis na nodeu s nepraznim `<base>/<svc>/_data` se odbija“ vrijedi i za cilj premještanja

**Putanje:** Java izvori su relativni na `controller/src/main/java/net/slavus/spaas/`, Java testovi na `controller/src/test/java/net/slavus/spaas/`, GUI na `controller/src/main/webui/src/`, migracije na `controller/src/main/resources/db/migration/`.

**Naredbe:**
- Java unit: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Klasa> -DargLine=-Xmx1g`
- E2E: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Klasa> -DargLine=-Xmx1g`
- GUI: `npm --prefix controller/src/main/webui test -- <datoteka>` i `npm --prefix controller/src/main/webui run check`

## Postupak (odluka korisnika)

Lakši postupak, izvršavanje kroz subagente: implementacija s testovima (TDD, zabilježen RED) za svaki zadatak.
- **Zaseban review (rizični zadaci):** 5 (posao nadogradnje), 6 (Postgres major, podaci), 8 (vraćanje na stanje prije), 9 (premještanje na drugi node), 11 (drift Caddyfilea), 12 (drift noda).
- **Grupni review, jedan krug ispravaka:** skupina A = 1, 2, 3, 4; skupina B = 7, 10.
- **E2E (13)** je zadnji zadatak, a nakon njega ide završni review cijelog plana.

Redoslijed: 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10 → 11 → 12 → 13. Task 3 i 7 (GUI) mogu ići odmah nakon svog backenda.

## Global Constraints

- **Ograničenja iz planova 1–5 vrijede i dalje:** Java 25; TDD sa zabilježenim RED; Edit/Write umjesto heredoca i skripti za izmjene datoteka.
- **Tajne:** nema tajni u gitu u čistom tekstu. Vjerodajnice registryja su u `secrets/registry/<host>.age` (age, primatelji iz `Recipients.read(git)`). Nikad se ne logiraju, ne vraćaju u API-ju i ne pišu u poruku posla.
- **Admin vjerodajnice backupa nikad na nodeovima.** Premještanje i povratak koriste postojeći put (`RestoreSteps.fetchResticWithTempCreds`: vjerodajnice za čitanje i lozinka repozitorija u privremenom direktoriju koji se briše), nikad administratorski ključ s pravom brisanja.
- **Strogi host ključevi, bez TOFU.** Promjena host ključa noda nikad nije drift koji se može prihvatiti; ostaje greška spajanja (`HostKeyMismatchException`).
- **Caddy admin API** sluša samo na localhostu. Port 2019 se nikad ne objavljuje (ni u composeu Caddyja koji mijenja drift ili L4).
- **Nikad ne srušiti servise koji rade na preuzetim serverima.** Nadogradnja i premještanje odbijaju preuzete servise koji nisu usklađeni (`adoption.state != managed`), uz 422 `SERVICE_UNMANAGED`. Drift noda na preuzetom serveru ne nudi „pregazi“ cijelim profilom (samo postupno ojačavanje iz plana 2/4).
- **Brave:** redoslijed NodeOps → RepoLock. Pod RepoLockom se nikad ne čeka na NodeOps (samo `tryClaim`). Svaka operacija koja zaustavlja ili rekreira kontejnere uzima `NodeOps` noda (`claimWaiting` izvan RepoLocka; zauzeto daje 409 `NODE_BUSY`) i `ServiceBusy` servisa (409 `SERVICE_BUSY`). Premještanje uzima oba noda, uvijek abecednim redom imena.
- **Svaka promjena iz GUI-ja je git commit** (izvor `Spaas-Source: gui`, prihvaćeni drift `drift`, pozadinski posao `job`).
- **Tekst za korisnika** ide u `src/lib/i18n/hr.json` (hrvatski, jedina datoteka jezika zasad). Poruke grešaka s kontrolera su na hrvatskom.
- **Testovi pod ograničenjem memorije:** `MAVEN_OPTS=-Xmx768m`, `-DargLine=-Xmx1g`. Bez Dockera i Mavena izvan navedenih naredbi.
- **E2E** koristi dind nodeove kao `e2e/ServiceLifecycleE2EIT.java` (Quarkus test, `QuarkusTestResourceLifecycleManager`, `src/test/docker/node/Dockerfile.wg`) i imagee učitane s računala (`docker save/load`). Jedini registry je lokalni kontejner `registry:2.8.3` u testnoj mreži.
- **Stari direktoriji** (Postgres prije nove glavne verzije, izvorni direktorij premještenog servisa) čuvaju se 7 dana. Briše ih samo zakazano čišćenje, i to samo putanje upisane u tablicu `kept_dir` koje odgovaraju strogom uzorku (Task 6).
- **Registry:** samo HTTPS, osim hosta s izričitim `insecure: true` u `cluster.yml`. Vjerodajnice se šalju samo na HTTPS realm tokena. Preusmjeravanja se ne prate na drugi host.

## Review Focus

1. **Provjera drifta usred nadogradnje ili premještanja.** Compose na nodeu već ima novi tag, a commita još nema. Drift se za zauzet servis ne smije prijaviti, a „pregazi“ ga ne smije vratiti usred posla. Test `busyServiceSkippedByDriftCheck` je u Tasku 10; `driftCheckDuringUpgradeReportsNothing` u Tasku 5.
2. **Registry nedostupan, 429 ili kriva lozinka.** Kartica Nadogradnja i popis servisa rade dalje sa zadnjim poznatim tagovima i prikazuju „registry nedostupan: …, zadnja provjera prije N“. Nakon 429 se poštuje `Retry-After`, a nijedan GUI zahtjev ne čeka na registry. Test `rateLimitedKeepsCacheAndHonoursRetryAfter` je u Tasku 2.
3. **„Vrati na stanje prije“ nakon kasnijih promjena.** Ako je servis u međuvremenu premješten, odbija se (`ROLLBACK_NODE_CHANGED`). Kasniji commitovi servisa navode se prije potvrde, jer ih povratak poništava. Testovi `rollbackRefusedAfterMove` i `laterCommitsListedBeforeConfirm` su u Tasku 8.
4. **Čišćenje starih direktorija** briše samo ono što je upisano i odgovara uzorku. Upis s `..`, simboličkom vezom ili putanjom izvan `<base>/<svc>/_old/` i `<base>/.spaas-moved/` se odbija i ostaje kao pažnja. Test `purgeOnlyDeletesRegisteredOldDirs` je u Tasku 6.
5. **Kontroler pada ili se SSH prekine usred nadogradnje.** Servis ne smije tiho ostati zaustavljen ili napola nadograđen. Pri pokretanju kontrolera nedovršen red u `upgrade_run` postaje pažnja „nadogradnja prekinuta“, a stanje noda se vidi kao drift. Test `interruptedUpgradeBecomesAttention` je u Tasku 5.

---

### Task 1: Reference imageova i usporedba tagova

Čisti kod bez mreže. Sve ostalo u planu se oslanja na ova pravila.

**Files:**
- Create: `upgrade/ImageRef.java`, `upgrade/TagScheme.java`
- Test: `upgrade/ImageRefTest.java`, `upgrade/TagSchemeTest.java`

**Interfaces:**
- Produces:
  - `record ImageRef(String registry, String repository, String tag, String digest)`
    - `static ImageRef parse(String image)`
    - `String apiHost()`: Docker Hub je `registry-1.docker.io`
    - `String cacheKey()`: `registry/repository`
    - `String withTag(String tag)`: zadržava izvorni zapis registryja (`postgres` ostaje `postgres`, ne `docker.io/library/postgres`)
  - `record TagScheme.Version(String prefix, List<Integer> numbers, String suffix, String family)`; `static Optional<Version> TagScheme.parse(String tag)`
  - `enum TagScheme.Kind { PATCH, MINOR, MAJOR }`
  - `record TagScheme.Candidate(String tag, Kind kind)`
  - `static List<Candidate> TagScheme.newer(String current, Collection<String> tags)`: uzlazno, najnoviji zadnji
  - `static Optional<Integer> TagScheme.major(String tag)`
- **Pravila (algoritam koji testovi ne određuju sami):**
  - tag se parsira kao `^(v?)(\d+(?:\.\d+){0,3})(.*)$`; što ne odgovara (npr. `latest`, `alpine`, `stable`) nema verziju, pa nema prijedloga
  - `family` je sufiks u kojem je svaki niz znamenki zamijenjen s `#` (`-alpine3.20` → `-alpine#.#`)
  - kandidat mora imati isti `prefix`, isti broj brojčanih dijelova (preciznost) i istu `family`
  - sufiks s `rc|beta|alpha|dev|nightly|snapshot|preview|edge` (bez obzira na velika i mala slova) isključuje se, osim ako ga ima i trenutni tag
  - redoslijed je po brojevima, zatim po brojevima iz sufiksa
  - `Kind` je MAJOR kad se razlikuje prvi broj, MINOR za drugi, inače PATCH (i kad se razlikuje samo broj u sufiksu)
  - image zakucan digestom (`@sha256:`) nema prijedloga

- [ ] **Step 1: Testovi:**
  - `parsesDockerHubOfficial`: `postgres:16-alpine` → registry `docker.io`, repository `library/postgres`, `apiHost()` = `registry-1.docker.io`
  - `parsesRegistryWithPortAndDigest`: `registry.example.hr:8443/team/app@sha256:<64 hex>` → tag null, digest postavljen; `localhost:5000/x/y:1` → registry `localhost:5000`
  - `parsesGhcrAndDefaultsTagToLatest`: `ghcr.io/owner/app` → tag `latest`
  - `withTagKeepsOriginalSpelling`: `postgres:15` → `withTag("16")` = `postgres:16`
  - `alpineStaysAlpine`: `newer("16-alpine", [15-alpine, 16-alpine, 17-alpine, 17.1-alpine, 17-bookworm, 18beta1-alpine, latest, alpine])` = `[17-alpine MAJOR]`
  - `semverKinds`: `newer("1.11.0", [v1.12.0, 1.12.0, 1.11.1, 2.0.0-rc1, 2.0.0])` = `[1.11.1 PATCH, 1.12.0 MINOR, 2.0.0 MAJOR]`
  - `vPrefixKept`: `newer("v1.11.0", [1.12.0, v1.12.0])` = `[v1.12.0 MINOR]`
  - `suffixVersionIsPatch`: `newer("16.4-alpine3.20", [16.4-alpine3.21, 16.4-alpine3.19])` = `[16.4-alpine3.21 PATCH]`
  - `unversionedAndDigestHaveNoCandidates`: `latest`, `stable` i image s digestom → prazno
  - `majorOfPostgresTags`: `15` → 15, `15.4-bookworm` → 15, `16-alpine3.20` → 16, `latest` → prazno
- [ ] **Step 2: RED:** `… test -Dtest='ImageRefTest,TagSchemeTest'`. Očekivano: FAIL (klase ne postoje).
- [ ] **Step 3: Implementiraj** `ImageRef.parse` i `TagScheme` po pravilima iznad (bez regexa koji bi mogao eksplodirati: `{0,3}` i `\d+` su ograničeni duljinom taga, a tag dulji od 128 znakova se odbacuje).
- [ ] **Step 4: GREEN:** ista naredba. Očekivano: PASS.
- [ ] **Step 5: Commit:** `feat(upgrade): reference imageova i usporedba tagova`.

### Task 2: Registry klijent, vjerodajnice i predmemorija tagova

**Files:**
- Create:
  - `upgrade/RegistryClient.java`, `upgrade/RegistryCredentials.java`, `upgrade/TagCache.java`, `upgrade/UpgradeCheckService.java`
  - `api/UpgradeResource.java`
  - `V14__registry_tags.sql`
- Modify:
  - `repo/ClusterConfig.java`: `registries`
  - `repo/RepoPaths.java`: `registryCreds(host)`
  - `api/ServiceResource.java`, `api/dto/ServiceSummary.java`: `upgrade`
- Test: `upgrade/RegistryClientTest.java` (lažni server na `com.sun.net.httpserver.HttpServer`), `upgrade/UpgradeCheckServiceTest.java`, `upgrade/RegistryCredentialsTest.java`

**Interfaces:**
- Consumes: `ImageRef`, `TagScheme` (Task 1).
- Produces:
  - **`cluster.yml`:** `registries: [{host, insecure: false}]`. Host bez zapisa je javni registry bez vjerodajnica, preko HTTPS-a.
  - **`RegistryCredentials`:**
    - `Optional<Creds> get(String host)`, gdje je `record Creds(String username, String password)`
    - `void put(String host, Creds c, String author)`: commit `cluster.yml` i `secrets/registry/<host>.age` (sadržaj je `.env` oblik `USERNAME=`, `PASSWORD=`; host se kodira u `[a-z0-9.-]`, a `:` postaje `_`)
    - `void delete(String host, String author)`
  - **`RegistryClient`:**
    - `TagList listTags(ImageRef ref, Optional<Creds> creds, boolean insecure)`, gdje je `sealed interface TagList` s varijantama `Ok(List<String> tags)`, `RateLimited(Duration retryAfter)` i `Failed(String message)`
    - poziv je `GET https://<apiHost>/v2/<repository>/tags/list?n=1000`
    - na 401 čita `WWW-Authenticate`:
      - `Bearer realm,service,scope`: `GET realm?service=…&scope=repository:<repo>:pull`, uz Basic vjerodajnice ako postoje i samo kad je realm `https:`; token je `token` ili `access_token`; zatim ponovni pokušaj
      - `Basic`: ponovni pokušaj s Basic vjerodajnicama
    - stranice prati kroz `Link: <…>; rel="next"` (relativno na isti host, inače stop), najviše 50 stranica
    - `HttpClient.Redirect.NEVER`; spajanje 10 s, zahtjev 30 s; tijelo najviše 8 MB
    - 429 vraća `RateLimited(Retry-After ili 15 min)`
  - **`TagCache`:** tablica `registry_tags(repo TEXT PRIMARY KEY, fetched_at TEXT, tags TEXT, error TEXT, next_try TEXT)`
    - `Optional<Entry> get(String cacheKey)`; `void store(String cacheKey, TagList r, Instant now)`: greška čuva stare tagove i upisuje `error`
  - **`UpgradeCheckService`:**
    - `@Scheduled(every = "6h", delayed = "5m", concurrentExecution = SKIP) void scheduledRefresh()`
    - `void refreshAll()`: različiti `cacheKey` svih usklađenih servisa, redom, najmanje 1 s između zahtjeva prema istom hostu, preskače `next_try` u budućnosti. Stanje se čita pod RepoLockom, a mreža ide izvan njega.
    - `void refreshService(String svc)`: ne češće od jednom u 5 min po repozitoriju, inače 429 `REFRESH_TOO_SOON`
    - `Options options(String svc)`: samo iz predmemorije, gdje je `record Options(List<ContainerOptions> containers)` i `record ContainerOptions(String container, String image, String currentTag, List<TagScheme.Candidate> newer, String error, Instant checkedAt, boolean postgres)`
    - `Optional<TagScheme.Candidate> newest(String svc)`
  - **API:**
    - `GET /api/services/{n}/upgrades` vraća `Options`
    - `POST /api/services/{n}/upgrades/refresh`
    - `GET /api/registries` vraća `[{host, insecure, hasCredentials}]`, bez lozinke
    - `PUT /api/registries/{host} {username, password, insecure}`, `DELETE /api/registries/{host}`
  - **`ServiceSummary`** dobiva `UpgradeHint upgrade` (`{container, tag, kind}` ili null), iz `newest`.

- [ ] **Step 1: Testovi:**
  - `dockerHubBearerFlow`: lažni server vraća 401 s `Bearer realm="https://…/token",service="registry.test",scope="repository:library/postgres:pull"`; klijent dohvaća token i ponavlja zahtjev s `Authorization: Bearer`; rezultat su tagovi s obje stranice (`Link rel="next"`)
  - `credentialsNeverSentToHttpRealm`: realm `http://` uz `Creds` → `Failed`, a na lažni realm nije stigao `Authorization`
  - `nextLinkToOtherHostStopsPaging`
  - `rateLimitedKeepsCacheAndHonoursRetryAfter`: 429 s `Retry-After: 120` → `next_try` = now + 120 s; stari tagovi ostaju, `error` je postavljen, a `refreshAll` taj repozitorij preskače dok ne prođe `next_try`
  - `optionsReadOnlyFromCache`: `options()` ne zove `RegistryClient` (mock bez poziva)
  - `refreshTooSoonRejected`
  - `credentialsEncryptedAndNeverReturned`: `put` commita `.age`, `cluster.yml` nema lozinke, a `GET /api/registries` vraća samo `hasCredentials: true`
  - `insecureOnlyWhenExplicit`: `http://` registry bez `insecure: true` → `Failed("registry … nije HTTPS")`
- [ ] **Step 2–4:** RED, implementacija, GREEN (naredbe iz zaglavlja).
- [ ] **Step 5: Commit:** `feat(upgrade): tagovi iz registryja s predmemorijom i vjerodajnicama`.

### Task 3: Signal nove verzije i Postavke → Registryji (GUI)

**Files:**
- Create: `routes/settings/registries/+page.svelte`, `lib/upgrade.ts`
- Modify:
  - `routes/settings/+layout.svelte`: kartica „Registryji“
  - `lib/ServicesTable.svelte`, `lib/services/list.ts`: oznaka i filter
  - `lib/home.ts`: `attentionItems`
  - `routes/services/[name]/+page.svelte`: gumb „Nadogradi“ u zaglavlju
  - `lib/api.ts`, `lib/i18n/hr.json`
- Test: `lib/upgrade.test.ts`, `lib/services/list.test.ts` (proširenje), `lib/home.test.ts` (proširenje)

**Interfaces:**
- Consumes: `ServiceSummary.upgrade`, `/api/registries` (Task 2).
- Produces:
  - `api.upgrades(svc)`, `api.refreshUpgrades(svc)`, `api.registries()`, `api.putRegistry(host, req)`, `api.deleteRegistry(host)`
  - `upgradeLabel(hint): string`, npr. „17-alpine dostupan“ (mockup `stateChip`)
- **Popis servisa** dobiva oznaku „X dostupan“ u stupcu stanja i filter stanja „ima nadogradnju“ (`?filter=upgrade`).
- **Pažnja** dobiva stavku „N servisa ima noviju verziju“ (težina info, zelena LED kao u mockupu), s poveznicom na filtrirani popis.
- **Detalj servisa:** gumb „Nadogradi“ u zaglavlju otvara karticu `nadogradnja` (Task 7).
- **Postavke → Registryji:** popis hostova, dodavanje i izmjena (korisnik i lozinka/token; lozinka se upisuje, nikad se ne prikazuje), kvačica `insecure` s upozorenjem i brisanje.

- [ ] **Step 1: Testovi (vitest):**
  - `upgradeChipShowsTag`
  - `filterUpgradeOnlyWithHint`
  - `attentionCountsUpgrades`: 2 servisa s `upgrade` → jedna stavka „2 servisa ima noviju verziju“
  - `registryPasswordNeverRendered`
- [ ] **Step 2–4:** RED, implementacija, GREEN; uz to `run check` bez grešaka.
- [ ] **Step 5: Commit:** `feat(gui): oznaka nove verzije, filter, pažnja i registryji`.

### Task 4: Veza snimke i commita

**Files:**
- Create: `repo/CommitTrailers.java`, `V15__snapshot_images.sql`
- Modify:
  - `repo/CommitSource.java`: `tag(message, Map<String,String> extra)`
  - `repo/JGitStore.java`: parsiranje cijelog bloka traileru
  - `repo/CommitInfo.java`: `backup`, `upgrade`
  - `change/CommitPush.java`: preopterećenje s trailerima
  - `backup/BackupScript.java`: povodi `upgrade|move`, `SPAAS_LEAVE_STOPPED`, `imageRefs` u manifestu
  - `backup/BackupStatusService.java`: `REASONS`, `runForUpgrade`, `runForMove`, `Snapshot.images`
  - `backup/BackupPlanner.java`: image po kontejneru u planu
  - `api/HistoryResource.java`
  - GUI: `routes/history/+page.svelte`, `lib/backup/BackupTab.svelte`, `hr.json`
- Test: `repo/CommitTrailersTest.java`, `backup/BackupScriptTest.java` (proširenje), `backup/BackupStatusServiceTest.java` (proširenje), `api/HistoryResourceTest.java` (proširenje), `lib/history.test.ts`

**Interfaces:**
- Produces:
  - **Traileri:** `Spaas-Backup: <ts ISO>` i `Spaas-Upgrade: <container> <oldTag> <newTag>[ pg-major]` stoje prije `Spaas-Source`.
    - `CommitTrailers.parse(String message) -> Map<String,String>` čita zadnji blok redaka `Ključ: vrijednost`
    - `CommitTrailers.strip(String message) -> String`
  - `CommitSource.tag(String message, Map<String,String> extra)`
  - `CommitPush.run(CommitSource, GitStore, String oldHead, Map<String,byte[]> writes, Set<String> deletes, String message, String author, Map<String,String> trailers)`
  - `CommitInfo` dobiva `String backupTs` i `UpgradeInfo upgrade` (`record UpgradeInfo(String container, String from, String to, boolean pgMajor)`); oba su null kad traileri ne postoje ili su neispravni.
  - **Skripta backupa:**
    - povod `upgrade` (prije nadogradnje) i `move` (prije premještanja)
    - `SPAAS_LEAVE_STOPPED=1` (samo uz `SPAAS_MODE=full-stop`) ostavlja servis zaustavljen nakon kopije; trap ga ne pokreće
    - manifest dobiva `imageRefs: {<kontejner>: "<image:tag>"}` iz composea
  - **`BackupStatusService`:**
    - `String runForUpgrade(NodeExecutor ex, Job job, String svc)`: način servisa, povod `upgrade`
    - `String runForMove(NodeExecutor ex, Job job, String svc)`: full-stop, povod `move`, `SPAAS_LEAVE_STOPPED=1`, `SPAAS_IGNORE_RESTORE_MARKER=1`
    - oba vraćaju `ts` i bacaju kad backup ne uspije, kao `runFinal`
    - `Snapshot` dobiva `Map<String,String> images`; tablica `backup_snapshot` dobiva stupac `images TEXT`
- **GUI:**
  - **Povijest:** u retku i detalju commita piše „backup <ts> prije promjene“ (mockup `c.bk`).
  - **Kartica Backup:** stupac „Povod“ prikazuje „prije nadogradnje“ i „prije premještanja“, a novi stupac „Image“ prikazuje tag glavnog kontejnera.

- [ ] **Step 1: Testovi:**
  - `trailerBlockParsedWithSource`: poruka s `Spaas-Backup`, `Spaas-Upgrade` i `Spaas-Source` → sva tri; `strip` ostavlja samo tijelo
  - `singleSourceTrailerStillParsed`: stari commitovi plana 5 i dalje daju `source`
  - `forgedBackupTrailerIgnoredWhenMalformed`: `Spaas-Backup: ../x` → `backupTs` null
  - `leaveStoppedDoesNotRestart` (BackupScriptTest, ShellCommands): uz `SPAAS_LEAVE_STOPPED=1` nema `start` nakon kopije, ni u trapu
  - `leaveStoppedRequiresFullStop`: uz drugi način skripta završava s `failed` i porukom
  - `manifestHasImageRefs`
  - `upgradeReasonStored`: `runForUpgrade` → `Snapshot.reason` = `upgrade`, `images` = `{app: "…:1.0"}`
  - `historyShowsBackupBeforeChange` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(backup): povod nadogradnje i premještanja, image u snimci, trailer backupa u commitu`.

### Task 5: Posao nadogradnje kontejnera (rizično)

**Files:**
- Create:
  - `upgrade/UpgradeService.java`, `upgrade/UpgradePlan.java`, `upgrade/UpgradeRuns.java` (tablica `upgrade_run`)
  - `change/HttpsProbe.java` (izvučeno iz `ServiceCreation.https`)
  - `upgrade/RegistryPull.java` (privremeni `DOCKER_CONFIG` na nodeu)
  - `V16__upgrade_run.sql`
- Modify:
  - `compose/ComposeEdit.java`: `setImage`
  - `change/ServiceCreation.java`: koristi `HttpsProbe`
  - `backup/NodeTempDir.java`: postaje `public` (create, remove, randomName)
  - `api/UpgradeResource.java`
  - `api/ServiceResource.java`: `ServiceSummary.attention` dobiva i `UpgradeRuns.attention(svc)` (pažnja `upgrade-interrupted`)
  - `api/dto/ServiceSummary.java`, `api/dto/ServiceDetail.java`: `busy`, `activeJob`
- Test: `upgrade/UpgradeServiceTest.java` (`RecordingExecutor`, `testsupport/ShellCommands`), `compose/ComposeEditTest.java` (proširenje), `upgrade/RegistryPullTest.java`

**Interfaces:**
- Consumes:
  - `UpgradeCheckService.options` (Task 2)
  - `BackupStatusService.runForUpgrade` i `CommitPush.run(..., trailers)` (Task 4)
  - `ServiceDeployer.waitReady(NodeExecutor, String cmd, List<String> expected)`, `ComposeCmd.of(base, svc)`
  - `NodeOps.claimWaiting/asOwner/release`, `ServiceBusy.claim/asOwner/release`
  - `RestoreService.plan(svc, ts, "all", "inplace", null)` i `RestoreService.run(RestorePlan, String user, Job job)` za povratak podataka
- Produces:
  - `boolean ComposeEdit.setImage(String container, String image)`: mijenja samo vrijednost `image:` tog kontejnera; komentari i redoslijed ostaju
  - `record UpgradePlan(String service, String container, String fromImage, String toImage, boolean backupBefore, boolean backupForced, boolean pgMajor, List<String> steps, String composeDiff, List<Violation> warnings, Integer downtimeMinutes)`
  - `UpgradePlan UpgradeService.plan(String svc, String container, String tag, boolean backupBefore)`
  - `String UpgradeService.start(String svc, String container, String tag, boolean backupBefore, String expectedHead, String user)` vraća `jobId`
  - `Optional<String> UpgradeService.activeJob(String svc)`
  - `static Optional<String> HttpsProbe.check(NodeExecutors ex, ClusterState state, String domain, int attempts, Duration delay)`: prazno znači da HTTPS radi
  - `RegistryPull.pull(NodeExecutor ex, String cmd, String container, ImageRef ref, Optional<Creds> creds, JobStep step)`: s vjerodajnicama piše `config.json` (`auths.<host>.auth` = base64 `user:pass`, 0600) u `NodeTempDir`, izvodi `DOCKER_CONFIG=<dir> <cmd> pull <k>` i u `finally` briše direktorij
  - **API:**
    - `POST /api/services/{n}/upgrade/plan {container, tag, backupBefore}` vraća `UpgradePlan`
    - `POST /api/services/{n}/upgrade {container, tag, backupBefore, expectedHead}` vraća `{jobId}`
  - `ServiceSummary.busy` i `ServiceDetail.busy` (razlog iz `ServiceBusy.reason`); `ServiceDetail.activeJob {id, title}`
- **Provjere prije posla** (422 `Violation`):
  - `SERVICE_UNMANAGED`
  - `CONTAINER_UNKNOWN`
  - `TAG_NOT_OFFERED`: tag nije u `options().newer` ni u predmemoriji svih tagova repozitorija; zaštita od tipfelera
  - `BACKUP_RUNNING`: `BackupStatusService.state(svc).state()` je `running` („nadogradnja čeka backup“; GUI nudi ponovni pokušaj)
  - `CONFLICT` na `expectedHead`
- **Koraci posla** (svaki je `job.step`, pa ih GUI prikazuje uživo):
  1. backup servisa u njegovom načinu (`runForUpgrade`), osim ako je `backupBefore = false`; za Postgres major je obavezan (`backupForced`)
  2. oznaka `BackupScript.RESTORE_MARKER` u `/backups/<svc>/`, da zakazani backup ne krene usred nadogradnje (briše se u `finally`)
  3. `RegistryPull.pull` za kontejner
  4. novi `compose.yml` na nodeu (`ComposeEdit.setImage` nad composeom iz gita), pa `<cmd> up -d <k>`
  5. `waitReady` za `k`, zatim `<cmd> up -d` i `waitReady` za sve kontejnere
  6. `HttpsProbe.check` kad servis ima domenu
  7. commit pod RepoLockom:
     - `fetchAndFastForward`
     - ponovni `setImage` nad trenutnim composeom iz gita
     - ako se image kontejnera u gitu u međuvremenu promijenio, to je `UPGRADE_CONFLICT` i ide povratak
     - poruka `<svc>: <k> <old> na <new>`, traileri `Spaas-Backup` i `Spaas-Upgrade`, izvor `gui`
  8. `BackupInstaller.installAfterApply(svc)`: skripta dobiva novi commit
- **Povratak kad korak 3–6 ne uspije:**
  - na node se vraća compose iz gita, pa `up -d` i `waitReady`
  - ako stari tag ni tada nije zdrav, a backup postoji, vraćanje inplace `all` iz te snimke ide unutar istog posla (`RestoreService.run` kao vlasnik brava)
  - posao završava s `Job.ROLLED_BACK`, bez commita
  - korak 7 bez pusha (`ConflictException`) isto vraća stari compose
- **`upgrade_run(service, job, started_at, state)`:** upis na početku, `done` na kraju. Red koji je `running` pri pokretanju kontrolera postaje pažnja servisa `upgrade-interrupted`: „Nadogradnja prekinuta usred posla; provjeri drift i stanje kontejnera“.

- [ ] **Step 1: Testovi:**
  - `stepsInOrderWithBackupBefore`: zabilježene naredbe redom: skripta backupa s `SPAAS_REASON=upgrade`, marker, `pull app`, `up -d app`, `up -d`, curl, pa commit s oba traileru
  - `noBackupWhenUnchecked`: nema skripte, nema `Spaas-Backup`
  - `failedHealthRollsBackWithoutCommit`: `waitReady` ne prođe → compose iz gita ponovno na nodeu, `up -d`, `Job.ROLLED_BACK`, HEAD nepromijenjen
  - `oldTagUnhealthyRestoresSnapshot`: i stari tag pada → poziva se `RestoreService.run` sa snimkom iz koraka 1
  - `holdsNodeOpsAndBusyWholeJob`: za vrijeme posla `nodeOps.busy(node)` i `busy.reason(svc)` postoje; nakon kraja ih nema (i nakon iznimke)
  - `refusedWhileBackupRunning`: 422 `BACKUP_RUNNING`
  - `remoteImageChangeIsConflict`: remote u međuvremenu promijeni image → `UPGRADE_CONFLICT`, povratak
  - `driftCheckDuringUpgradeReportsNothing`: `DriftService.check()` dok posao drži servis ne vraća drift za taj servis (ovisi o Tasku 10, test se aktivira tamo; ovdje `@Disabled` s razlogom)
  - `privatePullUsesTempDockerConfigRemovedAfter`: `config.json` je zapisan u `/dev/shm/spaas-registry.<hex>` s 0600 i obrisan i kad pull ne uspije; lozinka se ne pojavljuje u `job.log` ni u zabilježenim naredbama
  - `interruptedUpgradeBecomesAttention`
  - `setImageKeepsComments` (ComposeEditTest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(upgrade): nadogradnja kontejnera s backupom, koracima i povratkom`.

### Task 6: Postgres, nova glavna verzija (rizično, podaci)

**Files:**
- Create: `upgrade/PostgresMajorUpgrade.java`, `upgrade/KeptDirs.java` (tablica `kept_dir` i zakazano čišćenje)
- Create: `V17__kept_dir.sql`
- Modify: `upgrade/UpgradeService.java` (grananje za `pgMajor`)
- Test: `upgrade/PostgresMajorUpgradeTest.java`, `upgrade/KeptDirsTest.java`

**Interfaces:**
- Consumes: `UpgradeService` (Task 5), `TagScheme.major` (Task 1), labela `spaas.backup=postgres` i `ServiceDeployer.OWNER_LABEL` (`spaas.owner`; bez labele novi direktorij dobiva vlasnika starog, `stat -c %u:%g`).
- Produces:
  - `boolean PostgresMajorUpgrade.applies(ComposeFile cf, String container, String fromTag, String toTag)`: strategija postgres i različit `major`
  - `int PostgresMajorUpgrade.estimateMinutes(long dbBytes)` = `max(1, round(dbBytes / 1e9 * 1.5))` (mockup: 1,5 min po GB)
  - `long PostgresMajorUpgrade.databaseBytes(NodeExecutor ex, String cmd, String container)`: `psql -Atc "select sum(pg_database_size(datname)) from pg_database"` kroz `exec -T`, s korisnikom iz `$POSTGRES_USER`
  - `void PostgresMajorUpgrade.run(Context ctx)`, gdje `record Context(NodeExecutor ex, Job job, String base, String svc, String container, String dataDir, String fromTag, String toTag, byte[] newCompose)`
  - `KeptDirs`:
    - `void keep(String svc, String node, String path, String reason, LocalDate until)`
    - `List<Entry> list(String svc)`
    - `@Scheduled(cron = "0 30 4 * * ?") void purgeExpired()`
    - `static boolean allowed(String base, String svc, String path)`
- **Koraci** (umjesto koraka 3–5 iz Taska 5; backup prije je obavezan):
  1. `pg_dumpall` iz starog kontejnera: `<cmd> exec -T <k> sh -c 'pg_dumpall -U "$POSTGRES_USER"' > /backups/<svc>/upgrade-<ts>/dumpall.sql` na hostu noda; zatim provjera da datoteka nije prazna i da završava s `PostgreSQL database cluster dump complete`
  2. popis baza prije (`select datname from pg_database where not datistemplate`)
  3. `<cmd> stop`
  4. `mv <base>/<svc>/_data/<dir> <base>/<svc>/_old/<dir>.<oldMajor>-<ts>` (isti datotečni sustav, izvan `_data`, pa ga backupi ne kopiraju); `mkdir` novog `<dir>` s vlasnikom iz `spaas.owner` (inače vlasnik starog direktorija)
  5. za novu verziju ≥ 18 mount `./_data/<dir>:/var/lib/postgresql/data` postaje `./_data/<dir>:/var/lib/postgresql` (image 18+ ima `PGDATA=/var/lib/postgresql/18/docker` i odbija start sa starim mountom); `ComposeEdit` mijenja samo taj volumen
  6. novi compose na nodeu, `<cmd> up -d <k>`, `waitReady`
  7. `psql -v ON_ERROR_STOP=0 -U "$POSTGRES_USER" -d postgres -f -` iz `dumpall.sql` (greška „role … already exists“ za superkorisnika je očekivana i ne ruši korak)
  8. popis baza poslije mora sadržavati sve baze iz koraka 2, inače korak ne uspijeva
  9. `<cmd> up -d` za ostale, `waitReady`, HTTPS i commit kao u Tasku 5 (trailer `Spaas-Upgrade … pg-major`)
  10. `KeptDirs.keep(svc, node, <_old putanja>, "pg-major", today + 7)`; `dumpall.sql` ostaje u `/backups/<svc>/upgrade-<ts>/` i upisuje se s istim rokom
- **Povratak kad korak 3–9 ne uspije:** `stop`, novi direktorij ide u `_old/<dir>.<newMajor>-failed-<ts>` (upisan s rokom 7 dana), stari se vraća na mjesto, stari compose, `up -d`, `waitReady`, `Job.ROLLED_BACK`.
- **Čišćenje:**
  - `allowed` prihvaća samo `<base>/<svc>/_old/<ime>` i `<base>/.spaas-moved/<svc>-<ts>` (Task 9) te `/backups/<svc>/upgrade-<ts>`
  - `<ime>` je `[a-z0-9_.-]+`, bez `..`
  - prije `rm -rf` ide `test ! -L`
  - node se uzima s `NodeOps.tryClaim`; zauzet node se preskače do sutra
  - nedopuštena putanja ostaje u tablici, uz pažnju `kept-dir-invalid`

- [ ] **Step 1: Testovi:**
  - `appliesOnlyForPostgresMajor`: `postgres:15-alpine` → `16-alpine` da; `15.3` → `15.4` ne; `redis:7` → `8` ne
  - `stepsDumpStopRenameStartRestore`: točne naredbe redom, `mv` u `_old/pg.15-<ts>`, a `mkdir` novog s vlasnikom `999`
  - `pg18ChangesMountTarget`: `16` → `18` mijenja točno taj mount, a ostali volumeni su bajt-identični
  - `restoreMissingDatabaseFails`: baza iz koraka 2 nedostaje poslije → povratak, stari direktorij na mjestu, `ROLLED_BACK`
  - `emptyDumpStopsBeforeStop`: prazan `dumpall.sql` → nema `stop`, ništa se ne premješta
  - `keptForSevenDays`: red u `kept_dir` s rokom `today + 7`
  - `estimateFromSize`: 4 GB → 6 min, 100 MB → 1 min
  - `purgeOnlyDeletesRegisteredOldDirs` (KeptDirsTest): upisi `…/_old/../../etc`, `/services/x/_data/pg` i simbolička veza se ne brišu i daju pažnju; ispravan istekao upis se briše, a neistekao ostaje
  - `purgeSkipsBusyNode`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(upgrade): Postgres nova glavna verzija kroz dump i restore, stari direktorij 7 dana`.

### Task 7: Kartica Nadogradnja (GUI)

**Files:**
- Create: `lib/services/UpgradeTab.svelte`
- Modify:
  - `lib/upgrade.ts` (Task 3)
  - `routes/services/[name]/+page.svelte`: kartica `nadogradnja`, između `.env` i `backup` kao u spec 17
  - `lib/ServicesTable.svelte`: „nadogradnja u tijeku“
  - `lib/api.ts`, `hr.json`
- Test: `lib/services/upgrade.test.ts`

**Interfaces:**
- Consumes: `api.upgrades`, `api.upgradePlan(svc, req)`, `api.startUpgrade(svc, req)` (Task 5), `ServiceDetail.activeJob/busy`, `lib/ui/JobSteps.svelte`, `lib/ui/Confirm.svelte`.
- Produces (po mockupu `svcUpgrade`):
  - **Kontejner:** odabir, uz „(ima novije)“ kad `newer` nije prazan.
  - **Nova verzija:** najnoviji tag je unaprijed odabran i označen „(najnovija)“; bez kandidata piše „nema novijih“ i gumb je onemogućen. Uz to ide zadnja provjera registryja ili greška te gumb „Provjeri sada“.
  - **Backup prije:** kvačica s načinom servisa; za Postgres major je uključena i zaključana, uz napomenu zašto.
  - **Koraci** i **diff composea** dolaze iz `upgradePlan`, nikad se ne računaju u pregledniku.
  - **Postgres major:** upozorenje (tekst iz mockupa) s procjenom zastoja `downtimeMinutes` i napomenom da stari direktorij ostaje 7 dana.
  - **Tijekom posla:** `JobSteps` uživo (`activeJob`), oznaka „nadogradnja u tijeku“ na popisu i u zaglavlju; ostale kartice koje spremaju odbijaju spremanje s porukom razloga zauzeća.
  - **Napomena o povratku** (mockup): „backup prije nadogradnje vezan je uz commit; u Povijesti klikni Vrati na stanje prije“.
  - **Kraj posla:** `ok` osvježava detalj; `rolled-back` daje poruku „Nadogradnja nije uspjela, vraćeno na <stari tag>“ i log posla.

- [ ] **Step 1: Testovi (vitest):**
  - `newestPreselectedAndMarked`
  - `noCandidatesDisablesButton`
  - `pgMajorLocksBackupAndShowsEstimate`
  - `stepsAndDiffComeFromServer`: promjena taga poziva `upgradePlan` (debounce), bez lokalnog računanja
  - `runningJobShowsSteps`
  - `rolledBackShowsMessage`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `run check`.
- [ ] **Step 5:** Snimke zaslona (kartica, Postgres upozorenje, posao u tijeku) spremi u direktorij izvještaja.
- [ ] **Step 6: Commit:** `feat(gui): kartica Nadogradnja`.

### Task 8: „Vrati na stanje prije“ (rizično)

**Files:**
- Create: `upgrade/UpgradeRollback.java`
- Modify:
  - `api/HistoryResource.java`
  - `routes/history/+page.svelte`
  - `lib/backup/RestoreDialog.svelte` (način „povratak“), `lib/api.ts`, `hr.json`
- Test: `upgrade/UpgradeRollbackTest.java`, `lib/history.test.ts` (proširenje)

**Interfaces:**
- Consumes:
  - `CommitInfo.backupTs/upgrade` (Task 4)
  - `KeptDirs.list` (Task 6)
  - `RestoreService.start(svc, ts, "all", "inplace", null, confirmName, user)` (postoji)
  - `GitStore.log(limit, "services/<svc>/")`, `GitStore.readAt`
- Produces:
  - `record RollbackPlan(String commit, String service, String snapshotTs, String method, List<CommitInfo> laterCommits, List<String> steps, List<String> warnings)`, gdje je `method` `restore` ili `kept-dir`
  - `RollbackPlan UpgradeRollback.plan(String commit)`
  - `String UpgradeRollback.start(String commit, String confirmName, String user)` vraća `jobId`
  - **API:** `GET /api/history/{id}/rollback` vraća `RollbackPlan`; `POST /api/history/{id}/rollback {confirmName}` vraća `{jobId}`
- **Provjere:**
  - commit ima `backupTs` (inače 422 `ROLLBACK_NO_BACKUP`)
  - snimka postoji u `BackupStatusService.snapshots(svc)` sa statusom ok (`ROLLBACK_SNAPSHOT_MISSING`)
  - node u `app.yml` snimke je jednak trenutnom nodeu servisa (`ROLLBACK_NODE_CHANGED`: servis je premješten, pa se vraća samo ručno kroz karticu Backup)
  - `confirmName` je ime servisa
- **`laterCommits`:** commitovi koji poslije tog commita mijenjaju `services/<svc>/`. GUI ih navodi prije potvrde, jer ih povratak poništava (stanje iz snimke postaje novi commit).
- **Način:**
  - `kept-dir`: upgrade je `pgMajor` i upis u `kept_dir` za `_old/<dir>.<oldMajor>-*` još postoji. Posao (NodeOps i busy):
    1. sigurnosna snimka (`runSafety`)
    2. `stop`
    3. trenutni `<dir>` ide u `_old/<dir>.<newMajor>-rollback-<ts>` (upisan na 7 dana)
    4. stari se vraća na mjesto
    5. compose i `app.yml` iz commita roditelja
    6. `up -d`, `waitReady`
    7. commit `<svc>: vraćeno na stanje prije <short>`, s trailerom `Spaas-Backup` sigurnosne snimke
  - `restore`: inače, `RestoreService.start(..., "all", "inplace", ...)` (sigurnosna snimka, podaci i konfiguracija iz snimke, commit). Ovaj plan ništa ne mijenja u `RestoreService` osim što poruka commita navodi povratak.
- **GUI:** u detalju commita s `backupTs` je gumb „Vrati na stanje prije“ (mockup). Dijalog prikazuje snimku, način, `laterCommits`, upozorenje da se gube promjene podataka nakon `<ts>` i potvrdu upisom imena. Zatim ide na stranicu posla.

- [ ] **Step 1: Testovi:**
  - `restoreMethodUsesLinkedSnapshot`: `RestoreService.start` je pozvan s `ts` iz traileru, `all`, `inplace`
  - `keptDirMethodForPgMajor`: dok upis postoji, naredbe su `stop`, dva `mv` (redom), compose roditelja i `up -d`; `RestoreService` se ne zove
  - `keptDirExpiredFallsBackToRestore`
  - `rollbackRefusedAfterMove`: 422 `ROLLBACK_NODE_CHANGED`
  - `laterCommitsListedBeforeConfirm`
  - `noBackupTrailerRefused`
  - `confirmNameRequired`
  - `rollbackButtonOnlyWithBackup` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat: vrati na stanje prije nadogradnje iz Povijesti`.

### Task 9: Premještanje servisa na drugi node (rizično)

**Files:**
- Create: `change/ServiceMove.java`, `lib/services/ServiceMove.svelte`
- Modify:
  - `backup/RestoreService.java`: `planMove`, `restoreOnto`
  - `backup/RestorePlan.java`: cilj `move`
  - `backup/BackupInstaller.java`: koristi postojeće `installService` i `uninstallService(node, svc)`
  - `api/ServiceResource.java`
  - `lib/services/ServiceSettings.svelte`: okvir „node“
  - `lib/api.ts`, `hr.json`
- Test: `change/ServiceMoveTest.java`, `backup/RestoreServiceTest.java` (proširenje), `lib/services/move.test.ts`

**Interfaces:**
- Consumes:
  - `BackupStatusService.runForMove` (Task 4)
  - `KeptDirs.keep` (Task 6)
  - `HttpsProbe.check` (Task 5)
  - `NodeService.cachedMemory(node)` (`Memory(totalMb, availableMb)`), `ComposeFile.memoryLimitMb`
  - `ChangeChecks.preCheck`
  - `ChangeService.save(ChangeRequest)`: promjena `node` već dodjeljuje `hostPort` i prepisuje compose za ciljni node te Caddy rutu
  - `RestoreSteps.fetchResticWithTempCreds`, `RestorePlan.crossNode()`
- Produces:
  - `record MoveOptions(long dataBytes, Integer downtimeSeconds, List<Candidate> candidates)`, gdje je `record Candidate(String node, Long availableMb, long reservedMb, Long totalMb, boolean fits, List<Violation> warnings)`
  - `MoveOptions ServiceMove.options(String svc)`
    - `dataBytes` dolazi iz `du -sb <base>/<svc>/_data` (timeout 30 s; greška daje null i napomenu)
    - `reservedMb` je zbroj memorijskih limita servisa na tom nodeu
    - `fits` je `availableMb ≥` limit memorije servisa (ili `totalMb − reservedMb` kad `availableMb` nije poznat)
    - upozorenja kao `ServiceCreation.placementWarnings` (`LOW_RAM`, `NODE_CORDONED`, edge bez `allowServicesOnEdge` je greška)
  - `int ServiceMove.estimateSeconds(long bytes, Double measuredBytesPerSec)` = `60 + 3 * bytes / rate`; `rate` je izmjereni protok zadnje uspješne snimke (`sizeBytes / durationSec`), inače 40 MB/s
  - `String ServiceMove.start(String svc, String targetNode, String confirmName, String user)` vraća `jobId`
  - `RestorePlan RestoreService.planMove(String svc, String ts, String targetNode)`: cilj `move`, `targetService` = `svc`, snimka iz restica na ciljnom nodeu
  - `void RestoreService.restoreOnto(RestorePlan p, Job job)`: samo podaci (datoteke i dumpovi baza) u `<base>/<svc>` ciljnog noda; ne commita, ne pokreće aplikaciju na praznom `_data` (baze se pokreću samo za `pg_restore`/`mariadb`, pa zaustavljaju)
  - **API:** `GET /api/services/{n}/move` vraća `MoveOptions`; `POST /api/services/{n}/move {node, confirmName}` vraća `{jobId}`
- **Provjere** (422):
  - `SERVICE_UNMANAGED`
  - `MOVE_SAME_NODE`
  - `MOVE_NEEDS_OFFSITE`: bez cilja backupa u `cluster.yml` nema prijenosa snimke
  - `DATA_DIR_NOT_EMPTY`: `<base>/<svc>` već postoji na cilju (isto pravilo kao novi servis)
  - `CONFIRM_MISMATCH`
  - greške `ChangeChecks.preCheck` za ciljni node
- **Posao** (oba noda kroz `NodeOps.claimWaiting` abecednim redom, `ServiceBusy` servisa):
  1. `runForMove` na izvoru: hladna snimka, servis ostaje zaustavljen (početak zastoja), snimka ide u restic
  2. `planMove`, pa `restoreOnto` na cilju (provjera manifesta kao kod vraćanja)
  3. `ChangeService.save` s novim `node` i `apply = true`, kao vlasnik oba noda i servisa: commit, deploy na cilju, Caddy ruta prema novom upstreamu
  4. `HttpsProbe.check` kad servis ima domenu
  5. `BackupInstaller.uninstallService(oldNode, svc)` i `installService(svc)` (skripta, raspored i restic lozinka na cilju)
  6. izvor: `<cmd> down` (bez `-v`), `mv <base>/<svc> <base>/.spaas-moved/<svc>-<ts>`, `KeptDirs.keep(... 7 dana)`; `/backups/<svc>` na izvoru se upisuje s rokom 30 dana
- **Povratak:**
  - greška u koraku 1–2: na izvoru `up -d`, a na cilju se briše djelomični `<base>/<svc>` (samo ako ga je stvorio ovaj posao)
  - greška u koraku 3–4: novi commit vraća `app.yml` s izvornim nodeom (`ChangeService.save`, apply), pa se izvor pokreće, a cilj ide u `down`
  - posao završava s `Job.ROLLED_BACK`
- **GUI, okvir „node“ u Postavkama** (mockup): odabir noda sa „slobodno N G RAM“ i oznakom „ne stane“, procjena zastoja, tekst koraka („backup, kopija snimke na novi node, restore, promjena Caddy rute, gašenje starog“), „Premjesti“ s potvrdom upisom imena, pa stranica posla.

- [ ] **Step 1: Testovi:**
  - `stepsInOrderAcrossTwoNodes`: naredbe na izvoru (skripta s `SPAAS_REASON=move` i `SPAAS_LEAVE_STOPPED=1`), na cilju (restic s privremenim vjerodajnicama, provjera manifesta, vraćanje bez `up -d` aplikacije prije commita), zatim commit `app.yml` s novim nodeom i `hostPort`, pa `down` i `mv` na izvoru
  - `appNeverStartedOnEmptyData`: na cilju nema `up -d` aplikacijskog kontejnera prije nego što su podaci vraćeni
  - `bothNodesClaimedInNameOrder`: zahtjev za premještanje `b`→`a` uzima `a` pa `b`; drugi posao na bilo kojem od njih dobiva `NODE_BUSY`
  - `failedRestoreRestartsSource`: izvor `up -d`, cilj počišćen, bez commita
  - `failedHttpsRevertsCommit`: dva commita (premještanje i povratak), izvor radi
  - `targetDirExistsRejected`, `noOffsiteRejected`, `edgeWithoutAllowRejected`
  - `adminCredentialsNeverOnTarget`: zabilježene naredbe na cilju ne sadrže administratorski ključ ni lozinku (samo vjerodajnice za čitanje iz `secrets/backup/<node>.age`)
  - `estimateUsesMeasuredRate`
  - `candidatesShowFreeRamAndFit` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat: premještanje servisa na drugi node`.

### Task 10: Drift do kraja: vrste, `.env` i prihvaćanje po datoteci

**Files:**
- Modify:
  - `drift/Drift.java`, `drift/DriftDetector.java`, `drift/DriftService.java`
  - `api/DriftResource.java`
  - `V18__drift_kinds.sql`
  - GUI: `lib/services/DriftBanner.svelte`, `routes/history/+page.svelte`, `lib/HistoryCompact.svelte`, `lib/home.ts`, `lib/api.ts`, `hr.json`
- Test: `drift/DriftDetectorTest.java`, `drift/DriftServiceTest.java` (proširenja), `lib/services/detail.test.ts`, `lib/history.test.ts`

**Interfaces:**
- Produces:
  - `record Drift(String kind, String subject, String node, Instant detectedAt, String diff, List<String> files, String acceptBlocked)`
    - `kind` je `service | caddy | node`
    - `files` su odjeljci diffa (`compose.yml`, `app.yml`, `.env`; za Caddy `Caddyfile` i `conf/<rel>`; za node ključevi stavki)
    - `acceptBlocked` je razlog zašto se ne može prihvatiti (null kad može)
    - kompatibilni konstruktor `Drift(String service, String node, Instant detectedAt, String diff)` daje `kind = service`; `service()` ostaje kao alias za `subject` kad je `kind = service`
  - Tablica `drift` dobiva stupce `kind TEXT NOT NULL DEFAULT 'service'`, `files TEXT`, `accept_blocked TEXT`, a ključ postaje `(kind, subject)`.
  - `void DriftService.accept(String kind, String subject, Set<String> files, boolean revertUnapplied, String user)`
    - za `service`: prazan `files` znači sve; inače se s noda uzimaju samo te datoteke, a ostale ostaju iz gita
    - validacija (`ChangeChecks.preCheck`, `validateCompose`, `EnvFile.parse`) ide nad kombinacijom
  - `String DriftService.overwrite(String kind, String subject, String user)` (za `service` postojeće ponašanje)
  - `DriftService.check()`:
    - stanje se učitava pod RepoLockom
    - SSH ide izvan njega (ispravak stavke iz plana 1)
    - upis u tablicu ide pod RepoLockom
    - servisi zauzeti u `ServiceBusy` i nodeovi zauzeti u `NodeOps` se preskaču i zadržavaju stari red
  - **`.env`:**
    - razlika samo u obliku zapisa (isti ključevi i vrijednosti, drugi redoslijed, navodnici, CRLF) nije drift
    - diff `.env` sadrži samo oznake `~ + -` i ključeve, s oznakom `(tajna)` za tajne (`EnvFile.isSecretKey` ili oznaka iz `.env.age`), nikad vrijednosti
    - diff tekstualnih datoteka s razlikom samo u CRLF ili zadnjem prijelomu retka daje redak `~ (samo prijelomi redaka)`, a ne prazno tijelo
  - **API:**
    - `GET /api/drift` vraća sve vrste
    - `POST /api/drift/{kind}/{subject}/accept {files?, revertUnapplied?}`, `POST /api/drift/{kind}/{subject}/overwrite`
    - stari `/api/drift/{service}/accept|overwrite` ostaju kao alias za `kind = service`
    - `accept` s `acceptBlocked` daje 422 `DRIFT_NOT_ACCEPTABLE` s razlogom
- **GUI:**
  - `DriftBanner`: kvačice po datoteci za „Prihvati u git“ (zadano sve), „Pregazi verzijom iz gita“ i oznaka tajnih ključeva
  - Povijest i sažeti popis: drift svih vrsta s naslovom po vrsti, npr. „Caddyfile na edgeu promijenjen ručno“ ili „node hel10 odstupa od profila“
  - Pažnja: drift Caddyja i noda kao stavke

- [ ] **Step 1: Testovi:**
  - `acceptOnlyEnvKeepsComposeFromGit`: node ima drugačiji compose i `.env`; prihvaćanje `files=[.env]` commita samo `.env.age`
  - `acceptPartialValidatesCombination`: prihvaćanje samo `app.yml` koji traži kontejner kojeg nema u composeu iz gita daje `ValidationException`
  - `envFormatOnlyIsNotDrift`
  - `envDiffMarksSecretsNeverValues`
  - `crlfOnlyDiffHasBody`
  - `busyServiceSkippedByDriftCheck`: servis u `ServiceBusy` → stari red ostaje, novi se ne stvara; isto za node u `NodeOps`
  - `checkDoesNotHoldRepoLockDuringSsh`: `RecordingExecutor` koji u `exec` provjerava `RepoLock.heldByCurrentThread() == false`
  - `legacyEndpointsStillWork`
  - aktiviraj `driftCheckDuringUpgradeReportsNothing` iz Taska 5
  - `bannerAcceptsSelectedFiles` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(drift): vrste drifta, .env i prihvaćanje po datoteci, SSH izvan RepoLocka`.

### Task 11: Drift Caddyfilea na edgeu (rizično)

**Files:**
- Create: `drift/CaddyDrift.java`
- Modify:
  - `change/ApplyState.java`: sažetak primijenjenog Caddyfilea (tablica `caddy_applied(path TEXT PRIMARY KEY, sha256 TEXT, applied_at TEXT)`, `V19__caddy_applied.sql`)
  - `caddy/CaddyApplier.java`: nakon uspješnog reloada i rekreacije javlja sažetak primijenjenih bajtova
  - `caddy/EdgeCaddyChange.java`: zapis sažetka
  - `drift/DriftService.java`: vrsta `caddy`
  - `caddy/ManualCaddyService.java`: prihvaćanje ručnog dijela i conf datoteka
  - GUI: `routes/settings/caddy/+page.svelte` (banner), `hr.json`
- Test: `drift/CaddyDriftTest.java`, `change/ApplyStateTest.java` (proširenje)

**Interfaces:**
- Consumes:
  - `CaddyApplier.apply(...)` (validacija prije reloada; promjena L4 portova uzima `NodeOps` edgea)
  - `EdgeCaddyChange.render(state, existing, excluded)` i `applyCaddy(state, r, conf, notice)`
  - `ManualCaddyService.saveManual(text, expectedHead, author)` i `saveConf(path, text, expectedHead, author)`
  - `ManualCaddyfile` (granica `# --- ručno ---`)
  - `ClusterConfig.caddy()` za direktorij (`<base>/<dir>/conf/Caddyfile`)
- Produces:
  - `ApplyState.caddyAppliedSha() -> Optional<Map<String,String>>` (putanja → sha256, za `Caddyfile` i `conf/*`); `ApplyState.setCaddyAppliedSha(Map<String,String>)`; spremljeno u SQLiteu, preživljava restart
  - `Optional<Drift> CaddyDrift.detect(ClusterState s, NodeExecutor edge, ApplyState a)`
    - jedan `sha256sum` za `conf/Caddyfile` i `conf/*`, uspoređen sa sažetkom primijenjenog
    - dok je `ApplyState` Caddy „na čekanju“ (git je noviji od edgea), drift se ne prijavljuje
    - bez spremljenog sažetka uspoređuje se s iscrtavanjem iz gita; drift tada nosi napomenu „osnovica nepoznata“
  - `CaddyDrift.accept(Set<String> files, String user)`:
    - promjena samo u ručnom dijelu postaje `saveManual` s ručnim dijelom s edgea (ista `caddy validate` provjera; neispravno daje 422 s porukom Caddyja)
    - `conf/<rel>` ide kroz `saveConf`
    - promjena u generiranom dijelu daje `acceptBlocked` = „generirani dio se iscrtava iz app.yml i ruta; premjesti izmjenu u ručni dio ili pregazi“ (`CADDY_GENERATED_DRIFT`)
  - `CaddyDrift.overwrite(String user)`: iscrtavanje iz gita i `applyCaddy` (validacija, reload ili rekreacija uz `NodeOps` edgea), pa novi sažetak. Neuspjela validacija ne dira Caddy koji radi.
- **GUI, Postavke → Caddy:** banner drifta s diffom, akcije „Prihvati ručni dio u git“ (onemogućena uz razlog kad je drift u generiranom dijelu) i „Pregazi verzijom iz gita“.

- [ ] **Step 1: Testovi:**
  - `manualPartEditIsAcceptable`: diff samo ispod oznake → `acceptBlocked` null; prihvaćanje commita ručni dio bajt-identičan onome s edgea
  - `generatedPartEditBlocksAccept`
  - `pendingCaddyIsNotDrift`
  - `appliedShaSurvivesRestart`: nova instanca `ApplyState` nad istom bazom vraća isti sažetak
  - `l4StrippedCaddyfileIsNotDrift`: edge bez L4 modula ima Caddyfile bez `layer4`; sažetak primijenjenih bajtova je osnovica, pa to nije drift
  - `overwriteValidatesBeforeReload`: neispravan Caddyfile iz gita ne izvodi `reload` i vraća grešku; stari Caddyfile ostaje
  - `confFileDriftAcceptedThroughSaveConf`
  - `adminPortNeverPublished`: compose Caddyja nakon pregazivanja nema `2019`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(drift): drift Caddyfilea na edgeu s prihvaćanjem ručnog dijela`.

### Task 12: Drift noda (rizično)

**Files:**
- Create: `drift/NodeDrift.java`
- Modify:
  - `repo/NodeConfig.java`: `driftAccepted`
  - `provision/ProfileDriftService.java`: prihvaćene stavke nisu odstupanje
  - `backup/BackupInstaller.java`: `expectedNodeFiles(node)`, iscrtane skripte i crontab za usporedbu
  - `drift/DriftService.java`: vrsta `node`
  - GUI: `routes/nodes/[name]/+page.svelte` (kartica Profil), `hr.json`
- Test: `drift/NodeDriftTest.java`, `provision/ProfileDriftServiceTest.java` (proširenje), `backup/BackupInstallerTest.java` (proširenje)

**Interfaces:**
- Consumes:
  - `ProfileDriftService.status(node)` (`Status`, `Item(step, item, want, have, skipped, accepted)`)
  - `ProfileDriftService.startApply(node, user)` (samo `origin: spaas`)
  - `HardeningStore` (postupno ojačavanje preuzetog servera)
  - `BackupInstaller.installNode(node)`
- Produces:
  - `NodeConfig.driftAccepted: List<AcceptedItem>`, gdje je `record AcceptedItem(String step, String item, String have, String acceptedBy, String at)`, u `nodes/<n>.yml`. `ProfileDriftService` stavku s istim `step`, `item` i `have` označava kao `accepted` (kao `HardeningStore`). Promijeni li se `have`, stavka je opet odstupanje.
  - `Optional<Drift> NodeDrift.detect(ClusterState s, String node)`: spaja
    - odstupanja profila iz zadnjeg `Status` (bez nove SSH provjere; ona ostaje na 6 h)
    - generirane datoteke noda: `/etc/spaas/backup/<svc>.sh` i crontab `spaas-node` prema `BackupInstaller.expectedNodeFiles`
  - `NodeDrift.accept(String node, Set<String> items, String user)`:
    - stavke profila idu u `driftAccepted` (commit izvora `drift`, poruka `<node>: prihvaćeno odstupanje <step>/<item>`)
    - stavke koraka `sshd`, `firewall` i `fail2ban` daju `acceptBlocked` „sigurnosna postavka; samo pregazi“
    - generirane datoteke daju `acceptBlocked` „generirana datoteka“
  - `NodeDrift.overwrite(String node, String user)`:
    - node iz čarobnjaka: `ProfileDriftService.startApply` (posao, NodeOps) i `BackupInstaller.installNode`
    - preuzeti server: samo `installNode` za generirane datoteke, a za stavke profila poruka i poveznica na postupno ojačavanje
    - vraća `jobId` kad je pokrenut posao
- **GUI:** kartica Profil na detalju noda dobiva popis odstupanja s kvačicama, „Prihvati odabrano u git“ (stavke s `acceptBlocked` su onemogućene, uz razlog) i „Pregazi (primijeni profil ponovno)“. Drift noda se vidi i u Povijesti i Pažnji (Task 10).

- [ ] **Step 1: Testovi:**
  - `acceptedItemNoLongerDrift`: nakon prihvaćanja sljedeći `Status.of` za istu stavku je `in-sync`
  - `changedHaveIsDriftAgain`
  - `securityItemsCannotBeAccepted`: stavka `sshd/PasswordAuthentication` → 422 `DRIFT_NOT_ACCEPTABLE`
  - `generatedBackupScriptOverwriteReinstalls`: izmijenjena `/etc/spaas/backup/app.sh` → drift; pregazivanje zove `installNode` i nakon toga nema drifta
  - `adoptedNodeOverwriteDoesNotRunProfile`: preuzeti server → `startApply` se ne zove
  - `hostKeyChangeIsNeverDrift`: `HostKeyMismatchException` pri provjeri daje grešku provjere, ne drift s akcijom „prihvati“
  - `acceptCommitsNodeYmlOnly`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(drift): drift noda (profil i generirane datoteke) u toku prihvati ili pregazi`.

### Task 13: E2E nadogradnje, premještanja i drifta

**Files:**
- Create: `controller/src/test/java/net/slavus/spaas/e2e/UpgradeMoveE2EIT.java`
- Modify: `controller/src/test/docker/node/node-entrypoint.sh` (`dockerd-entrypoint.sh dockerd ${DOCKERD_ARGS:-}`, za `--insecure-registry=<ip>:5000` u testu)

**Okruženje** (kao `ServiceLifecycleE2EIT.Env`, uz nodeove kao `MultiNodeE2EIT`):
- dva dind noda s WireGuardom (`edge` i `n2`, `Dockerfile.wg`); `n2` se dodaje kroz `POST /api/nodes` kao postojeći node (WireGuard prema edgeu, `spaas-node`), kao u planu 4
- `restic/rest-server:0.13.0` kao offsite cilj
- `registry:2.8.3` u istoj mreži
- **Punjenje registryja:** prije starta nodeova test s računala (testcontainers Docker klijent, `localhost:<mapirani port>`) pusha:
  - `e2e/whoami:1.0`, `1.1`, `2.0`, `2.1-broken` i `1.1-alpine`; whoami je `traefik/whoami:v1.11.0` pretagiran, a `2.1-broken` je image s `ENTRYPOINT ["false"]`
  - `library/postgres:15-alpine` i `16-alpine`
- **Konfiguracija:** nodeovi dobivaju `DOCKERD_ARGS=--insecure-registry=<ip registryja>:5000`, a `cluster.yml` dobiva `registries: [{host: <ip>:5000, insecure: true}]`. Vjerodajnice registryja se ne koriste (javni lokalni registry); privatni pull je pokriven u Tasku 5.

- [ ] **Step 1: Testovi** (redom, `@Order`):
  1. `tagDiscoveryFromLocalRegistry`: servis `app` s `<reg>/e2e/whoami:1.0` i domenom. Nakon `POST /api/services/app/upgrades/refresh`:
     - `GET …/upgrades` nudi `1.1` i `2.0`, a ne `1.1-alpine` ni `2.1-broken` (druga obitelj sufiksa)
     - `/api/services` za `app` ima `upgrade.tag` = `2.0`, kind `MAJOR`
  2. `upgradeWithBackupBeforeAndLiveSteps`: nadogradnja `app` na `1.1` uz backup prije. Posao ima korake redom (backup, pull, up, health, HTTPS, commit) i dok traje vidi se u `ServiceDetail.activeJob` i `busy`. Nakon posla:
     - `docker inspect` daje image `…:1.1`
     - HTTPS kroz edge radi
     - zadnji commit ima `Spaas-Backup` i `Spaas-Upgrade`
     - snimka ima povod `upgrade` i `images.app` = `…:1.0`
     - `/api/drift` je prazan
  3. `failedUpgradeRollsBack`: nadogradnja na `2.1-broken` (nije u `newer`, ali je u predmemoriji tagova repozitorija, pa ga `TAG_NOT_OFFERED` propušta) → posao `rolled-back`, kontejner radi na `1.1`, HEAD nepromijenjen, nema drifta
  4. `historyRollbackToStateBefore`: nakon koraka 2 se u `_data` piše datoteka `poslije.txt`. „Vrati na stanje prije“ za commit iz koraka 2 (plan navodi 0 kasnijih commitova servisa) daje image `…:1.0` i nema `poslije.txt`.
  5. `postgresMajorUpgradeKeepsOldDir`: servis `db` (`<reg>/library/postgres:15-alpine`, strategija postgres) s tablicom i jednim retkom. Nadogradnja na `16-alpine`:
     - plan ima `pgMajor`, `backupForced` i `downtimeMinutes ≥ 1`
     - nakon posla `SHOW server_version` počinje s `16`, a redak postoji
     - postoji `<base>/db/_old/pg.15-*`, a `kept_dir` ima rok `today + 7`
     - „Vrati na stanje prije“ (način `kept-dir`) vraća verziju `15` s istim retkom
  6. `moveToSecondNode`: `GET /api/services/app/move` ima kandidata `n2` s `fits` i `downtimeSeconds`. Premještanje na `n2`:
     - HTTPS kroz edge radi i servira podatke (marker datoteka iz `_data`)
     - na edgeu nema kontejnera `app`, a postoji `<base>/.spaas-moved/app-*`
     - skripta backupa `app` je na `n2`, a na edgeu je nema
     - `app.yml` u gitu ima `node: n2` i `hostPort`
  7. `envDriftAcceptOnlyEnv`: ručna izmjena `.env` i `compose.yml` (komentar) na `n2` → drift `service/app` s `files` `[compose.yml, .env]`, diff bez vrijednosti. Prihvaćanje `files=[.env]` mijenja `.env.age` u commitu, compose u gitu ostaje, a novi drift ima samo `compose.yml`, koji se zatim pregazi.
  8. `caddyfileDrift`:
     - izmjena ručnog dijela `conf/Caddyfile` na edgeu (komentar u ručnom dijelu) → drift `caddy`; prihvaćanje daje ručni dio u gitu jednak edgeu
     - izmjena generiranog dijela → `accept` daje 422 `DRIFT_NOT_ACCEPTABLE`; `overwrite` daje sažetak edge datoteke jednak primijenjenom, a HTTPS i dalje radi
  9. `nodeDriftGeneratedFile`: izmjena `/etc/spaas/backup/app.sh` na `n2` → drift `node/n2`; `accept` daje 422; `overwrite` vraća skriptu, a ručni backup `app` uspijeva. Prihvaćanje stavki profila pokriveno je unit testovima (Task 12), jer provjera profila u dindu treba pakete s interneta (kao `ProvisionE2EIT`, `-Dspaas.it.provision=true`).
- [ ] **Step 2:** Pokreni `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=UpgradeMoveE2EIT -DargLine=-Xmx1g`. Očekivano: PASS (9/9). Zatim pokreni i `ServiceLifecycleE2EIT` i `MultiNodeE2EIT` (promjena `node-entrypoint.sh` i drifta ih dira). Očekivano: PASS.
- [ ] **Step 3: Commit:** `test(e2e): nadogradnje, premještanje i drift`.

---

## Odluke donesene u planu (zadane vrijednosti)

- **Registry:** samo `tags/list` (Registry API v2), bez Docker Hub web API-ja. Novi build istog taga (promijenjen digest) se ne prijavljuje kao nova verzija, jer bi to tražilo manifest zahtjeve koji se broje u Docker Hub ograničenje. Provjera ide svakih 6 h i ručno, najviše jednom u 5 min po repozitoriju.
- **Usporedba tagova:** prati se oblik trenutnog taga (preciznost, prefiks `v`, obitelj sufiksa). `16-alpine` nudi samo `17-alpine`, a ne `17.1-alpine` ni `17-bookworm`. Promjena oblika je ručna izmjena composea.
- **Privatni registry:** vjerodajnice su na kontroleru (`secrets/registry/<host>.age`). Na node dolaze samo za pull, u privremenom `DOCKER_CONFIG`-u koji se briše.
- **Postgres major:** backup prije je obavezan. Stari direktorij ide u `<base>/<svc>/_old/` (izvan `_data`, pa ga backupi ne kopiraju) i čuva se 7 dana. Povratak unutar tih 7 dana koristi taj direktorij, a poslije njih snimku. `pg_upgrade` ostaje za kasnije (spec 12).
- **Premještanje:** ide samo preko offsite cilja (restic), kao vraćanje na drugi node iz plana 4. Izravne kopije node → node nema, jer nodeovi nemaju međusobni SSH. Izvorni direktorij čuva se 7 dana, a lokalne snimke na izvoru 30 dana.
- **„Prihvati“ za drift noda** zapisuje iznimku u `nodes/<n>.yml` (`driftAccepted`). Sigurnosne stavke (sshd, vatrozid, fail2ban) i generirane datoteke mogu se samo pregaziti.
- **Drift Caddyfilea:** osnovica je sažetak zadnjih primijenjenih bajtova (SQLite), ne iscrtavanje iz gita, jer edge može legitimno imati Caddyfile bez L4 ili bez neobjavljivih portova. Prihvatiti se može samo ručni dio i `conf/*`.

## Samoprovjera

- **Roadmap plan 6:**
  - stavka 1 (kartica Nadogradnja): Taskovi 2, 5 i 7
  - stavka 2 (Postgres major): Task 6
  - stavka 3 (veza backupa i commita, „Vrati na stanje prije“): Taskovi 4 i 8
  - stavka 4 (signal nove verzije, #14, #27, #30): Task 3
  - stavka 5 (premještanje, #55): Task 9
  - stavka 6 (drift za `.env`, Caddyfile i nodeove): Taskovi 10, 11 i 12
- **Mockup:**
  - `svcUpgrade`, `upSteps`, `upPrev`: Task 7
  - `stateChip`, `attention`: Taskovi 3 i 7
  - `vHistory`/`histList` (backup uz commit, vraćanje, drift): Taskovi 4, 8 i 10
  - `svcSettings` (okvir node): Task 9
  - `BACKUPS.kind`/`tag`: Task 4
- **Spec:**
  - 10.3 (prihvati, pregazi) i 10.4 (nodeovi): Taskovi 10–12
  - 11 (nadogradnja čeka backup, manifest s imageom): Taskovi 4 i 5
  - 12 (svi koraci, povratak, Postgres): Taskovi 5, 6 i 8
  - 13 (odstupanje od profila): Task 12
  - 17 (kartica Nadogradnja, premještanje u Postavkama, vraćanje u Povijesti): Taskovi 7, 8 i 9
- **Nije u planu 6:**
  - RBAC na novim endpointima (plan 7; zasad svaki prijavljeni korisnik, uz audit)
  - metrike i stvarna potrošnja RAM-a u preporuci smještaja (plan 8; ovdje `cachedMemory` i limiti)
  - nadogradnja samog spaasa kroz ovaj tok (plan 9)
  - `pg_upgrade`
