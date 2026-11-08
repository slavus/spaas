# spaas plan 1: Temelj, implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Kontroler u kontejneru koji drži konfiguraciju klastera u gitu. Na jednom nodeu (edge) preko SSH-a podiže servise iz docker compose datoteka i izlaže ih kroz Caddy s wildcard certifikatom. Ima osnovnu detekciju drifta i GUI kostur u dogovorenom vizualnom jeziku.

**Architecture:** Quarkus aplikacija (`controller/`) s modulima po odgovornosti:
- `repo`: model i git
- `compose`: pravila i uvoz
- `caddy`: generiranje i primjena
- `node`: SSH izvršavanje
- `secrets`: age i .env
- `deploy`
- `change`: tok promjene
- `drift`
- `sync`: praćenje remotea
- `auth`
- `api`

GUI je SvelteKit (adapter-static) ugrađen preko Quinoa. Sve što se radi na nodeu je obična `docker compose` naredba preko SSH-a.

**Tech Stack:**

| Dio | Tehnologija |
|---|---|
| Osnova | Java 21, Quarkus (zadnja stabilna 3.x), native build |
| Baza | quarkus-jdbc-sqlite (Quarkiverse), Flyway |
| Git | JGit (+ `org.eclipse.jgit.ssh.apache`) |
| SSH | Apache MINA SSHD (`sshd-core`) |
| Ostalo | Jackson YAML, Jagged (age), BouncyCastle (Argon2id), java-diff-utils |
| GUI | Quinoa, SvelteKit + Vitest |
| Testovi | Testcontainers |

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`

Ovo je plan 1 od 8. Kasniji planovi:
2. preuzimanje postojećeg servera
3. backup
4. više nodeova, WireGuard i profili
5. nadogradnje i potpun drift
6. korisnici, uloge i LDAP
7. nadzor i obavijesti
8. agent, Swarm, lokalizacija i installer

Plan 1 radi s **jednim nodeom koji je ujedno edge** (`allowServicesOnEdge: true`).

## Global Constraints

- **Java i biblioteke:** Java 21. Paket je `net.slavus.spaas`. Verzije biblioteka su zadnje stabilne u trenutku izvršavanja i pinaju se u `controller/pom.xml`.
- **Ime servisa:** mora odgovarati regexu `^[a-z0-9][a-z0-9-]{1,30}$`. Drugačije ime odbija se na svakom ulazu: API, uvoz, čitanje repoa.
- **Putanje:** bazna putanja na nodeu dolazi iz `cluster.yml` (`basePath`), a zadano je `/services`. Na nodeu je `<basePath>/<servis>/{compose.yml,app.yml,.env,_data/}`.
- **Prava datoteka:** `.env` na nodeu ima prava `0600`, a `compose.yml` i `app.yml` `0644`.
- **Tajne u gitu:** nikad u čistom tekstu, uvijek kao `services/<servis>/.env.age` (age, binarno).
- **Caddy admin API:** sluša samo na `localhost:2019` unutar kontejnera. Port 2019 se nigdje ne objavljuje.
- **Caddyfile:** generirani dio je iznad linije `# --- ručno ---`; sve ispod nje prenosi se bajt po bajt.
- **Compose projekt** se zove isto kao servis (`--project-name <servis>`). Ime kontejnera je `<servis>-<kontejner>-1`.
- **Tajne u .env:** ključ je tajna ako sadrži `PASS`, `SECRET`, `KEY` ili `TOKEN` (bez obzira na velika i mala slova).
- **Autor commita:** `<korisnik> <<korisnik>@spaas.local>`.
- **GUI vizualni jezik:**

  | Token | Vrijednost |
  |---|---|
  | `--bg` | `#dde1e5` |
  | `--white` | `#fbfcfd` |
  | `--ink` | `#1b232d` |
  | `--mu` | `#66717e` |
  | `--soft` | `#c9cfd6` |
  | `--or` | `#ff5b1f` |
  | `--ok` | `#1f9d6b` |
  | `--hi` | `#e8a13a` |
  | `--scr` | `#16202b` |

  - Fontovi: JetBrains Mono za sve, Barlow Condensed za velike brojeve i naslove stranica.
  - Okviri: 2px, s legendom urezanom u rub; rasterska sjena ispod okvira i gumba.
  - Klizači samo za ono što se podešava; očitanja su trake bez ručke.
- **Tekst u GUI-ju:** hrvatski. Svi stringovi idu iz `src/lib/i18n/hr.json`, ne pišu se izravno u komponente.
- **Resursi:** kontroler ispod 150 MB RAM-a u mirovanju (native). Nema Prometheusa ni zasebne baze.
- **Lozinke:** Argon2id s parametrima memory 19456 KiB, iterations 2, parallelism 1.

## Review Focus

1. **Ime servisa s `../`, velikim slovima ili razmakom** u API-ju ili uvozu mora se odbiti s 422, prije bilo kakvog zapisa na disk ili u git. Test je u Tasku 3 i Tasku 12.
2. **Ručni dio Caddyfilea** mora preživjeti svako generiranje bajt po bajt. Ako u postojećem Caddyfileu nema oznake `# --- ručno ---`, cijeli postojeći sadržaj postaje ručni dio i ništa se ne briše. Test je u Tasku 6.
3. **Remote HEAD se pomaknuo** između učitavanja i spremanja u GUI-ju (netko je pushao). Spremanje vraća 409, lokalni commit se poništava i ništa se ne pregazi. Test je u Tasku 10.
4. **Host ključ noda se promijenio:** spajanje se odbija s jasnom greškom i ne prihvaća se novi ključ. Test je u Tasku 7.
5. **.env vrijednost s `=`, `#`, razmacima, praznim stringom ili navodnicima** mora proći put .env → .env.age → node → natrag nepromijenjena. Vrijednost s jednostrukim navodnikom (`'`) odbija se s porukom. Test je u Tasku 5.

---

### Task 0: Git repo, spike u povijest, kostur projekta

**Files:**
- Create: `.gitignore` (dodati `.superpowers/`, `.playwright-mcp/`, `controller/target/`, `node_modules/`, `controller/src/main/webui/build/`)
- Delete (nakon prvog commita): `pom.xml`, `src/`, `mvnw*`, `.mvn/`, `HELP.md`, `Caddyfile`, `compose.yaml`, `.classpath`, `.project`, `.factorypath`, `.settings/`, `.vscode/`, `target/`
- Move: `Dockerfile` → `images/caddy/Dockerfile`
- Create: `controller/` kao Quarkus Maven projekt (`net.slavus.spaas:spaas-controller`). Ekstenzije: `rest-jackson`, `jdbc-sqlite` (Quarkiverse), `flyway`, `scheduler`, `smallrye-health`, `quinoa`, `junit5`, `rest-assured`

