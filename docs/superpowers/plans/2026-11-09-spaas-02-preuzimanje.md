# spaas plan 2: Preuzimanje postojećeg servera, implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** spaas preuzima servere na kojima servisi već rade, a da pritom ništa ne sruši. Plan pokriva:
- dodavanje noda u klaster
- otkrivanje koje samo čita i daje izvještaj s rizicima
- uvoz postojećih compose projekata u git kao „preuzet, nije usklađen“
- preuzimanje postojećeg Caddyja (njegovi blokovi postaju ručni dio)
- usklađivanje servisa jedan po jedan s mogućnošću povratka

**Architecture:** Nadogradnja kontrolera iz plana 1. Dodaju se novi paketi `adopt` (otkrivanje, uvoz, preuzimanje Caddyja, usklađivanje) i `jobs` (dugotrajni poslovi s koracima koje GUI prati). Postojeći paketi `change`, `drift`, `sync` i `caddy` uče razliku između servisa kojima upravlja spaas i preuzetih servisa. Sve na nodeu i dalje su obične `docker` naredbe preko SSH-a.

**Tech Stack:** isti kao u planu 1, uz **Java 25** (odluka korisnika nakon plana 1).

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`, odjeljak 13 („Preuzimanje postojećeg servera“), uz odjeljke 6, 7, 9 i 10.

**Ulaz iz plana 1:** `docs/superpowers/plans/2026-11-08-spaas-01-temelj-ostaci.md`. Task 9 zatvara stavke označene za plan 2.

## Opseg

Plan 2 **ne** uključuje sljedeće:
- **Ojačavanje noda iz koraka 3 u spec 13** (ključevi, fail2ban, vatrozid u načinu revizije, isključivanje lozinke). To dijeli mehanizam profila s pripremom noda, pa ide u **plan 4**. Plan 2 te nalaze samo prikazuje u izvještaju otkrivanja.
- **Usklađivanje servisa na nodeu koji nije edge.** Tome treba WireGuard iz plana 4. Preuzeti servisi na ostalim nodeovima u planu 2 imaju sve osim usklađivanja: vide se, imaju logove, restart, drift i pregaženje.
- **Backup s resticom** dolazi u planu 3. Usklađivanje u planu 2 prije svake promjene radi sigurnosnu kopiju (tar) podataka servisa u `<basePath>/../backups/adopt/<servis>/<vrijeme>/` na nodeu i čuva je do ručnog brisanja.

## Global Constraints

- Sva ograničenja iz plana 1 vrijede i dalje (`docs/superpowers/plans/2026-11-08-spaas-01-temelj.md`, Global Constraints). Izmijenjeno je samo ovo: Java 25 (`maven.compiler.release=25`).
- **Ništa se na nodeu ne mijenja bez izričite akcije korisnika.** Otkrivanje i uvoz samo čitaju node. Zapisuju samo u git.
- **Stanja preuzetog servisa** u `app.yml` (`adoption.state`):

  | Stanje | Značenje |
  |---|---|
  | `unmanaged` | preuzet, nije usklađen |
  | `converting` | usklađivanje u tijeku; stari objavljeni portovi još smiju postojati |
  | `managed` | usklađen; isto kao servis kreiran u spaasu |

  Servis bez `adoption` bloka je `managed`.
- **Preuzeti servis (`unmanaged`):**
  - compose datoteke u gitu su doslovna kopija s noda i alat ih ne prepisuje
  - pravila iz spec 7 se na njih ne primjenjuju
  - nisu u generiranom dijelu Caddyfilea
  - akcije se izvode u njihovom izvornom direktoriju s izvornim imenom projekta: `docker compose --project-directory <sourceDir> -p <project> -f <svaka izvorna compose datoteka>`
- **Povratak:** svaki korak usklađivanja i preuzimanja Caddyja ima povratak. Kad korak ne uspije, alat sam radi povratak i bilježi ga u log posla.
- **Tekst:** sav tekst za korisnika je na hrvatskom. Novi GUI stringovi idu u `hr.json`.
- **Sigurnosna kopija pri usklađivanju:**
  - imenovani volumen: `docker run --rm -v <vol>:/v:ro -v <bkp>:/b alpine:3.20 tar -C /v -czf /b/<vol>.tgz .`
  - bind mount direktorij: `tar -C <dir> -czf <bkp>/<ime>.tgz .`
  - u log ide veličina, a u `manifest.txt` popis

## Review Focus

1. **Compose projekt s više datoteka** (`-f a.yml -f b.yml`), `.env` uz compose i imenovanim volumenima: uvoz mora sačuvati sve datoteke, a `restart` i `logs` moraju koristiti iste `-f` datoteke i isto ime projekta. Inače bi compose podigao drugi projekt. Test je u Tasku 4 i Tasku 5.
2. **Stari Caddyfile s `import`, snippetima i globalnim blokom** mora preživjeti preuzimanje tako da se stare domene i dalje poslužuju. Globalni blok starog Caddyfilea ne smije završiti dvaput. Test je u Tasku 6.
3. **Preuzimanje Caddyja ne uspije usred koraka** (novi Caddy ne prođe provjeru domena): stari Caddy mora ponovno raditi, a git ostaje bez commita o preuzimanju. Test je u Tasku 6.
4. **Usklađivanje ne uspije nakon seljenja volumena**: povratak vraća izvorni projekt iz `sourceDir` s izvornim compose datotekama i podacima iz sigurnosne kopije, a servis ostaje `unmanaged`. Test je u Tasku 7.
5. **Node s tisućama kontejnera ili s kontejnerima bez compose labela** (samostalni `docker run`): otkrivanje ne smije pasti ni vratiti nepotpun izvještaj bez upozorenja. Samostalni kontejneri se prikazuju kao „nije compose, ne može se preuzeti automatski“. Test je u Tasku 2.

---

### Task 1: Model preuzetog servisa i više nodeova

**Files:**
- Modify: `controller/src/main/java/net/slavus/spaas/repo/ServiceSpec.java` (novo polje `Adoption adoption`)
- Modify: `controller/src/main/java/net/slavus/spaas/change/{ChangeChecks,ChangeService,ClusterState}.java`, `controller/src/main/java/net/slavus/spaas/caddy/CaddyfileRenderer.java`
- Test: `controller/src/test/java/net/slavus/spaas/repo/RepoYamlTest.java`, `controller/src/test/java/net/slavus/spaas/change/ChangeServiceTest.java`, `controller/src/test/java/net/slavus/spaas/caddy/CaddyfileRendererTest.java`

**Interfaces:**
- Produces:
  - `record Adoption(State state, String sourceDir, String project, List<String> composeFiles, List<String> originalPorts)`
    - `enum State { UNMANAGED, CONVERTING, MANAGED }`, u YAML-u lowercase
    - `composeFiles` su imena datoteka relativno na `sourceDir`, redom kao u `-f`
    - `originalPorts` su `ports` zapisi prije usklađivanja, a koriste se za povratak
  - `ServiceSpec.isManaged()` vraća true ako je `adoption == null` ili `adoption.state()==MANAGED`
  - `RepoPaths.adoptedFile(String svc, String fileName)` vraća `services/<svc>/source/<fileName>`. Tu se čuvaju doslovne kopije svih izvornih compose datoteka preuzetog servisa. `services/<svc>/compose.yml` za `unmanaged` servis ne postoji.
  - `RepoPaths.adoptedEnvAge(String svc)` vraća `services/<svc>/source/.env.age`
- Ponašanje:
  - `ChangeService.save` za servis koji nije managed baca `ValidationException` s kodom `SERVICE_UNMANAGED` („Servis je preuzet i nije usklađen. Najprije ga uskladi.“)
  - `ChangeChecks.preCheck` dopušta node koji nije edge samo za servise koji nisu managed. Za managed servis na takvom nodeu vraća kod `NODE_NOT_EDGE` („Usklađeni servisi u ovoj verziji rade samo na edge nodeu.“), sve do plana 4.
  - `CaddyfileRenderer` preskače servise koji nisu managed
  - `ClusterState` učitava preuzete servise bez `compose.yml` i stavlja ih u `services()`

- [ ] **Step 1: Testovi:**
  - `RepoYamlTest.readsAdoptionBlock()`: YAML s `adoption: {state: unmanaged, sourceDir: /apps/demo, project: demo, composeFiles: [compose.yml, compose.override.yml], originalPorts: ["8080:80"]}` daje ispravan record, a write ga vraća lowercase
  - `ChangeServiceTest.saveRejectsUnmanagedService()`
  - `ChangeServiceTest.managedServiceOnNonEdgeNodeRejected()`
  - `CaddyfileRendererTest.skipsUnmanagedServices()`
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml test -Dtest='RepoYamlTest,ChangeServiceTest,CaddyfileRendererTest'`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni isti test i zatim cijeli `test`. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): model preuzetog servisa`.

### Task 2: Otkrivanje noda (samo čitanje)

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/{NodeDiscovery,DiscoveryReport,ComposeProjectInfo,ContainerInfo,ProxyInfo,Risk}.java`
- Test: `controller/src/test/java/net/slavus/spaas/adopt/NodeDiscoveryTest.java` (s `RecordingExecutor` i stvarnim izlazima Dockera 27 i 29 kao fixtureima u `src/test/resources/discovery/`), `controller/src/test/java/net/slavus/spaas/adopt/NodeDiscoveryIT.java` (dind kontejner iz `src/test/docker/node` s pripremljenim projektom)

