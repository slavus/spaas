# spaas plan 7: Korisnici, uloge, LDAP, audit, tajne — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Prava, uloge i opsezi iz `cluster/rbac.yml` provjeravaju se na svakom endpointu. Prijava radi lokalno (argon2id i TOTP) i preko LDAP-a, a račun `breakglass` radi i kad LDAP ne radi. Audit log je samo za dodavanje i ima pregled. GUI se prilagođava pravima i ima „Prikaži kao“ i „Moji servisi“. Uz to idu Postavke → Korisnici, Uloge, LDAP, Audit i Tajne, kartica Pristup, timovi, „prikaži tajnu“, SSH ključevi admina i operatera na nodeovima, recovery ključevi i rotacija ključa klastera. Održavanje restica više ne stavlja administratorske vjerodajnice backupa na edge node.

**Architecture:**
- Novi paket `rbac`: model (prava, uloge, opsezi, dodjele), `cluster/rbac.yml` i izračun efektivnih prava. Provjera je u JAX-RS filteru `AuthorizationFilter`. On čita anotaciju `@Requires` metode resursa i odbija svaki endpoint bez anotacije (fail-closed). Provjere po poljima i filtriranje popisa idu kroz `@RequestScoped` bean `Access`.
- Paket `auth` dobiva `LoginService` (lokalni račun, LDAP, TOTP u dva koraka s kratkotrajnom kartom), `Totp` (RFC 6238 nad JDK `Mac`, bez biblioteke), `Principal` u sesiji i `breakglass`. LDAP je u paketu `ldap`: klijent UnboundID LDAP SDK, sinkronizacija i provjere veze.
- Tajne: `AgeIdentity` zamjenjuje razbacane `AgeKeys.load(...)` (trenutni ključ i umirovljeni ključevi samo za čitanje povijesti). `ReencryptService` ponovno šifrira sve `*.age` u jednom commitu pod `RepoLock`.
- Održavanje restica (`ResticMaintenance`) za S3 i rest cilj izvodi se u procesu kontrolera (restic binary u imageu kontrolera, tajne samo u okolini procesa). SFTP ostaje na edgeu s ključem backupa edge noda, kao i dosad, bez administratorskih vjerodajnica.