- [ ] **Step 1:** Pokreni `git init` u korijenu projekta. Commitaj postojeće stanje kao `chore: rani Spring Boot spike (referenca)`.
- [ ] **Step 2:** Obriši datoteke spikea s popisa iznad i premjesti `Dockerfile` u `images/caddy/`. Generiraj Quarkus projekt u `controller/` (`quarkus create app` ili code.quarkus.io) s gornjim ekstenzijama.
- [ ] **Step 3:** Pokreni `./mvnw -f controller/pom.xml test`. Očekivano: BUILD SUCCESS (generirani health test prolazi).
- [ ] **Step 4:** Commit: `chore: Quarkus kostur kontrolera, spike uklonjen (spec 19)`.

### Task 1: Model repoa (cluster.yml, nodes/*.yml, app.yml)

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/repo/{ClusterConfig,NodeConfig,ServiceSpec,RepoYaml,RepoPaths,ServiceName}.java`
- Test: `controller/src/test/java/net/slavus/spaas/repo/RepoYamlTest.java`

**Interfaces:**
- Produces:
  - `record ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode, Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage, String wgSubnet, int hostPortStart)`
    - `enum TlsMode { DNS, INTERNAL }`
    - `enum Network { WIREGUARD, SWARM }`
    - Zadano: `basePath="/services"`, `tlsMode=DNS`, `network=WIREGUARD`, `wgSubnet="10.10.0.0/24"`, `hostPortStart=18000`, `defaultLanguage="hr"`.
  - `record NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp, Map<String,String> labels, List<String> profiles, Mode mode, String basePath)`
    - `enum Mode { SSH, AGENT }`
    - `hostKey` u formatu `SHA256:...`.
  - `record ServiceSpec(String name, String node, Map<String,String> labels, String domain, Expose expose, Integer hostPort, Backup backup, List<String> admins)`
    - `record Expose(String container, int port)`
    - `record Backup(String mode, String schedule, Keep keep, String verify, List<String> pre, List<String> post)`
    - `record Keep(int local, int daily, int weekly, int monthly)`
  - `RepoYaml` sa statičkim `<T> T read(byte[] yaml, Class<T> type)` i `byte[] write(Object value)`. Koristi Jackson YAML, a ključevi su camelCase kao u spec 5.
  - `RepoPaths` sa statičkim `clusterYml()`, `nodeYml(String node)`, `serviceDir(String svc)`, `composeYml(String svc)`, `appYml(String svc)`, `envAge(String svc)` i `caddyfile()`, prema strukturi iz spec 5.
  - `ServiceName.validate(String name)` baca `IllegalArgumentException` ako ime ne odgovara regexu.

- [ ] **Step 1: Test** `RepoYamlTest`:
  - `readsAppYmlFromSpec()`: parsira primjer `app.yml` iz spec 5 (nextcloud) i provjerava `expose.container()=="app"`, `backup.keep().local()==3` i `backup.pre().size()==1`.
  - `roundTripsClusterConfigWithDefaults()`: `write(read(x))` daje isti objekt, a nedostajuća polja dobivaju gornje zadane vrijednosti.
  - `rejectsInvalidServiceNames()`: `ServiceName.validate` baca za `"../etc"`, `"Nextcloud"`, `"a"` i `"ima razmak"`, a prihvaća `"n8n"` i `"uptime-kuma"`.
- [ ] **Step 2:** Pokreni `./mvnw -f controller/pom.xml test -Dtest=RepoYamlTest`. Očekivano: FAIL (klase ne postoje).
- [ ] **Step 3:** Implementiraj recorde i pomoćne klase.
- [ ] **Step 4:** Isti test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(repo): model cluster.yml, nodes, app.yml`.

### Task 2: GitStore (JGit)

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/repo/{GitStore,JGitStore,CommitInfo,SyncResult,PushRejectedException}.java`
- Test: `controller/src/test/java/net/slavus/spaas/repo/JGitStoreTest.java`

**Interfaces:**
- Produces `interface GitStore`:
  - `String head()`
  - `Optional<byte[]> read(String path)`
  - `List<String> list(String dir)`: imena izravne djece
  - `String commit(Map<String,byte[]> writes, Set<String> deletes, String message, String author)`
  - `void push() throws PushRejectedException`
  - `SyncResult fetchAndFastForward()`
  - `void resetHard(String commit)`
  - `List<CommitInfo> log(int limit, String pathPrefix /*nullable*/)`
  - `String diff(String commit)`: unified diff prema roditelju
- Produces recorde:
  - `record CommitInfo(String id, String shortId, String message, String author, Instant time, List<String> paths)`
  - `record SyncResult(String oldHead, String newHead, boolean fastForwarded, boolean diverged, List<String> changedPaths)`
- `JGitStore(Path workDir, String remoteUrl, Path sshKey /*nullable za file:// u testovima*/)`: kloniraj ako `workDir` ne postoji. SSH transport ide preko `org.eclipse.jgit.ssh.apache`.

- [ ] **Step 1: Test** `JGitStoreTest`, uz lokalni bare repo kao remote u `@TempDir`:
  - `commitWritesFilesAndAuthor()`: nakon `commit(Map.of("a/b.txt", bytes), Set.of(), "msg", "ana")` vrijedi da `read("a/b.txt")` vraća iste bajtove i da `log(1,null).get(0).author()=="ana"`.
  - `fastForwardReportsChangedPaths()`: drugi klon pusha `services/x/app.yml`; `fetchAndFastForward()` vraća `fastForwarded=true` i `changedPaths` sadrži taj put.
  - `divergedIsReportedNotForced()`: lokalni i udaljeni commit se razilaze; rezultat je `diverged=true`, a `head()` ostaje lokalni.
  - `pushRejectedWhenRemoteAhead()`: lokalni commit, remote je u međuvremenu dobio commit, pa `push()` baca `PushRejectedException`.
- [ ] **Step 2:** Pokreni test, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj `JGitStore`.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(repo): GitStore na JGitu`.

