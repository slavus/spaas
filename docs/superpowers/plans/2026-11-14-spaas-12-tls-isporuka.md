# spaas plan 12: isporuka certifikata iz Caddyja aplikacijama — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Servis labelama zatraži certifikat; Caddy ga dohvaća preko ACME-a, a spaas ga atomski isporučuje na node servisa i nakon obnove pokreće reload ili restart.

**Architecture:** Novi paket `tls/`: `TlsRequests` (čita i validira labele iz composea servisa), `CaddyCertNames` (imena za koja Caddy mora tražiti certifikat, ulaz u `CaddyfileRenderer`), `CaddyCertSource` (čita certifikat i ključ iz Caddyjevog storagea na edgeu preko NodeExecutora), `CertDelivery` (formati, atomski zapis na node, vlasnik i prava, sažetak), `CertDeliveryService` (raspored svakih 10 min, isporuka nakon deploya, premještanja, restorea, uklanjanje, reload/restart), stanje u bazi (`V35__cert_delivery.sql`), API i GUI na servisu, upozorenja. Lock poredak NodeOps → RepoLock; mrežni I/O nikad pod RepoLockom.

**Tech Stack:** postojeći (Java 25, Quarkus, SQLite/Flyway, MINA SSHD NodeExecutor, Svelte 5 GUI, 12 jezika). Caddy 2.11 sintaksa za certifikat bez rute provjeriti kroz `ctx7` (`/caddyserver/caddy` ili website docs) prije Taska 2.

**Spec:** `docs/superpowers/specs/2026-11-14-spaas-tls-isporuka-design.md` (cijeli, uključujući „Dodatne odluke nakon provjere dizajna“).

## Global Constraints

- Labele na kontejneru: `spaas.tls.name` (jedno ili više imena odvojenih zarezom), `spaas.tls.format` (`pem` | `combined` | `pkcs12`, zadano `pem`), `spaas.tls.dir` (putanja u kontejneru gdje je montiran `./_data/certs/<prvo ime>`), `spaas.tls.reload` (opcionalno; argv kao JSON lista, izvodi se kao `docker compose exec -T <kontejner> <argv>`).
- Datoteke: `pem` → `fullchain.pem`, `privkey.pem`; `combined` → `combined.pem` (ključ pa lanac); `pkcs12` → `cert.p12` s lozinkom iz tajne `TLS_P12_PASSWORD` (generira spaas, u `.env`). Ključ i p12 `0600`, certifikati `0644`, vlasnik iz `spaas.owner`. Zapis atomski (privremena datoteka u istom direktoriju + `mv`), ključ i certifikat zajedno.
- Dopuštena imena: domena servisa, njezine poddomene, imena L4 ruta servisa; `*.<domena servisa>` samo uz postavljen DNS provider. Isto pravilo za predloške iz kataloga.
- `_data/certs/` isključen iz backupa servisa; ključ nikad u gitu, logu, audit zapisu, API odgovoru ni argv-u.
- Prvi deploy čeka certifikat najviše 10 min (korak posla „Čekam certifikat“), inače posao pada s razlogom i servis se ne pokreće.
- Reload ako je `spaas.tls.reload` zadan, inače `docker compose restart <kontejner>`; samo kad se sadržaj promijenio.
- Provjera obnove svakih 10 min; upozorenja: istek < 14 dana, neuspjela isporuka, neuspio reload/restart.
- `@Requires` + EndpointPolicies za nove endpointe; view-as samo čitanje; GUI tekstovi u 12 kataloga; dokumentacija na engleskom (`docs/guide/tls-delivery.md`, `templates.md`, `repo-format.md`).

## Review Focus

1. Dva servisa dijele isto ime (npr. `mail.example.com` za SMTP i IMAP), jedan se obriše — ime ostaje u Caddyju, drugi i dalje dobiva obnove (test u Tasku 2 i 4).
2. Caddy ima isto ime pod dva issuera (ACME i internal) ili istekao stari certifikat — bira se važeći s najkasnijim `notAfter`, ACME ispred internal (Task 3).
3. Prekid veze usred isporuke — na nodeu ostaje stari ili novi par, nikad mješavina (Task 3).
4. Restart kontrolera — nema reloada/restarta aplikacije ako se certifikat nije promijenio (Task 4).
5. Servis premješten na drugi node / vraćen iz backupa — certifikat isporučen prije pokretanja (Task 4).

---

### Task 1: Labele i validacija
**Files:** Create `tls/TlsRequest.java` (`record TlsRequest(String container, List<String> names, Format format, String dir, List<String> reload, String owner)`), `tls/TlsRequests.java` (`static List<TlsRequest> parse(ComposeFile c)`, `static List<Violation> check(List<TlsRequest> r, AppSpec app, List<L4Route> routes, boolean dnsProvider)`); Modify `compose/ComposeValidator.java`, `templates/CatalogPolicy.java` (reload u istom obliku kao hookovi), `backup/BackupPlanner.java` (isključi `_data/certs`).
- [ ] Testovi `TlsRequestsTest`: `parsesNamesFormatDirReload`, `defaultFormatPem`, `rejectsForeignDomain`, `allowsSubdomainAndL4Name`, `wildcardNeedsDnsProvider`, `requiresMountOfOwnCertsDir`, `reloadMustBeArgvNotShell`, `catalogTemplateCannotRequestForeignName`; `BackupPlannerTest.certsDirExcluded`.
- [ ] RED → implementacija → GREEN → commit `feat(tls): labele za certifikate i validacija`.