**Tech Stack:** kao u planovima 1–6 (Java 25, Quarkus, SvelteKit sa Svelte 5, JGit, SQLite/Flyway, Apache MINA SSHD, BouncyCastle Argon2, jagged age). Nove ovisnosti:
- `com.unboundid:unboundid-ldapsdk`, zadnja 7.x iz Maven Centrala, zakucana točna verzija. To je čista Java bez JNDI-ja i refleksije, pa radi u native imageu. Context7 je nema u indeksu. Quarkus `elytron-security-ldap` (provjereno u Context7) konfigurira se statičkim svojstvima, a ovdje se LDAP postavke mijenjaju u GUI-ju, pa ne odgovara.
- npm `qrcode-generator` (MIT, bez ovisnosti) za QR kod pri upisu TOTP-a, zakucana točna verzija.
- `restic` (statički binary iz GitHub releasea, zakucana verzija i sha256) u `src/main/docker/Dockerfile.native`.

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`:
- §14: tajne, recovery ključevi, rotacija, GUI za `.env`
- §15: korisnici, uloge, prava, LDAP, audit
- §17: Postavke (Tajne, Korisnici, Uloge i prava, LDAP, Audit log), Prijava, kartica Pristup
- §5: `cluster/rbac.yml`, `secrets/ldap.age`
- §13: SSH ključevi admina i operatera

**Ulaz:**
- `docs/superpowers/plans/2026-11-11-spaas-plan-5-9-roadmap.md`, odjeljak „Plan 7“, stavke 1–14 (mockup #4 #6 #9 #21 #23 #32 #40 #42 #48 #54 #57 #60 #99 #107 #108 #111–#115)
- mockup `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`:
  - `PERMS`, `ROLES`, `assignments`, `scopeOk`, `can`, `deny`: model prava i napomena „Nemaš pravo“
  - `vLogin`: prijava
  - `toggleMenu`, `switchUser`, `hdr`: „Prikaži kao“ i banner
  - `svcAccess`: kartica Pristup
  - `SETT`, `setUsers`, `userModal`, `setRoles`, `setLdap`, `setAudit`, `setSecrets`: Postavke
  - `vHome`: „Moji servisi“
- odgođene stavke koje ovaj plan preuzima:
  - plan 1, Task 9: neograničeno korisničko ime u auditu kod neuspjele prijave i lozinka bez gornje granice (Task 3)
  - plan 3: RBAC na backupu i vraćanju (Task 4)
  - plan 4: samo admin za profile, primjenu profila, SSH ključeve klastera i `fail2ban/unban`; SSRF kod `POST /api/backup/target/probe` (Task 4)
  - plan 5: RBAC na katalogu, ručnom Caddyfileu, rutama i webhooku; „prikaži tajnu“ uz pravo; timovi (Taskovi 4, 10 i 11). Napomena „openldap je samo na internoj mreži, kontroler mu mora moći pristupiti“ (Task 7).
  - plan 6: RBAC na nadogradnjama, registryjima, premještanju, driftu, čuvanim direktorijima i vjerodajnicama čitača (Task 4). Iz ledgera: „ResticMaintenance (forget/prune) piše `backup-admin.age` u privremeni direktorij na edge nodeu“ (Task 15).

**Putanje:** Java izvori su relativni na `controller/src/main/java/net/slavus/spaas/`, Java testovi na `controller/src/test/java/net/slavus/spaas/`, GUI na `controller/src/main/webui/src/`, migracije na `controller/src/main/resources/db/migration/`. Zadnja migracija u trenutku pisanja je `V23__drift_blocked.sql`. Ovaj plan uzima `V24`–`V28`. Ako je plan 6 u međuvremenu zauzeo neki broj, svaki task uzima sljedeći slobodni.

**Naredbe:**
- Java unit: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Klasa> -DargLine=-Xmx1g`
- E2E: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Klasa> -DargLine=-Xmx1g`
- GUI: `npm --prefix controller/src/main/webui test -- <datoteka>` i `npm --prefix controller/src/main/webui run check`

## Postupak (odluka korisnika)

Lakši postupak, izvršavanje kroz subagente: implementacija s testovima (TDD, zabilježen RED) za svaki zadatak.
- **Zaseban review (rizični zadaci):**
  - 3: prijava, TOTP, breakglass
  - 4: provjera prava na svakom endpointu
  - 7: LDAP i sinkronizacija
  - 12: SSH ključevi na nodeovima
  - 14: recovery ključevi i rotacija ključa klastera
  - 15: vjerodajnice održavanja
- **Grupni review, jedan krug ispravaka:** skupina A = 1, 2, 5; skupina B = 6, 11, 13; skupina C = 8, 9, 10 (GUI).
- **E2E (16)** je zadnji zadatak, a nakon njega ide završni review u tri dijela: (a) prijava, LDAP i prava, (b) tajne, ključevi i održavanje, (c) GUI.

Redoslijed: 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10 → 11 → 12 → 13 → 14 → 15 → 16. Task 15 ne ovisi ni o čemu iz ovog plana i može ići bilo kad nakon Taska 4. GUI zadaci (8–10) idu nakon svog backenda.

## Global Constraints

- **Ograničenja iz planova 1–6 vrijede i dalje:** Java 25; TDD sa zabilježenim RED; Edit/Write umjesto heredoca i skripti za izmjene datoteka.
- **Nema tajni u gitu u čistom tekstu.** LDAP bind lozinka je u `secrets/ldap.age` (`.env` oblik `BIND_PASSWORD=`). `cluster/rbac.yml` nema lozinki. TOTP tajne i hashevi lozinki su samo u bazi kontrolera. TOTP tajna je šifrirana AES-256-GCM ključem `<keys-dir>/totp.key` (0600, nije u gitu). Tajne se nikad ne logiraju, ne pišu u poruku posla ni u audit i ne vraćaju u API-ju. Jedina iznimka je `POST …/env/reveal` uz pravo `svc.secrets` (Task 11).
- **Admin vjerodajnice backupa nikad na nodeovima**, ni na edgeu kao nodeu. Kontrolerov proces ih smije držati u memoriji i u okolini svog podprocesa, ali nikad u datoteci, argv-u, tablici ni logu (Task 15).
- **Strogi host ključevi, bez TOFU.** Raspoređivanje SSH ključeva korisnika ide kroz postojeće `NodeExecutors` s provjerom host ključa iz `nodes/<n>.yml`.
- **Caddy admin API** sluša samo na localhostu. Interni LDAP servis (Task 7) objavljuje se samo na wg IP-u noda ili na mreži `edge`, nikad na javnom sučelju ni kao Caddy ruta.
- **Nikad ne srušiti servise koji rade na preuzetim serverima.** Raspoređivanje ključeva ne dira node bez bloka spaas u `authorized_keys` (kao `ClusterKeys` danas). Rotacija ključa klastera ne dira nodeove, jer oni dobivaju samo dešifrirane tajne.
- **Brave:** redoslijed NodeOps → RepoLock. Pod RepoLockom se nikad ne čeka na NodeOps. Ponovno šifriranje i commit idu pod jednim `RepoLock.run`, a mrežni pozivi (LDAP, SSH) uvijek izvan RepoLocka.
- **Svaka promjena iz GUI-ja je git commit.** Uloge, dodjele, LDAP postavke i mapiranja su u `cluster/rbac.yml` (izvor `Spaas-Source: gui`, a za poslove `job`). Korisnici, lozinke, TOTP, sesije, LDAP predmemorija i audit su u SQLiteu.
- **Breakglass uvijek radi.** Lokalni račun `breakglass` ima ugrađenu ulogu Admin klastera na cijelom klasteru. Ta uloga nije u `rbac.yml`, ne može se oduzeti i ne ovisi o LDAP-u ni o ispravnosti `rbac.yml`. Kad je `rbac.yml` neispravan, svi ostali dobivaju 403 `RBAC_INVALID`, a breakglass radi.
- **Svaki endpoint se provjerava na poslužitelju.** Skrivanje u GUI-ju je samo za udobnost. Metoda resursa bez `@Requires`, `@AnyUser` ili `@Public` odbija se s 403, a test pokrivenosti (Task 4) puca ako je takva metoda dodana.
- **Audit log je samo za dodavanje.** SQLite okidači odbijaju `UPDATE` i `DELETE` nad `audit`, a redovi su povezani lancem sažetaka (`hash`, `prev_hash`). Nema API-ja za brisanje.
- **Prava (točni identifikatori iz mockupa):** `svc.view`, `svc.logs`, `svc.control`, `svc.deploy`, `svc.upgrade`, `svc.env`, `svc.secrets`, `svc.backup`, `svc.restore`, `svc.create`, `svc.delete`, `svc.access`, `node.view`, `node.manage`, `cluster.settings`, `users.manage`, `audit.view`. `node.*`, `cluster.*`, `users.*` i `audit.*` vrijede samo s opsegom cijeli klaster.
- **Ugrađene uloge (iz mockupa):**
  - `admin` (Admin klastera): sva prava, zaključana
  - `operator` (Operater): sva prava osim `users.manage`, `cluster.settings` i `svc.access`
  - `owner` (Vlasnik servisa): `svc.view`, `svc.logs`, `svc.control`, `svc.deploy`, `svc.upgrade`, `svc.env`, `svc.secrets`, `svc.backup`, `svc.restore`, `svc.delete`, `svc.access`
  - `dev` (Developer): `svc.view`, `svc.logs`, `svc.control`, `svc.deploy`, `svc.upgrade`, `svc.env`, `svc.backup`
  - `viewer` (Čitač): `svc.view`, `svc.logs`, `node.view`
- **Testovi pod ograničenjem memorije:** `MAVEN_OPTS=-Xmx768m`, `-DargLine=-Xmx1g`. Bez Dockera i Mavena izvan navedenih naredbi.
- **E2E** koristi dind nodeove kao `e2e/ServiceLifecycleE2EIT.java` i `e2e/UpgradeMoveE2EIT.java` (`QuarkusTestResourceLifecycleManager`, `src/test/docker/node/Dockerfile.wg`). Uz njih ide kontejner `vegardit/openldap:2.6.10` (isti image kao ugrađeni predložak) u testnoj mreži.
- **Tekst za korisnika** ide samo u `src/lib/i18n/hr.json`. Ostali jezici dolaze u planu 9. Poruke grešaka s kontrolera su na hrvatskom.
- **Postojeći testovi i dev način:** `spaas.auth.totp-required` je zadano `true`, a `%test` i `%dev` ga postavljaju na `false`. Tako postojeći testovi i E2E-ovi i dalje rade s prijavom `admin` i lozinkom. Profil E2E-a ovog plana ga uključuje.

## Review Focus

1. **Curenje tajne mimo `svc.secrets`.** Korisnik s `svc.env` bez `svc.secrets` sprema `.env` u kojem tajni skida oznaku `secret` (vrijednost `null` znači „zadrži staro“). Ista opasnost je prebacivanje u tekstni način i natrag te komentar koji citira vrijednost. Vrijednost tada ne smije postati vidljiva. Očekuje se 403 `SECRET_FLAG_NEEDS_SECRETS`. Test `clearingSecretFlagNeedsSecretsPerm` je u Tasku 4, a `revealForbiddenInViewAs` u Tasku 11.
2. **Neispravan `rbac.yml` ili `rbac.yml` bez admina** (ručni push, sukob spajanja). Nitko osim breakglassa ne smije dobiti prava, a breakglass mora proći. Pažnja „rbac.yml nije ispravan: …“ vidi se nakon prijave breakglassom. Testovi `invalidRbacYmlOnlyBreakglassWorks` i `rbacWithoutAdminsBreakglassStillAdmin` su u Tasku 1, a `invalidRbacReturns403ForOthers` u Tasku 4.
3. **LDAP spor, nedostupan ili vraća prazan rezultat.** Prijava ne smije visjeti (veza 5 s, operacija 10 s), a breakglass radi. Sinkronizacija koja dobije 0 korisnika ili grešku ne onemogućuje nikoga i ne uklanja SSH ključeve. Ostaje zadnje poznato stanje, uz pažnju `ldap-sync-failed`. Testovi `syncWithEmptyResultDisablesNobody` i `ldapTimeoutDoesNotBlockLocalLogin` su u Tasku 7.
4. **Rotacija ključa klastera prekinuta usred posla** (pad kontrolera nakon commita, a prije zamjene ključa; push odbijen). Kontroler ne smije ostati bez ključa koji dešifrira HEAD, a umirovljeni ključ i dalje čita povijest gita. Testovi `crashAfterCommitBeforeSwapRecoversOnStartup`, `pushRejectedKeepsOldKey` i `rollbackAfterRotationReencryptsEnv` su u Tasku 14.
5. **Povećanje vlastitih prava kroz dodjelu ili oznaku tima.** Vlasnik servisa dodjeljuje ulogu s pravima koja sam nema ili mijenja `tim` servisa da bi ga obuhvatio opseg s više prava. „Prikaži kao“ ne smije pisati. Testovi `grantLimitedToOwnPerms` (Task 10), `teamChangeNeedsAccessAndTargetTeam` (Task 4) i `viewAsIsReadOnly` (Task 5) pokrivaju to.

---

### Task 1: Model prava i `cluster/rbac.yml`

Čisti kod bez baze i mreže. Sve ostalo se oslanja na ova pravila.

**Files:**
- Create: `rbac/Perm.java`, `rbac/Role.java`, `rbac/Scope.java`, `rbac/RbacConfig.java`, `rbac/RbacYaml.java`, `rbac/Grants.java`, `rbac/Rbac.java`, `rbac/LdapSettings.java`
- Modify: `repo/RepoPaths.java` (`rbacYml()` = `cluster/rbac.yml`, `ldapSecret()` = `secrets/ldap.age`)
- Test: `rbac/RbacYamlTest.java`, `rbac/RbacTest.java`

**Interfaces:**
- Produces:
  - `enum Perm` s točnim identifikatorima iz Global Constraints:
    - `String id()`
    - `static Perm parse(String id)`: nepoznato daje `IllegalArgumentException`
    - `boolean clusterOnly()`
    - `String group()`: „Servisi“, „Infrastruktura“ ili „Klaster“
    - `String label()`: opis iz mockupa `PERMS`
  - `record Role(String id, String name, Set<Perm> perms, boolean builtin, boolean locked)`
    - `static List<Role> builtins()`: točno pet uloga iz Global Constraints
  - `sealed interface Scope`: `Cluster`, `Service(String name)`, `Label(String key, String value)`
    - tekstni oblik `cluster`, `service:<ime>`, `label:<ključ>=<vrijednost>`
    - `static Scope parse(String)`, `String text()`
    - `boolean covers(ServiceRef s)`
  - `record ServiceRef(String name, Map<String,String> labels)`
  - `record Assignment(String user, String role, Scope scope)`
  - `record GroupMapping(String group, String role, Scope scope)`
  - `record RbacConfig(List<Role> roles, List<Assignment> assignments, LdapSettings ldap)`
    - `roles` su sve uloge osim `admin`. Ugrađena uloga koje nema u datoteci ima zadana prava.
  - `record LdapSettings(boolean enabled, String url, boolean startTls, String bindDn, String userBase, String userFilter, String uidAttr, String mailAttr, String nameAttr, String groupBase, String memberAttr, int syncMinutes, String caCertPem, InternalLdap service, List<GroupMapping> groups)`
    - `record InternalLdap(String service, String container, int port)`
    - `syncMinutes` je 15, 60 ili 0 (samo pri prijavi)
  - `RbacYaml`: `static RbacConfig parse(byte[] yaml)` (baca `RbacInvalidException(String message)`) i `static byte[] write(RbacConfig c)` (stabilan redoslijed)
  - `Rbac`:
    - `static Grants grants(String user, Set<String> ldapGroups, RbacConfig cfg, Map<String, ServiceSpec> services)`
    - `static Grants breakglass()`
  - `Grants`:
    - `boolean can(Perm p, ServiceRef s)`, `boolean canCluster(Perm p)`, `boolean canAnyService(Perm p)`
    - `Set<Perm> on(ServiceRef s)`, `Set<Perm> cluster()`
    - `List<Grant> sources()`, gdje je `record Grant(String role, Scope scope, String origin)`, a `origin` je `izravno`, `LDAP <grupa>` ili `app.yml`
    - `boolean any()`: ima li ijednu ulogu
- **Pravila (algoritam koji testovi ne određuju sami):**
  - `cluster/rbac.yml`:
    ```yaml
    roles:
      - {id: operator, name: Operater, perms: [svc.view, …]}
      - {id: auditor, name: Revizor, perms: [audit.view, node.view]}
    assignments:
      - {user: hrvoje, role: admin, scope: cluster}
      - {user: ana, role: owner, scope: "service:outline"}
    ldap:
      enabled: true
      url: ldaps://ldap.example.hr:636
      # … ostala polja LdapSettings
      groups:
        - {group: "cn=spaas-admins,ou=groups,dc=example,dc=hr", role: admin, scope: cluster}
    ```
  - `app.yml` `admins: [ana]` tumači se kao dodjela `owner` na tom servisu, s izvorom `app.yml`. Pristup se u GUI-ju time ne uređuje (Task 10).
  - Pravo iz `clusterOnly()` vrijedi samo kroz opseg `Cluster`. Uloga koja ga ima, a dodijeljena je na servis ili oznaku, daje samo svoja `svc.*` prava.
  - Validacija:
    - `id` uloge je `[a-z][a-z0-9-]{1,31}`
    - `admin` se ne smije pojaviti u `roles`
    - nepoznato pravo ili uloga u dodjeli je greška
    - korisničko ime je `[A-Za-z0-9._-]{1,64}`
    - oznaka je `[a-z0-9-]{1,32}=[A-Za-z0-9._-]{1,64}`
    - `breakglass` se ne smije pojaviti u dodjelama
  - Datoteke nema: konfiguracija je prazna (samo ugrađene uloge). Prvo pokretanje (Task 6) zapisuje početni `rbac.yml`.

- [ ] **Step 1: Testovi:**
  - `builtinRolesMatchMockup`: točni skupovi prava za svih pet uloga; `admin` je `locked`
  - `roundTripStable`: `write(parse(x))` je jednak bajt po bajt za kanonski primjer
  - `clusterOnlyPermsNeedClusterScope`: `operator` na `service:x` nema `node.view`, a ima `svc.deploy` na `x`
  - `labelScopeMatchesTeam`: `viewer` na `label:tim=office` vidi servis s `labels: {tim: office}`, a servis s `tim: web` ne vidi
  - `appYmlAdminsAreOwners`: `admins: [ana]` daje `ana` `svc.secrets` na tom servisu, s izvorom `app.yml`
  - `ldapGroupGrants`: grupa (usporedba DN-a bez obzira na velika i mala slova i razmake oko `,`) daje ulogu s opsegom
  - `invalidRbacYmlOnlyBreakglassWorks`: neispravan YAML daje `RbacInvalidException`, a `Rbac.breakglass().canCluster(USERS_MANAGE)` je `true`
  - `rbacWithoutAdminsBreakglassStillAdmin`
  - `adminRoleCannotBeRedefined`, `unknownPermRejected`, `breakglassNotAssignable`
- [ ] **Step 2: RED:** `… test -Dtest='RbacYamlTest,RbacTest'`. Očekivano: FAIL (klase ne postoje).
- [ ] **Step 3: Implementiraj** po pravilima iznad (YAML preko postojećeg `jackson-dataformat-yaml`, kao `repo/RepoYaml`).
- [ ] **Step 4: GREEN:** ista naredba. Očekivano: PASS.
- [ ] **Step 5: Commit:** `feat(rbac): prava, uloge, opsezi i cluster/rbac.yml`.

### Task 2: Audit log samo za dodavanje, s pregledom

**Files:**
- Create: `V24__audit_append_only.sql`, `api/AuditResource.java`
- Modify: `auth/Audit.java`
- Test: `auth/AuditTest.java`, `api/AuditResourceTest.java`

**Interfaces:**
- Consumes: ništa iz ovog plana (endpoint dobiva `@Requires(AUDIT_VIEW)` u Tasku 4).
- Produces:
  - migracija:
    - `audit` dobiva stupce `ip TEXT`, `detail TEXT`, `prev_hash TEXT`, `hash TEXT` te indekse `(ts)`, `(username)` i `(action)`
    - okidači `audit_no_update` i `audit_no_delete` (`BEFORE UPDATE/DELETE ON audit BEGIN SELECT RAISE(ABORT, 'audit je samo za dodavanje'); END`)
    - postojeći redovi dobivaju lanac pri prvom pokretanju (`Audit.backfillChain()`, jednom)
  - `Audit`:
    - `void record(String user, String action, String object)` ostaje
    - `void record(String user, String action, String object, String detail, String ip)`
    - korisničko ime se reže na 64 znaka, a objekt i detalj na 512 (ostatak plana 1)
    - `null` korisnik postaje `sustav`
    - upis je `synchronized` (lanac): `hash = sha256hex(prev_hash + "\n" + ts + "\n" + username + "\n" + action + "\n" + object + "\n" + detail)`
  - `record AuditEntry(long id, String ts, String username, String action, String object, String detail, String ip)`
  - `Page<AuditEntry> query(String user, String action, String text, Long beforeId, int limit)`: silazno po `id`, `limit` najviše 200
  - `List<String> actions()`
  - `OptionalLong verifyChain()`: id prvog pokvarenog reda
  - API:
    - `GET /api/audit?user=&action=&q=&before=&limit=` vraća `{entries, next}`
    - `GET /api/audit/actions`
    - `GET /api/audit/verify` vraća `{ok, brokenAt}`

- [ ] **Step 1: Testovi:**
  - `updateAndDeleteRejected`: izravni `UPDATE` i `DELETE` u SQLiteu bacaju grešku s „samo za dodavanje“
  - `chainDetectsTamper`: uz okidač privremeno isključen u testnoj bazi (`DROP TRIGGER`), promjena `object` u srednjem redu daje `verifyChain()` = id tog reda
  - `longUsernameTruncated`: 5000 znakova postaje 64
  - `nullUserIsSystem`
  - `queryFiltersAndPages`: filter po korisniku i radnji, `before` daje sljedeću stranicu, `limit` 1000 postaje 200
  - `existingRowsBackfilled`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(audit): audit samo za dodavanje s lancem sažetaka i pregledom`.