### Task 3: Pravila za compose i uvoz

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/compose/{ComposeFile,ComposeValidator,Violation,ComposeImporter,ImportResult,BackupKind}.java`
- Test: `controller/src/test/java/net/slavus/spaas/compose/{ComposeValidatorTest,ComposeImporterTest}.java`

**Interfaces:**
- Produces:
  - `ComposeFile.parse(byte[] yaml)`: radi nad `Map<String,Object>` (Jackson YAML) i čuva redoslijed ključeva. Metode: `byte[] toYaml()`, `List<String> containers()`, `String image(String c)`, `Map<String,String> labels(String c)`, `List<String> volumes(String c)`, `List<String> ports(String c)`, `List<String> networks(String c)`.
  - `enum BackupKind { POSTGRES, MARIADB, REDIS, SQLITE, FILES, NONE }`, label vrijednosti su lowercase. Uz to `static BackupKind detect(String image, boolean hasVolumes)` prema tablici iz spec 11: `postgres*` daje POSTGRES; `mariadb*` i `mysql*` daju MARIADB; `redis*` daje REDIS; ostalo daje FILES ako ima volumene, inače NONE. Usporedba ide po imenu imagea bez registryja i taga.
  - `record Violation(String code, String container, String message)`
  - `ComposeValidator.validate(ComposeFile f, ServiceSpec spec, ClusterConfig c, NodeConfig node) -> List<Violation>`. Kodovi pravila (spec 7):
    - `VOLUME_NOT_UNDER_DATA`: volumen nije bind mount pod `./_data/`
    - `PUBLIC_PORT`: bilo koji `ports:` zapis. Iznimka: izloženi kontejner u načinu WIREGUARD na nodeu koji nije edge, sa zapisom točno `"<wgIp>:<hostPort>:<port>"`.
    - `MISSING_INTERNAL_NETWORK`
    - `EDGE_ON_NON_EXPOSED`
    - `EXPOSED_NOT_ON_EDGE`: samo ako je `domain != null`
    - `MISSING_ENV_FILE`
    - `MISSING_LIMITS`
    - `MISSING_BACKUP_LABEL`
    - `MISSING_SQLITE_PATH`
    - `RESTART_POLICY`: mora biti `unless-stopped`
    - `DOMAIN_OUTSIDE_BASE`: `domain` ne završava na `.`+baseDomain
  - `ComposeImporter.importCompose(byte[] yaml, String serviceName) -> ImportResult`
    - `record ImportResult(byte[] compose, EnvFile env, String exposedContainer, Integer exposedPort, List<String> notes)`, a `EnvFile` dolazi iz Taska 5.
    - Pravila uvoza (spec 7):
      - imenovani i bind volumeni postaju `./_data/<kontejner>[-n]`
      - `ports:` se uklanja; prvi kontejner s portom postaje izloženi, a port je ciljni (container) port
      - dodaju se mreže `internal` i (za izloženi) `edge` s `edge: {external: true}`
      - dodaju se `env_file: .env`, `restart: unless-stopped`, limiti ako ih nema (`cpus: "1.0"`, `memory: 512M`) i labela `spaas.backup` preko `BackupKind.detect`
      - `environment` se seli u `EnvFile`
      - svaka izmjena dodaje jednu ljudski čitljivu rečenicu na hrvatskom u `notes`

- [ ] **Step 1: Testovi** `ComposeValidatorTest`, po jedan test za svaki kod, na minimalnom composeu koji krši samo to pravilo. Uz to:
  - `validServicePassesAllRules()`: n8n s postgresom prema pravilima iz spec 7 vraća praznu listu
  - `wireguardPortOnWgIpAllowedOnlyForExposedOnRemoteNode()`
- [ ] **Step 2: Testovi** `ComposeImporterTest`:
  - `importsPrototypeCustomCompose()`: ulaz je compose iz prototipa (`web` s `ports: ["8080:8080"]` i `./uploads`; `db` je `postgres:16.6` s imenovanim volumenom `pgdata`). Očekuje se:
    - `exposedContainer=="web"` i `exposedPort==8080`
    - `ports(web)` je prazan
    - `volumes(db)` sadrži `./_data/db:/var/lib/postgresql/data`
    - `labels(db).get("spaas.backup")=="postgres"`
    - `ComposeValidator` nad rezultatom (s `domain` pod baseDomain, na edge nodeu) vraća praznu listu
  - `movesEnvironmentToEnvFileAndMarksSecrets()`: `POSTGRES_PASSWORD` je tajna, `TZ` nije.
  - `rejectsInvalidServiceName()`: `importCompose(x, "../x")` baca `IllegalArgumentException`.
- [ ] **Step 3:** Pokreni `-Dtest='Compose*Test'`, očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni test, očekivano: PASS.
- [ ] **Step 6:** Commit: `feat(compose): pravila servisa i uvoz vlastitog composea`.

### Task 5: Tajne: EnvFile i age

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/secrets/{EnvFile,EnvEntry,AgeCrypto,JaggedAgeCrypto,AgeKeys}.java`
- Test: `controller/src/test/java/net/slavus/spaas/secrets/{EnvFileTest,AgeCryptoTest}.java`

**Interfaces:**
- Produces:
  - `record EnvEntry(String key, String value, boolean secret)`
  - `EnvFile`:
    - `static EnvFile parse(byte[] content)`
    - `byte[] serialize()`
    - `List<EnvEntry> entries()`
    - `EnvFile with(String key, String value)`
    - `EnvFile without(String key)`
    - `static boolean isSecretKey(String key)`
    - `Set<String> changedKeys(EnvFile other)`
  - Format serijalizacije:
    - vrijednost koja odgovara `^[A-Za-z0-9_./:@+-]*$` ide sirovo kao `KEY=value`
    - inače ide u jednostrukim navodnicima, `KEY='vrijednost s razmakom # i ='`
    - vrijednost koja sadrži `'` baca `IllegalArgumentException("vrijednost ne smije sadržavati jednostruki navodnik")`
    - parser prihvaća oba oblika, a komentare i prazne redove preskače
  - `interface AgeCrypto`:
    - `byte[] encrypt(byte[] plain, List<String> recipients)`
    - `byte[] decrypt(byte[] cipher, String identity)`
  - `JaggedAgeCrypto` koristi `com.exceptionfactory.jagged` (`jagged-x25519`).
  - `AgeKeys`:
    - `static KeyPair generate()`, gdje je `record KeyPair(String identity, String recipient)` u formatima `AGE-SECRET-KEY-1...` i `age1...`
    - `static String load(Path)`
    - `static void save(Path, String identity)` s pravima 0600