**Interfaces:**
- Produces:
  - `NodeDiscovery.discover(NodeExecutor ex) -> DiscoveryReport`. Izvodi **samo** naredbe s ovog popisa, a svaka može pasti bez rušenja cijelog otkrivanja (greška ide u `DiscoveryReport.warnings`):
    - `cat /etc/os-release`
    - `docker version --format '{{json .}}'`
    - `docker compose ls --all --format json`
    - `docker ps -a --no-trunc --format '{{json .}}'`
    - `docker inspect <id...>` u serijama po 50
    - `docker volume ls --format '{{json .}}'`
    - `df -B1 --output=target,avail,size /`
    - `sshd -T 2>/dev/null | grep -Ei '^(passwordauthentication|permitrootlogin|port) '`
    - `cat ~/.ssh/authorized_keys 2>/dev/null | wc -l`
    - vatrozid: `ufw status 2>/dev/null; firewall-cmd --state 2>/dev/null; nft list ruleset 2>/dev/null | head -c 20000`
  - `record DiscoveryReport(String os, String dockerVersion, List<ComposeProjectInfo> projects, List<ContainerInfo> standalone, List<String> volumes, List<ProxyInfo> proxies, Map<String,String> sshd, int authorizedKeys, long diskFreeBytes, String firewall, List<Risk> risks, List<String> warnings)`
  - `record ComposeProjectInfo(String name, String workingDir, List<String> configFiles, List<ContainerInfo> containers)`
    - `configFiles` dolazi iz labele `com.docker.compose.project.config_files`, apsolutne putanje
  - `record ContainerInfo(String id, String name, String service, String image, String state, List<String> ports, List<String> mounts, List<String> networks)`
    - `ports` u obliku `"0.0.0.0:8080->80/tcp"`
    - `mounts` u obliku `"volume:<ime>:<odredište>"` ili `"bind:<izvor>:<odredište>"`
  - `record ProxyInfo(String container, String project, String image, String configHostPath, List<String> networks)`
    - Kontejner se prepoznaje kao proxy ako mu image odgovara `caddy*`, `traefik*`, `nginx*` ili `*nginx-proxy*`.
    - Za caddy, `configHostPath` je izvor bind mounta čije je odredište `/etc/caddy/Caddyfile` ili `/etc/caddy`. Inače je null.
  - `record Risk(String level /*info|warn|danger*/, String message)` na hrvatskom. Najmanje sljedeći rizici:
    - `danger`: „Port X je objavljen na svim adresama.“
    - `warn`: „Prijava lozinkom je uključena.“
    - `warn`: „Vatrozid nije aktivan.“
    - `info`: „N samostalnih kontejnera nije u compose projektu i ne mogu se preuzeti automatski.“
    - `warn`: „Manje od 10% slobodnog diska.“