### Task 3: Prijava — lokalni računi, TOTP, breakglass, sesije (rizično)

**Files:**
- Create:
  - `auth/Totp.java`, `auth/TotpKey.java`, `auth/LoginService.java`, `auth/LoginTickets.java`, `auth/LoginThrottle.java`, `auth/Principal.java`, `auth/Breakglass.java`, `auth/ExternalAuthenticator.java`
  - `V25__users_mfa_sessions.sql`
- Modify:
  - `auth/AuthResource.java`, `auth/SessionStore.java`, `auth/SessionFilter.java`, `auth/UserStore.java`
  - `init/InitCommand.java`: podnaredba `breakglass-reset`
  - `src/main/resources/application.properties`: `spaas.auth.totp-required`, `%test`/`%dev` `false`
- Test: `auth/TotpTest.java`, `auth/LoginServiceTest.java`, `auth/AuthResourceTest.java` (proširenje), `auth/BreakglassTest.java`, `init/BreakglassResetTest.java`

**Interfaces:**
- Consumes: `Audit` (Task 2), `Rbac`/`Grants` (Task 1; „korisnik bez uloge se ne može prijaviti“ ide kroz `ExternalAuthenticator` i `RbacService` iz Taska 6). Do Taska 6 to je lambda koja čita `rbac.yml` iz gita.
- Produces:
  - migracija:
    - `users` + `display_name`, `totp_secret BLOB` (AES-GCM: nonce i šifrat), `totp_enabled INTEGER`, `totp_last_step INTEGER`, `disabled INTEGER`, `last_login TEXT`, `password_changed_at TEXT`, `ssh_key TEXT` (ostaje prazan do Taska 12)
    - `sessions` + `created_at`, `last_seen`, `source` (`local|ldap`), `groups TEXT` (JSON), `view_as TEXT`
  - `Totp`:
    - `static String newSecret()`: 20 nasumičnih bajtova, base32 bez `=`
    - `static OptionalLong verify(String secret, String code, Instant now, long lastStep)`: HMAC-SHA1, 30 s, 6 znamenki, prozor ±1 korak. Vraća prihvaćeni korak, a korak ≤ `lastStep` se odbija (ponovna upotreba).
    - `static String uri(String issuer, String user, String secret)`: `otpauth://totp/<issuer>:<user>?secret=…&issuer=…&algorithm=SHA1&digits=6&period=30`
  - `TotpKey`: `byte[] seal(byte[] plain)`, `byte[] open(byte[] sealed)`. Ključ je `<keys-dir>/totp.key` i stvara se s 0600 ako ne postoji.
  - `record Principal(String username, String source, Set<String> groups, String viewAs)`. `SessionFilter` ga postavlja u svojstvo `spaas.principal`, uz postojeći `USER_PROPERTY`.
  - `interface ExternalAuthenticator { Optional<ExternalUser> authenticate(String username, char[] password) throws AuthUnavailableException; }`
    - `record ExternalUser(String username, String displayName, Set<String> groups)`
    - prazna CDI implementacija do Taska 7
  - `LoginService`:
    - `LoginResult login(String username, char[] password, String ip)`
    - `LoginResult totp(String ticket, String code, String ip)`
    - `LoginResult enroll(String ticket, String code, String ip)`
  - `sealed interface LoginResult`:
    - `Ok(String token)`
    - `NeedTotp(String ticket)`
    - `NeedEnroll(String ticket, String secret, String uri)`
    - `Refused(String message)`
    - `Throttled(Duration retryAfter)`
    - `Unavailable(String message)`
  - API:
    - `POST /api/auth/login {username, password}` vraća 204 s cookiejem, ili 200 `{step: "totp"|"enroll", ticket, secret?, uri?}`, ili 401 / 429 / 503
    - `POST /api/auth/totp {ticket, code}`, `POST /api/auth/totp/enroll {ticket, code}`
    - `POST /api/auth/password {old, new}`: samo lokalni računi, najmanje 12 znakova, opozove ostale sesije korisnika
- **Pravila:**
  - korisničko ime: obrezano, najviše 64 znaka, `[A-Za-z0-9._-]`; lozinka najviše 1024 znaka; inače odmah 401 s općom porukom
  - redoslijed provjere:
    1. throttle
    2. lokalni korisnik postoji: argon2id (i `DUMMY_HASH` kad ne postoji, kao danas)
    3. inače `ExternalAuthenticator`
    4. onemogućen korisnik
    5. `grants.any()`, inače poruka „Korisnik nema nijednu ulogu“
    6. TOTP kad je `spaas.auth.totp-required` ili je korisnik upisao TOTP
  - Lokalnost računa se ne otkriva prije točne lozinke (nema nabrajanja). To je namjerno odstupanje od mockupa, gdje se polje TOTP pojavljuje dok se tipka ime.
  - karta za TOTP vrijedi 5 min, samo jednom i samo za to korisničko ime, a čuva se u memoriji
  - throttle: 5 neuspjeha po paru (korisnik u malim slovima, IP) u 15 min daje 429 `Retry-After`; uspjeh briše brojač. Breakglass se time ne može zaključati s druge adrese.
  - sesija: trajanje 12 h, neaktivnost 2 h (`last_seen`, upis najviše jednom u minuti); onemogućen ili obrisan korisnik gubi sve sesije
  - **breakglass:**
    - `Breakglass.bootstrap()` (StartupEvent): stvara `breakglass` ako ne postoji. Lozinka je iz `SPAAS_BREAKGLASS_PASSWORD`, ili se generira (24 znaka) i upisuje u `<keys-dir>/breakglass-initial.txt` (0600). Datoteka se briše čim se lozinka promijeni.
    - pažnja klastera `breakglass-initial` vrijedi dok datoteka postoji
    - svaka prijava breakglassom: audit `prijava breakglass` i pažnja `breakglass-used` (warn) dok je admin ne označi pregledanom
    - `Grants` za breakglass je uvijek `Rbac.breakglass()`, bez obzira na `rbac.yml` i LDAP
  - `spaas breakglass-reset`: bez podizanja Quarkusa, izravni JDBC na bazu iz `spaas.state-dir`. Postavlja novu lozinku (ispisuje se jednom na stdout), briše TOTP i sesije breakglassa i dodaje audit `breakglass resetiran`.
  - audit: `prijava`, `prijava odbijena` (detalj: razlog bez lozinke), `prijava breakglass`, `TOTP upisan`, `odjava`, `lozinka promijenjena`

- [ ] **Step 1: Testovi:**
  - `rfc6238Vectors`: tajna `12345678901234567890` (ASCII) daje za T=59 `287082`, za T=1111111109 `081804`, a za T=1234567890 `005924` (6 znamenki iz RFC 6238 SHA1 vektora)
  - `replayRejected`: isti kod drugi put daje prazno
  - `windowPlusMinusOneStep`
  - `localLoginNeedsTotpWhenEnrolled`: lozinka OK daje `NeedTotp`, a kod daje `Ok`
  - `firstLoginEnrolls`: korisnik bez TOTP-a uz `totp-required` daje `NeedEnroll`; pogrešan kod ne upisuje TOTP
  - `wrongPasswordSameResponseForUnknownUser`: isti status i tijelo
  - `ticketSingleUseAndExpires`
  - `throttlePerUserAndIp`: 5 neuspjeha s IP-a A daje 429, a s IP-a B se `breakglass` i dalje prijavljuje
  - `userWithoutRolesRefused`
  - `disabledUserSessionsRevoked`
  - `oversizedInputRefused`: lozinka od 2000 znakova daje 401 bez argon2 računanja (mjeri se lažnim hasherom)
  - `breakglassCreatedWithInitialFile`: datoteka je 0600, a nakon `POST /api/auth/password` nestaje
  - `breakglassIgnoresInvalidRbac`
  - `breakglassResetCli`
  - `idleTimeoutExpiresSession`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`-Dtest='TotpTest,LoginServiceTest,AuthResourceTest,BreakglassTest,BreakglassResetTest'`).
- [ ] **Step 5: Commit:** `feat(auth): prijava s TOTP-om, breakglass, throttle i sesije s principalom`.

### Task 4: Provjera prava na svakom endpointu (rizično)

**Files:**
- Create: `rbac/Requires.java`, `rbac/AnyUser.java`, `rbac/Public.java`, `rbac/AuthorizationFilter.java`, `rbac/Access.java`, `rbac/RbacState.java`, `backup/ProbeGuard.java`
- Modify:
  - svi resursi u `api/`, `auth/AuthResource.java`, `sync/WebhookResource.java`: anotacije po tablici ispod
  - `api/ServiceResource.java`: provjere po poljima u `save`, `saveSettings` i `create`
  - `backup/BackupTargetService.java`: `probeSftp` kroz `ProbeGuard`
  - `api/ErrorMapper.java`: `ForbiddenException` daje 403 `{error, code, perm}`
- Test: `rbac/EndpointCoverageTest.java`, `rbac/AuthorizationFilterTest.java` (QuarkusTest s korisnicima `viewer`, `dev-x`, `owner-x`, `operator`), `api/ServiceResourceRbacTest.java`, `backup/ProbeGuardTest.java`

**Interfaces:**
- Consumes: `Grants`, `Rbac`, `RbacYaml` (Task 1); `Principal` (Task 3).
- Produces:
  - `@Requires(value = Perm[] anyOf, scope = Target.SERVICE | Target.CLUSTER | Target.ANY_SERVICE, param = "name")`
    - `SERVICE` čita path param `param` i traži pravo na tom servisu
    - `ANY_SERVICE` traži pravo na barem jednom servisu ili opsegu oznake
  - `@AnyUser`: svaki prijavljeni korisnik
  - `@Public`: bez sesije, samo login, TOTP i `POST /api/webhook/git`
  - `AuthorizationFilter` (`@Provider`, `@Priority(Priorities.AUTHORIZATION)`, `@Context ResourceInfo`):
    - metoda bez anotacije daje 403 `NO_POLICY`
    - nedostatak prava daje 403 `FORBIDDEN` s porukom „Nemaš pravo: <label>“
    - servis koji korisnik ne vidi (`svc.view`) daje 404 kao nepostojeći
    - pri neispravnom `rbac.yml` svi osim breakglassa dobivaju 403 `RBAC_INVALID`
    - u načinu „prikaži kao“ svaka metoda osim `GET` daje 403 `VIEW_AS_READ_ONLY`, osim `DELETE /api/auth/view-as` i `POST /api/auth/logout`
  - `Access` (`@RequestScoped`):
    - `Principal principal()`, `Grants grants()`
    - `void require(Perm p, String svc)`, `void requireCluster(Perm p)`
    - `boolean canView(String svc)`
    - `Grants` se računa jednom po zahtjevu
  - `RbacState` (`@ApplicationScoped`): `RbacConfig` po HEAD-u gita u predmemoriji; `Optional<String> invalid()`
  - `ProbeGuard.check(String host, int port, BackupTarget current, List<String> allow)`. Dopušteno je:
    - host i port trenutnog cilja, ili host iz `cluster.yml` `backup.probeAllow`
    - inače samo port 22 ili 23 na hostu koji se razrješava isključivo u javne adrese (ne loopback, privatne, link-local, CGNAT `100.64/10`, wg podmrežu klastera ni `host.docker.internal`)
    - inače 422 `PROBE_NOT_ALLOWED`
