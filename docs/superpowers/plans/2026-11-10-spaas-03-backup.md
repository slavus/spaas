# spaas plan 3: Backup i vraćanje, implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Svaki servis ima backup po specifikaciji. Plan pokriva:
- generički format snimke i tri načina (online, app-stop, full-stop)
- strategije po kontejneru (postgres, mariadb, redis, sqlite, files, none) i hookove
- izvršavanje na nodeu koje radi i kad kontroler ne radi (kontejner `spaas/node`)
- restic offsite s repozitorijem po servisu
- održavanje s kontrolera (`check`, `forget --prune`)
- vraćanje (sve, samo baze ili samo datoteke; preko postojećeg ili kao kopija)
- tjednu provjeru vraćanja
- GUI za sve to

**Architecture:**
- **Kontroler** za svaki servis generira bash skriptu backupa iz `app.yml` i labela u composeu. Na node je instalira zajedno s lozinkom resticovog repozitorija i crontabom.
- **Kontejner `spaas/node`** na svakom nodeu izvršava crontab (supercronic) i skripte. Ima pristup Docker socketu, `/backups`, `/etc/spaas` i baznoj putanji servisa.
- **Rezultati:** skripte zapisuju `manifest.json` i `last.json`, a kontroler ih čita preko SSH-a.
- **Vraćanje i provjera** su poslovi (`JobService`) na kontroleru.