- [ ] **Step 1: Testovi** `NodeDiscoveryTest`:
  - `parsesComposeProjectsWithMultipleConfigFiles()`
  - `standaloneContainersListedSeparately()`
  - `detectsCaddyProxyAndConfigPath()`
  - `oneFailingCommandBecomesWarningNotFailure()`
  - `inspectIsBatchedBy50()`: 120 kontejnera daju tri `docker inspect` poziva
  - `risksPublishedPortAndPasswordAuth()`
  - `onlyWhitelistedCommandsRun()`: svaka zabilježena naredba počinje jednim od prefiksa s popisa
- [ ] **Step 2: Test** `NodeDiscoveryIT`:
  - dind node; u njemu se prije testa podigne `/apps/demo` (compose s `-f compose.yml -f compose.override.yml`, `traefik/whoami`, port `8080:80`, imenovani volumen) i samostalni `docker run -d --name solo alpine sleep 1d`
  - očekuje se jedan projekt `demo` s dvije `configFiles`, `solo` u `standalone` i rizik za port 8080
- [ ] **Step 3:** Pokreni `-Dtest=NodeDiscoveryTest` i `verify -DskipITs=false -Dit.test=NodeDiscoveryIT`. Očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni isto. Očekivano: PASS.
- [ ] **Step 6:** Commit: `feat(adopt): otkrivanje noda bez promjena`.