- **Tablica (svaka metoda dobiva točno ovo; „ostali GET“ i „ostale izmjene“ vrijede samo unutar svog resursa):**

  | Resurs | Pravo |
  |---|---|
  | `ServiceResource` | `/status`, `/head`, `GET /services` (filtrirano, Task 5): `@AnyUser`. `GET /services/{n}`, `env-history`, `containers`: `svc.view`. `logs`: `svc.logs`. `PUT /services/{n}`, `PUT …/settings`: `svc.deploy` (i polja, ispod). `POST /services/preview`, `POST /services`: `svc.create` `ANY_SERVICE`. `initial-credentials`: `svc.view` (i samo autor, kao danas). `DELETE /services/{n}`, `release`: `svc.delete`. `GET move`: `svc.deploy`. `POST move`, `resolve`, `DELETE move/attention`: `node.manage` CLUSTER. `actions/{action}`: `svc.control` |
  | `BackupResource` | `GET /services/{n}/backups`, `backup-plan`: `svc.view`. `GET /backups`, `/backups/last24h`: `@AnyUser` (filtrirano). `backups/run`, `backups/verify`: `svc.backup`. `restore/plan`, `restore`: `svc.restore`. `backup/target*` (i `probe`), `node-credentials`, `admin-credentials`, `reader-credentials`, `maintenance/*`, `backups/deleted*`: `cluster.settings` |
  | `UpgradeResource` | `GET upgrades`: `svc.view`. `refresh`, `upgrade/plan`, `upgrade`, `upgrade/attention`, `upgrade/pg-major`: `svc.upgrade`. `/registries*`: `cluster.settings` |
  | `HistoryResource` | `GET`, `GET /{id}`: `@AnyUser` (filtrirano). `rollback` (`GET` i `POST`): `svc.restore` na servisu commita (provjera u kodu kroz `Access.require`) |
  | `DriftResource` | `GET`: `@AnyUser` (filtrirano). `/{service}/accept`, `/{service}/overwrite`: `svc.deploy`. `/{kind}/{subject}/…` za `caddy` i `node`: `cluster.settings`; za `service`: `svc.deploy` na `subject` (u kodu) |
  | `NodeResource` | `GET` (popis, detalj, `discovery`, `profile`, `security`, `fail2ban*`, `os-updates`): `node.view`. `backup-credentials` (`GET`/`PUT`), `profile/apply`, `PUT profiles`, `fail2ban/unban`: `cluster.settings` (profil je root kod na svakom nodeu). Ostale izmjene: `node.manage` |
  | `ProfileResource` | `GET`: `node.view`. `check-all`: `node.manage`. `PUT`/`DELETE`: `cluster.settings` |
  | `ClusterResource` | `GET ssh-keys*`: `node.view`. `PUT`/`DELETE`: `cluster.settings` |
  | `AdoptResource` | sve: `node.manage` |
  | `AttentionResource` | `node.view` |
  | `RouteResource`, `CaddyResource` | `GET` popis ruta i peerova: `node.view`. Sve ostalo (i `GET /caddy/*`, `probe`, `caddy-image`): `cluster.settings` |
  | `TemplateResource` | `GET /templates`, `GET /templates/{id}`: `svc.create` `ANY_SERVICE`. `catalogs*`: `cluster.settings` |
  | `ImportResource`, `DnsResource` | `svc.create` ili `svc.deploy`, `ANY_SERVICE` |
  | `JobResource` | `@AnyUser` (filtrirano, Task 5) |
  | `WebhookResource` | `POST /git`: `@Public`. `secret` (`GET`/`POST`/`DELETE`): `cluster.settings` |
  | `AuthResource` | `login`, `totp*`: `@Public`. `me`, `logout`, `password`, `DELETE view-as`: `@AnyUser`. `POST view-as`: `users.manage` |
  | `AuditResource` | `audit.view` |

- **Provjere po poljima (`ServiceResource`):**
  - `save`:
    - promjena composea ili `spec` traži `svc.deploy`
    - promjena bilo koje varijable `.env` (dodavanje, brisanje, vrijednost, komentar, footer) traži `svc.env`
    - skidanje oznake `secret` s postojeće tajne traži `svc.secrets`, inače 403 `SECRET_FLAG_NEEDS_SECRETS`
  - `create`: `svc.create` mora pokrivati novi servis, tj. opseg cijeli klaster ili oznaku koju zahtjev postavlja (`labels`)
  - promjena oznake `tim` (u `save` ili `saveSettings`) traži `svc.access` na servisu i `svc.create` na novoj vrijednosti `label:tim=<nova>` (ili klaster), inače 403 `TEAM_CHANGE_FORBIDDEN`

- [ ] **Step 1: Testovi:**
  - `everyResourceMethodHasPolicy`: refleksijom preko svih klasa s `@Path` u paketu `net.slavus.spaas` (popis iz Jandex indeksa Quarkus testa ili skeniranjem classpatha) svaka metoda s `@GET/@POST/@PUT/@DELETE/@PATCH` ima točno jednu od `@Requires`, `@AnyUser` ili `@Public`. `@Public` je dopušten samo na popisu iznimaka iz tablice.
  - `viewerGets403OnEveryMutation`: parametriziran popisom svih metoda koje nisu `GET`. Viewer s opsegom `service:x` na svakoj dobiva 403 ili 404, a nikad 2xx ni 5xx.
  - `unknownServiceAndInvisibleServiceBoth404`
  - `devCannotTouchProfilesKeysUnban`: `PUT /api/profiles/x`, `PUT /api/cluster/ssh-keys/x`, `POST /api/nodes/n/fail2ban/unban` daju 403; `operator` također dobiva 403, `admin` dobiva 2xx
  - `ownerCanRestoreOwnServiceOnly`
  - `clearingSecretFlagNeedsSecretsPerm`: `dev` (ima `svc.env`, nema `svc.secrets`) šalje `{key: DB_PASS, value: null, secret: false}` i dobiva 403, a `.env.age` je nepromijenjen
  - `envChangeNeedsEnvPerm`: korisnik samo s `svc.deploy` mijenja vrijednost i dobiva 403
  - `teamChangeNeedsAccessAndTargetTeam`
  - `createChecksLabelScope`: `svc.create` na `label:tim=web` stvara s `tim: web`, a bez oznake ili s `tim: office` dobiva 403
  - `invalidRbacReturns403ForOthers`
  - `probeGuard`: `127.0.0.1:22`, `10.0.0.5:22`, `metadata 169.254.169.254:80` i javni host na portu 5432 se odbijaju; trenutni cilj i host iz `probeAllow` prolaze
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(rbac): provjera prava na svakom endpointu i po poljima`.

### Task 5: Filtrirani pregledi, `/api/auth/me` i „Prikaži kao“

**Files:**
- Modify:
  - `api/ServiceResource.java` (`GET /services`, `/status`)
  - `api/HistoryResource.java`, `api/JobResource.java`, `api/BackupResource.java` (`/backups`, `/backups/last24h`), `api/DriftResource.java` (`GET`)
  - `jobs/JobService.java`, `jobs/Job.java`: `service`
  - `auth/AuthResource.java`, `auth/SessionStore.java`
- Test: `api/FilteredViewsTest.java`, `auth/ViewAsTest.java`

**Interfaces:**
- Consumes: `Access` (Task 4), `Grants` (Task 1).
- Produces:
  - `JobService.start(String title, String user, String service, Consumer<Job> work)`. Postojeća metoda s tri argumenta ostaje (`service = null`). Pozivi koji rade nad servisom prelaze na novu (backup, vraćanje, nadogradnja, premještanje, stvaranje, brisanje).
  - `Job.service()`. Posao je vidljiv:
    - korisniku koji ga je pokrenuo
    - s `svc.view` na `service`
    - bez servisa: s `node.view` na klasteru
  - `GET /api/auth/me` vraća `{username, displayName, source, mfa, viewAs, cluster: [perm], services: {ime: [perm]}, anyService: [perm], rbacInvalid}`
  - `POST /api/auth/view-as {username}`:
    - traži `users.manage`
    - ne smije biti `breakglass` ni sam korisnik
    - ciljni korisnik mora postojati (lokalni ili poznati LDAP, s grupama iz `ldap_user`)
    - audit `prikaz kao` s objektom ciljnog korisnika
  - `DELETE /api/auth/view-as`
  - pravila filtriranja:
    - servisi: samo s `svc.view`
    - povijest: commit je vidljiv ako svaka promijenjena putanja pod `services/<s>/` ima `svc.view` na `s`; ostale putanje traže `node.view` na klasteru. Diff (`GET /{id}`) slijedi isto pravilo, uz 404.
    - drift: servisni s `svc.view`, a `caddy` i `node` s `node.view`
    - backupi i zadnjih 24 h: samo vidljivi servisi
    - `/status`: brojevi samo nad vidljivim servisima; nodeovi samo s `node.view`

- [ ] **Step 1: Testovi:**
  - `servicesFilteredByScope`: `viewer` na `label:tim=office` dobiva samo servise s tom oznakom
  - `historyHidesOtherServicesAndClusterCommits`: commit koji mijenja `services/a` i `services/b` nije vidljiv korisniku koji vidi samo `a`
  - `jobOfOtherServiceHidden`: `GET /api/jobs/{id}` tuđeg servisa daje 404
  - `meListsPermsPerService`
  - `viewAsIsReadOnly`: admin u načinu „prikaži kao“ `dev` vidi popis kao `dev`, a `PUT /api/services/x` daje 403 `VIEW_AS_READ_ONLY`; nakon `DELETE /api/auth/view-as` admin opet može pisati
  - `viewAsNeedsUsersManage`, `viewAsBreakglassRefused`, `viewAsAudited`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(rbac): filtrirani pregledi, /me s pravima i prikaži kao`.

### Task 6: `RbacService` i upravljanje korisnicima (API)

**Files:**
- Create: `rbac/RbacService.java`, `rbac/RbacChanged.java`, `rbac/RbacBootstrap.java`, `api/UserResource.java`, `api/RbacResource.java`
- Modify: `auth/UserStore.java`, `sync/RepoWatcher.java` (event pri promjeni `cluster/rbac.yml` s remotea), `rbac/RbacState.java`
- Test: `rbac/RbacServiceTest.java`, `rbac/RbacBootstrapTest.java`, `api/UserResourceTest.java`