- [ ] **Step 1: Test** `EnvFileTest`:
  - `roundTripsTrickyValues()`: vrijednosti `"a=b"`, `"x # y"`, `"  razmak "`, `""` i `"\"dvostruki\""` prolaze `parse(serialize())` nepromijenjene
  - `rejectsSingleQuote()`
  - `secretDetection()`: `DB_PASSWORD`, `api_token`, `N8N_ENCRYPTION_KEY` i `SECRET` jesu tajne. `KEYCLOAK_HOSTNAME` je također tajna, jer sadrži KEY, a pravilo iz specifikacije primjenjuje se doslovno. `TZ` i `WEBHOOK_URL` nisu tajne.
  - `changedKeysListsOnlyKeys()`
- [ ] **Step 2: Test** `AgeCryptoTest`:
  - `encryptsForTwoRecipientsEitherCanDecrypt()`
  - `wrongIdentityFails()`
- [ ] **Step 3:** Pokreni `-Dtest='EnvFileTest,AgeCryptoTest'`, očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni test, očekivano: PASS.
- [ ] **Step 6:** Commit: `feat(secrets): .env format i age šifriranje`.

### Task 6: CaddyfileRenderer

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/caddy/{CaddyfileRenderer,Upstreams}.java`
- Test: `controller/src/test/java/net/slavus/spaas/caddy/CaddyfileRendererTest.java`

**Interfaces:**
- Produces:
  - `Upstreams.of(ServiceSpec s, ClusterConfig c, NodeConfig node) -> String`:
    - edge node ili SWARM: `<servis>-<expose.container>-1:<expose.port>`
    - WIREGUARD i node nije edge: `<node.wgIp>:<s.hostPort>`
  - `CaddyfileRenderer.render(ClusterConfig c, List<ServiceSpec> services, Map<String,NodeConfig> nodes, byte[] existing /*nullable*/) -> byte[]`
- Izlaz je točno ovog oblika:
  - servisi su sortirani po imenu
  - samo servisi s `domain != null`
  - kad je `tlsMode=INTERNAL`, tls blok je `tls internal`
  - GUI kontrolera je ruta `spaas.<baseDomain>` na `spaas-controller-1:8080`

```
# spaas: generirano iz gita. Ne uređuj iznad linije "# --- ručno ---".
{
	email <acmeEmail>
	admin localhost:2019
	metrics {
		per_host
	}
}

*.<baseDomain> {
	tls {
		dns <dnsProvider> {env.DNS_API_TOKEN}
	}
	@spaas host spaas.<baseDomain>
	handle @spaas {
		reverse_proxy spaas-controller-1:8080
	}
	@<servis> host <domain>
	handle @<servis> {
		reverse_proxy <upstream>
	}
	handle {
		abort
	}
}

# --- ručno ---
<ručni dio>
```

- [ ] **Step 1:** Provjeri sintaksu globalne opcije `metrics { per_host }` i `tls { dns ... }` za Caddy 2.10: `npx ctx7@latest library "Caddy" "metrics per_host global option"`, a zatim `docs`. Ako je sintaksa drugačija, prilagodi predložak i zapiši izvor u komentar klase.
- [ ] **Step 2: Test** `CaddyfileRendererTest`:
  - `rendersServicesSortedWithUpstreams()`: dva servisa (jedan bez domene); izlaz sadrži `@gitea host git.apps.example.hr` i ne sadrži interni servis
  - `preservesManualSectionByteForByte()`: `existing` ima ručni dio s tabovima, CRLF retkom i unicodeom; dio iza oznake u izlazu je identičan
  - `existingWithoutMarkerBecomesManual()`: `existing` je `"stari.example.hr {\n\trespond hi\n}\n"` bez oznake; izlaz ga sadrži cijelog ispod oznake
  - `internalTlsMode()`: izlaz sadrži `tls internal` i ne sadrži `dns`
  - `wireguardRemoteUpstream()`: servis na nodeu `n2` (wgIp `10.10.0.2`, hostPort `18007`) daje `reverse_proxy 10.10.0.2:18007`
- [ ] **Step 3:** Pokreni test, očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni test, očekivano: PASS.
- [ ] **Step 6:** Commit: `feat(caddy): generiranje Caddyfilea s ručnim dijelom`.

### Task 7: NodeExecutor preko SSH-a

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/node/{NodeExecutor,ExecResult,SshNodeExecutor,HostKeyMismatchException,SshKeys}.java`
- Test: `controller/src/test/java/net/slavus/spaas/node/SshNodeExecutorIT.java` (Testcontainers, image `lscr.io/linuxserver/openssh-server`, korisnik s ključem)

**Interfaces:**
- Produces:
  - `record ExecResult(int exitCode, String stdout, String stderr) { boolean ok() { return exitCode == 0; } }`
  - `interface NodeExecutor extends AutoCloseable`:
    - `ExecResult exec(String command, Duration timeout)`
    - `ExecResult exec(String command, byte[] stdin, Duration timeout)`
    - `void write(String path, byte[] content, String mode)`: atomično, kao `cat > <path>.spaas-tmp && chmod <mode> <path>.spaas-tmp && mv <path>.spaas-tmp <path>` sa stdinom
    - `Optional<byte[]> read(String path)`
  - `SshNodeExecutor(NodeConfig node, java.security.KeyPair key)`:
    - provjerava host ključ prema `node.hostKey()` (SHA256 otisak)
    - kod neslaganja baca `HostKeyMismatchException(expected, actual)` i ne spaja se
  - `static String SshNodeExecutor.probeHostKey(String address, int port)` vraća otisak bez prijave
  - `SshKeys`:
    - `static java.security.KeyPair generateEd25519()`
    - `static void save(Path priv, KeyPair kp)` (0600)
    - `static KeyPair load(Path)`
    - `static String publicOpenSsh(KeyPair)`

- [ ] **Step 1: Test** `SshNodeExecutorIT`:
  - `execReturnsExitCodeAndStreams()`: `sh -c 'echo out; echo err >&2; exit 3'` daje exitCode 3, `out` i `err`
  - `writeIsAtomicAndSetsMode()`: nakon zapisa `stat -c %a` vraća `600`
  - `readMissingFileIsEmpty()`
  - `refusesChangedHostKey()`: `NodeConfig.hostKey="SHA256:krivi"` baca `HostKeyMismatchException`
  - `probeReturnsFingerprint()`: format `^SHA256:[A-Za-z0-9+/]{43}$`
- [ ] **Step 2:** Pokreni `./mvnw -f controller/pom.xml verify -Dit.test=SshNodeExecutorIT`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj `sshd-core` i ključeve.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(node): SSH izvršavanje s provjerom host ključa`.

### Task 8: ServiceDeployer i CaddyApplier

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/deploy/{ServiceDeployer,DeployResult,ComposeCmd}.java`, `controller/src/main/java/net/slavus/spaas/caddy/CaddyApplier.java`
- Test: `controller/src/test/java/net/slavus/spaas/deploy/{ServiceDeployerTest,CaddyApplierTest}.java` s `RecordingExecutor` (testni `NodeExecutor` koji bilježi naredbe i vraća skriptirane rezultate)