### Task 3: Dodavanje noda

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/NodeService.java`, `controller/src/main/java/net/slavus/spaas/api/NodeResource.java`
- Test: `controller/src/test/java/net/slavus/spaas/api/NodeResourceTest.java`

**Interfaces:**
- Consumes:
  - `SshNodeExecutor.probeHostKey(address, port)` (plan 1)
  - `CommitPush`, `RepoLock`, `ClusterState`
  - `NodeDiscovery` (Task 2)
- Produces:
  - `POST /api/nodes/probe {address, port}` vraća `{fingerprint}`; greška veze daje 502 `{error}`
  - `POST /api/nodes {name, address, port, user, hostKey, basePath, labels}`:
    - commita `nodes/<name>.yml` porukom `nodeovi: dodan <name>`
    - prije commita se jednom spaja s danim `hostKey` i provjerava da `docker version` radi; inače 422 `{error}` bez commita
    - ime se validira istim pravilom kao servis
    - `basePath` je obavezan (npr. `/apps`)
  - `GET /api/nodes` vraća `[{name, address, edge, basePath, services}]`
  - `GET /api/nodes/{name}/discovery` vraća `DiscoveryReport` kao JSON (svaki poziv ponovno otkriva)
  - Audit: „node dodan“.

- [ ] **Step 1: Testovi** `NodeResourceTest`:
  - `probeReturnsFingerprint()`: `NodeExecutors` je mock, a probe ide kroz injektirani `HostKeyProber` (novi mali interfejs radi testiranja)
  - `addNodeCommitsYml()`
  - `addNodeRejectsWhenDockerMissing()`
  - `invalidNodeName422()`
  - `discoveryReturnsReport()`
  - `unauthenticated401()`
- [ ] **Step 2:** Pokreni `-Dtest=NodeResourceTest`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni isti test. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): dodavanje noda i API za otkrivanje`.

### Task 4: Uvoz compose projekta bez promjena

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/AdoptService.java` (metoda `importProject`), `controller/src/main/java/net/slavus/spaas/api/AdoptResource.java`
- Test: `controller/src/test/java/net/slavus/spaas/adopt/AdoptImportTest.java`

**Interfaces:**
- Consumes: `NodeDiscovery`, `CommitPush`, `RepoLock`, `Recipients`, `AgeCrypto`, `EnvFile`
- Produces:
  - `AdoptService.importProject(String node, String project, String serviceName, String user) -> String commit`. Koraci:
    1. Ponovno otkrivanje projekta na nodeu. Ako ga nema, `ValidationException` s kodom `PROJECT_NOT_FOUND`.
    2. `serviceName` je zadano ime projekta, prevedeno na pravilo imena (mala slova, `_` postaje `-`). Validira se i mora biti slobodno (inače `SERVICE_EXISTS`).
    3. Čita sve `configFiles` doslovno i, ako postoji, `<workingDir>/.env`.
    4. `.env` se parsira tolerantno (Task 9, `EnvFile.parseLenient`) i šifrira u `adoptedEnvAge`. Ključevi koji se ne mogu prenijeti idu u `notes`.
    5. Commit `services/<svc>/app.yml` (`adoption.state: unmanaged`, `sourceDir`, `project`, `composeFiles` kao imena relativno na `sourceDir`, `node`, bez domene) i `services/<svc>/source/<ime>` za svaku datoteku.
    6. Poruka commita: `<svc>: preuzet s <node> (nije usklađen)`.
  - Izvorna compose datoteka izvan `workingDir` (apsolutna putanja na drugom mjestu) daje `ValidationException` s kodom `COMPOSE_OUTSIDE_PROJECT`.
  - `POST /api/adopt/import {node, project, service}` vraća `{commit, notes}`.

- [ ] **Step 1: Testovi** `AdoptImportTest`:
  - `importsAllComposeFilesVerbatimAndEnvEncrypted()`: dvije `-f` datoteke ostaju bajt po bajt iste, a `.env` je samo kao `.age`
  - `serviceNameDerivedAndValidated()`: `My_App` daje `my-app`
  - `existingServiceRejected()`
  - `lenientEnvKeepsExportLines()`: `export A=1` daje ključ `A`
  - `nodeIsNotModified()`: `RecordingExecutor` nema `write` ni naredbu koja mijenja stanje
- [ ] **Step 2:** Pokreni test. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): uvoz postojećeg compose projekta u git`.