**Interfaces:**
- Consumes: `RbacYaml`, `RbacConfig` (Task 1); `Audit` (Task 2); `Access` (Task 4); `CommitPush.run(CommitSource.GUI, …)`; `RepoLock`.
- Produces:
  - `RbacService`:
    - `RbacConfig current()`
    - `String save(RbacConfig next, String expectedHead, String author, String message)`: validacija, zatim `RepoLock.run` → `CommitPush.run(GUI, …, RepoPaths.rbacYml())`. Pomaknut HEAD daje 409 (`ConflictException`, kao `ChangeService`).
    - nakon commita CDI event `RbacChanged(String commit)`
  - `RbacBootstrap` (StartupEvent): kad `cluster/rbac.yml` ne postoji, commita početni s dodjelom `admin` na `cluster` za svakog postojećeg lokalnog korisnika osim `breakglass` (izvor `job`, poruka `rbac: početne uloge`)
  - `record UserView(String username, String displayName, String source, List<String> groups, List<Grants.Grant> grants, boolean mfa, String lastLogin, boolean disabled, boolean hasSshKey)`
  - API (`users.manage`):
    - `GET /api/users`: lokalni i poznati LDAP korisnici
    - `POST /api/users {username, displayName, password}`: lokalni korisnik, lozinka najmanje 12 znakova
    - `PUT /api/users/{u} {displayName?, password?, disabled?}`: lozinka i `disabled` opozivaju sesije
    - `DELETE /api/users/{u}`: nije dopušteno za `breakglass` ni za sebe; uklanja i izravne dodjele (commit)
    - `POST /api/users/{u}/totp/reset`
    - `PUT /api/users/{u}/assignments [{role, scope}]`: zamjenjuje izravne dodjele korisnika, jedan commit
    - `GET /api/rbac`: uloge (ugrađene i vlastite) i katalog prava `Perm` (id, grupa, opis)
    - `PUT /api/rbac/roles {roles, expectedHead}`: commit; `admin` se ignorira ako je poslan
  - audit: `korisnik stvoren|izmijenjen|obrisan|onemogućen`, `TOTP resetiran`, `dodjela uloga`, `izmjena uloga`

- [ ] **Step 1: Testovi:**
  - `bootstrapCommitsAdminsForExistingUsers`
  - `bootstrapSkipsWhenFileExists`
  - `saveCommitsWithGuiSourceAndFiresEvent`
  - `staleHeadConflict`
  - `deleteBreakglassRefused`, `deleteSelfRefused`
  - `disableRevokesSessions`
  - `assignmentsReplaceOnlyThatUser`
  - `rolesSaveCannotTouchAdmin`
  - `pushedRbacChangeFiresEvent`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(rbac): upravljanje korisnicima i ulogama kroz rbac.yml`.

### Task 7: LDAP — prijava, sinkronizacija, testovi veze, openldap u klasteru (rizično)

**Files:**
- Create:
  - `ldap/LdapClient.java`, `ldap/UnboundLdapClient.java`, `ldap/LdapEndpoint.java`, `ldap/LdapAuthenticator.java`, `ldap/LdapSync.java`, `ldap/LdapUsers.java`, `ldap/LdapUnavailableException.java`
  - `api/LdapResource.java`
  - `V26__ldap_users.sql`
- Modify:
  - `controller/pom.xml`: `com.unboundid:unboundid-ldapsdk` (točna 7.x verzija)
  - `repo/ServiceSpec.java`: polje `internal` (Boolean, null = ne)
  - `change/ChangeService.java` (`placeOnNode`)
  - `templates`: predložak `openldap` dobiva `expose: {container: ldap, port: 389}` i `internal: true`
  - `NativeReflection.java`, ako native build zatraži registraciju
- Test: `ldap/UnboundLdapClientTest.java` (ugrađeni `InMemoryDirectoryServer` iz UnboundID SDK-a, bez Dockera), `ldap/LdapSyncTest.java`, `ldap/LdapEndpointTest.java`, `change/ChangeServiceInternalTest.java`, `api/LdapResourceTest.java`

**Interfaces:**
- Consumes: `LdapSettings`, `GroupMapping` (Task 1); `ExternalAuthenticator`, `SessionStore` (Task 3); `RbacService` (Task 6); `Upstreams.of`.
- Produces:
  - `LdapClient`:
    - `Optional<LdapUser> authenticate(LdapSettings s, String bindPassword, String username, char[] password)`
    - `Optional<LdapUser> lookup(LdapSettings s, String bindPassword, String username)`
    - `List<LdapUser> lookupAll(LdapSettings s, String bindPassword, Collection<String> usernames)`
    - `List<String> testConnection(LdapSettings s, String bindPassword)`: retci kao u mockupu `setLdap`
    - mrežna greška ili timeout daje `LdapUnavailableException`
    - `record LdapUser(String dn, String username, String displayName, String mail, Set<String> groups)`
  - `LdapAuthenticator implements ExternalAuthenticator`. `LdapUnavailableException` postaje `AuthUnavailableException`, a `LoginService` vraća 503 „LDAP nije dostupan; lokalni računi (breakglass) rade“.
  - `LdapUsers`: tablica `ldap_user(username PK, dn, display_name, mail, groups TEXT, last_sync TEXT, last_login TEXT, disabled INTEGER)`
    - samo korisnici koji su se barem jednom prijavili; bez lozinki
  - `LdapSync`:
    - `@Scheduled(every = "1m", concurrentExecution = SKIP)` provjerava je li prošao `syncMinutes`
    - `SyncResult syncNow(String user)`: `{users, disabled, changed, error}`
    - CDI event `UserAccessChanged(Set<String> usernames)` za Task 12
  - `LdapEndpoint.resolve(LdapSettings s, ClusterState state)`:
    - `s.service()` postavljen: `ldap://` + `Upstreams.of(spec, cluster, node)`. Na edgeu je to `<svc>-<container>-1:389` preko mreže `edge`, inače `<wgIp>:<hostPort>`.
    - inače `s.url()`
  - API (`users.manage`):
    - `GET /api/ldap`: postavke, `hasPassword`, `lastSync`, `lastError`; bez lozinke
    - `PUT /api/ldap {settings, bindPassword?, expectedHead}`: commit `cluster/rbac.yml` i `secrets/ldap.age` u jednom commitu
    - `POST /api/ldap/test`
    - `POST /api/ldap/test-user {username}`: vraća `{dn, groups, grants}`, bez prijave korisnika
    - `POST /api/ldap/sync`
- **Pravila:**
  - URL:
    - `ldaps://` je dopušten svugdje
    - `ldap://` samo uz `startTls: true` ili za interni servis (`service`, promet ide kroz wg ili lokalnu mrežu `edge`)
    - TLS uvijek provjerava certifikat i ime hosta: CA iz `caCertPem` ili sistemski truststore; nema „vjeruj svima“
  - timeouti: spajanje 5 s, operacija 10 s
  - prijava:
    1. prazna lozinka se odbija prije binda (nema anonimnog binda)
    2. servisni bind
    3. pretraga `(&<userFilter>(<uidAttr>=<ime>))` preko `Filter.createEqualityFilter` (escape)
    4. točno jedan rezultat
    5. bind kao DN korisnika
    6. grupe: kad je zadan `groupBase`, pretraga `(<memberAttr>=<DN korisnika>)` ispod njega (DN-ovi grupa); inače atribut `memberOf` korisnika
  - sinkronizacija:
    - osvježava grupe svih korisnika iz `ldap_user`
    - korisnik kojeg više nema postaje `disabled`, uz opoziv sesija; nove grupe vrijede u postojećim sesijama (`sessions.groups`)
    - greška ili 0 pronađenih (a tablica ima aktivnih korisnika) ne mijenja ništa i daje pažnju `ldap-sync-failed`
    - u svakom slučaju pri prijavi se grupe čitaju iznova
  - `internal: true` u `app.yml`:
    - zahtijeva `expose`, a ne dopušta `domain` ni L4 na istom kontejneru
    - na ne-edge nodeu `placeOnNode` objavljuje `expose` na wg IP-u s host portom (kao `publishWithoutDomain`)
    - na edgeu kontejner ulazi u mrežu `edge` (`withEdgeNetwork`), bez host porta
    - Caddyfile ne dobiva rutu
  - audit: `LDAP postavke`, `LDAP sinkronizacija` (sažetak), `LDAP test korisnika`