**Tech Stack:** kao u planovima 1–2 (Java 25, Quarkus, SvelteKit). Na nodeu: image `spaas/node` (alpine, docker-cli, docker-cli-compose, restic, rsync, sqlite, zstd, jq, bash, supercronic).

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`, odjeljci 11 (Backup) i 14 (Tajne), uz 4 (kontejneri).

**Ulaz iz plana 2:** `docs/superpowers/plans/2026-11-09-spaas-02-preuzimanje-ostaci.md`. Task 9 zatvara stavke označene za plan 3.

## Opseg i odluke

- **Image:** `spaas/tools` i `spaas/node` iz spec 4 spajaju se u **jedan image `spaas/node`** *(moja odluka: manje komponenti, a ista funkcija)*. Kontejner na nodeu je dugotrajni kontejner sa schedulerom. Skripte se izvršavaju u njemu, a ručno ih pokrećeš ovako: `docker exec spaas-node /etc/spaas/backup/<servis>.sh`.
- **Što nije u planu 3:** agent način (metrike i naredbe preko agenta) dolazi u planu 8. U planu 3 `spaas/node` samo izvršava raspored.
- **Nadogradnje servisa** (spec 12) dolaze u planu 5. Plan 3 daje API „backup sada“ koji će plan 5 koristiti.
- **Ciljevi u v1:** S3 (Hetzner Object Storage, MinIO, AWS), SFTP (Hetzner Storage Box) i rest-server. S3 ključeve admin unosi ručno po nodeu (spec 11).

## Global Constraints

- Sva ograničenja iz planova 1 i 2 vrijede i dalje (Java 25, tekst na hrvatskom, nema tajni u gitu u čistom tekstu, Write/Edit umjesto heredoca, TDD).
- **Snimka na nodeu:** `/backups/<servis>/<UTC yyyyMMdd'T'HHmmss'Z'>/` sa sadržajem:
  - `manifest.json`
  - `config/` (`compose.yml`, `app.yml`, `env.age`)
  - `db/`
  - `data/`

  Uz to `/backups/<servis>/last.json` sadrži `{ts, status: ok|failed, durationSec, sizeBytes, error?}`.
- **`manifest.json`** ima polja:
  - `service`, `ts`, `commit` (git commit iz kojeg je skripta generirana), `mode`
  - `images` (kontejner → digest)
  - `strategies` (kontejner → strategija)
  - `files` (relativna putanja → sha256)
  - `sizeBytes`
- **Restic:**
  - repozitorij je `<target.url>/spaas/<servis>`
  - lozinka je `/etc/spaas/restic/<servis>.pass` (0600), u gitu šifrirana kao `secrets/restic/<servis>.age`
  - vjerodajnice noda su u `/etc/spaas/restic/node.env` (0600), u gitu kao `secrets/backup/<node>.age`
  - admin vjerodajnice (pravo brisanja) su samo u `secrets/backup-admin.age` i nikad ne idu na nodeove
- **Zadani raspored:** `0 */6 * * *` ako je `_data` servisa manji od 100 GB, inače `0 3 * * *`. Pomak u minutama (0–9) računa se iz hasha imena servisa, pa je deterministički.
- **Zadana retencija:** lokalno 3, offsite 7 dnevnih, 4 tjedna i 6 mjesečnih.
- **Zaključavanje:** `flock -n /backups/<servis>/.lock`. Ako je zauzeto, backup se ne pokreće, a u `last.json` ide status `failed` s greškom „backup već radi“.
- **Hookovi:** izvršavaju se kroz `docker compose ... exec -T <kontejner> sh -c '<hook>'`, a ne na hostu, osim ako hook počinje s `host:`. Hook koji ne uspije prekida backup, a `post` hook se izvršava uvijek (trap).
- **Skripta mora proći `shellcheck -S warning`**. U testovima se pokreće kroz kontejner `koalaman/shellcheck-alpine` ako je dostupan.

## Review Focus

1. **Servis s postgresom u načinu online:** dump se radi dok baza radi i streama se izvan kontejnera. Lozinka se ne pojavljuje u argumentima procesa (`ps`) ni u logu. Test je u Tasku 1 i Tasku 11.
2. **Backup koji pukne usred** (npr. disk pun nakon dumpa): `post` hook i ponovno pokretanje zaustavljenih kontejnera moraju se izvršiti (trap). Status je `failed`, a nepotpuna snimka se briše ili je označena kao nepotpuna i ne broji se u lokalnu retenciju. Test je u Tasku 1.
3. **Vraćanje preko postojećeg** s krivim kontrolnim zbrojem u manifestu: odbija se prije bilo kakve promjene. Test je u Tasku 7.
4. **Kontroler ne radi:** backupi se i dalje izvode po crontabu na nodeu, a status se pokupi kad se kontroler vrati. Test je u Tasku 11 (kontroler je zaustavljen dok se backup izvršava).
5. **Promjena rasporeda ili načina u `app.yml`** (preko GUI-ja ili git pusha) mora regenerirati skriptu i crontab na nodeu. Promjena koja ne prođe validaciju ne smije pregaziti postojeću ispravnu skriptu. Test je u Tasku 4.

---

### Task 1: Plan i skripta backupa

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/{BackupPlan,BackupPlanner,BackupScript,BackupStep,Strategy}.java`
- Test: `controller/src/test/java/net/slavus/spaas/backup/{BackupPlannerTest,BackupScriptTest}.java`