### Task 5: Poslovi, logovi i akcije za preuzete servise

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/jobs/{JobService,Job,JobStep}.java`, `controller/src/main/java/net/slavus/spaas/api/JobResource.java`, `controller/src/main/java/net/slavus/spaas/deploy/ServiceActions.java`
- Modify: `controller/src/main/java/net/slavus/spaas/drift/{DriftDetector,DriftService}.java`, `controller/src/main/java/net/slavus/spaas/sync/RepoWatcher.java`, `controller/src/main/java/net/slavus/spaas/api/ServiceResource.java`
- Test: `controller/src/test/java/net/slavus/spaas/jobs/JobServiceTest.java`, `controller/src/test/java/net/slavus/spaas/deploy/ServiceActionsTest.java`, `controller/src/test/java/net/slavus/spaas/drift/DriftDetectorTest.java`

**Interfaces:**
- Produces:
  - `JobService.start(String title, String user, Consumer<Job> work) -> String jobId`. Posao se izvodi u jednoj virtualnoj niti.
  - `Job` ima:
    - `step(String name)` koji vraća `JobStep` s metodama `ok(String detail)` i `fail(String error)`
    - `log(String line)`
    - status `running|ok|failed|rolled-back`
  - Poslovi se čuvaju u memoriji (zadnjih 100) i bilježe se u audit.
  - `GET /api/jobs/{id}` vraća `{id, title, status, steps:[{name,status,detail}], log, startedAt, finishedAt}`
  - `ServiceActions` za oba tipa servisa:
    - `restart(svc)`, `stop(svc)`, `start(svc)`
    - `logs(svc, int tail)` vraća `String`; tail 1–2000, zadano 200
    - managed servis koristi `ComposeCmd`. Preuzeti koristi `docker compose --project-directory <sourceDir> -p <project> -f <f1> -f <f2> ...` (svi argumenti su escapeani).
  - API:
    - `POST /api/services/{name}/actions/{restart|stop|start}` vraća 200 `{ok, output}` i audit
    - `GET /api/services/{name}/logs?tail=200` vraća `{text}`
  - `DriftDetector` za preuzeti servis uspoređuje `sourceDir/<svaka composeFile>` s `services/<svc>/source/<ime>` i `sourceDir/.env` s dešifriranim `source/.env.age`. Diff za `.env` sadrži samo ključeve, kao i dosad.
  - `DriftService.overwrite` za preuzeti servis vraća izvorne datoteke iz gita u `sourceDir` i radi `up -d` s izvornim argumentima.
  - `DriftService.accept` za preuzeti servis commita datoteke s noda bez validacije pravila (pravila za `unmanaged` ne vrijede).
  - `RepoWatcher`: promjena preuzetog servisa u gitu znači samo drift. Watcher ga **ne** primjenjuje i ne mijenja `sourceDir`.

- [ ] **Step 1: Testovi**:
  - `JobServiceTest.stepsAndStatusRecorded()`
  - `JobServiceTest.failingWorkMarksFailed()`
  - `ServiceActionsTest.adoptedRestartUsesOriginalProjectAndAllFiles()`: naredba sadrži `-p demo` i oba `-f` redom
  - `ServiceActionsTest.logsTailClamped()`
  - `DriftDetectorTest.adoptedServiceComparesSourceFiles()`
  - `RepoWatcher` test `adoptedChangeIsNotApplied()`
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni testove. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): poslovi, logovi i akcije za preuzete servise`.

### Task 6: Preuzimanje postojećeg Caddyja

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/CaddyTakeover.java`
- Modify: `controller/src/main/java/net/slavus/spaas/repo/ClusterConfig.java` (polje `CaddyState caddy`), `controller/src/main/java/net/slavus/spaas/api/AdoptResource.java`
- Test: `controller/src/test/java/net/slavus/spaas/adopt/CaddyTakeoverTest.java`

**Interfaces:**
- Produces:
  - `record CaddyState(boolean takenOver, String oldProject, String oldContainer, List<String> extraNetworks)` u `cluster.yml` pod ključem `caddy`
  - `CaddyTakeover.plan(DiscoveryReport r) -> TakeoverPlan`
    - `record TakeoverPlan(ProxyInfo old, byte[] oldCaddyfile, String oldGlobalBlock, String oldSites, List<String> domains, List<String> networks)`
    - stari Caddyfile se čita s edge noda preko `configHostPath`
    - globalni blok (prvi `{ ... }` na vrhu) se odvaja od ostatka
    - `domains` su sve adrese stranica, bez wildcarda i bez `:port`
  - `CaddyTakeover.run(TakeoverPlan p, String user, Job job)`. Koraci su `JobStep`ovi redom:
    1. kopija starog Caddyfilea u `/etc/spaas/adopt-backup/<vrijeme>/Caddyfile` na nodeu
    2. priprema `caddy/Caddyfile` u radnoj kopiji, **bez commita**: generirani dio + ručni dio = `oldSites`. Opcije iz `oldGlobalBlock` koje spaas ne generira (npr. `email`, `servers`, `log`) idu kao komentar `# iz starog globalnog bloka:` uz upozorenje u logu posla. Globalni blok ne smije biti dvaput.
    3. zapis spaas Caddy compose datoteke na `<basePath>/caddy/compose.yml` s mrežama `edge` + `extraNetworks` (sve external)
    4. `docker compose -p <oldProject> stop <stari caddy servis>`
    5. `docker compose -f <base>/caddy/compose.yml up -d`, zatim `caddy validate`
    6. provjera svake domene: `curl -sk -o /dev/null -w '%{http_code}' --resolve <d>:443:127.0.0.1 https://<d>/` na nodeu. Prihvaća se svaki kod osim `000` i `5xx`. Status je zapisan u detalj koraka.
    7. tek ako sve prođe: commit `caddy/Caddyfile` i `cluster.yml` (`caddy.takenOver=true`, ostala polja) porukom `caddy: preuzet postojeći <oldProject>`
  - Povratak kod bilo kojeg neuspjeha nakon koraka 4:
    - `docker compose -f <base>/caddy/compose.yml down`, zatim `docker compose -p <oldProject> start <servis>`
    - `git.resetHard(oldHead)`
    - posao dobiva status `rolled-back`
  - `POST /api/adopt/caddy/plan {node}` vraća plan bez bajtova (domene, mreže, upozorenja).
  - `POST /api/adopt/caddy/takeover {node}` vraća `{jobId}`.