### Task 2: Caddy traži certifikate i za imena bez rute
**Files:** Create `tls/CaddyCertNames.java` (`static SortedSet<String> required(ClusterState s)` — unija svih valjanih imena svih servisa); Modify `caddy/CaddyfileRenderer.java` (blok za imena bez HTTP rute prema ctx7 dokumentaciji Caddyja 2.11).
- [ ] Testovi: `CaddyCertNamesTest.unionAcrossServices`, `sharedNameStaysWhileOneServiceNeedsIt`; `CaddyfileRendererTest.namesWithoutRouteAreManaged`, `wildcardUsesDnsChallenge`, `noBlockWhenNoRequests`; `caddy validate` prolazi u postojećem testu valjanosti.
- [ ] Commit `feat(tls): Caddy dohvaća certifikate i bez HTTP rute`.

### Task 3: Izvor i isporuka
**Files:** Create `tls/CaddyCertSource.java` (`Optional<CertPair> read(NodeExecutor edge, String name)`; `record CertPair(byte[] chainPem, byte[] keyPem, Instant notAfter, String issuer, String sha256)`), `tls/CertDelivery.java` (`String deliver(NodeExecutor node, Path serviceDir, TlsRequest r, CertPair c, Optional<char[]> p12Password)` vraća sažetak isporučenog sadržaja; `Optional<String> deliveredHash(NodeExecutor node, Path serviceDir, TlsRequest r)`), PKCS12 u Javi (`KeyStore` PKCS12).
- [ ] Testovi: `CaddyCertSourceTest.picksLatestValidPrefersAcme` (Review Focus 2), `missingNameIsEmpty`; `CertDeliveryTest.pemFilesAndModes`, `combinedOrderKeyThenChain`, `pkcs12OpensWithPassword`, `atomicWriteNeverMixesPair` (prekid nakon prvog `mv` simuliran fake executorom → oba stara ili oba nova; Review Focus 3), `keyNeverInArgvOrLog` (snima sve naredbe executora).
- [ ] Commit `feat(tls): čitanje iz Caddyja i atomska isporuka`.

### Task 4: Servis isporuke, obnova i životni ciklus
**Files:** Create `tls/CertDeliveryService.java` (`@Scheduled(every="10m") void check()`, `void beforeStart(String service, String node)` — čeka ≤ 10 min, `void onRemoved(String service, String node)`), `V35__cert_delivery.sql` (`cert_delivery(service, name, node, hash, not_after, delivered_at, error)`); Modify `ServiceDeployer`/`ChangeService` (poziv `beforeStart` prije prvog `up`), `MoveJob` i `RestoreService` (isporuka prije pokretanja), brisanje servisa (`onRemoved`), `AttentionFeed` (`cert-expiring`, `cert-delivery-failed`, `cert-reload-failed`).
- [ ] Testovi `CertDeliveryServiceTest`: `firstDeployWaitsForCert`, `firstDeployFailsAfterTimeoutWithReason`, `renewalDeliversAndReloads`, `renewalWithoutReloadRestartsContainer`, `noReloadWhenUnchangedAfterControllerRestart` (RF 4), `nodeFileDriftRedeliversWithoutRestartWhenSameContent`, `moveAndRestoreDeliverBeforeStart` (RF 5), `sharedNameSecondServiceStillServed` (RF 1), `removeDeletesFilesKeepsSharedName`, `attentionExpiringUnder14Days`, `lockOrderNodeOpsThenRepoLockNoNetworkUnderRepoLock`.
- [ ] Commit `feat(tls): isporuka, obnova, reload i životni ciklus`.

### Task 5: API, GUI i dokumentacija
**Files:** `api/ServiceTlsResource.java` (`@Requires(SERVICE_VIEW) GET /api/services/{s}/tls` → imena, issuer, `notAfter`, node, zadnja isporuka, greška; `@Requires(SERVICE_DEPLOY) POST /api/services/{s}/tls/deliver` → posao; view-as 403), EndpointPolicies, smoke-gets, NativeReflection; GUI kartica „TLS“ na servisu; 12 kataloga; `docs/guide/tls-delivery.md` (kada L4 terminacija, a kada isporuka; primjer OpenLDAP i Postfix/Dovecot), `templates.md`, `repo-format.md` (`DocsConsistencyTest`).
- [ ] Testovi: `ServiceTlsResourceTest` (prava, view-as, nikad ključ u odgovoru), vitest kartice, catalog testovi, DocsConsistencyTest.
- [ ] Commit `feat(tls): API, GUI i upute`.

### Task 6: E2E i predložak
**Files:** `e2e/CertDeliveryE2EIT.java` (demo klaster, `tls internal`): servis na `node-1` s labelom → datoteke stignu, `openssl s_client` na aplikaciju vidi certifikat koji Caddy poslužuje; simulirana obnova (zamjena certifikata u Caddy storageu) → ponovna isporuka i reload; premještanje na `node-2` → isporuka prije starta. Ažurirati `catalog/templates/lldap` da nudi LDAPS kroz isporuku (alternativa L4 terminaciji) i pustiti njegov `CatalogTemplateE2EIT`.
- [ ] Commit `test(tls): E2E isporuke certifikata`.

---

## Završna provjera i spajanje
- [ ] Puni unit, vitest, svelte-check, `CertDeliveryE2EIT`, `CatalogTemplateE2EIT` za lldap, postojeći E2E koji diraju deploy/move/restore (ServiceLifecycleE2EIT, UpgradeMoveE2EIT, BackupE2EIT).
- [ ] Završni review + sigurnosna provjera (privatni ključevi, prava datoteka, imena tuđih domena, injekcija u reload).
- [ ] Ostaci, merge, izvješće.

## Postupak
Lakši SDD; zaseban review za Taskove 3 i 4 (rizični: privatni ključevi, restart aplikacija), skupni za 1, 2, 5; E2E zadnji.