**Interfaces:**
- Produces:
  - `enum Strategy { POSTGRES, MARIADB, REDIS, SQLITE, FILES, NONE }`. Čita se iz labele `spaas.backup`, a fallback je `BackupKind.detect`.
  - `record BackupStep(String kind /*lock|hook|stop|dump|copy|config|manifest|start|offsite|prune*/, String description, String shell)`
  - `record BackupPlan(String service, String mode, List<BackupStep> steps, List<String> snapshotTree)`. `snapshotTree` je popis putanja u snimci za GUI.
  - `BackupPlanner.plan(ServiceSpec spec, ComposeFile compose, ClusterConfig c, NodeConfig node, String commit) -> BackupPlan`. Koraci po spec 11:
    - **online:** dump baza, copy datoteka dok servis radi
    - **app-stop:** stop aplikacijskih kontejnera, dump, copy, start
    - **full-stop:** `compose stop`, hladna kopija cijelog `_data`, start
  - Naredbe po strategiji:
    - **postgres:** `exec -T <c> sh -c 'pg_dump -Fc -U "$POSTGRES_USER" "$POSTGRES_DB"' > db/<c>.dump` i `pg_dumpall --globals-only` u `db/<c>-globals.sql`. Varijable se razrješavaju **unutar** kontejnera, pa se lozinka ne pojavljuje u argumentima.
    - **mariadb:** `exec -T <c> sh -c 'mariadb-dump --single-transaction --routines --triggers --all-databases -uroot -p"$MARIADB_ROOT_PASSWORD"' | zstd > db/<c>.sql.zst`. Lozinka je u env kontejnera, ne na hostu.
    - **redis:** `redis-cli BGSAVE`, zatim petlja koja čeka promjenu `LASTSAVE` (najviše 300 s), zatim `docker cp <container>:/data/dump.rdb db/<c>.rdb`
    - **sqlite:** `docker run --rm --volumes-from <container> spaas/node sqlite3 <path> ".backup '/tmp/x'"` pa kopija u `db/<c>.sqlite3`. Može i jednostavnije, preko `-v <_data dir>:/d`.
    - **files:** `rsync -a --delete <base>/<svc>/_data/<dir>/ data/<dir>/`
    - **none:** ništa
  - `BackupScript.render(BackupPlan p, String basePath) -> String`: bash skripta s `set -euo pipefail`. Redom:
    1. `flock`
    2. `trap` koji izvodi `post` hookove i pokreće ono što je zaustavljeno, te upisuje `last.json` s `failed` ako je izlaz različit od 0
    3. koraci
    4. sha256 svih datoteka u `manifest.json` (preko `jq`)
    5. lokalna retencija (briše najstarije potpune snimke iznad N)
    6. `restic backup <dir> --tag <svc> --host <node>`, s lozinkom iz datoteke
    7. `last.json` s `ok`

    Nepotpuna snimka (izlaz prije manifesta) se briše u trapu.

- [ ] **Step 1: Testovi** `BackupPlannerTest`:
  - `onlinePostgresAndFiles()`
  - `appStopStopsOnlyAppContainers()`
  - `fullStopColdCopiesWholeData()`
  - `hooksRunInContainerUnlessHostPrefixed()`
  - `unknownComposeDefaultsFullStop()`
  - `noneStrategySkipsContainer()`
  - `passwordNeverInHostArguments()`: nijedna shell naredba ne sadrži vrijednost iz `.env`, samo `$VAR` unutar `sh -c` jednostrukih navodnika
- [ ] **Step 2: Testovi** `BackupScriptTest`:
  - `scriptHasLockTrapManifestRetentionRestic()`
  - `trapRestartsStoppedAndRunsPostHooks()`: skripta se izvodi u lokalnom bashu s lažnim `docker` i `restic` (PATH shim) koji puca nakon dumpa; provjerava se da je `start` pozvan, da je `post` izveden i da je `last.json` `failed`
  - `incompleteSnapshotRemoved()`
  - `shellcheckClean()`: preskače se ako Docker nije dostupan
- [ ] **Step 3:** Pokreni `controller/mvnw -f controller/pom.xml test -Dtest='Backup*Test'`. Očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni isti test. Očekivano: PASS.
- [ ] **Step 6:** Commit: `feat(backup): plan i skripta backupa po servisu`.

### Task 2: Image `spaas/node` i deploy na node

**Files:**
- Create: `images/node/Dockerfile`, `images/node/entrypoint.sh`, `deploy/node/compose.yml`, `deploy/node/README.md`
- Test: `controller/src/test/java/net/slavus/spaas/backup/NodeImageIT.java`