**Interfaces:**
- Consumes:
  - `NodeExecutor` (Task 7)
  - `ComposeFile`, `BackupKind` (Task 3)
  - `EnvFile` (Task 5)
- Produces:
  - `record DeployResult(boolean ok, String log, String error)`
  - `ComposeCmd.of(String base, String svc)` vraća prefiks `docker compose -f <base>/<svc>/compose.yml --project-name <svc>`
  - `ServiceDeployer.deploy(NodeExecutor ex, String basePath, ServiceSpec spec, byte[] compose, byte[] appYml, EnvFile env) -> DeployResult`. Redoslijed naredbi je fiksan:
    1. `mkdir -p` za sve `./_data/...` direktorije iz composea
    2. `write` za `compose.yml` (0644), `app.yml` (0644) i `.env` (0600)
    3. ako je servis izložen: `docker network inspect edge >/dev/null 2>&1 || docker network create edge`
    4. `<ComposeCmd> pull`
    5. ako postoje kontejneri s labelom `postgres|mariadb|redis`: `<ComposeCmd> up -d <ti kontejneri>`, pa čekanje
    6. `<ComposeCmd> up -d --remove-orphans`
    7. čekanje
  - Čekanje: svakih 2 s `<ComposeCmd> ps --format json`, dok svi kontejneri nisu `running` i (ako imaju healthcheck) `healthy`. Timeout je 120 s.
  - Kod greške prekida s `ok=false` i stderr u `error`.
  - `CaddyApplier.apply(NodeExecutor edge, String basePath, byte[] caddyfile) -> DeployResult`:
    1. `write <base>/caddy/conf/Caddyfile.new`
    2. `docker compose -f <base>/caddy/compose.yml exec -T caddy caddy validate --config /etc/caddy/Caddyfile.new --adapter caddyfile`
    3. ako validacija ne prođe: `rm` za `.new` i `ok=false` s izlazom validacije. Stari Caddyfile ostaje.
    4. inače `mv Caddyfile.new Caddyfile`, pa `... exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile`

- [ ] **Step 1: Testovi**:
  - `deployRunsCommandsInOrder()`: servis s postgresom; snimljeni niz naredbi odgovara gornjem redoslijedu
  - `stopsOnPullFailure()`: pull vrati exit 1, pa `ok=false` i nema `up`
  - `envWrittenWith0600()`
  - `caddyInvalidConfigKeepsOld()`: validate vrati exit 1, pa nema `mv` ni `reload` i `ok=false`
- [ ] **Step 2:** Pokreni `-Dtest='ServiceDeployerTest,CaddyApplierTest'`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(deploy): primjena servisa i Caddyfilea na nodeu`.

### Task 9: SQLite, lokalni admin, sesije, audit

**Files:**
- Create: `controller/src/main/resources/db/migration/V1__init.sql`, `controller/src/main/java/net/slavus/spaas/auth/{PasswordHasher,UserStore,SessionStore,AuthResource,SessionFilter,Audit}.java`
- Modify: `controller/src/main/resources/application.properties` (`quarkus.datasource.db-kind=sqlite`, `quarkus.datasource.jdbc.url=jdbc:sqlite:${spaas.state-dir:/data/state}/spaas.db`, `quarkus.flyway.migrate-at-start=true`)
- Test: `controller/src/test/java/net/slavus/spaas/auth/{PasswordHasherTest,AuthResourceTest}.java`

**Interfaces:**
- Tablice:
  - `users(username TEXT PK, password_hash TEXT NOT NULL, created_at TEXT NOT NULL)`
  - `sessions(token TEXT PK, username TEXT NOT NULL, expires_at TEXT NOT NULL)`
  - `audit(id INTEGER PK AUTOINCREMENT, ts TEXT, username TEXT, action TEXT, object TEXT)`
  - `drift(service TEXT, node TEXT, detected_at TEXT, diff TEXT, PRIMARY KEY(service,node))`
- Produces:
  - `PasswordHasher.hash(char[]) -> String` u PHC formatu `$argon2id$v=19$m=19456,t=2,p=1$...` (BouncyCastle) i `PasswordHasher.verify(char[], String) -> boolean`
  - `Audit.record(String user, String action, String object)`
  - API:
    - `POST /api/auth/login {username,password}`: 204 i cookie `spaas_session` (HttpOnly, Secure, SameSite=Strict, 12 h); inače 401
    - `POST /api/auth/logout`: 204
    - `GET /api/auth/me`: `{username}`
  - `SessionFilter` vraća 401 za sve `/api/*` osim `/api/auth/login` i `/q/health*` kad nema valjane sesije.
  - Pri prvom pokretanju, ako je `users` prazna i postoji `SPAAS_ADMIN_PASSWORD`, stvara se korisnik `admin`. U planu 1 svaki prijavljeni korisnik je admin, a uloge dolaze u planu 6.

- [ ] **Step 1: Testovi**:
  - `hashHasPhcPrefixAndVerifies()`
  - `wrongPasswordFails()`
  - `loginSetsCookieAndMeWorks()`: RestAssured, uz `SPAAS_ADMIN_PASSWORD=test-lozinka-123` u testnom profilu
  - `apiWithoutSessionIs401()`
- [ ] **Step 2:** Pokreni `-Dtest='PasswordHasherTest,AuthResourceTest'`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(auth): lokalni admin, sesije, audit u SQLiteu`.

### Task 10: ChangeService, tok promjene

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/change/{ChangeService,ChangeRequest,ChangeResult,ConflictException,ValidationException,ClusterState,NodeExecutors}.java`
- Test: `controller/src/test/java/net/slavus/spaas/change/ChangeServiceTest.java` (pravi `JGitStore` s bare remoteom u temp direktoriju i `RecordingExecutor`)

**Interfaces:**
- Consumes:
  - `GitStore`, `RepoYaml`, `RepoPaths` (1–2)
  - `ComposeValidator` (3)
  - `EnvFile`, `AgeCrypto` (5)
  - `CaddyfileRenderer` (6)
  - `ServiceDeployer`, `CaddyApplier` (8)
  - `Audit` (9)
- Produces:
  - `interface NodeExecutors { NodeExecutor forNode(String node); }`: produkcijski stvara `SshNodeExecutor` iz `nodes/<n>.yml` i ključa `/data/keys/id_ed25519`
  - `ClusterState.load(GitStore) -> ClusterState` sa sljedećim:
    - `ClusterConfig cluster()`
    - `Map<String,NodeConfig> nodes()`
    - `Map<String,ServiceSpec> services()`
    - `byte[] compose(String svc)`
    - `EnvFile env(String svc, AgeCrypto, String identity)`
  - `record ChangeRequest(String service, byte[] compose, ServiceSpec spec, List<EnvEntry> env /*value==null za tajnu znači: bez promjene*/, String message, boolean apply, String expectedHead, String author)`
  - `record ChangeResult(String commit, boolean applied, String applyError)`
  - `ChangeService.save(ChangeRequest r) -> ChangeResult`. Koraci:
    1. `ServiceName.validate`, pa `fetchAndFastForward`
    2. ako `head()!=expectedHead`, baca `ConflictException(currentHead)`
    3. spajanje env-a sa starim (`null` tajne zadržavaju staru vrijednost)
    4. `ComposeValidator`; ako ima kršenja, baca `ValidationException(List<Violation>)` bez commita
    5. zapis `compose.yml`, `app.yml`, `.env.age` (primatelji iz `cluster/recipients.txt`, jedan po retku) i novog `caddy/Caddyfile` (`CaddyfileRenderer` s postojećim kao `existing`)
    6. `commit`, pa `push`; ako push bude odbijen, radi se `resetHard(staroHead)` i baca `ConflictException`
    7. ako je `apply`: `ServiceDeployer.deploy`, pa `CaddyApplier.apply` na edgeu; greška primjene ne poništava commit nego vraća `applied=false` i `applyError`
    8. `Audit.record(author,"servis spremljen",service)`
  - `ChangeService.deleteServiceNotSupportedInPlan1`: brisanje servisa nije dio plana 1, pa se ne implementira.

- [ ] **Step 1: Testovi**:
  - `savesCommitsPushesAndApplies()`: remote sadrži novi commit s `services/n8n/compose.yml` i `.env.age` (ne sadrži `.env`); recorder ima `up -d` i `caddy reload`
  - `conflictWhenRemoteMovedAndNothingOverwritten()`: drugi klon pusha nakon što je klijent pročitao `expectedHead`; očekuje se `ConflictException`, a remote HEAD je i dalje commit drugog klona
  - `validationFailureMakesNoCommit()`
  - `nullSecretKeepsOldValue()`: dešifrirani `.env.age` iz novog commita sadrži staru vrijednost `POSTGRES_PASSWORD`
  - `applyFailureKeepsCommitAndReportsError()`: pull vrati exit 1, pa `applied=false` i `applyError` sadrži stderr; commit postoji
  - `rejectsPathTraversalName()`: ime `"../x"` baca `IllegalArgumentException`; ništa nije zapisano ni u radnu kopiju ni na node
- [ ] **Step 2:** Pokreni `-Dtest=ChangeServiceTest`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(change): commit, push i primjena promjene servisa`.