- [ ] **Step 1: Testovi** `CaddyTakeoverTest`:
  - `planSplitsGlobalBlockAndListsDomains()`: Caddyfile s globalnim blokom, snippetom `(common)`, `import common` i tri stranice (jedna `:8080`) daje dvije domene bez porta, a `oldSites` sadrži snippet
  - `successCommitsAfterAllDomainsAnswer()`
  - `domainCheckFailureRollsBackAndNoCommit()`: curl vrati `000`, pa se stari caddy ponovno pokreće, HEAD je nepromijenjen i status je `rolled-back`
  - `globalBlockNotDuplicated()`
- [ ] **Step 2:** Pokreni test. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): preuzimanje postojećeg Caddyja s povratkom`.

### Task 7: Usklađivanje preuzetog servisa

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/adopt/ConversionService.java`, `controller/src/main/java/net/slavus/spaas/adopt/ConversionPlan.java`
- Modify: `controller/src/main/java/net/slavus/spaas/compose/ComposeValidator.java` (stanje `converting` dopušta portove iz `originalPorts`), `controller/src/main/java/net/slavus/spaas/api/AdoptResource.java`
- Test: `controller/src/test/java/net/slavus/spaas/adopt/ConversionServiceTest.java`

**Interfaces:**
- Consumes:
  - `ComposeImporter.importCompose`: dobiva spojeni compose izvornih datoteka, `docker compose ... config` izlaz s noda
  - `ServiceDeployer`, `CaddyApplier`, `CaddyfileRenderer`, `CommitPush`, `JobService`, `ServiceActions`
- Produces:
  - `ConversionService.plan(String svc, String domain, String exposeContainer, Integer exposePort) -> ConversionPlan`
    - uvjeti: servis je `unmanaged` i na edge nodeu; Caddy je preuzet (`caddy.takenOver`), inače `ValidationException` s kodom `CADDY_NOT_TAKEN_OVER`
    - spojeni compose dolazi iz `docker compose --project-directory .. -p .. -f .. config` na nodeu (samo čita)
  - `record ConversionPlan(String service, byte[] newCompose, List<String> volumeMoves /*"vol:<ime> -> _data/<dir>" ili "bind:<izvor> -> _data/<dir>"*/, List<String> originalPorts, String domain, List<String> notes)`
  - `ConversionService.run(ConversionPlan p, String user, Job job)`. Koraci:
    1. sigurnosna kopija svih volumena i bind direktorija (Global Constraints) u `<basePath>/../backups/adopt/<svc>/<vrijeme>/`
    2. `docker compose <izvorni argumenti> stop`
    3. kopiranje podataka u `<basePath>/<svc>/_data/<dir>`; volumen se kopira kroz `alpine:3.20` s `cp -a`, a izvor se ne briše
    4. zapis novog compose s `originalPorts` (stanje `converting`) i commit `app.yml` (`converting`, domena, expose) te `compose.yml`
    5. `ServiceDeployer.deploy` s imenom projekta `<svc>`; ako se izvorni projekt zove drugačije, ostaje zaustavljen
    6. Caddy apply s novom rutom
    7. provjera domene curlom (kao u Tasku 6)
    8. uklanjanje portova: ponovni compose bez `ports`, `deploy`, `caddy validate` i provjera domene
    9. commit `adoption.state: managed` (`originalPorts` i `sourceDir` ostaju zapisani zbog povijesti)
  - Povratak za neuspjeh u koracima 3–8:
    - `docker compose -p <svc> down`
    - vraćanje podataka iz sigurnosne kopije u izvorna mjesta (samo ako je korak 2 prošao i izvor je promijenjen; zadano se izvor ne dira, pa povratak samo ponovno pokreće izvorni projekt)
    - `docker compose <izvorni argumenti> up -d`
    - commit koji vraća `app.yml` na `unmanaged`, s porukom `<svc>: usklađivanje vraćeno`
    - Caddy apply bez rute
    - status posla `rolled-back`
  - `POST /api/adopt/convert/plan {service, domain, exposeContainer, exposePort}` vraća `ConversionPlan` bez bajtova (compose kao tekst).
  - `POST /api/adopt/convert {..}` vraća `{jobId}`.