**Interfaces:**
- `images/node/Dockerfile`:
  - baza `alpine:3.20`
  - paketi `docker-cli docker-cli-compose restic rsync sqlite zstd jq bash coreutils util-linux tzdata`
  - supercronic (verzija pinana, sha256 provjeren)
  - entrypoint pokreće `supercronic /etc/spaas/backup/crontab` (prazan crontab je u redu)
  - `HEALTHCHECK` provjerava da supercronic radi
- `deploy/node/compose.yml`:
  - projekt `spaas-node`, kontejner `spaas-node`
  - volumeni `/var/run/docker.sock`, `/backups:/backups`, `/etc/spaas:/etc/spaas` i `${SPAAS_BASE}:${SPAAS_BASE}` (ista putanja unutra i vani, tako da `docker compose` putanje vrijede)
  - `restart: unless-stopped`, `mem_limit: 128m`
- Bazna putanja dolazi iz `.env` noda (`SPAAS_BASE=/apps`).

- [ ] **Step 1: Test** `NodeImageIT`:
  - build `images/node` (`--network host` ako treba)
  - `docker run --rm spaas/node restic version`, `docker compose version`, `sqlite3 --version` i `supercronic -test /dev/null` daju exit 0
  - kontejner sa crontabom `* * * * * echo ok > /tmp/x` za 70 s ima `/tmp/x`
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=NodeImageIT`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni isti test. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): image spaas/node s rasporedom`.

### Task 3: Cilj backupa i tajne

**Files:**
- Modify: `controller/src/main/java/net/slavus/spaas/repo/ClusterConfig.java` (polje `BackupTarget backup`), `RepoPaths` (`resticPassword(svc)`, `nodeBackupCreds(node)`, `backupAdmin()`)
- Create: `controller/src/main/java/net/slavus/spaas/backup/{BackupSecrets,BackupTargetService}.java`, `controller/src/main/java/net/slavus/spaas/api/BackupResource.java`
- Modify: `change/ChangeService` (novi servis), `adopt/AdoptService` (uvoz) i `adopt/ConversionService` (završetak): generira se lozinka resticovog repozitorija ako ne postoji
- Test: `BackupSecretsTest`, `BackupResourceTest`

**Interfaces:**
- Produces:
  - `record BackupTarget(String type /*s3|sftp|rest*/, String url, Keep defaults, boolean offsiteInCluster)` u `cluster.yml` pod ključem `backup`
    - `url` je npr. `s3:https://fsn1.your-objectstorage.com/bucket`, `sftp:u123@u123.your-storagebox.de:/spaas` ili `rest:https://backup.example.hr/`
    - `offsiteInCluster` je true kad je cilj u istom klasteru (npr. Garage); GUI tada upozorava „nije offsite“
  - `BackupSecrets.ensurePassword(String svc)`: generira 32 nasumična bajta (base64url) i šifrira ih u `secrets/restic/<svc>.age`. Idempotentno je.
  - API:
    - `GET /api/backup/target` i `PUT /api/backup/target` (commit `backup: cilj`)
    - `PUT /api/nodes/{name}/backup-credentials {env: {KEY: value}}` šifrira u `secrets/backup/<node>.age` (npr. `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` ili SFTP ključ)
    - `PUT /api/backup/admin-credentials {env}` šifrira u `secrets/backup-admin.age`
    - GET nikad ne vraća vrijednosti, samo imena ključeva
- Svi odgovori su bez vrijednosti tajni, uz audit „backup vjerodajnice promijenjene“.

- [ ] **Step 1: Testovi**:
  - `passwordGeneratedOnceAndEncrypted()`
  - `newServiceImportAndConversionEnsurePassword()`
  - `targetRoundTrip()`
  - `credentialsNeverReturned()`
  - `adminCredsNotWrittenToAnyNode()`: provjerava se `RecordingExecutor` u Tasku 4
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): cilj backupa i tajne`.

### Task 4: Instalacija backupa na node

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/BackupInstaller.java`
- Modify: `change/ChangeService`, `sync/RepoWatcher`, `adopt/ConversionService` i `adopt/NodeService`. Instalacija se poziva nakon uspješne primjene servisa, nakon promjene `app.yml` (backup sekcija), pri dodavanju noda (deploy `spaas-node`) i pri promjeni cilja.
- Test: `BackupInstallerTest`