### Task 11: Drift i praćenje remotea

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/drift/{DriftDetector,Drift,DriftService}.java`, `controller/src/main/java/net/slavus/spaas/sync/RepoWatcher.java`
- Test: `controller/src/test/java/net/slavus/spaas/drift/DriftDetectorTest.java`, `controller/src/test/java/net/slavus/spaas/sync/RepoWatcherTest.java`

**Interfaces:**
- Consumes: `ClusterState`, `ChangeService`, `NodeExecutors`, `ServiceDeployer`, `CaddyApplier`, `AgeCrypto`
- Produces:
  - `record Drift(String service, String node, Instant detectedAt, String diff)`. `diff` je unified diff za `compose.yml` i `app.yml` (java-diff-utils), a za `.env` samo popis promijenjenih ključeva u obliku `~ KLJUČ`.
  - `DriftDetector.check(ClusterState s, NodeExecutors ex, AgeCrypto age, String identity) -> List<Drift>`:
    - za svaki servis jedan `exec` naredbom `sha256sum <base>/<svc>/compose.yml <base>/<svc>/app.yml <base>/<svc>/.env`
    - usporedba s SHA-256 očekivanih bajtova
    - samo za razlike se čitaju datoteke radi diffa
  - `DriftService`:
    - zakazano svakih 5 min (`@Scheduled(every="5m")`), sprema u tablicu `drift`
    - `accept(String svc, String user)`: datoteke s noda postaju commit `"<svc>: prihvaćena ručna izmjena s <node>"`, a `.env` se ponovno šifrira
    - `overwrite(String svc, String user)`: `ServiceDeployer.deploy` iz gita
    - obje akcije brišu red iz tablice i bilježe audit
  - `RepoWatcher`:
    - zakazano svakih 60 s, radi `fetchAndFastForward`
    - za `changedPaths` pod `services/<svc>/` primjenjuje taj servis
    - ako se promijenilo `caddy/Caddyfile` ili bilo koji `app.yml`, primjenjuje Caddy
    - kad je `diverged=true`, ne primjenjuje ništa i postavlja `RepoWatcher.lastError()` na `"lokalna i udaljena grana su se razišle"`

- [ ] **Step 1: Testovi**:
  - `noDriftWhenHashesMatch()`
  - `driftShowsUnifiedDiffAndEnvKeysOnly()`: na nodeu je `memory: 6144M` i nova tajna; diff sadrži `+` redak s memorijom i `~ PHP_SECRET`, a ne sadrži vrijednost
  - `acceptCreatesCommit()`
  - `overwriteRedeploys()`
  - `watcherAppliesOnlyChangedServices()`
  - `watcherDoesNothingWhenDiverged()`
- [ ] **Step 2:** Pokreni `-Dtest='DriftDetectorTest,RepoWatcherTest'`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(drift): detekcija drifta i praćenje remotea`.