- [ ] **Step 1: Testovi:**
  - `authenticatesAndReadsGroupsBySearch`
  - `authenticatesWithMemberOf`
  - `emptyPasswordRefused`
  - `usernameIsFilterEscaped`: ime `*)(uid=*` ne nalazi nikoga
  - `twoMatchesRefused`
  - `ldapTimeoutDoesNotBlockLocalLogin`: lažni server koji ne odgovara (ServerSocket bez accepta) daje LDAP prijavi 503 u ≤ 6 s, a lokalni korisnik se odmah prijavljuje
  - `plainLdapRejectedForExternalUrl`
  - `syncDisablesRemovedUserAndRevokesSessions`
  - `syncWithEmptyResultDisablesNobody`
  - `syncErrorKeepsState`
  - `groupChangeAppliesToExistingSession`
  - `testUserShowsGrants`
  - `bindPasswordEncryptedNeverReturned`
  - `internalExposePublishesOnWgOnly`: compose ima `ports: ["<wgIp>:<hostPort>:389"]`, a Caddyfile nema rutu
  - `internalOnEdgeJoinsEdgeNetwork`
  - `endpointForInternalService`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(ldap): LDAP prijava, sinkronizacija, test veze i interni openldap`.

### Task 8: GUI — prijava, prava u sučelju, „Prikaži kao“, „Moji servisi“

**Files:**
- Create: `lib/access.ts`, `lib/ui/Deny.svelte`, `lib/home/MyServices.svelte`
- Modify:
  - `lib/api.ts`: `me`, `loginTotp`, `loginEnroll`, `viewAs`, `ForbiddenError` za 403
  - `lib/session.svelte.ts`: `session.me`
  - `routes/login/+page.svelte`
  - `routes/+layout.svelte`: navigacija, izbornik korisnika, banner
  - `routes/+page.svelte`: „Moji servisi“
  - `routes/settings/+layout.svelte`: kartice po pravima
  - `lib/ServiceControls.svelte`, `lib/services/BackupNow.svelte`, `lib/services/ComposeEditor.svelte`, `lib/services/EnvEditor.svelte`, `lib/services/UpgradeTab.svelte`, `lib/services/ServiceDelete.svelte`, `lib/services/ServiceMove.svelte`, `lib/services/ServiceSettings.svelte`, `routes/services/[name]/+page.svelte`, `routes/backups/+page.svelte`, `routes/nodes/[name]/+page.svelte`
  - `lib/Topology.svelte`, `lib/HistoryCompact.svelte`
  - `package.json`: `qrcode-generator`
  - `lib/i18n/hr.json`
- Test: `lib/access.test.ts`, `routes/login/page.test.ts`, `lib/home.test.ts` (proširenje), `routes/services/[name]/page.test.ts` (proširenje)

**Interfaces:**
- Consumes: `/api/auth/me`, `/api/auth/login|totp|totp/enroll`, `/api/auth/view-as` (Taskovi 3 i 5); `/api/users` (Task 6) za popis u „prikaži kao“.
- Produces:
  - `type Me` (oblik iz Taska 5)
  - `can(me: Me, perm: string, svc?: string): boolean`, `canCluster(me, perm)`, `canAnyService(me, perm)`
- **Ponašanje (mockup):**
  - prijava:
    - korisnik i lozinka, zatim korak TOTP (6 znamenki) ili upis TOTP-a (QR iz `uri`, tajna kao tekst i polje za prvi kod)
    - podnožje „LDAP ne radi? Lokalni račun breakglass radi uvijek.“
    - 429 daje „Previše pokušaja, pokušaj za N min“; 503 daje poruku LDAP-a
  - navigacija:
    - Nodeovi i Promet samo s `node.view`
    - kartice Postavki po mockupu `SETT`: Klaster, Profili, Backup, Ključevi, Katalog, Git, Caddy, Registryji i Tajne traže `cluster.settings`; Korisnici, Uloge i LDAP traže `users.manage`; Audit traži `audit.view`
    - „Novi servis“ traži `svc.create` na bilo kojem opsegu
  - gumbi i polja:
    - start, stop i restart traže `svc.control`; „Backup sada“ `svc.backup`; vraćanje `svc.restore`; Nadogradi `svc.upgrade`; brisanje i otpuštanje `svc.delete`; premještanje `node.manage`
    - compose i Postavke bez `svc.deploy` su samo za čitanje; `.env` bez `svc.env` je samo za čitanje
    - na mjestu skrivenog okvira je `Deny`: „Nemaš pravo: <opis>. Pravo daje admin klastera ili vlasnik servisa.“
  - izbornik korisnika:
    - „prikaži kao (provjera prava)“ s korisnicima i njihovim ulogama (samo s `users.manage`)
    - banner „Gledaš kao **ana** (ldap): Vlasnik servisa na servis nextcloud, … · natrag na <ja>“
    - u tom načinu su svi gumbi za izmjenu onemogućeni
  - početna:
    - bez `node.view` na klasteru: „Moji servisi“ (kartice vidljivih servisa sa stanjem, backupom i poveznicom) umjesto topologije i najopterećenijih nodeova
    - pažnja i povijest samo iz filtriranih API-ja
  - 403 iz API-ja: poruka iz tijela u `SaveFeedback`, bez preusmjeravanja

- [ ] **Step 1: Testovi (vitest):**
  - `canRespectsScopes`
  - `clusterOnlyPermsIgnoreServiceGrants`
  - `loginTotpFlow`: lažni `fetch` vraća `{step: 'totp'}`, a zatim 204
  - `loginEnrollShowsSecret`
  - `navHidesNodesWithoutNodeView`
  - `envReadOnlyWithoutEnvPerm`
  - `denyShownInsteadOfDelete`
  - `viewAsBannerAndDisabledButtons`
  - `homeShowsMyServicesWithoutNodeView`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `npm … run check` bez grešaka.
- [ ] **Step 5: Commit:** `feat(gui): prijava s TOTP-om, sučelje prema pravima, prikaži kao i moji servisi`.

### Task 9: GUI — Postavke → Korisnici, Uloge i prava, LDAP, Audit log

**Files:**
- Create:
  - `routes/settings/users/+page.svelte`, `lib/settings/UserModal.svelte`
  - `routes/settings/roles/+page.svelte`, `routes/settings/ldap/+page.svelte`, `routes/settings/audit/+page.svelte`
  - `lib/settings/rbac.ts`
- Modify: `routes/settings/+layout.svelte`, `lib/api.ts`, `lib/i18n/hr.json`
- Test: `lib/settings/rbac.test.ts`, `routes/settings/page.test.ts`

**Interfaces:**
- Consumes: `/api/users*`, `/api/rbac*` (Task 6), `/api/ldap*` (Task 7), `/api/audit*` (Task 2), `can` (Task 8).
- Produces:
  - `scopeText(scope: string): string`: `cluster` → „cijeli klaster“, `service:x` → „servis x“, `label:tim=y` → „oznaka tim=y“
  - `matrixDiff(before, after): {role, added: string[], removed: string[]}[]`
- **Ekrani (mockup `setUsers`, `userModal`, `setRoles`, `setLdap`, `setAudit`):**
  - Korisnici:
    - tablica: korisnik i ime, izvor (chip „lokalni“ / „LDAP“), LDAP grupe, uloge (izravno i iz grupa, s porijeklom), MFA, zadnja prijava
    - redak bez uloga ima „nema, ne može se prijaviti“
    - onemogućen korisnik je proziran
    - gumb „Dodaj lokalnog korisnika“ i poveznica „sinkroniziraj LDAP sada“ (rezultat kao poruka)
    - modal:
      - lozinka („ostavi prazno za bez promjene“, najmanje 12 znakova)
      - za lokalne „resetiraj TOTP“
      - izravne dodjele: uloga i opseg (cijeli klaster, servis, oznaka `tim=` iz postojećih vrijednosti)
      - za LDAP korisnike napomena „Dodjele iz LDAP grupa uređuju se u kartici LDAP.“
  - Uloge i prava:
    - matrica pravo × uloga, grupirana po „Servisi / Infrastruktura / Klaster“
    - `admin` ima oznaku „zaključano“ i onemogućene kvačice; ugrađene uloge imaju oznaku „ugrađena“; vlastite imaju „obriši“
    - „nova uloga“ i „Spremi uloge“ (prije spremanja sažetak `matrixDiff`)
    - napomena o opsegu iz mockupa
  - LDAP:
    - polja iz `LdapSettings`; bind lozinka se upisuje, a nikad ne prikazuje
    - izbor „LDAP servis u klasteru“ (servisi s `internal: true`) ili vanjski URL
    - sinkronizacija: svakih 15 min, svakih 60 min, samo pri prijavi
    - „Testiraj vezu“ i „Testiraj korisnika“ s izlazom u tamnom okviru „rezultat testa · zadnja sinkronizacija“
    - mapiranje grupa: tablica, „dodaj mapiranje“ i „ukloni“
    - napomena o breakglassu
  - Audit:
    - filteri „svi korisnici“ i „sve radnje“ (iz `/api/audit/actions`) te tekst
    - tablica vrijeme / korisnik / radnja / objekt, „učitaj starije“ (`before`)
    - redak stanja lanca (`/api/audit/verify`): „lanac ispravan“ ili „lanac prekinut kod #N“

- [ ] **Step 1: Testovi (vitest):**
  - `scopeTextAll`
  - `matrixDiffDetectsChanges`
  - `adminColumnLocked`
  - `ldapPasswordNeverPrefilled`
  - `userWithoutRolesWarned`
  - `auditPagingUsesBefore`
- [ ] **Step 2–4:** RED, implementacija, GREEN, `check`.
- [ ] **Step 5: Commit:** `feat(gui): postavke korisnika, uloga, LDAP-a i audit loga`.

### Task 10: Kartica Pristup servisa i timovi

**Files:**
- Create: `api/AccessResource.java`, `lib/services/AccessTab.svelte`
- Modify:
  - `rbac/RbacService.java`
  - `change/ServiceSettings.java`, `change/ServiceCreation.java`: polje `team`
  - `lib/services/ServiceSettings.svelte`, `routes/new/+page.svelte` (korak Osnovno)
  - `lib/ServicesTable.svelte`, `lib/services/list.ts`: filter po timu
  - `routes/services/[name]/+page.svelte`: kartica `pristup`
  - `lib/api.ts`, `lib/i18n/hr.json`
- Test: `api/AccessResourceTest.java`, `change/ServiceSettingsTest.java` (proširenje), `lib/services/list.test.ts` (proširenje), `lib/services/access.test.ts`

**Interfaces:**
- Consumes: `RbacService.save`, `Grants.sources()` (Taskovi 1 i 6); provjera oznake tima (Task 4).
- Produces:
  - `GET /api/services/{n}/access` (`svc.view`) vraća `[{user, source, role, scope, origin}]`: svi korisnici čije dodjele pokrivaju servis (izravno, oznaka, LDAP grupa, `app.yml`)
  - `POST /api/services/{n}/access {user, role}` (`svc.access`): dodjela s opsegom `service:<n>`
    - uloge `admin` i `operator` nisu dopuštene, inače 422 `ROLE_NOT_SERVICE_SCOPED`
    - uloga ne smije imati pravo koje dodjeljivač nema na tom servisu, inače 403 `GRANT_EXCEEDS_OWN`
  - `DELETE /api/services/{n}/access {user, role}` (`svc.access`): samo izravne dodjele s opsegom tog servisa
  - `ServiceSettings.Request` i `ServiceCreation.Request` dobivaju `String team`: `null` ne mijenja, prazno uklanja `labels.tim`
  - filter popisa `?team=<v>`; stupac/oznaka tima u popisu
- **GUI (mockup `svcAccess`):**
  - tablica korisnik / izvor / uloga / opseg / dodijeljeno
  - „ukloni“ samo za izravne dodjele na servis; ostali retci imaju oznaku „iz LDAP-a“ ili „iz app.yml“
  - dodjela: izbor korisnika i uloge (bez admina i operatera)
  - bez prava se prikazuje `Deny` „dodjela pristupa“
  - napomena o tri izvora i o `cluster/rbac.yml`

- [ ] **Step 1: Testovi:**
  - `listsAllSources`
  - `grantLimitedToOwnPerms`: `dev` s dodanim `svc.access` dodjeljuje `owner` (ima `svc.secrets`) i dobiva 403
  - `adminRoleNotServiceScoped`
  - `removeOnlyDirect`
  - `teamSetAndCleared`
  - `wizardTeamLabel`
  - `listFilterByTeam` (vitest)
  - `accessTabDenyWithoutPerm` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(rbac): kartica pristup servisa i oznaka tima`.

### Task 11: `.env` — „prikaži“ tajnu uz pravo i pisanje bez prava čitanja

**Files:**
- Modify: `api/ServiceResource.java`, `lib/services/EnvEditor.svelte`, `lib/services/env.ts`, `lib/api.ts`, `lib/i18n/hr.json`
- Test: `api/EnvRevealTest.java`, `lib/services/envEditor.test.ts` (proširenje)

**Interfaces:**
- Consumes: `Access` (Task 4), `Audit` (Task 2).
- Produces:
  - `POST /api/services/{n}/env/reveal {key}` (`svc.secrets`) vraća `{value}`
    - ključ koji nije tajna ili ne postoji daje 404
    - u načinu „prikaži kao“ daje 403 `VIEW_AS_READ_ONLY` (filter iz Taska 4 to već čini za POST, a test to brani)
    - audit `prikazao tajnu`, objekt `<svc>/.env, ključ <K>`
    - odgovor ima `Cache-Control: no-store`
  - `api.revealEnv(svc, key)`