**Interfaces:**
- Produces: `BackupInstaller.installService(String svc)` i `installNode(String node)`.
  - **Na nodeu servisa, za managed servise:**
    - `/etc/spaas/backup/<svc>.sh` (0700, iz `BackupScript`)
    - `/etc/spaas/backup/<svc>/env.age` (kopija `.env.age` iz gita za `config/`)
    - `/etc/spaas/restic/<svc>.pass` (0600)
    - `/etc/spaas/restic/node.env` (0600)
    - regenerirani `/etc/spaas/backup/crontab` sa svim managed servisima noda (`<minuta+pomak> ... /etc/spaas/backup/<svc>.sh >> /backups/<svc>/backup.log 2>&1`)
    - ako `spaas-node` ne radi, deploy `deploy/node/compose.yml` u `/etc/spaas/node/`
  - **Preuzeti (`unmanaged`) servisi** nemaju backup skriptu. Njihov backup dolazi pri usklađivanju.
  - Zapis je atomičan (`.new` pa `mv`). Ako `BackupPlanner` za servis baci grešku validacije, postojeća skripta ostaje, a greška ide u attention (`backupInstallError`).
  - Crontab se ponovno učitava sam (supercronic prati datoteku).
  - Uklanjanje servisa iz rasporeda kad više nije managed.

- [ ] **Step 1: Testovi**:
  - `installsScriptPasswordCrontabWithJitter()`
  - `invalidPlanKeepsOldScript()`
  - `deploysSpaasNodeWhenMissing()`
  - `unmanagedServiceGetsNoSchedule()`
  - `appYmlBackupChangeViaWatcherReinstalls()`
  - `adminCredsNeverWritten()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): instalacija skripti i rasporeda na node`.