### Task 12: REST API

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/api/{ServiceResource,HistoryResource,DriftResource,ImportResource,dto/*.java,ErrorMapper}.java`
- Test: `controller/src/test/java/net/slavus/spaas/api/ServiceResourceTest.java` (QuarkusTest; `@InjectMock` za `NodeExecutors` vraća `RecordingExecutor`; git remote je bare repo u temp direktoriju, koji se konfigurira kroz testni profil `spaas.repo-url`)

**Interfaces (točni putevi i oblici):**
- `GET /api/head` vraća `{head}`.
- `GET /api/services` vraća `[{name,node,domain,state,containers:[{name,image,backup}]}]`. `state` je jedno od `ok|drift|apply-failed`.
- `GET /api/services/{name}` vraća `{spec, compose, env:[{key,value,secret}], head}`. Za tajne je `value` uvijek `null`, jer prikaz tajni dolazi u planu 6.
- `PUT /api/services/{name}` prima `{spec, compose, env, message, apply, expectedHead}`:
  - 200 `{commit,applied,applyError}`
  - 409 `{currentHead}`
  - 422 `{violations:[{code,container,message}]}`
  - 422 `{error}` za neispravno ime
- `POST /api/import` prima `{name, compose}` i vraća 200 `{compose, env, exposedContainer, exposedPort, notes}` (bez commita).
- `GET /api/history?limit=50&service=` vraća `[{id,shortId,message,author,time,paths}]`.
- `GET /api/history/{id}` vraća `{diff}`.
- `GET /api/drift` vraća `[{service,node,detectedAt,diff}]`.
- `POST /api/drift/{service}/accept` i `POST /api/drift/{service}/overwrite` vraćaju 200 `{commit?}`.
- `ErrorMapper` mapira `ConflictException` na 409, a `ValidationException` i `IllegalArgumentException` na 422.

- [ ] **Step 1: Testovi**:
  - `putThenGetRoundTrip()`
  - `secretsNeverReturned()`: odgovor GET-a ne sadrži stvarnu vrijednost lozinke nigdje u tijelu
  - `staleHeadIs409()`
  - `invalidNameIs422()`: `PUT /api/services/..%2Fx` i `PUT /api/services/Nextcloud` daju 422
  - `importPreviewDoesNotCommit()`: head je isti prije i poslije
- [ ] **Step 2:** Pokreni `-Dtest=ServiceResourceTest`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj.
- [ ] **Step 4:** Pokreni test, očekivano: PASS.
- [ ] **Step 5:** Commit: `feat(api): REST za servise, povijest, drift, uvoz`.

### Task 13: GUI kostur (SvelteKit, Quinoa)

**Files:**
- Create: `controller/src/main/webui/` (SvelteKit, `@sveltejs/adapter-static` s `fallback: 'index.html'`, TypeScript, Vitest + `@testing-library/svelte`)
- Create komponente u `src/lib/ui/`:
  - `Panel.svelte`: fieldset i legenda, s opcionalnim `sub` tekstom i `foot` slotom
  - `Btn.svelte`: varijante `default|primary|dark|danger` i rasterska sjena
  - `Meter.svelte`: samo za čitanje, bez role slider; iznad 75% dobiva narančasti uzorak
  - `Slider.svelte`: `input type=range`, oznaka iznad ručke i crtice
  - `Tabs.svelte`
  - `Code.svelte`: tamni blok s naslovom
  - `Led.svelte`
  - `Chip.svelte`
- Create: `src/lib/styles/tokens.css`, `src/lib/i18n/hr.json`, `src/lib/i18n/t.ts` (`t(key: string): string`)
- Create rute:
  - `src/routes/+layout.svelte`: zaglavlje s logom `spaas/<ime klastera>`, navigacija (Pregled, Servisi, Povijest), stanje gita (`main @ <shortId>`) i gumb „Novi servis“
  - `src/routes/login/+page.svelte`
  - `src/routes/+page.svelte`: Pregled; okviri „treba pažnju“ (drift i neuspjela primjena), servisi i povijest
  - `src/routes/services/[name]/+page.svelte`: kartice Pregled, Compose, .env
  - `src/routes/history/+page.svelte`: popis i diff; za drift akcije „Prihvati u git“ i „Pregazi“
  - `src/routes/new/+page.svelte`: korak 1 je lijepljenje composea i pregled uvoza (`POST /api/import`); korak 2 su ime i poddomena; korak 3 je `PUT` s porukom commita
- Modify: `application.properties`: `quarkus.quinoa.ui-dir=src/main/webui`, `quarkus.quinoa.build-dir=build`, `quarkus.quinoa.enable-spa-routing=true`, `quarkus.quinoa.package-manager-install=true`
- Test: `src/lib/ui/ui.test.ts`

**Interfaces:**
- Consumes: REST API iz Taska 12 (točni putevi i oblici navedeni su tamo).
- Ponašanje koje se mora vidjeti:
  - 409 pri spremanju prikazuje poruku iz `hr.json` (`greska.konflikt`: „Netko je u međuvremenu promijenio konfiguraciju. Osvježi i ponovi.“) i ne gubi uneseni tekst
  - 422 prikazuje popis kršenja uz ime kontejnera
  - `applyError` se prikazuje kao `note` okvir s izlazom naredbe
  - tajne u .env kartici prikazane su kao `••••••••`; prazno polje znači bez promjene

- [ ] **Step 1: Testovi** `ui.test.ts`:
  - `Meter nema ručku ni role slider`: renderiranje `Meter value=80` daje element bez `role="slider"` i bez `input`, a ima klasu `hot`
  - `Slider je input range s oznakom`
  - `Panel prikazuje legendu`
  - `t vraća hrvatski tekst i ključ kad prijevoda nema`
- [ ] **Step 2:** Pokreni `npm --prefix controller/src/main/webui run test`, očekivano: FAIL.
- [ ] **Step 3:** Implementiraj tokene, komponente i stranice. Izgled prati `prototip-v2.html` (vidi spec, uvod): okviri, sjene, tipografija, raspored.
- [ ] **Step 4:** Pokreni isti test, očekivano: PASS. Zatim `./mvnw -f controller/pom.xml package -DskipTests`, očekivano: BUILD SUCCESS s ugrađenim GUI-jem.
- [ ] **Step 5:** Ručna provjera: `./mvnw -f controller/pom.xml quarkus:dev`, prijava, spremanje servisa (sa stubom za SSH iz dev profila) i prikaz povijesti. Snimi screenshot u PR.
- [ ] **Step 6:** Commit: `feat(gui): kostur GUI-ja u vizualnom jeziku iz prototipa`.

### Task 14: Imageovi, init i deploy na edge

**Files:**
- Create: `controller/src/main/java/net/slavus/spaas/init/InitCommand.java` (Quarkus `@QuarkusMain`; ako je prvi argument `init`, pokreće se init, inače server)
- Create: `controller/src/main/docker/Dockerfile.native` (baza `quay.io/quarkus/quarkus-micro-image:2.0`, korisnik 1001, volumeni `/data/state` i `/data/keys`)
- Modify: `images/caddy/Dockerfile` (xcaddy s DNS pluginom za Hetzner)
- Create: `deploy/edge/spaas/compose.yml`, `deploy/edge/caddy/compose.yml`, `deploy/README.md`
- Test: `controller/src/test/java/net/slavus/spaas/init/InitCommandTest.java`

**Interfaces:**
- `spaas init --base-domain <d> --acme-email <e> --dns-provider <p> --repo <url> --edge-address <host> [--tls internal]`:
  1. generira `/data/keys/age.key` i `/data/keys/id_ed25519` (0600)
  2. dohvaća host ključ edge noda (`probeHostKey`)
  3. u repo zapisuje `cluster.yml` (s `allowServicesOnEdge: true`, `edgeNode: edge`), `nodes/edge.yml`, `cluster/recipients.txt` (javni age ključ) i početni `caddy/Caddyfile`
  4. commita kao `spaas: init klastera` i pusha
  5. ispisuje javni SSH ključ i upute (dodati ga u `authorized_keys` noda i kao deploy key s pravom pisanja)
  6. ako repo već sadrži `cluster.yml`, prekida s porukom i ništa ne mijenja
- `deploy/edge/caddy/compose.yml`:
  - image `spaas/caddy`
  - portovi `80:80`, `443:443`, `443:443/udp`
  - **bez 2019**
  - volumeni `./conf:/etc/caddy`, `./_data/data:/data`, `./_data/config:/config`
  - `env_file: .env` s `DNS_API_TOKEN`
  - mreža `edge` (external)
- `deploy/edge/spaas/compose.yml`:
  - image `spaas/controller`
  - volumeni `./_data/state:/data/state`, `./_data/keys:/data/keys`
  - mreža `edge`
  - `extra_hosts: ["host.docker.internal:host-gateway"]`, jer kontroler SSH-om ulazi na vlastiti host
  - `deploy.resources.limits.memory: 256M`
  - `restart: unless-stopped`

- [ ] **Step 1:** Provjeri koji je Caddy DNS plugin za Hetzner ispravan u trenutku izvršavanja (Hetzner seli DNS u Cloud API): `npx ctx7@latest library "caddy-dns hetzner" "Caddy DNS provider module for Hetzner"` ili GitHub `caddy-dns`. Upiši modul u `images/caddy/Dockerfile` i izvor u komentar.
- [ ] **Step 2: Test** `InitCommandTest`:
  - `initWritesClusterAndKeys()`: bare remote i `@TempDir` za `/data`; datoteke postoje, `age.key` ima prava 600, a `cluster.yml` ima `basePath: /services`
  - `initRefusesExistingCluster()`
- [ ] **Step 3:** Pokreni `-Dtest=InitCommandTest`, očekivano: FAIL.
- [ ] **Step 4:** Implementiraj.
- [ ] **Step 5:** Pokreni test, očekivano: PASS.
- [ ] **Step 6:** Pokreni `./mvnw -f controller/pom.xml package -Dnative -Dquarkus.native.container-build=true` i `docker build -f controller/src/main/docker/Dockerfile.native -t spaas/controller controller`. Očekivano: image je izgrađen.
- [ ] **Step 7:** Pokreni `docker run --rm -m 256m -p 8080:8080 -e SPAAS_ADMIN_PASSWORD=x spaas/controller`. Na drugom terminalu, nakon 10 s, `docker stats --no-stream` pokazuje manje od 150 MiB, a `curl -s localhost:8080/q/health/live` vraća `"status":"UP"`.
- [ ] **Step 8:** Pokreni `docker build -t spaas/caddy images/caddy`, a zatim `docker run --rm spaas/caddy caddy list-modules | grep dns.providers`. Očekivano: modul iz Stepa 1 je na popisu.
- [ ] **Step 9:** Commit: `feat: init klastera, imageovi kontrolera i Caddyja, deploy za edge`.

### Task 15: End-to-end na pravom Dockeru

**Files:**
- Create: `controller/src/test/docker/node/Dockerfile` (`docker:27-dind` + `openssh-server`, root s ključem iz testa)
- Create: `controller/src/test/java/net/slavus/spaas/e2e/SingleNodeE2EIT.java`

**Interfaces:**
- Consumes: `InitCommand`, `ChangeService`, `SshNodeExecutor`, `CaddyApplier`, `DriftService` (Taskovi 7–14)

- [ ] **Step 1: Test** `SingleNodeE2EIT`, s privilegiranim kontejnerom iz `src/test/docker/node`. Koraci testa:
  1. `init --tls internal` s bare remoteom
  2. na nodeu se podigne `deploy/edge/caddy` (image `caddy:2.10`, jer je u testu dovoljan `tls internal`)
  3. `ChangeService.save` za servis `whoami` (`traefik/whoami`, port 80, domena `who.test.local`, `baseDomain=test.local`)
  4. iz noda: `curl -sk --resolve who.test.local:443:127.0.0.1 https://who.test.local` vraća 200 i sadrži `Hostname:`
  5. ručno na nodeu `sed -i 's/512M/640M/' /services/whoami/compose.yml`; `DriftDetector.check` vraća jedan drift; `overwrite` vraća `512M`
  6. ručni dio Caddyfilea dodan na nodeu i u gitu (`respond /ping "pong"` pod `ping.test.local`) preživi novo spremanje servisa
- [ ] **Step 2:** Pokreni `./mvnw -f controller/pom.xml verify -Dit.test=SingleNodeE2EIT`. Očekivano: PASS (traje nekoliko minuta).
- [ ] **Step 3:** Commit: `test(e2e): servis na jednom nodeu kroz Caddy, drift i ručni dio`.

---

## Samoprovjera (izvršena)

- **Pokrivenost specifikacije za opseg plana 1:**

  | Spec | Taskovi |
  |---|---|
  | 4 (kontejneri, kontroler na edgeu) | 14 |
  | 5 (repo) | 1, 2, 14 |
  | 6 (node, putanje) | 1, 8 |
  | 7 (pravila, uvoz, instalacija bez backupa i SELinuxa) | 3, 8 |
  | 9 (Caddy) | 6, 8, 14 |
  | 10 (tok i drift) | 10, 11 |
  | 14 (tajne: age, .env.age, nodeovi bez ključa) | 5, 10 |
  | 17 (vizualni jezik, hr) | 13 |
  | 19 (spike) | 0 |

  Ostali odjeljci pripadaju planovima 2 do 8.
- **Namjerno odgođeno:**
  - TOTP, uloge i LDAP: plan 6
  - SELinux oznake i priprema noda: plan 4
  - prvi backup pri instalaciji: plan 3
  - prikaz tajni: plan 6
- **Konzistentnost tipova:** `NodeExecutor`, `ExecResult`, `ServiceSpec`, `EnvFile`/`EnvEntry`, `ChangeRequest`/`ChangeResult` i `DeployResult` koriste se pod istim imenima u svim taskovima.