- **GUI (#42, #48):**
  - redak tajne ima „prikaži“ samo uz `svc.secrets`; vrijednost se vidi 30 s, zatim se opet skriva
  - bez `svc.secrets`, a uz `svc.env`: polje „nova vrijednost“ (prazno = zadrži) i „generiraj“; vrijednost se nikad ne čita
  - tekstni način bez `svc.secrets` prikazuje tajne kao `KLJUČ=` uz oznaku `# tajna, vrijednost skrivena`. Pri spremanju se taj redak šalje kao `value: null`, a ne kao prazna vrijednost.

- [ ] **Step 1: Testovi:**
  - `revealNeedsSecretsPerm`
  - `revealAudited`
  - `revealNonSecret404`
  - `revealForbiddenInViewAs`
  - `noStoreHeader`
  - `writeOnlySecretKeepsValueWhenEmpty` (vitest)
  - `textModeHiddenSecretSentAsNull` (vitest)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(env): prikaz tajne uz pravo i audit, pisanje tajne bez čitanja`.

### Task 12: SSH ključevi admina i operatera na nodeovima (rizično)

**Files:**
- Create: `provision/UserSshKeys.java`, `V27__user_key_state.sql`
- Modify:
  - `provision/ClusterKeys.java`: blok s ključevima korisnika; `redeploy(String reason, String user)`
  - `api/UserResource.java`, `auth/AuthResource.java`: ključ
  - `routes/settings/users/+page.svelte`, `lib/settings/UserModal.svelte`, `routes/+layout.svelte` (izbornik korisnika „moj SSH ključ“)
  - `lib/api.ts`, `lib/i18n/hr.json`
- Test: `provision/UserSshKeysTest.java`, `provision/ClusterKeysTest.java` (proširenje)

**Interfaces:**
- Consumes:
  - `RbacChanged` (Task 6), `UserAccessChanged` (Task 7), `Grants` (Task 1)
  - `ClusterKeys.authorizedKeys`, `AuthorizedKeysBlock.replace`, `NodeOps`, `JobService`
- Produces:
  - ključ korisnika je u gitu (`cluster/user-keys/<korisnik>.pub`; javni ključ, nije tajna)
    - postavlja ga sam korisnik: `PUT /api/auth/ssh-key {key}`, `DELETE /api/auth/ssh-key` (`@AnyUser`, nije dopušteno u „prikaži kao“)
    - ili admin: `PUT/DELETE /api/users/{u}/ssh-key` (`users.manage`)
    - validacija kao `ClusterKeys.put` (tip, RSA ≥ 3072)
    - commit izvora `gui`
  - `UserSshKeys`:
    - `Map<String,String> eligible()`: korisnik → redak ključa, za korisnike koji imaju `node.manage` na klasteru, nisu onemogućeni, i za LDAP korisnike s grupama iz `ldap_user`
    - `void reconcile(String reason, String user)`: kad se skup otisaka razlikuje od `user_key_state(username, fingerprint, deployed_at)`, pokreće `ClusterKeys.redeploy`
    - pokreće se na `RbacChanged`, `UserAccessChanged`, promjeni ključa, dodavanju noda, i `@Scheduled(every = "1h")`
  - `ClusterKeys`:
    - blok spaas = ključ kontrolera, ključevi klastera, zatim `eligible()` s komentarom `spaas-user:<korisnik>`
    - ključevi korisnika ulaze samo u upis koji radi posao, ne u `bootstrap/<n>.sh` (skripta ostaje reproducibilna iz gita). Ručno pokrenuta skripta ih privremeno uklanja, a sljedeći reconcile (najviše 1 h) ih vraća.
  - pažnja noda `user-key-pending` (error) kad uklanjanje ključa s noda nije uspjelo; nestaje sljedećim uspješnim upisom
  - audit: `SSH ključ korisnika postavljen|uklonjen`, `SSH ključevi korisnika raspoređeni` (popis korisnika i nodeova, bez ključeva)

- [ ] **Step 1: Testovi** (`RecordingExecutor`, kao postojeći testovi `ClusterKeys`):
  - `operatorKeyDeployedToAllNodes`
  - `viewerKeyNotDeployed`
  - `serviceScopedOperatorNotEligible`
  - `roleLossRemovesKey`: `RbacChanged` bez dodjele daje novi blok bez retka, na svakom nodeu
  - `ldapGroupLossRemovesKey`
  - `disabledUserKeyRemoved`
  - `nodeWithoutSpaasBlockUntouched`
  - `failedRemovalRaisesAttention`
  - `bootstrapScriptHasNoUserKeys`
  - `revokedClusterKeyStillExcluded`
  - `viewAsCannotSetKey`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(keys): SSH ključevi admina i operatera na nodeovima, uklanjanje pri gubitku uloge`.

### Task 13: `AgeIdentity`, primatelji s oznakama i Postavke → Tajne (pregled)

**Files:**
- Create:
  - `secrets/AgeIdentity.java`, `secrets/RecipientsFile.java`, `secrets/SecretsInventory.java`
  - `api/SecretsResource.java`, `routes/settings/secrets/+page.svelte`
- Modify:
  - svi pozivi `AgeKeys.load(Path.of(keysDir, "age.key"))`: `drift/DriftService.java`, `adopt/ConversionService.java`, `change/ChangeService.java`, `backup/VerifyService.java`, `backup/RestoreService.java`, `backup/ResticMaintenance.java`, `backup/BackupTargetService.java`, `backup/BackupInstaller.java`, `sync/RepoWatcher.java`, `sync/WebhookService.java`, `api/ServiceResource.java`, `upgrade/RegistryCredentials.java`
  - `dev/DevRemote.java` i `init/InitCommand.java` ostaju na `AgeKeys`, jer rade bez CDI-ja
  - `secrets/JaggedAgeCrypto.java`: `decryptAny`
  - `repo/GitStore.java`, `repo/JGitStore.java`: `listTree()`
  - `routes/settings/+layout.svelte`, `lib/api.ts`, `lib/i18n/hr.json`
- Test: `secrets/AgeIdentityTest.java`, `secrets/RecipientsFileTest.java`, `secrets/SecretsInventoryTest.java`, `repo/JGitStoreTest.java` (proširenje)

**Interfaces:**
- Consumes: `Recipients.read`, `RepoPaths`.
- Produces:
  - `AgeIdentity` (`@ApplicationScoped`):
    - `String current()`
    - `List<String> all()`: trenutni, zatim `age.key.next` ako postoji (Task 14), zatim `<keys-dir>/retired/*.key` od najnovijeg
    - `String recipient()`
    - `void reload()`
  - `byte[] JaggedAgeCrypto.decryptAny(byte[] cipher, List<String> identities)`
  - `List<String> GitStore.listTree()`: sve putanje datoteka na HEAD-u
  - `RecipientsFile`:
    - `List<Entry> parse(byte[])`, `byte[] write(List<Entry>)`
    - `record Entry(String label, String recipient, Kind kind)`, `enum Kind { CLUSTER, RECOVERY }`
    - komentar `# cluster` ili `# recovery: <oznaka>` u retku iznad primatelja
    - stari format bez komentara: prvi primatelj je `CLUSTER`, ostali `RECOVERY` s oznakom `recovery N`
    - `Recipients.read` i dalje vraća samo primatelje
  - `SecretsInventory.list()` vraća `[{path, kind, usedWhere, stanzas, expected, decryptable}]` za svaki `*.age` u `listTree()`
    - `kind` i `usedWhere` po tablici iz spec §14: `services/*/.env.age` daje „samo node servisa“, `secrets/restic/*` „samo node servisa“, `secrets/backup/<node>.age` „node, samo njegovi prefiksi“, `secrets/backup-reader.age` „privremeno na ciljnom nodeu pri kopiji“, `secrets/backup-admin.age` „samo kontroler“, `secrets/ldap.age` „samo kontroler“, `secrets/registry/*` „kontroler i node pri pullu“, `secrets/webhook.age` „samo kontroler“, `services/*/source/*.age` „preuzeti servis“
    - `stanzas` je broj X25519 stanza u zaglavlju
    - `expected` je broj primatelja; razlika znači „treba ponovno šifrirati“
  - `GET /api/secrets` (`cluster.settings`) vraća `{files, recipients}`
- **GUI (mockup `setSecrets`):**
  - tablica tajna / git / šifrirano za / gdje se koristi / rotacija: stalni retci (ključ klastera, WG, `spaas-control`, host ključevi) i retci iz inventara
  - redak s `stanzas != expected` označen je bojom drifta
  - okvir „age primatelji“ s oznakama i napomena „Oporavak bez kontrolera“
  - gumbi „dodaj recovery ključ“ i „rotiraj ključ klastera“ dolaze u Tasku 14 (ovdje su skriveni)

- [ ] **Step 1: Testovi:**
  - `allIncludesRetiredNewestFirst`
  - `decryptAnyTriesAll`
  - `recipientsLegacyFormat`
  - `recipientsRoundTrip`
  - `inventoryListsEveryAgeFile`
  - `inventoryFlagsStanzaMismatch`
  - `listTreeRecursive`
  - postojeći testovi klasa koje su prešle na `AgeIdentity` prolaze bez izmjene ponašanja (`-Dtest='*Service*Test,*Credentials*Test,RepoWatcherTest'`)
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(secrets): AgeIdentity, primatelji s oznakama i pregled tajni`.

### Task 14: Recovery ključevi i rotacija ključa klastera (rizično)

**Files:**
- Create: `secrets/ReencryptService.java`, `secrets/ClusterKeyRotation.java`
- Modify:
  - `api/SecretsResource.java`, `secrets/AgeIdentity.java` (oporavak pri pokretanju)
  - `upgrade/UpgradeRollback.java`: vraćeni `.env.age` se ponovno šifrira
  - `routes/settings/secrets/+page.svelte`, `lib/api.ts`, `lib/i18n/hr.json`
- Test: `secrets/ReencryptServiceTest.java`, `secrets/ClusterKeyRotationTest.java`, `upgrade/UpgradeRollbackTest.java` (proširenje)

**Interfaces:**
- Consumes: `AgeIdentity`, `RecipientsFile`, `GitStore.listTree`, `decryptAny` (Task 13); `CommitPush`, `RepoLock`, `JobService`, `Audit`.
- Produces:
  - `ReencryptService.reencryptAll(List<RecipientsFile.Entry> next, String message, String author, CommitSource src)` vraća commit
    - pod jednim `RepoLock.run`: za svaki `*.age` iz `listTree()` radi `decryptAny`, zatim `encrypt` za `next`; uz to upisuje `cluster/recipients.txt`
    - **jedan** commit kroz `CommitPush.run`
    - ako se ijedna datoteka ne može dešifrirati, ništa se ne commita i baca se `ValidationException` s popisom putanja
  - API (`cluster.settings`, audit `recovery ključ dodan|uklonjen`, `ključ klastera rotiran`):
    - `POST /api/secrets/recipients {label, recipient}`:
      - samo X25519 (`age1` + bech32, 62 znaka)
      - plugin primatelji (`age1yubikey1…` i ostali `age1<ime>1…`) daju 422 `PLUGIN_RECIPIENT_UNSUPPORTED` s porukom da je potreban age-plugin u imageu kontrolera (kasniji plan)
      - duplikat daje 422
    - `DELETE /api/secrets/recipients/{recipient}`: ključ klastera se ne može ukloniti
    - `POST /api/secrets/rotate` vraća `{jobId}`
  - `ClusterKeyRotation.run(Job job, String user)`, koraci posla:
    1. „novi ključ“: `AgeKeys.generate()` se upisuje u `<keys-dir>/age.key.next` (0600)
    2. „ponovno šifriranje“: `reencryptAll` s novim ključem klastera i istim recovery ključevima, pod RepoLockom
    3. „zamjena ključa“: još pod istim RepoLockom, `age.key` → `retired/<yyyyMMdd-HHmmss>.key`, `age.key.next` → `age.key` (`Files.move` `ATOMIC_MOVE`), zatim `AgeIdentity.reload()`
    - push odbijen ili druga greška u koraku 2: `age.key.next` se briše, a stanje je nepromijenjeno
  - `AgeIdentity.recoverOnStartup()` kad `age.key.next` postoji:
    - HEAD `cluster/recipients.txt` sadrži njegov primatelj: dovrši zamjenu (korak 3)
    - inače: obriši `age.key.next`
    - audit `rotacija dovršena pri pokretanju` ili `nedovršena rotacija odbačena`
  - `UpgradeRollback`: kad se vraća stari `.env.age`, dešifrira se kroz `decryptAny` i šifrira za trenutne primatelje, a stari šifrat se ne kopira. Usporedba „env se promijenio“ ide po dešifriranom sadržaju.
- **GUI:**
  - „dodaj recovery ključ“: modal s oznakom i primateljem, upozorenjem „sve .age datoteke se ponovno šifriraju, jedan commit“ i poveznicom na commit nakon uspjeha
  - „ukloni“ uz recovery ključ
  - „rotiraj ključ klastera“: potvrda upisom imena klastera, zatim koraci posla (`JobSteps`)
  - napomena: „Stare verzije u povijesti gita ostaju šifrirane starim ključem; kontroler ga čuva samo za čitanje povijesti. Ako je ključ kompromitiran, rotiraj i same tajne.“

- [ ] **Step 1: Testovi:**
  - `addRecoveryReencryptsEverythingInOneCommit`: repo s `.env.age` dva servisa, restic lozinkom, `backup-admin`, `ldap.age` i `registry`. Nakon dodavanja je HEAD~1 = stari HEAD, a svaka `.age` datoteka se dešifrira i recovery identitetom i ključem klastera.
  - `undecryptableFileAbortsWithoutCommit`
  - `pluginRecipientRejected`
  - `clusterRecipientNotRemovable`
  - `rotateSwapsKeyAndRetiresOld`: nakon rotacije `age.key` dešifrira HEAD, `retired/*.key` dešifrira stari commit, a `EnvHistory` i dalje vidi promjene prije rotacije
  - `pushRejectedKeepsOldKey`
  - `crashAfterCommitBeforeSwapRecoversOnStartup`
  - `crashBeforeCommitDiscardsNext`
  - `concurrentServiceSaveWaitsForRotation`: spremanje servisa za vrijeme rotacije čeka RepoLock i šifrira za nove primatelje
  - `rollbackAfterRotationReencryptsEnv`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(secrets): recovery ključevi i rotacija ključa klastera u jednom commitu`.

### Task 15: Održavanje restica bez administratorskih vjerodajnica na nodeu (rizično)

**Problem (ledger plana 6):** `ResticMaintenance` (`check`, `forget --prune` i `forgetAll`) upisuje dešifrirani `backup-admin.age` u privremeni direktorij na edge nodeu (`NodeTempDir`, `ResticMaintenance.java` oko redaka 203–255 i 294–339). To krši pravilo „admin vjerodajnice backupa nikad na nodeovima“.

**Odluka:**
- Za S3 i rest cilj restic se izvodi u procesu kontrolera (podproces `restic` iz imagea kontrolera). Lozinka repozitorija i administratorske vjerodajnice idu samo u okolinu podprocesa (`ProcessBuilder.environment()`: `RESTIC_REPOSITORY`, `RESTIC_PASSWORD`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` i ostalo iz `backup-admin`). Nikad ne idu u argv, datoteku ni log.
- SFTP ostaje na edgeu s ključem backupa edge noda, kao dosad. Tu nema administratorskih vjerodajnica.
- Zasebni „maintenance identitet“ je odbačen. To bi bio još jedan ključ s pravom brisanja koji opet negdje mora živjeti.

**Files:**
- Create: `backup/ResticProcess.java`
- Modify:
  - `backup/ResticMaintenance.java`
  - `src/main/docker/Dockerfile.native`: restic, zakucana verzija i sha256 po arhitekturi, kopija u `/usr/local/bin/restic`
  - `application.properties`: `spaas.restic-binary` (zadano `/usr/local/bin/restic`)
- Test: `backup/ResticProcessTest.java`, `backup/ResticMaintenanceTest.java` (prilagodba)

**Interfaces:**
- Consumes: postojeći `ResticMaintenance` (`Kind`, `forgetAll`, `Inputs`, `Svc`, `redact`, `summary`).
- Produces:
  - `ResticProcess.run(List<String> args, Map<String,String> env, Duration timeout)` vraća `ExecResult`
    - okolina počinje prazna (samo `PATH`, `HOME` u privremenom direktoriju kontrolera 0700 i `RESTIC_CACHE_DIR` pod `spaas.state-dir`), plus `env`
    - stdout i stderr su ograničeni na 8 MB; timeout ubija proces
    - `args` se provjeravaju: nijedan ne smije sadržavati vrijednost iz `env` (inače `IllegalArgumentException`)
  - `ResticMaintenance`:
    - za ne-SFTP repozitorij `resticRun` ide kroz `ResticProcess`, a repozitorij kroz `RESTIC_REPOSITORY` (ni URL s `user:pass@` za rest ne ide u argv)
    - SFTP grana ostaje na edgeu, a `NodeTempDir` služi samo za nju
    - rezultati, tablica `restic_maintenance` i pažnje se ne mijenjaju
  - Mreža: kontroler je na edgeu i dolazi do vanjskog cilja kao i edge. Do cilja u klasteru (`offsiteInCluster`, npr. Garage na wg IP-u) dolazi kroz host routing, kao Caddy do upstreama na wg-u. Kad cilj nije dostupan, poruka posla to kaže, a nema povratka na stari način.

- [ ] **Step 1: Testovi:**
  - `maintenanceNeverWritesAdminCredsToNode`: `RecordingExecutor` edgea nema nijedan `write` niti naredbu koja sadrži vrijednosti iz `backup-admin` ili lozinku repozitorija; za S3 cilj nema nijednog SSH poziva
  - `credentialsOnlyInProcessEnv`: lažni `restic` (shell skripta u temp dir, `spaas.restic-binary`) upisuje argv i okolinu u datoteku; argv nema tajni, a okolina ima `RESTIC_PASSWORD` i `AWS_SECRET_ACCESS_KEY`
  - `restRepositoryUrlWithCredsNotInArgv`
  - `argsContainingSecretRejected`
  - `timeoutKillsProcess`
  - `sftpStillRunsOnEdgeWithoutAdminCreds`
  - `forgetAllUsesProcess`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`-Dtest='ResticProcessTest,ResticMaintenanceTest,DeletedServicePurgeTest'`).
- [ ] **Step 5: Commit:** `fix(backup): održavanje restica s kontrolera, administratorske vjerodajnice nikad na nodeu`.

### Task 16: E2E — korisnici, LDAP, prava, TOTP, breakglass, audit, tajne i ključevi

**Files:**
- Create: `e2e/UsersRbacE2EIT.java`, `src/test/resources/e2e/ldap/seed.ldif`
- Test: isto

**Okolina:**
- jedan dind node (`Dockerfile.wg`, kao `UpgradeMoveE2EIT.Env`)
- kontejner `vegardit/openldap:2.6.10` u testnoj mreži; `seed.ldif` se učitava s `ldapadd` kroz `docker exec`, uz lozinku iz okoline, ne iz argv-a
  - `ou=people` s korisnicima `ana`, `ivo` i `tomo`
  - `ou=groups` s grupama `groupOfNames`: `cn=spaas-ops` (`ivo`) i `cn=office` (`ana`)
- profil s `spaas.auth.totp-required=true` i `SPAAS_BREAKGLASS_PASSWORD`
- LDAP se postavlja kroz `PUT /api/ldap` s URL-om `ldap://` uz `startTls: false`. Zato ga test postavlja kao interni servis: `service` pokazuje na lažni `app.yml` LDAP servisa s adresom testnog kontejnera. Ako to nije izvedivo bez tihog zaobilaska pravila, testni profil uključuje `ldaps` s certifikatom koji kontejner generira (`LDAP_TLS_*`), a CA se predaje kroz `caCertPem`.

**Scenarij (`@Order`):**
1. Prijava `admin`: prva prijava daje `step: enroll`; kod se računa s `Totp` iz vraćene tajne. Ponovna prijava traži `step: totp`, a isti kod drugi put se odbija.
2. LDAP:
   - `PUT /api/ldap`, `POST /api/ldap/test` daje sve retke „ok“
   - mapiranje `cn=spaas-ops` → `operator`/`cluster` i `cn=office` → `viewer`/`label:tim=office`
   - `POST /api/ldap/test-user {ana}` vraća `viewer` na oznaci
3. Prijava `ivo` (LDAP) radi bez TOTP-a. `GET /api/auth/me` ima `node.manage` na klasteru. `tomo` (bez grupe) dobiva „nema nijednu ulogu“.
4. Odbijanja:
   - `ana` (`viewer`): `PUT /api/services/x`, `POST /api/services/x/actions/restart`, `POST /api/services/x/env/reveal`, `PUT /api/profiles/x` i `POST /api/backup/target/probe` daju 403 ili 404
   - `GET /api/services` sadrži samo servis s `tim: office`
   - `ivo` (`operator`): `PUT /api/cluster/ssh-keys/x` daje 403
5. SSH ključ:
   - `ivo` postavlja `PUT /api/auth/ssh-key`; nakon posla node ima redak `spaas-user:ivo` u `/root/.ssh/authorized_keys`
   - `ldapmodify` miče `ivo` iz `cn=spaas-ops`, zatim `POST /api/ldap/sync`; nakon posla retka više nema, a sesija `ivo` dobiva 401 ili 403
6. Breakglass:
   - `docker stop` LDAP kontejnera; prijava `ana` daje 503 u ≤ 6 s
   - prijava `breakglass` (lozinka iz profila i TOTP upis) daje 204
   - `GET /api/users` radi
   - LDAP se zatim pokreće ponovno
7. Audit (`GET /api/audit`) ima redom: `prijava`, `TOTP upisan`, `prijava odbijena` (`tomo`), `LDAP postavke`, `SSH ključ korisnika postavljen`, `LDAP sinkronizacija`, `prijava breakglass` i `prikaz kao` (admin prikazuje kao `ana`, a `PUT` u tom načinu daje 403). `GET /api/audit/verify` je `ok`.
8. Tajne:
   - `POST /api/secrets/recipients` s novim X25519 primateljem: HEAD se pomaknuo za točno 1 commit, a svaka `.age` datoteka u repou se dešifrira recovery identitetom
   - `POST /api/secrets/rotate`: posao `ok`, HEAD +1 commit, `age.key` je novi i dešifrira sve, recovery identitet i dalje dešifrira sve, a `retired/` ima stari ključ
   - servis `x` se nakon rotacije sprema i primjenjuje, a node ima ispravan `.env`

- [ ] **Step 1: Napiši test i `seed.ldif`.**
- [ ] **Step 2: Pokreni:** `… verify -DskipITs=false -Dit.test=UsersRbacE2EIT -DargLine=-Xmx1g`. Očekivano: PASS. Greška proizvoda se popravlja u kodu s unit testom koji je reproducira, a ne u E2E-u.
- [ ] **Step 3: Regresija:** `ServiceLifecycleE2EIT` i `UpgradeMoveE2EIT` prolaze (s `%test` `totp-required=false`, a početni `rbac.yml` daje `admin` ulogu `admin`).
- [ ] **Step 4: Commit:** `test(e2e): korisnici, LDAP, prava, TOTP, breakglass, audit i tajne`.

---

## Pokrivenost (self-review)

- **Roadmap plan 7:**
  - 1 (RBAC jezgra, samo admin, SSRF): Taskovi 1, 4, 5 i 6
  - 2 (GUI prema pravima): Task 8
  - 3 (Korisnici): Taskovi 6 i 9
  - 4 (Uloge): Taskovi 6 i 9
  - 5 (LDAP): Taskovi 7 i 9
  - 6 (Audit): Taskovi 2 i 9
  - 7 (Prijava): Taskovi 3 i 8
  - 8 (Pristup): Task 10
  - 9 (prikaži tajnu, pisanje bez čitanja): Task 11
  - 10 (Timovi): Task 10
  - 11 (Moji servisi): Task 8
  - 12 (Prikaži kao): Taskovi 5 i 8
  - 13 (SSH ključevi): Task 12
  - 14 (Tajne, recovery, rotacija): Taskovi 13 i 14
- **Spec:**
  - §14: Taskovi 11, 13 i 14
  - §15: Taskovi 1–10. Korisnik bez uloge se ne prijavljuje: Task 3. Audit bilježi i čitanja: Taskovi 2, 5 i 11.
  - §17: Taskovi 8–10, 13 i 14
  - §13 (SSH ključevi): Task 12
- **Ledger:**
  - plan 1 (audit ime, granica lozinke): Taskovi 2 i 3
  - planovi 3–6 (RBAC na svim endpointima): Task 4
  - plan 5 (openldap samo interno): Task 7
  - plan 6 (ResticMaintenance): Task 15
- **Nije u planu 7:**
  - prijevodi GUI-ja (plan 9, ovdje samo `hr.json`)
  - plugin primatelji age (YubiKey) za šifriranje (traže age-plugin u imageu kontrolera)
  - obavijesti o pažnji (plan 8)
  - zadržavanje ili arhiviranje starih audit redova (audit raste bez brisanja)