### Task 5: Status backupa, ručni backup, pažnja

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/BackupStatusService.java`, `controller/src/main/resources/db/migration/V3__backup.sql`
- Modify: `api/BackupResource.java`, `api/ServiceResource.java` (stanje), `api/ServiceResource` status za attention
- Test: `BackupStatusServiceTest`, `BackupResourceTest`

**Interfaces:**
- Tablica: `backup_snapshot(service, ts, status, size_bytes, duration_sec, commit, location /*local|offsite|both*/, verified INTEGER, PRIMARY KEY(service, ts))`
- `BackupStatusService`:
  - zakazano svakih 5 minuta, i odmah nakon ručnog backupa
  - po nodeu čita `last.json` i `ls /backups/<svc>/*/manifest.json` (jq sažetak) preko SSH-a, pa sinkronizira tablicu
  - offsite stanje dolazi iz `restic snapshots --json` (preko `docker exec spaas-node`, s node vjerodajnicama), najviše jednom na sat
- Attention:
  - zadnji status `failed` daje „backup nije uspio“
  - zadnji uspješni backup stariji od 2× interval rasporeda daje „backup kasni“
- API:
  - `GET /api/services/{n}/backups` vraća `[{ts,status,sizeBytes,durationSec,commit,location,verified}]`
  - `GET /api/backups` vraća sažetak po servisu
  - `POST /api/services/{n}/backups/run` vraća `{jobId}`; posao izvršava `docker exec spaas-node /etc/spaas/backup/<svc>.sh`, čeka i čita `last.json`
  - `GET /api/services/{n}/backup-plan` vraća `BackupPlan` (koraci i stablo) za GUI

- [ ] **Step 1: Testovi**:
  - `syncsSnapshotsFromNode()`
  - `failedAndLateRaiseAttention()`
  - `manualRunJobReadsLastJson()`
  - `planEndpointReturnsSteps()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): status, ručni backup i upozorenja`.

### Task 6: Održavanje resticovih repozitorija

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/ResticMaintenance.java`
- Test: `ResticMaintenanceTest`

**Interfaces:**
- Za svaki servis s repozitorijem:
  - **tjedno (nedjelja 04:00 UTC):** `restic check --read-data-subset=5%`
  - **mjesečno (1. u mjesecu 05:00 UTC):** `restic forget --keep-daily D --keep-weekly W --keep-monthly M --prune`
- Izvršava se na **edge** nodeu: `docker run --rm --env-file <tmp 0600> -e RESTIC_PASSWORD_FILE=/p ... spaas/node restic ...`. Admin vjerodajnice i lozinka repozitorija pišu se u privremene datoteke (0600) i brišu se u `finally`.
- Rezultati idu u tablicu `restic_maintenance(service, kind, ts, ok, output)`, a neuspjeh se prikazuje kao pažnja.
- Ručno pokretanje: `POST /api/backup/maintenance/{check|prune}` vraća `{jobId}`.

- [ ] **Step 1: Testovi**:
  - `checkUsesSubsetAndAdminCredsOnEdgeOnly()`
  - `pruneUsesRetention()`
  - `tempFilesRemovedEvenOnFailure()`
  - `failureRaisesAttention()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): restic check i prune s kontrolera`.

### Task 7: Vraćanje

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/{RestoreService,RestorePlan}.java`
- Modify: `api/BackupResource.java`
- Test: `RestoreServiceTest`

**Interfaces:**
- `RestoreService.plan(String svc, String ts, String scope /*all|db|files*/, String target /*inplace|copy*/, String copyNode) -> RestorePlan`. Snimka se uzima lokalno ako postoji, inače iz resticovog repozitorija (`restic restore <id> --target /backups/<svc>/restore-<ts>`).
- `run` je posao s koracima:
  1. provjera sha256 svih datoteka iz manifesta; neslaganje daje `MANIFEST_MISMATCH`, odbijanje prije promjena
  2. za `inplace`: sigurnosni backup trenutnog stanja (skripta servisa u načinu full-stop, preko varijable okoline `SPAAS_MODE=full-stop`)
  3. `compose stop`
  4. vraćanje datoteka: `rsync -a --delete data/<dir>/ _data/<dir>/`
  5. za baze: `up -d <db>`, čekanje healthy, zatim:
     - postgres: `pg_restore --clean --if-exists -U "$POSTGRES_USER" -d "$POSTGRES_DB"`, stdin iz dump datoteke
     - mariadb: `zstd -dc | mariadb`
     - redis: zaustavljeni redis, kopija `dump.rdb` u `_data`
     - sqlite: zamjena datoteke
  6. za `scope=all`: `compose.yml`, `app.yml` i `.env` iz `config/` vraćaju se commitom kroz `ChangeService` (poruka `<svc>: vraćen backup od <ts>`, autor je korisnik)
  7. `up -d` i health check
- **Kopija:** novi servis `<svc>-restore` na `copyNode` bez domene, kreiran kroz `ChangeService` s `create=true`. Podaci se vraćaju u kopiju, a original se ne dira.
- API:
  - `POST /api/services/{n}/restore/plan` vraća `{steps, warnings}`
  - `POST /api/services/{n}/restore {ts, scope, target, copyNode, confirmName}` vraća `{jobId}`. Za `inplace`, `confirmName` mora biti jednak imenu servisa, inače 422 `CONFIRM_MISMATCH`.

- [ ] **Step 1: Testovi**:
  - `manifestMismatchRefusesBeforeChanges()`
  - `inplaceTakesSafetyBackupFirst()`
  - `dbOnlyRestoresDumpsNotFiles()`
  - `filesOnlySkipsDb()`
  - `copyCreatesRestoreServiceWithoutDomain()`
  - `allScopeCommitsConfig()`
  - `restoreFromResticWhenNotLocal()`
  - `confirmNameRequiredForInplace()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): vraćanje preko postojećeg i kao kopija`.

### Task 8: Tjedna provjera vraćanja

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/backup/VerifyService.java`
- Test: `VerifyServiceTest`