- [ ] **Step 1: Testovi** `ConversionServiceTest`:
  - `planUsesMergedConfigAndListsVolumeMoves()`
  - `requiresCaddyTakenOver()`
  - `successEndsManagedWithoutPorts()`: zadnji compose nema `ports`, `app.yml` je `managed`, a koraci su redom
  - `failureAfterMoveRollsBackToOriginalProject()`: provjera domene u koraku 7 vrati `000`, pa se pokreće izvorni `up -d` s izvornim `-p` i `-f`, `app.yml` je `unmanaged`, a status je `rolled-back`
  - `sourceDataNeverDeleted()`: nijedna naredba ne sadrži `rm` nad izvornim putanjama ni `docker volume rm`
- [ ] **Step 2:** Pokreni test. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test. Očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(adopt): usklađivanje preuzetog servisa s povratkom`.

### Task 8: GUI za nodeove, preuzimanje i usklađivanje

**Files:**
- Create rute:
  - `controller/src/main/webui/src/routes/nodes/+page.svelte`: popis nodeova i gumb „Dodaj node“
  - `controller/src/main/webui/src/routes/nodes/add/+page.svelte`: čarobnjak. Koraci su adresa, provjera ključa s prikazom otiska i potvrdom („Otisak odgovara?“), basePath i spremanje.
  - `controller/src/main/webui/src/routes/nodes/[name]/+page.svelte`: izvještaj otkrivanja (rizici s razinama, projekti s gumbom „Preuzmi“, samostalni kontejneri, proxy s gumbom „Preuzmi Caddy“)
  - `controller/src/main/webui/src/routes/jobs/[id]/+page.svelte`: koraci `[x] [>] [ ] [!]` i log, osvježavanje svake 2 s
- Create: `controller/src/main/webui/src/lib/ui/JobSteps.svelte`
- Modify:
  - `routes/services/[name]/+page.svelte`: preuzeti servis dobiva oznaku „preuzet, nije usklađen“, kartice Pregled, Izvorne datoteke (samo čitanje) i Logovi, gumbe Restart, Zaustavi i Pokreni te čarobnjak „Uskladi“ (domena, kontejner, port, prikaz plana, potvrda, pa prijelaz na stranicu posla)
  - `routes/+layout.svelte`: nav „Nodeovi“
  - `src/lib/api.ts`, `src/lib/i18n/hr.json`
- Test: `src/lib/ui/ui.test.ts` (JobSteps), `src/lib/adopt.test.ts`

**Interfaces:**
- Consumes: REST iz Taskova 3–7 (točni putevi su tamo).
- Ponašanje:
  - potvrda otiska je obavezna; bez nje nema spremanja
  - „Preuzmi Caddy“ i „Uskladi“ prije pokretanja prikazuju plan i traže potvrdu (`Confirm` iz plana 1)
  - logovi se prikazuju u tamnom bloku s gumbom za osvježavanje
  - `rolled-back` posao prikazuje se narančastim okvirom s porukom „Promjena je vraćena, servis radi kao prije.“

- [ ] **Step 1: Testovi**:
  - `JobSteps prikazuje stanja koraka`
  - `adopt.ts: fingerprint mora biti potvrđen prije spremanja`
  - `jobPoll staje kad posao završi`
- [ ] **Step 2:** Pokreni `npm --prefix controller/src/main/webui test`. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj prema vizualnom jeziku iz plana 1 (komponente u `src/lib/ui`).
- [ ] **Step 4:** Pokreni test, `svelte-check` i `controller/mvnw -f controller/pom.xml package -DskipTests`. Očekivano: PASS i BUILD SUCCESS.
- [ ] **Step 5:** Snimke zaslona (dev profil) za otkrivanje, dodavanje noda i stranicu posla spremi u direktorij izvještaja taska.
- [ ] **Step 6:** Commit: `feat(gui): nodeovi, preuzimanje i usklađivanje`.

### Task 9: Stavke iz plana 1 za plan 2

**Files:**
- Modify:
  - `controller/src/main/java/net/slavus/spaas/secrets/EnvFile.java` (`parseLenient`)
  - `controller/src/main/java/net/slavus/spaas/drift/DriftDetector.java`
  - `controller/src/main/java/net/slavus/spaas/sync/RepoWatcher.java`
  - `controller/src/main/java/net/slavus/spaas/change/ChangeService.java`
  - `controller/src/main/java/net/slavus/spaas/compose/{ComposeImporter,ComposeValidator}.java`
- Test: odgovarajući postojeći testovi

**Interfaces:**
- Produces:
  - `EnvFile.parseLenient(byte[]) -> LenientResult(EnvFile env, List<String> skipped)`:
    - prihvaća `export KEY=...`
    - prihvaća vrijednosti u dvostrukim navodnicima (bez escape obrade, vanjski navodnici se skidaju)
    - vrijednosti s `'` unutar dvostrukih navodnika postaju neprenosive i idu u `skipped`, s porukom koja navodi ključ
    - neispravni redovi idu u `skipped`
  - `DriftDetector.envDiff` koristi `parseLenient`. Ako parsiranje ne uspije, piše „.env nije moguće parsirati“, a diff za `compose.yml` i `app.yml` se i dalje prikazuje.
  - `RepoWatcher` pri startu označi sve servise kao pending. Ako se kontroler restarta, neprimijenjena promjena se primijeni, a ne prikazuje kao drift.
  - `ChangeService` generira Caddyfile samo iz servisa koji prolaze punu validaciju. Isto pravilo koristi watcher, pa ruta neispravnog servisa više ne treperi.
  - `DOMAIN_DUPLICATE` se pripisuje novijem servisu. Postojeći servis s tom domenom zadržava rutu.
  - `ComposeImporter`:
    - bind mount pojedinačne datoteke ostaje mount datoteke, `./_data/<c>/<ime datoteke>:<odredište>`; bilješka kaže da datoteku treba kopirati
    - za odbačene vlastite mreže i dodatne `env_file` zapise ide bilješka „uklonjeno: …“
    - izbjegava sudar s postojećim `./_data/<c>`
  - `ComposeValidator`:
    - `container_name` daje kod `CONTAINER_NAME_FORBIDDEN`
    - `deploy.replicas` > 1 daje kod `REPLICAS_FORBIDDEN`
    - top-level mreža `edge` bez `external: true` daje kod `EDGE_NOT_EXTERNAL`