**Interfaces:**
- Za servise s `backup.verify: weekly` (zadano za servise s bazom), subotom u 03:30 UTC plus pomak po servisu:
  1. zadnja potpuna lokalna snimka
  2. privremena kopija se podiže **bez gita**, izravno kroz `ServiceDeployer`: projekt `<svc>-verify`, direktorij `<base>/.verify/<svc>/`, bez domene, bez objavljenih portova
  3. vraćanje baza i datoteka kao u Tasku 7
  4. health check (svi kontejneri running/healthy unutar 180 s)
  5. `compose down -v` i `rm -rf` direktorija, uvijek (`finally`)
- `backup_snapshot.verified` postaje 1 ako je provjera prošla. Neuspjeh se prikazuje kao pažnja.
- Ručno pokretanje: `POST /api/services/{n}/backups/verify` vraća `{jobId}`.

- [ ] **Step 1: Testovi**:
  - `verifyDeploysOutsideGitAndAlwaysCleansUp()`
  - `successMarksVerified()`
  - `failureRaisesAttentionAndStillCleansUp()`
  - `noPublishedPortsInVerifyCopy()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(backup): tjedna provjera vraćanja`.

### Task 9: Stavke iz plana 2 za plan 3

**Files:** `adopt/ConversionService.java`, `adopt/NodeDiscovery.java`, `deploy/README.md`, `e2e/AdoptE2EIT.java`

**Interfaces:**
- Povratak usklađivanja na mjestu, kad se projekt zove kao servis: nakon `up -d` radi se `docker network rm <svc>_internal` (najbolji pokušaj, greška se samo zapisuje).
- `AdoptE2EIT` dobiva scenarij povratka usklađivanja na mjestu, s provjerom da su anonimni volumeni očuvani i da nema mreže `<svc>_internal`.
- Otkrivanje izostavlja spaasove projekte (`spaas`, `spaas-caddy`, `spaas-node` i projekt čiji je `workingDir` direktorij kontrolera), tako da se ne mogu „preuzeti“.
- `deploy/README.md`: kontroler ide u `/opt/spaas` (izvan bazne putanje servisa). Postojeće upute treba ažurirati.
- Ponovni pokušaj usklađivanja: kopije koje su ostale od povratka miču se u `<bkp>/stale-<dir>` (kao I10), umjesto da se koristi novo ime `<c>-2`.

- [ ] **Step 1: Testovi** (po jedan za svaku stavku), plus proširenje `AdoptE2EIT`.
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `fix: stavke iz plana 2`.

### Task 10: GUI za backup

**Files:**
- Create:
  - `controller/src/main/webui/src/lib/backup/{BackupTab.svelte,RestoreDialog.svelte}`
  - `controller/src/main/webui/src/routes/backups/+page.svelte`
  - `controller/src/main/webui/src/routes/settings/backup/+page.svelte`
- Modify:
  - `routes/services/[name]/+page.svelte`: kartica Backup za managed servise
  - `routes/+layout.svelte`: nav „Backupi“ i „Postavke“
  - `src/lib/api.ts`, `hr.json`
- Test: `src/lib/backup/backup.test.ts`

**Interfaces:**
- **Kartica Backup** (prema spec 17 i prototipu `prototip-v2.html`):
  - način kao tri opcije s opisom
  - tablica strategija po kontejneru, s padajućim izbornikom i oznakom „prepoznato“
  - hookovi prije i poslije
  - raspored (padajući izbornik)
  - retencija kao klizači (lokalno 1–10, dnevno 1–30, tjedno 0–12, mjesečno 0–24)
  - provjera (checkbox)
  - generirani koraci (`GET backup-plan`) u tamnom bloku i stablo snimke
  - popis snimki s gumbom „vrati“
  - gumbi „Spremi plan“ (sprema `app.yml` kroz postojeći PUT servisa) i „Backup sada“ (posao)
- **Dijalog vraćanja:** opseg, cilj, node za kopiju, prikaz koraka (`restore/plan`), za `inplace` upis imena servisa za potvrdu, pa stranica posla.
- **Stranica Backupi:** pregled po servisu (način, što se sprema, zadnji, provjera, retencija, „sada“) i tablica strategija.
- **Postavke → Backup:**
  - cilj (tip i URL), uz upozorenje kad cilj nije offsite
  - vjerodajnice po nodeu (obrazac, prikazuju se samo imena ključeva)
  - admin vjerodajnice
  - zadana retencija
  - gumbi „restic check“ i „prune sada“

- [ ] **Step 1: Testovi**:
  - retencijski klizači šalju ispravne vrijednosti
  - dijalog vraćanja traži upis imena za `inplace`
  - vjerodajnice se nikad ne prikazuju
- [ ] **Step 2:** Pokreni `npm --prefix controller/src/main/webui test`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni vitest, `svelte-check` i `package`. Očekivano: PASS.
- [ ] **Step 5:** Snimke zaslona spremi u direktorij izvještaja.
- [ ] **Step 6:** Commit: `feat(gui): backup, vraćanje i postavke backupa`.

### Task 11: End-to-end backup i vraćanje na pravom Dockeru

**Files:** `controller/src/test/java/net/slavus/spaas/e2e/BackupE2EIT.java`

- [ ] **Step 1: Test** `BackupE2EIT`. Postavka: dind node; uz njega kontejner `restic/rest-server` (bez append-only, za test) kao cilj. Koraci:
  1. init, cilj `rest:http://<rest>:8000/`, vjerodajnice noda
  2. servis `notes` (postgres:16 + `traefik/whoami` s `_data` datotekom), način online
  3. instalacija backupa na node: skripta, crontab i kontejner `spaas-node` rade
  4. ručni backup: `last.json` je `ok`, `manifest.json` ima sha256, `restic snapshots` ima jednu snimku, a `ps` tijekom dumpa ne sadrži lozinku
  5. `DROP TABLE` u bazi, vraćanje `inplace` s opsegom `db`: tablica je natrag, a sigurnosni backup postoji
  6. vraćanje kao kopija na isti node: `notes-restore` radi s istim podacima
  7. kontroler zaustavljen (bez poziva), crontab postavljen na svaku minutu: nova snimka nastaje bez kontrolera; nakon toga `BackupStatusService` je pokupi
  8. tjedna provjera ručno: `verified=1`, a direktorij `.verify` je obrisan
  9. `ResticMaintenance` check i prune: ok
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=BackupE2EIT`. Očekivano: PASS.
- [ ] **Step 3:** Commit: `test(e2e): backup i vraćanje`.

---

## Samoprovjera (izvršena)

- **Pokrivenost spec 11:**

  | Dio spec 11 | Taskovi |
  |---|---|
  | Format snimke | 1 |
  | Načini, strategije, hookovi, zaključavanje | 1 |
  | Raspored s pomakom | 4 |
  | Provjera | 8 |
  | Upozorenje kod neuspjeha | 5 |
  | Vraćanje (opseg, cilj, potvrda, manifest) | 7 |
  | Restic (repozitorij po servisu, vjerodajnice noda, check/prune s kontrolera, ciljevi) | 3, 6 |
  | Izvršavanje bez kontrolera | 2, 4, 11 |
- **Spec 14 (tajne):** Task 3. Admin ključ nikad ne ide na nodeove.
- **Stavke za plan 3 iz `-ostaci.md` plana 2:** Task 9.