- [ ] **Step 1: Testovi** (po jedan za svaku stavku iznad), u `EnvFileTest`, `DriftDetectorTest`, `RepoWatcherTest`, `ChangeServiceTest`, `ComposeImporterTest` i `ComposeValidatorTest`.
- [ ] **Step 2:** Pokreni testove. Očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni cijeli `test`. Očekivano: PASS.
- [ ] **Step 5:** Commit: `fix: stavke iz plana 1 (env, watcher, caddy rute, uvoz, validator)`.

### Task 10: End-to-end preuzimanje na pravom Dockeru

**Files:**
- Create: `controller/src/test/java/net/slavus/spaas/e2e/AdoptE2EIT.java`

**Interfaces:**
- Consumes: sve iz Taskova 1–9, `InitCommand` i image noda iz plana 1.

- [ ] **Step 1: Test** `AdoptE2EIT`. Na dind nodeu se prije testa stvori postojeće stanje slično korisnikovom: `/apps/caddy` (caddy:2.10 s Caddyfileom koji ima globalni blok i `old.test.local { tls internal; reverse_proxy demo-web-1:80 }`), `/apps/demo` (`traefik/whoami` kao servis `web`, port `8080:80`, imenovani volumen `demo_data`, zajednička mreža `proxy`) i samostalni kontejner. Koraci testa:
  1. `init --tls internal` s `--edge-port`, pa node `edge` s `basePath: /apps`
  2. otkrivanje vraća projekte `caddy` i `demo` i proxy `caddy`
  3. uvoz `demo`; na nodeu se ništa ne mijenja (hashevi datoteka su isti prije i poslije)
  4. preuzimanje Caddyja: `https://old.test.local` i dalje vraća 200 preko novog Caddyja, a stari caddy je zaustavljen
  5. usklađivanje `demo` s domenom `demo.test.local`: `https://demo.test.local` vraća 200, port 8080 više ne odgovara, a `app.yml` je `managed`
  6. drugi servis s namjerno pokvarenom provjerom (domena koja ne odgovara) daje `rolled-back`, a izvorni projekt i dalje radi
- [ ] **Step 2:** Pokreni `controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=AdoptE2EIT`. Očekivano: PASS.
- [ ] **Step 3:** Commit: `test(e2e): preuzimanje postojećeg servera`.

---

## Samoprovjera (izvršena)

- **Pokrivenost spec 13:**

  | Korak u spec 13 | Taskovi |
  |---|---|
  | Načela (potvrda, backup, povratak) | 6, 7 |
  | 1. Otkrivanje | 2, 3 |
  | 2. Uvoz | 4, 5 |
  | 3. Ojačavanje | izvan opsega, plan 4 (rizici se prikazuju u 2 i 8) |
  | 4. Usklađivanje | 7, 8 |
  | 5. Novi Caddy | 6 |
- **Stavke za plan 2 iz `-ostaci.md`:** Task 9.
- **Konzistentnost tipova:** `Adoption`, `DiscoveryReport`, `Job`/`JobStep`, `ServiceActions`, `TakeoverPlan` i `ConversionPlan` koriste se pod istim imenima u svim taskovima.
