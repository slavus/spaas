# spaas plan 9: Agent, Swarm, prijevodi, instalacija, dorada — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Kontroler se prvi put gradi i provjerava kao native image. GUI radi na 12 jezika (`Intl`, RTL za arapski), a jezik se bira u izborniku korisnika, na prijavi i kao zadani jezik klastera. Klaster može prijeći s WireGuarda na Swarm overlay i natrag, a nodeovi mogu raditi u agent načinu: metrike i događaji stižu uživo preko wg0. Postavke → Klaster uređuju baznu domenu, git, DNS providera i jezik te prikazuju runtime. spaas se instalira jednom naredbom i nadograđuje sam sebe, uz backup i automatski povratak, a format repoa ima verziju i migracije. Uz to dolaze paleta naredbi Ctrl+K, toastovi, vrijeme sinkronizacije u zaglavlju, podnožje topologije i dokumentacija.

**Architecture:**
- **Plan je podijeljen na 9a i 9b, u istom dokumentu i na istoj grani.** 9a (Taskovi 1–8) donosi native image, prijevode, Postavke → Klaster, Swarm i agent. 9b (Taskovi 9–15) donosi format repoa, distribuciju imageova, instalaciju, vlastitu nadogradnju, doradu, dokumentaciju i E2E. Nakon 9a ide kontrolna točka: puni unit i vitest te kratko izvješće korisniku. 9b počinje tek nakon nje.
- **Native image (Task 1)** se gradi u Dockeru (višefazni `Dockerfile.native`: Mandrel builder pa micro image), pa sloj builda i maven cache idu na `/var` (Docker root `/var/lib/docker`), a ne na `/home`. Gradi se jednom, uz čišćenje nakon builda. Smoke test je Testcontainers IT koji pokreće gotov image s dind nodeom, openldapom, mailpitom i echo primateljem.
- **Prijevodi (Taskovi 2–3)** su JSON katalozi po jeziku u `src/lib/i18n/<jezik>.json`, istog stabla ključeva kao `hr.json`. Hrvatski i engleski pišu se ručno. Ostalih 10 jezika strojno prevodi implementer (LLM) iz `en.json` i commita ih, a GUI ih označava kao „beta“. Učitavaju se lijeno (Vite chunk po jeziku). Množina ide kroz `Intl.PluralRules` (CLDR sufiksi `_one`, `_few`, `_many`…), a datumi i brojevi kroz `Intl` s lokalom jezika. Poruke s poslužitelja ostaju hrvatske (odluka). GUI prevodi njihov `code` kad za njega ima ključ, a izvorni tekst prikazuje kao detalj.
- **Swarm (Taskovi 5–6)** je samo mreža. Na edgeu se radi `docker swarm init` uz adrese wg0, ostali nodeovi se pridružuju kao workeri, a nastaje attachable overlay `spaas-overlay` s eksplicitnim podmrežama koje se ne preklapaju s WireGuardom. U Swarm načinu izloženi kontejner udaljenog servisa je na `spaas-overlay` i **zadržava** objavu `<wgIp>:<hostPort>`. Prebacivanje prepisuje composeove, Caddyfile i `cluster.yml` u jednom commitu i primjenjuje se node po node. Za vrijeme prijelaza na Swarm Caddy ima dva upstreama (`lb_policy first`), pa servis ne pada. Povratak na WireGuard radi u svakom trenutku, jer objava na wg0 nikad ne nestaje.
- **Agent (Taskovi 7–8)** je kolektor `spaas-metrics` u agent načinu. Svakih 5 s šalje uzorak, a događaje iz `docker events` šalje odmah, HTTP-om preko wg0 na `<edge wgIp>:7080`. Tamo sluša zaseban Vert.x HTTP poslužitelj u kontroleru (samo dvije rute, ne GUI ni API). Svaki zahtjev nosi HMAC ključem noda (`secrets/agent/<node>.age`), a izvorna IP adresa mora biti wg IP noda. Naredbe i dalje idu SSH-om (odluka), pa oba načina izvode iste operacije. SSH čitanje uzoraka ostaje kao rezerva, svakih 10 min.
- **Instalacija (Taskovi 10–11):** imageovi `ghcr.io/slavus/spaas-{controller,node,caddy}` grade se u GitHub Actionsu, a `install.sh` je prilog GitHub releasea. `curl -fsSL …/install.sh | sh` instalira Docker, podiže kontroler u **načinu postavljanja** (`/setup`, jednokratni token, dostupno samo kroz SSH tunel na `127.0.0.1:8080`), a čarobnjak u pregledniku izvede postojeći `init` i podigne Caddy. Nodeovi i edge povlače imageove iz registryja. Kad povlačenje ne uspije, image se gradi iz ugrađenog konteksta, kao dosad.
- **Vlastita nadogradnja (Task 12)** prati tok nadogradnje servisa: popis novijih tagova iz registryja, plan, posao. Kontroler napravi backup (`VACUUM INTO` za `spaas.db`, kopija ključeva) i zapis `self-upgrade.json`. Zatim na edgeu pokrene pomoćni kontejner `spaas-self-upgrade` (image `spaas/node`) koji zamijeni image, čeka `/q/health/ready` i kod neuspjeha vrati stari image, compose i bazu. Format repoa ima verziju (`formatVersion` u `cluster.yml`). Migracije su jedan commit s trailerom, a stariji kontroler noviji format samo čita.

**Tech Stack:** kao u planovima 1–8 (Java 25, Quarkus 3.40, SvelteKit sa Svelte 5, SQLite/Flyway, Apache MINA SSHD, JGit). Novo:
- Mandrel builder `quay.io/quarkus/ubi9-quarkus-mandrel-builder-image:jdk-25` (već u `application.properties`). Build ide kroz višefazni Dockerfile, `-Dquarkus.native.native-image-xmx=5g` (Context7 `/quarkusio/quarkus`, „Multi-stage Dockerfile“, „OutOfMemoryError“).
- Docker Swarm overlay: portovi 2377/tcp, 7946/tcp+udp i 4789/udp. `--default-addr-pool` se zadaje samo pri `swarm init`, a zadani pool `10.0.0.0/8` preklapa se s wg `10.10.0.0/24` (Context7 `/docker/docs`, „overlay.md“, „swarm/_index.md“).
- `@fontsource/jetbrains-mono` i `@fontsource/barlow-condensed` (lokalni fontovi umjesto Google Fontsa; verzije se zakucaju pri implementaciji).
- `openssl` u `spaas/node` (HMAC u bashu). Novi tagovi: `spaas/node:0.6.0` i `spaas/caddy:0.6.0` (DNS pluginovi cloudflare i route53 uz hetzner; verzije pluginova se zakucaju pri implementaciji).
- GitHub Actions (release), GHCR.

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`:
- §4: agent način, `spaas/node`, runtime iza sučelja
- §5: `cluster.yml` (mreža, zadani jezik, DNS provider)
- §8: Swarm overlay
- §17: GUI (Ctrl+K, Postavke → Klaster, prijava s jezikom) i **Lokalizacija**
- §17b: instalacija jednom naredbom, nadogradnja samog spaasa, format repoa s verzijom, dokumentacija, bez telemetrije
- §18: native image, distroless/micro baza

**Ulaz:**
- `docs/superpowers/plans/2026-11-11-spaas-plan-5-9-roadmap.md`, odjeljak „Plan 9“, stavke 1–7 (sve pokrivene, vidi tablicu pokrivenosti na kraju)
- mockup `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`:
  - `LANGS`, `setLang`, `toggleMenu`, `vLogin`: 12 jezika, izbornik korisnika, prijava (#5, #8, #103, #123)
  - `setCluster`: mreža, runtime (Podman i k3s isključeni), jezik, bazna domena, git, DNS (#101, #102, #104)
  - `openPalette`, `palF`, `palK`: Ctrl+K (#1)
  - `hdrUpd`: `main @ <commit>` i „sync prije N s“ preko `Intl.RelativeTimeFormat` (#3)
  - `toast`, `.toasts`: kratke poruke (#7)
  - `vHome` → `.foot`: „mreža, runtime, edge“ i „uredi mrežu“ (#18)
  - `chassis` → `.leds`: četvrti LED je način rada (#73); čarobnjak noda, „Način: agent / samo SSH“ (#91)
  - instalacija, nadogradnja i dokumentacija (#119–#122)
- odgođene stavke koje ovaj plan preuzima:
  - planovi 7 i 8: native image nije izgrađen (`EndpointPolicies` bez refleksije, UnboundID + JSSE/PKCS12/`CertificateFactory`, `X25519KeyFactory`, `@JsonValue` na `Scope`, quarkus-mailer s vlastitim `MailClient`, vlastiti `X509ExtendedTrustManager` sa sistemskim cacertsima, SSE `Multi`, DTO-ovi, restic u imageu, `-Xmx256m`) → Task 1
  - plan 1: native SSH prijava i git preko `ssh://` nisu provjereni; zapisi bez `@RegisterForReflection`; višak generatorskih Dockerfileova → Task 1
  - plan 1: fontovi s Google Fontsa („lokalno posluživanje dolazi kasnije“) → Task 2
  - plan 3: izgradnja `spaas/node` sinkrono u HTTP zahtjevu → Task 10
  - plan 6: nadogradnja samog spaasa kroz tok nadogradnje → Task 12
  - plan 7 i 8: prijevodi; tehničke oznake i hrvatski tekst zakucan u komponentama → Task 3
  - plan 8: agent način (5 s, push preko wg0; format uzorka i `SampleParser` su spremni) → Task 7; serije hostova po domeni pretpostavljaju jedan edge → zapisano u dokumentaciji (Task 14), bez promjene koda
  - `ChangeChecks`: `NODE_NOT_EDGE_SWARM` („u Swarm načinu servisi zasad samo na edgeu“) → Task 5
- **Nije u planu 9:** nacrti kataloga nextcloud, gitea i opencloud (odluka korisnika: na samom kraju, zasebno).

**Putanje:** Java izvori su relativni na `controller/src/main/java/net/slavus/spaas/`, Java testovi na `controller/src/test/java/net/slavus/spaas/`, GUI na `controller/src/main/webui/src/`. Zadnja migracija glavne baze je `V33__apply_failed.sql`, pa ovaj plan uzima `V34`. Ako je broj zauzet, uzima se sljedeći slobodni.

**Naredbe:**
- Java unit: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Klasa> -DargLine=-Xmx1g -Dquarkus.http.test-port=0`
- IT/E2E: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Klasa> -DargLine=-Xmx1g -Dquarkus.http.test-port=0`
- GUI: `npm --prefix controller/src/main/webui test -- <datoteka>` i `npm --prefix controller/src/main/webui run check`
- Native build: `dev/native-build.sh <tag>` (Task 1; samo kad zadatak to kaže)

## Postupak (odluka korisnika)

Lakši postupak, izvršavanje kroz subagente. Svaki zadatak ide s testovima (TDD, zabilježen RED).
- **Zaseban review (rizični zadaci):**
  - 1: native image (build na stroju s malo memorije i diska, refleksija, TLS, LDAP, mail)
  - 5 + 6: Swarm (prepisivanje composeova svih servisa, `swarm init/join/leave` na preuzetim serverima). Jedan zajednički review nakon Taska 6.
  - 7: agent (novi mrežni ulaz u kontroler, autentikacija, kontejner na svim nodeovima)
  - 10: distribucija imageova (mijenja kako svi nodeovi i edge dobivaju `spaas/node` i `spaas/caddy`)
  - 11: instalacija i način postavljanja (javni endpointi prije prve prijave, root na hostu)
  - 12: vlastita nadogradnja (kontroler mijenja sam sebe, povratak, baza)
- **Grupni review, jedan krug ispravaka:** skupina A = 2, 3, 4; skupina B = 8, 9, 13. Task 14 (dokumentacija) pregledava završni review (c).
- **E2E (15)** je zadnji zadatak. Nakon njega ide završni review u tri dijela: (a) native, format repoa, distribucija, instalacija i nadogradnja (1, 9, 10, 11, 12), (b) Postavke → Klaster, Swarm i agent (4, 5, 6, 7), (c) GUI, prijevodi i dokumentacija (2, 3, 8, 13, 14).

**Redoslijed:**
- 9a: 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → **kontrolna točka**
- 9b: 9 → 10 → 11 → 12 → 13 → 14 → 15

Task 3 se može raditi paralelno po jezicima, kad je `en.json` commitan. Task 9 ne ovisi ni o čemu iz 9a. Task 13 treba `RepoWatcher.lastSyncAt()` iz Taska 4.

## Odluke ovog plana (zadane vrijednosti)

1. **Pohrana prijevoda:** commitani JSON po jeziku. Nema prevođenja pri buildu ni vanjskog MT servisa. Strojne prijevode piše implementer iz `en.json`, a test pariteta brani ključeve, placeholdere i oblike množine. Novi ključ u budućnosti traži svih 12 jezika: `npm run i18n:missing` ispisuje što fali. Oznaka „beta“ stoji u `languages.ts` dok jezik ne pregleda izvorni govornik.
2. **Redoslijed izbora jezika:** izbor korisnika (poslužitelj) → zadnji izbor u ovom pregledniku (`localStorage`, za prijavu) → jezik preglednika, ako je podržan → zadani jezik klastera → `hr`. Arapski koristi `ar-u-nu-latn`: latinične znamenke, jer su IP adrese, portovi i logovi i tako latinični.
3. **Swarm:**
   - samo mreža (spec §8); servisi ostaju obični compose
   - overlay `spaas-overlay`, a ne `edge`: bridge `edge` na edgeu nose Caddy i kontroler, pa bi njegova zamjena srušila oba
   - pool `10.248.0.0/16`, overlay `10.249.0.0/24`, MTU 1370 (wg0 1420 − VXLAN 50); sve u `cluster.yml: swarm`
   - objava na wg0 ostaje u oba načina; L4 rute uvijek idu preko wg0
   - prijelaz se ne nastavlja sam nakon restarta kontrolera (pažnja i gumbi „Nastavi“ i „Vrati“)
   - node koji je već u tuđem swarmu se odbija; spaas nikad ne napušta tuđi swarm
4. **Agent:**
   - transport je HTTP preko wg0 na port 7080 edgea, uz HMAC-SHA256 (`ts.body`, kao potpis webhooka u planu 8) i provjeru izvorne IP adrese
   - ključ noda je u `secrets/agent/<node>.age` (git, šifrirano) i u `/etc/spaas/agent/key` (0600) na nodeu
   - naredbe i dalje idu SSH-om
   - edge ne može u agent način (`AGENT_NOT_ON_EDGE`): kontroler je na njemu
   - kolektor ostaje ograničen na 96 MB (spec traži 64 MB; odstupanje se zapisuje)
5. **Distribucija:**
   - GHCR `ghcr.io/slavus/spaas-{controller,node,caddy}`, amd64 i arm64, release na tag `v*`
   - `install.sh` i `SHA256SUMS` su prilozi releasea
   - `SpaasImages` koristi registry imena (prefiks `spaas.images.prefix`); kad povlačenje ne uspije, image se gradi iz ugrađenog konteksta
6. **Instalacija:**
   - `install.sh` je POSIX sh
   - način postavljanja je samo na `127.0.0.1:8080` (SSH tunel), uz jednokratni token u fragmentu URL-a
   - `/opt/spaas/compose.yml` održava spaas (instalacija i nadogradnja ga prepisuju); vlastite izmjene idu u `compose.override.yml`
   - ponovno pokretanje na instaliranom serveru ništa ne mijenja
   - postojeći Caddy i servisi se ne diraju (put „Postojeći server“)
7. **Format repoa:**
   - `formatVersion` u `cluster.yml`; bez polja vrijedi 1, trenutna verzija je 2
   - migracija je jedan commit s trailerom `Spaas-Repo-Format: N->M`
   - kontroler koji vidi noviji format radi samo za čitanje (`REPO_FORMAT_NEWER`)
   - nakon povratka iz nadogradnje migracijski commitovi se vraćaju automatski, ali samo kad ih nitko nije dirao
8. **Vlastita nadogradnja:**
   - backup prije svake nadogradnje
   - pomoćni kontejner izvan kontrolera
   - zdravlje se provjerava s 3 uzastopna `UP` u 300 s
   - kod neuspjeha se vraćaju stari image, `compose.yml`, `.env` i `spaas.db`
   - `metrics.db` se ne vraća: Flyway metrika ima `ignore-migration-patterns=*:future`, a migracije metrika smiju samo dodavati
   - čuvaju se zadnja 3 backupa
9. **Dokumentacija:** `docs/guide/*.md` na engleskom (open source publika) i kratki `README.md` u korijenu. `deploy/README.md` postaje poveznica.
10. **Poruke poslužitelja** (validacija, koraci poslova, obavijesti) ostaju hrvatske. GUI za svaki poznati `code` ima prijevod (`greska.kod.<CODE>`).

## Global Constraints

- **Ograničenja iz planova 1–8 vrijede i dalje:** Java 25; TDD sa zabilježenim RED; Edit/Write umjesto heredoca i skripti za izmjene datoteka.
- **Nema tajni u gitu u čistom tekstu.** Ključevi agenta su u `secrets/agent/<node>.age`. DNS token je samo u `.env` Caddyja na edgeu. Token za postavljanje je samo u `/opt/spaas/.env` (0600) i briše se nakon postavljanja. Swarm join token nikad nije u gitu, logu, poruci posla ni auditu. API nikad ne vraća tajnu, nego samo `set: true|false`.
- **Admin vjerodajnice backupa nikad na nodeovima.** Agent i pomoćni kontejner nadogradnje dobivaju samo ono što `spaas-node` već ima.
- **Strogi host ključevi, bez TOFU-a.** Novi git remote i repo u čarobnjaku postavljanja prihvaćaju se tek nakon potvrde otiska (`known_hosts`).
- **Caddy admin API samo na localhostu** (2019 se nigdje ne objavljuje). Port agenta 7080 nije GUI ni API: sluša samo `POST /agent/v1/*`.
- **Nikad ne srušiti servise koji rade na preuzetim serverima:**
  - Swarm se ne uvodi na node s preklapanjem podmreža ili u tuđem swarmu
  - instalacija ne dira postojeći Caddy ni `<base>/*`
  - pomoćni kontejner nadogradnje dira samo kontejner `controller` projekta `spaas`
  - agent mijenja samo kontejner `spaas-metrics`
- **Brave:** redoslijed NodeOps → RepoLock. Prebacivanje mreže zauzima NodeOps noda dok ga primjenjuje. Commitovi su pod jednim `RepoLock.run`, a SSH, registry i HTTP pozivi idu izvan RepoLocka.
- **Svaki endpoint ima `@Requires`, `@AnyUser` ili `@Public`.** Nakon svake nove metode resursa `EndpointCoverageTest` regenerira `target/EndpointPolicies.java`, a on se kopira u `rbac/EndpointPolicies.java`. Rute agenta na portu 7080 nisu JAX-RS i imaju vlastitu provjeru (Task 7).
- **Čitanja su filtrirana po pravima.** Postavke → Klaster, mreža i nadogradnja spaasa traže `cluster.settings`; način noda traži `node.manage`; jezik korisnika je `@AnyUser`. Paleta naredbi nudi samo ono što korisnik vidi.
- **„Prikaži kao“ je samo za čitanje.** Svaki novi PUT ili POST daje 403 `VIEW_AS_READ_ONLY`. Iznimka je `PUT /api/auth/lang`: on mijenja jezik prijavljenog korisnika, ne gledanog, pa ide u `VIEW_AS_WRITES` u `AuthorizationFilter`.
- **Memorija i disk:**
  - kontroler u produkciji radi s `-Xmx256m`
  - testovi: `MAVEN_OPTS=-Xmx768m`, `-DargLine=-Xmx1g`, `-Dquarkus.http.test-port=0`; vitest nikad istovremeno s Mavenom
  - prije teškog rada s Dockerom `df -h /home` (stop ispod 3 GB) i `df -h /var`
  - native build samo u Dockeru, jednom, s `native-image-xmx=5g` (Task 1)
- **Tekst za korisnika** ide u `src/lib/i18n/hr.json` i `en.json`, a od Taska 3 u svih 12 kataloga (test pariteta). Bez hrvatskog teksta zakucanog u komponentama.
- **Native image:** svi novi DTO-i i zapisi koji idu u JSON registriraju se u `NativeReflection.java`. To od Taska 1 brani `NativeReflectionCoverageTest`.
- **Svaka izmjena u `images/node` ili `images/caddy`** traži novi tag. U ovom planu je to `0.6.0` za oba; dok nije objavljen, isti tag dobiva novi sha. Uz tag ide novi `*_CONTEXT_SHA256` (`SpaasImagesTest`).
- **E2E** koristi dind nodeove kao `e2e/MultiNodeE2EIT.java` (`QuarkusTestResourceLifecycleManager`, `src/test/docker/node/Dockerfile.wg`) i `registry:2.8.3` kao `e2e/UpgradeMoveE2EIT.java`.

## Review Focus

1. **Prebacivanje mreže prekinuto napola** (restart kontrolera, node nedostupan usred primjene, pad SSH-a nakon `swarm join`). Servisi koji su radili ostaju dostupni kroz Caddy (dvostruki upstream, objava na wg0 ostaje). Zapis `networkMigration` u gitu kaže gdje se stalo. „Nastavi“ i „Vrati na WireGuard“ rade iz svakog međustanja. Testovi `stopsOnFailedNodeAndRecordsFailure`, `resumeContinuesFromPending`, `revertToWireguardFromPartialSwarm` i `restartWithMigrationRaisesAttention` su u Tasku 6.
2. **Preuzeti server s mrežama koje se sudaraju** (Dockerove mreže u `10.0.0.0/8`, ruta prema `10.249.0.0/24`, `docker_gwbridge` zauzet, node već u tuđem swarmu, vatrozid `deferred` s otvorenim 4789/udp). Provjera prije prebacivanja to odbija ili traži izričito prihvaćanje rizika, prije bilo kakve izmjene na nodeu. Testovi `preflightRejectsOverlappingPool`, `foreignSwarmRefused` i `deferredFirewallNeedsAcceptedRisk` su u Tasku 6.
3. **Nova verzija spaasa ne postane zdrava, ili migrira repo pa padne.** Stari kontroler se vraća sa starom bazom i radi. Migracijski commit repoa se vraća ako ga nitko nije dirao, inače kontroler radi samo za čitanje uz pažnju i uputu. GUI pokazuje razlog. Testovi `unhealthyRollsBackEnvComposeAndDb` (Task 12), `rolledBackRaisesAttentionAndRevertsFormat` (Task 12) i `revertRefusedWhenLaterCommitsTouchSameFiles` (Task 9).
4. **`install.sh` ponovno pokrenut ili pokrenut na serveru koji već ima servise i Caddy.** Ništa postojeće se ne prepisuje, ne zaustavlja ni ne restarta, a skripta ispisuje sljedeće korake. Testovi `rerunIsNoop`, `existingCaddyNotTouched` i `foreignPort443SkipsCaddy` su u Tasku 11.
5. **Krivotvoren ili ponovljen zahtjev agenta** (tuđe ime noda, krivi potpis, stari timestamp, ista poruka dvaput, ogromno tijelo, node u SSH načinu, poplava zahtjeva). Ništa se ne upisuje, odgovor je 401/409/413/429, a tijelo odgovora nikad ne otkriva ključ. Testovi `wrongSignature401`, `ipMismatch401`, `replay409`, `oversized413`, `sshModeNode401` i `rateLimited429` su u Tasku 7.

---

# Plan 9a

### Task 1: Native image: build i smoke test (rizično)

Prvi native build projekta. Gradi se jednom: najviše tri pokušaja ukupno (prvi i dva nakon ispravaka), a nakon trećeg neuspjeha zadatak staje i javlja. Prije builda statički testovi u JVM-u hvataju što mogu, da build ne pada na registracijama.

**Files:**
- Modify:
  - `controller/src/main/docker/Dockerfile.native`: višefazni; faza `build` iz Mandrel buildera s `mvnw package -Dnative -DskipTests`, zatim postojeće faze `restic` i runtime. `ARG SPAAS_VERSION` ide u `-Dquarkus.application.version`. Labele `org.opencontainers.image.version` i `org.opencontainers.image.source`.
  - `NativeReflection.java`, `controller/src/main/resources/application.properties` (ispravci nađeni buildom)
  - `deploy/README.md` (nova naredba builda)
- Create:
  - `.dockerignore` u korijenu: `**/target`, `**/node_modules`, `controller/src/main/webui/build`, `.git`, `.superpowers`, `docs`
  - `dev/native-build.sh`
  - `nativeimage/NativeReflectionCoverageTest.java`
  - `nativeimage/NativeSmokeGetsTest.java` + `controller/src/test/resources/native/smoke-gets.txt`
  - `nativeimage/NativeImageSmokeIT.java`
- Delete: `controller/src/main/docker/Dockerfile.legacy-jar`, `Dockerfile.native-micro` (generatorski višak iz plana 1). `Dockerfile.jvm` ostaje i sređuje se, jer E2E u Tasku 15 gradi JVM image.
- Modify (test): `controller/src/test/docker/node/Dockerfile` (+ `git`, da dind node bude i git poslužitelj preko `ssh://`)

**Interfaces:**
- Produces:
  - image `spaas/controller:<verzija>` (lokalno; registry ime dolazi u Tasku 10)
  - `dev/native-build.sh <tag>`:
    - prije builda: `df` na `/var` mora imati ≥ 15 GB, `MemAvailable` ≥ 7 GB, `/home` ≥ 3 GB; inače izlazi s kodom 3 i porukom
    - `docker build -f controller/src/main/docker/Dockerfile.native --build-arg SPAAS_VERSION=<tag> --build-arg NATIVE_XMX=5g -t spaas/controller:<tag> .` iz korijena repoa
    - maven repo kao BuildKit cache mount (`--mount=type=cache,id=spaas-m2,target=/home/quarkus/.m2`), pa ponovljeni build ne skida ovisnosti ponovno
    - bilježi `docker system df` prije i poslije, a na kraju radi samo `docker image prune -f --filter label=org.opencontainers.image.title=spaas-controller`. **Nikad globalni `docker builder prune` ni `docker image prune` bez filtra** (Task 1, fix round 1): stroj je dijeljen, a prvi build je tako obrisao tuđi build cache i viseće imageove. Build cache se čisti ručno i ciljano (`docker buildx du --verbose`, `docker builder prune --filter id=…`)
    - log ide u `controller/target/native-build.log`
  - `NativeImageSmokeIT` se preskače (`Assumptions`) bez `-Dspaas.it.controller-image=<image>`
- **Što smoke test pokreće:** Testcontainers mrežu s kontrolerom iz imagea (`-Xmx256m`, limit 1 GB), dind edge nodeom (sshd, docker i bare repo `/srv/spaas.git` preko `ssh://`), `vegardit/openldap:2.6.10` s LDAPS-om i vlastitim CA, `axllent/mailpit:v1.33.1` (plain i STARTTLS sa samopotpisanim certifikatom) i `mendhak/http-https-echo:43`. Inicijalizacija klastera ide naredbom `init` u istom imageu (`docker run … init --repo ssh://… --tls internal`).

- [ ] **Step 1: JVM testovi prije builda:**
  - `NativeReflectionCoverageTest.everyJsonTypeRegistered`: svaki record i enum iz paketa `net.slavus.spaas` dohvatljiv iz parametara i povratnih tipova metoda resursa (rekurzivno kroz polja, generike i `Map<String, Object>` vrijednosti koje resursi grade iz poznatih recorda) mora biti povratni tip resursa ili u `NativeReflection`. Poruka greške navodi tip i put do njega.
  - `NativeReflectionCoverageTest.repoYamlTypesRegistered`: svi tipovi koje `RepoYaml` čita (`ClusterConfig`, `NodeConfig`, `ServiceSpec`, `Profile`, `MonitoringConfig`, `rbac.yml` modeli…) su registrirani.
  - `NativeSmokeGetsTest.listMatchesResources`: popis svih `@GET` putanja bez parametara putanje (iz JAX-RS anotacija) jednak je `native/smoke-gets.txt`. Kod razlike test zapisuje `target/smoke-gets.txt` (kao `EndpointCoverageTest`).
- [ ] **Step 2: RED pa ispravci registracija u `NativeReflection`; GREEN.**
- [ ] **Step 3: Smoke testovi (`NativeImageSmokeIT`), svaki sa zabilježenim rezultatom:**
  - `startsAndStaysSmall`: `/q/health/ready` je `UP` u 10 s. Nakon 60 s mirovanja `docker stats` pokazuje ≤ 200 MiB (cilj iz spec §18 je 150 MiB; stvarna vrijednost ide u izvješće).
  - `initOverSshAndGit`: `init` uspije (age X25519 ključ, ed25519 SSH ključ, strogi `known_hosts`, JGit preko MINA-e na `ssh://`), a kontroler zatim klonira repo i `GET /api/status` ima `head`.
  - `loginArgon2`: prijava lokalnog admina i breakglassa (BouncyCastle Argon2).
  - `endpointPoliciesEnforced`: bez prijave 401; korisnik bez `cluster.settings` dobiva 403 s `code` na `GET /api/monitoring`; admin 200. `GET /api/rbac` vraća opsege kao tekst (`@JsonValue` na `Scope`).
  - `allGetsReturnJson`: za svaku putanju iz `smoke-gets.txt` admin dobiva 2xx ili očekivani 4xx s JSON tijelom, nikad 500 (nedostaje refleksija).
  - `ldapsWithCustomCa`: `POST /api/ldap/test` s PEM-om CA-a uspije (UnboundID, JSSE, PKCS12, `CertificateFactory`), a bez CA-a daje kontroliranu grešku certifikata.
  - `smtpAndWebhook`: probna obavijest stiže u mailpit (plain) i u echo s `X-Spaas-Timestamp` i potpisom. STARTTLS sa samopotpisanim certifikatom daje kontroliranu grešku „certifikat nije pouzdan“, ne 500 (vlastiti `X509ExtendedTrustManager` + sistemski cacerts).
  - `sseLogs`: tok logova servisa na edgeu (`text/event-stream`, `Multi`) daje bar jedan događaj u 20 s.
  - `resticInImage`: `docker exec … restic version` sadrži `0.18.1`.
- [ ] **Step 4: Build:** `dev/native-build.sh 0.9.0-native1`, zatim `-Dit.test=NativeImageSmokeIT -Dspaas.it.controller-image=spaas/controller:0.9.0-native1`. Svaki neuspjeh builda ili smoke testa ispravlja se u kodu ili konfiguraciji uz test koji ga hvata u JVM-u (Step 1), ako se može, pa ide novi build (najviše 3 ukupno).
- [ ] **Step 5: Čišćenje:** obrisati stare tagove `spaas/controller:0.9.0-native*` osim zadnjeg; `docker system df` je u izvješću.
- [ ] **Step 6: Commit:** `build(native): višefazni native build, smoke test i ispravci registracija`.

### Task 2: Prijevodi: jezgra (`Intl`, množina, RTL, fontovi, jezik korisnika)

**Files:**
- Create:
  - `lib/i18n/languages.ts`, `lib/i18n/locale.svelte.ts`, `lib/i18n/i18n.test.ts`
  - `lib/styles/rtl.test.ts`
  - `controller/src/main/resources/db/migration/V34__user_prefs.sql`
  - `auth/UserPrefs.java`, `i18n/Languages.java`, `api/PublicResource.java`
- Modify:
  - `lib/i18n/t.ts` (katalog po jeziku, lanac `lang → en → hr`, `tn` preko `Intl.PluralRules`)
  - `lib/i18n/hr.json`: sufiksi `_jedan` → `_one`, `_nekoliko` → `_few`; jednokratno, sve upotrebe `tn` ostaju iste
  - `lib/format.ts` i svi `'hr-HR'` u `metrics.ts`, `charts/scale.ts`, `charts/LineChart.svelte`, `services/UsageMeter.svelte`, `services/ServiceMetrics.svelte`, `nodes/NodeOverview.svelte`
  - CSS u `lib/styles/` i komponentama: fizička svojstva u logička (`margin-inline-start`, `inset-inline-end`, `text-align: start`…)
  - `app.html` (bez Google Fontsa); `package.json` (`@fontsource/jetbrains-mono`, `@fontsource/barlow-condensed`, zakucane verzije)
  - `routes/+layout.svelte` (jezik u izborniku korisnika, `lang` i `dir` na `<html>`); `routes/login/+page.svelte` (izbor jezika)
  - `auth/AuthResource.java` (`me.lang`, `PUT /api/auth/lang`), `rbac/AuthorizationFilter.java` (`VIEW_AS_WRITES` += `PUT /api/auth/lang`)
  - `repo/ClusterConfig.java`: `defaultLanguage` se provjerava protiv `Languages.SUPPORTED`. Nepoznata vrijednost se pri čitanju svodi na `hr` uz upozorenje, a ne ruši učitavanje.
- Test: `auth/UserPrefsTest.java`, `auth/AuthResourceTest.java` (dopuna), `api/PublicResourceTest.java`

**Interfaces:**
- Produces:
  - `type Lang = 'hr'|'en'|'zh'|'hi'|'es'|'fr'|'ar'|'pt'|'ru'|'de'|'ja'|'it'`
  - `LANGUAGES: readonly { code: Lang; name: string; locale: string; dir: 'ltr'|'rtl'; beta: boolean }[]`:
    - `name` je izvorni naziv iz mockupa (`LANGS`)
    - lokali: `hr-HR`, `en-GB`, `zh-CN`, `hi-IN`, `es-ES`, `fr-FR`, `ar-u-nu-latn`, `pt-BR`, `ru-RU`, `de-DE`, `ja-JP`, `it-IT`
    - `beta` je `false` samo za `hr` i `en`; `dir` je `rtl` samo za `ar`
  - `pickLang(user: string|null, stored: string|null, browser: readonly string[], cluster: string): Lang` (redoslijed iz odluke 2; `en-US` → `en`, `pt-PT` → `pt`)
  - `locale.svelte.ts`:
    - `export const locale = $state({ lang: 'hr' as Lang })`
    - `async function setLang(lang: Lang): Promise<void>`: lijeno učita katalog (`import.meta.glob('./*.json')`), postavi `document.documentElement.lang`, `dir` i `localStorage['spaas-lang']` (u `try/catch`)
    - `localeOf(lang): string`
  - `t(key, params?)` i `tn(key, n, params?)` (isti potpisi). `t` čita `locale.lang`, pa je reaktivan u predlošcima. `tn` bira `<ključ>_<kategorija>` prema `new Intl.PluralRules(localeOf(lang)).select(n)`, a bez takvog ključa uzima `<ključ>`.
  - `format.ts`:
    - `when(iso)`, `day(iso)`, `num(n: number, digits?: number)`, `pct(n)`, `bytes(n)`, `ago(iso: string, now?: number)`
    - `ago` koristi `Intl.RelativeTimeFormat(locale, { numeric: 'auto' })`
    - formateri se keširaju po lokalu
  - `V34__user_prefs.sql`: `user_prefs(username TEXT PRIMARY KEY, lang TEXT NOT NULL, updated_at TEXT NOT NULL)`
  - `UserPrefs`: `Optional<String> lang(String user)`, `void setLang(String user, String lang)`. Lokalni i LDAP korisnici koriste istu tablicu.
  - `Languages.SUPPORTED: List<String>` (12 kodova, istim redom kao u GUI-ju), `static boolean isSupported(String)`
  - `GET /api/auth/me` dobiva `lang` (jezik prijavljenog korisnika i u načinu „prikaži kao“; null kad ga nije birao)
  - `@AnyUser PUT /api/auth/lang {lang}`: 204; 422 `LANG_UNKNOWN`
  - `@Public GET /api/public`: `{setupRequired: false, defaultLanguage}`. Nikad ne baca: uz nedostupan repo vraća `hr`. `setupRequired` puni Task 11.
- **Pravila koja testovi ne određuju sami:**
  - Kod, logovi, editori composea i `.env`, diffovi i SVG grafovi dobivaju `dir="ltr"` i u arapskom.
  - Font stack je `'JetBrains Mono', ui-monospace, 'Noto Sans Mono CJK SC', 'Noto Sans Arabic', 'Noto Sans Devanagari', monospace`. CJK, arapski i devanagari fontovi se ne pakiraju (veličina); koriste se sistemski.

- [ ] **Step 1: Testovi:**
  - `i18n.test.ts`:
    - `fallsBackToEnglishThenCroatian` (ključ samo u `hr` vraća hrvatski; nepostojeći vraća sam ključ)
    - `pluralUsesIntlCategories`: `ru` 1/2/5/21 → `one/few/many/one`; `ar` 0/1/2/3/11/100 → `zero/one/two/few/many/other`; `ja` 5 → osnovni ključ; `hr` 1/2/5/11/21 kao dosad
    - `noLegacyPluralSuffixes` (u `hr.json` nema `_jedan` ni `_nekoliko`)
    - `setLangSetsHtmlLangAndDir` (`ar` → `dir=rtl`)
    - `pickLangOrder` (svih pet koraka redoslijeda)
    - `formatUsesLocale`: `day('2026-11-13')` je `13. 11. 2026.` u `hr`, `13/11/2026` u `en`, `13.11.2026` u `de`; `ar` daje latinične znamenke
    - `agoRelative`: −40 s → „prije 40 sekundi“ / „40 seconds ago“
  - `rtl.test.ts`, `noPhysicalProperties`: u `.svelte` i `.css` nema `margin-left|right`, `padding-left|right`, `left:`, `right:`, `border-left|right`, `text-align: left|right`, osim u retku s komentarom `rtl-ok`
  - Java:
    - `UserPrefsTest.roundTrip`
    - `AuthResourceTest`: `langRoundTrip`, `unknownLang422`, `langAllowedDuringViewAs` (204 i mijenja jezik prijavljenog korisnika), `meLangIsLoggedInUsers`
    - `PublicResourceTest`: `defaultLanguageWithoutAuth`, `brokenRepoGivesHr`
    - `ClusterConfigTest.unknownDefaultLanguageFallsBackToHr`
- [ ] **Step 2–4:** RED, implementacija, GREEN. Uz to `npm run check` i ručni pregled tri ekrana u `ar` i `ja` (snimke u izvješće).
- [ ] **Step 5: Commit:** `feat(i18n): jezgra prijevoda, Intl, RTL, lokalni fontovi i jezik korisnika`.

### Task 3: Prijevodi: katalozi za 12 jezika, kodovi grešaka, čišćenje zakucanog teksta

**Files:**
- Create:
  - `lib/i18n/en.json` (ručno)
  - `lib/i18n/{zh,hi,es,fr,ar,pt,ru,de,ja,it}.json` (strojni prijevod iz `en.json`)
  - `lib/i18n/catalog.test.ts`, `lib/i18n/noHardcodedText.test.ts`, `lib/i18n/allow-literals.txt`
  - `lib/i18n/error-codes.txt`, `lib/i18n/errorCodes.test.ts`
  - `controller/src/main/webui/scripts/i18n-missing.mjs` (`npm run i18n:missing`: ispiše ključeve koji fale po jeziku)
  - Java: `i18n/ErrorCodesTest.java`
- Modify:
  - `lib/errorInfo.ts` (`apiMessage(e: ApiError): { text: string; detail: string | null }`)
  - `routes/+layout.svelte`, `routes/login/+page.svelte` (oznaka „beta“ i napomena o strojnom prijevodu)
  - komponente koje imaju zakucan tekst (popis daje `noHardcodedText.test.ts`; poznati su `AccessTab.svelte` ` (LDAP)`, `—` i `users/+page.svelte` `LDAP`/`TOTP`/`MFA` iz review-a plana 7)
  - `package.json` (`i18n:missing`)

**Interfaces:**
- Consumes: `t`, `tn`, `LANGUAGES`, `localeOf` (Task 2)
- Produces:
  - `apiMessage(e)`: kad aktivni jezik nije `hr` i postoji `greska.kod.<CODE>`, `text` je prijevod, a `detail` hrvatska poruka poslužitelja. Inače je `text` poruka poslužitelja, a `detail` null.
  - `error-codes.txt`: abecedni popis svih kodova koje poslužitelj vraća. `ErrorCodesTest` ga izvlači iz izvora (`new Violation("X"`, `"code", "X"`, `CODE = "X"`, `ForbiddenException.*`) i uspoređuje; kod razlike zapisuje `target/error-codes.txt`.
- **Postupak strojnog prijevoda:**
  - Najprije se commita `en.json`. Zatim implementer (ili do 3 paralelna implementera, svaki s 3–4 jezika) prevodi `en.json` u ciljni jezik.
  - Placeholderi `{x}` ostaju doslovni, a za svaki ključ množine pišu se točno kategorije `Intl.PluralRules` tog jezika.
  - Tehnički pojmovi se ne prevode: Compose, `.env`, LDAP, TOTP, MFA, Caddy, WireGuard, Swarm, git, SSH, YAML, restic.
  - Svaki jezik je zaseban commit `i18n(<kod>): strojni prijevod (beta)`.

- [ ] **Step 1: Testovi:**
  - `catalog.test.ts`:
    - `allLanguagesSameKeys` (svih 12 ima točno ključeve iz `hr.json`, uz razliku samo u sufiksima množine)
    - `placeholdersMatch` (isti skup `{…}` kao `en`)
    - `pluralFormsComplete` (za svaki ključ množine sve kategorije jezika osim `other`, koji je osnovni ključ)
    - `noEmptyStrings`
    - `technicalTermsKept` (`Compose`, `LDAP`, `WireGuard` se pojavljuju gdje i u `en`)
  - `errorCodes.test.ts`, `everyCodeTranslatedInHrAndEn`
  - `noHardcodedText.test.ts`, `noLiteralTextInMarkup`: tekstni čvorovi i atributi `title|placeholder|aria-label|alt` u `.svelte` s barem jednim slovom izvan `{…}` padaju, osim riječi iz `allow-literals.txt`
  - Java: `ErrorCodesTest.committedListMatchesSources`
- [ ] **Step 2:** RED; `en.json`; ispravci zakucanog teksta i `greska.kod.*` u `hr.json` i `en.json`; GREEN za `hr` i `en`.
- [ ] **Step 3:** Strojni prijevodi po jezicima (commit po jeziku), dok `catalog.test.ts` ne prolazi za svih 12.
- [ ] **Step 4:** Izbornik korisnika i prijava: uz svaki beta jezik oznaka `beta` (`Chip`). Kad je beta jezik aktivan, u izborniku stoji redak „Strojni prijevod — ispravke su dobrodošle“ s poveznicom na `docs/guide/translations.md` (Task 14). Testovi u `layout.test.ts`: `betaChipOnMachineLanguages`, `noBetaOnHrEn`.
- [ ] **Step 5: Commit:** `feat(i18n): engleski i strojni prijevodi, kodovi grešaka, bez zakucanog teksta`.

### Task 4: Postavke → Klaster

**Files:**
- Create:
  - `api/ClusterSettingsResource.java`, `change/ClusterSettingsService.java`, `caddy/DnsProviders.java`
  - `routes/settings/cluster/+page.svelte`, `lib/settings/cluster.ts` (+ `cluster.test.ts`)
- Modify:
  - `caddy/CaddyfileRenderer.java` (`dns` blok po provideru)
  - `images/caddy/Dockerfile` (`caddy-dns/cloudflare`, `caddy-dns/route53`, zakucane verzije), `SpaasImages.java` (`CADDY` 0.6.0 + sha), `deploy/edge/caddy/compose.yml` (tag)
  - `repo/GitStoreProducer.java` (`<state-dir>/repo-url` ima prednost pred `spaas.repo-url`)
  - `sync/RepoWatcher.java` (`Optional<Instant> lastSyncAt()`: zadnji uspješni fetch)
  - `routes/settings/+layout.svelte` (stavka „Klaster“ prva)
  - `lib/api.ts`, `hr.json`, `en.json` (i ostalih 10 jezika po postupku iz Taska 3)
- Test: `api/ClusterSettingsResourceTest.java`, `caddy/CaddyfileRendererTest.java` (dopuna), `repo/GitStoreProducerTest.java`, `sync/RepoWatcherTest.java` (dopuna)

**Interfaces:**
- Produces:
  - `@Requires(CLUSTER_SETTINGS) GET /api/cluster/settings` → `ClusterSettingsView(String head, String name, String baseDomain, String acmeEmail, String tlsMode, String dnsProvider, boolean dnsTokenSet, String defaultLanguage, String network, String runtime, List<NodeRuntime> nodes, GitInfo git)`:
    - `runtime` je uvijek `"docker"`
    - `record NodeRuntime(String node, String dockerVersion)`
    - `record GitInfo(String url, String head, String syncedAt, String error)`
    - `dnsTokenSet` se čita s edgea (`test -s` na `.env` Caddyja, bez vrijednosti); kad edge nije dostupan, null
  - `@Requires(CLUSTER_SETTINGS) PUT /api/cluster/settings {expectedHead, baseDomain, acmeEmail, defaultLanguage}` → `{commit, warnings}`:
    - jedan commit: `cluster.yml` i ponovno renderirani Caddyfile kad se mijenja `baseDomain` ili `acmeEmail`
    - 409 kod zastarjelog HEAD-a; 422 `LANG_UNKNOWN` i `BASE_DOMAIN_INVALID`
    - upozorenje `SERVICES_ON_OLD_BASE {count}`: domene postojećih servisa se ne mijenjaju
  - `@Requires(CLUSTER_SETTINGS) PUT /api/cluster/settings/dns {expectedHead, provider, values}` → `{commit, jobId}`:
    - `provider` je iz `DnsProviders.SUPPORTED`
    - `values` su varijable providera; posao ih upiše u `.env` Caddyja na edgeu (SSH, stdin, 0600), commita `cluster.yml` i Caddyfile pa rekreira Caddy kroz postojeći `CaddyApplier` (promjena okoline traži rekreiranje)
    - stari Caddy image bez plugina daje 422 `CADDY_IMAGE_OUTDATED` uz poveznicu na nadogradnju Caddyja
  - `DnsProviders`: `record Provider(String id, String caddyName, List<String> envKeys)`, `SUPPORTED`:
    - `hetzner` [`DNS_API_TOKEN`]
    - `cloudflare` [`DNS_API_TOKEN`]
    - `route53` [`AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY`, `AWS_REGION`]
    - točnu sintaksu `dns` bloka za cloudflare i route53 provjeriti u README-u plugina (Context7 ili GitHub) i zapisati u Javadoc
  - `@Requires(CLUSTER_SETTINGS) POST /api/cluster/git-remote/probe {url}` → `{hostKey, fingerprint, reachable, empty, containsHead}`
  - `@Requires(CLUSTER_SETTINGS) POST /api/cluster/git-remote {url, hostKey, expectedHead}` → 202 `{restart: true}`:
    - dodaje potvrđeni ključ u `known_hosts`
    - novi remote mora biti prazan (tada se gura `main`) ili sadržavati trenutni HEAD
    - piše `<state-dir>/repo-url` (0600) i audit, a nakon odgovora `Quarkus.asyncExit(0)`; Docker ga ponovno pokreće s novim remoteom
    - 422 `REMOTE_DIVERGED`, `REMOTE_AUTH`
  - `RepoWatcher.lastSyncAt(): Optional<Instant>` (Task 13 ga stavlja u `/api/status`)
- **GUI:** sekcije Opće (bazna domena, ACME e-mail, zadani jezik), DNS (provider, polja s oznakom „postavljeno“, vrijednost se nikad ne prikazuje), Git (URL, HEAD, zadnja sinkronizacija, dijalog promjene s otiskom ključa i deploy ključem kontrolera), Runtime (Docker odabran; Podman i k3s onemogućeni uz „kasnije“; verzije Dockera po nodeu) i Mreža (samo prikaz; prekidač dodaje Task 6). Sve u stilu mockupa `setCluster`.

- [ ] **Step 1: Testovi:**
  - `ClusterSettingsResourceTest`:
    - `putBaseDomainRewritesCaddyfileInOneCommit`, `staleHead409`, `unknownLang422`, `viewAs403`
    - `dnsValuesNeverReturnedOrLogged` (vrijednost nije u odgovoru, auditu ni poruci posla)
    - `dnsUnsupportedProvider422`, `dnsOldCaddyImage422`
    - `gitProbeReturnsFingerprint`, `gitRemoteDivergedRefused`, `gitRemoteWritesStateUrl`
  - `CaddyfileRendererTest.dnsBlockPerProvider`
  - `GitStoreProducerTest.stateUrlOverridesConfig`
  - `RepoWatcherTest.lastSyncAtOnlyOnSuccess`
  - `cluster.test.ts`: `formRoundTrip`, `dnsShowsSetNotValue`, `runtimeOthersDisabled`, `gitChangeNeedsFingerprintConfirm`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`EndpointCoverageTest` i `EndpointPolicies`).
- [ ] **Step 5: Commit:** `feat(cluster): Postavke → Klaster (domena, jezik, DNS, git, runtime)`.

### Task 5: Swarm: model i prepisivanje (rizično, zajednički review s Taskom 6)

Čist kod bez SSH-a: što se piše u git za koju mrežu.

**Files:**
- Create: `net/NetworkRewrite.java`
- Modify:
  - `repo/ClusterConfig.java`: `Swarm swarm`, `NetworkMigration networkMigration`, `Integer formatVersion` (za Task 9, čitanje bez logike); novi konstruktor s dodanim poljima, stari pozivi ostaju
  - `compose/ComposeFile.java` (`withoutNetwork(String network)`)
  - `caddy/Upstreams.java` (vraća popis), `caddy/CaddyfileRenderer.java` (više upstreama)
  - `compose/ComposeValidator.java` (`isRemoteSwarm`, pravila za Swarm)
  - `change/ChangeChecks.java` (bez `NODE_NOT_EDGE_SWARM`), `change/ChangeService.java` (novi servis u Swarmu), `change/ServiceMove.java` (`movedCompose` u Swarmu)
  - `caddy/CaddyCompose.java` (Caddy na `spaas-overlay` kroz `extraNetworks` u Swarmu)
  - `NativeReflection.java`
- Test: `net/NetworkRewriteTest.java`, `caddy/UpstreamsTest.java`, `caddy/CaddyfileRendererTest.java`, `compose/ComposeValidatorTest.java`, `change/ChangeChecksTest.java`, `change/ServiceMoveTest.java` (dopune)

**Interfaces:**
- Produces:
  - `record Swarm(String addrPool, String overlaySubnet, Integer mtu, String overlay)`; zadano `10.248.0.0/16`, `10.249.0.0/24`, `1370`, `spaas-overlay`
  - `record NetworkMigration(String from, String to, List<String> pending, List<String> done, String failedNode, String error, String startedBy, String startedAt)`
  - `ComposeValidator.isRemoteSwarm(ClusterConfig, NodeConfig): boolean`
  - `NetworkRewrite.rewrite(ClusterState state, Map<String, byte[]> composes, ClusterConfig.Network to): Map<String, byte[]>`:
    - vraća samo promijenjene `services/<svc>/compose.yml`
    - **Swarm oblik** udaljenog izloženog kontejnera: na mreži `spaas-overlay` (`external: true`) i s objavom `<wgIp>:<hostPort>:<port>`
    - **WireGuard oblik:** samo objava, bez overlaya
    - servisi na edgeu, neupravljani i oni u usklađivanju se ne mijenjaju
  - `Upstreams.of(ServiceSpec, ClusterConfig, NodeConfig): List<String>`:
    - WireGuard ili edge: jedan upstream, kao dosad
    - Swarm: `<svc>-<kontejner>-1:<port>`
    - za vrijeme `networkMigration` s `to=swarm`, za node koji nije u `done`: `[overlay ime, wgIp:hostPort]`
  - `CaddyfileRenderer`: kad je upstreama više, piše `reverse_proxy a b { lb_policy first; lb_try_duration 5s; fail_duration 10s }` (sintaksu potvrditi u dokumentaciji Caddyja 2.11)
- **Pravila koja testovi ne određuju sami:**
  - `hostPort` se dodjeljuje i čuva u `app.yml` i u Swarm načinu (povratak bez gubitka).
  - Validator u Swarm načinu traži overlay na udaljenom izloženom kontejneru i dopušta (ne traži) objavu na wg0 s točno tim `hostPort`.
  - L4 objave ostaju na wg0 u oba načina.

- [ ] **Step 1: Testovi:**
  - `NetworkRewriteTest`:
    - `toSwarmAddsOverlayKeepsWgPublish`, `toWireguardRemovesOverlay`
    - `edgeServicesUntouched`, `unmanagedAndConvertingUntouched`
    - `roundTripIsByteIdentical` (wg → swarm → wg daje iste bajtove za generirane composeove)
    - `manualComposeCommentsKept`
  - `UpstreamsTest`: `swarmUsesContainerName`, `dualDuringMigrationUntilNodeDone`
  - `CaddyfileRendererTest.lbFirstWithTwoUpstreams`
  - `ComposeValidatorTest`: `swarmRemoteNeedsOverlay`, `swarmAllowsOwnWgPublishOnly`
  - `ChangeChecksTest.swarmAllowsRemoteNodes`
  - `ServiceMoveTest.movedComposeSwarm`
  - `ChangeServiceTest.newRemoteServiceInSwarmGetsOverlayAndHostPort`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(net): Swarm model i prepisivanje composeova i Caddyfilea`.

### Task 6: Swarm: prebacivanje node po node, povratak i GUI (rizično)

**Files:**
- Create:
  - `net/SwarmOps.java`, `net/NetworkPreflight.java`, `net/NetworkSwitchService.java`, `api/NetworkResource.java`
  - `lib/settings/NetworkSwitch.svelte` (+ test)
- Modify:
  - `attention/AttentionFeed.java` (`network-switch-failed`, `network-switch-interrupted`)
  - `routes/settings/cluster/+page.svelte` (sekcija Mreža s prekidačem); katalozi prijevoda
- Test: `net/SwarmOpsTest.java`, `net/NetworkPreflightTest.java`, `net/NetworkSwitchServiceTest.java`, `api/NetworkResourceTest.java`

**Interfaces:**
- Consumes: `NetworkRewrite.rewrite`, `Upstreams`, `ClusterConfig.Swarm/NetworkMigration` (Task 5); `NodeOps`, `JobService`, `ServiceDeployer`, `CaddyApplier`, `HttpsProbe`, `ContainerStatusCache`
- Produces:
  - `SwarmOps` (sve preko `NodeExecutor`):
    - `SwarmInfo info(NodeExecutor)` uz `record SwarmInfo(String state, String clusterId, String nodeId, boolean manager)` iz `docker info --format '{{json .Swarm}}'`
    - `String init(NodeExecutor edge, String wgIp, String addrPool)`: `docker swarm init --advertise-addr <wgIp> --listen-addr <wgIp>:2377 --data-path-addr <wgIp> --default-addr-pool <pool>`; vraća worker token (`docker swarm join-token -q worker`)
    - `void join(NodeExecutor, String token, String managerWgIp, String wgIp)`: `docker swarm join --token … --advertise-addr <wgIp> --data-path-addr <wgIp> <managerWgIp>:2377`
    - `void leave(NodeExecutor, boolean force)`
    - `void ensureOverlay(NodeExecutor edge, Swarm s)`: `docker network create -d overlay --attachable --subnet <overlaySubnet> --opt com.docker.network.driver.mtu=<mtu> spaas-overlay`, ako ga nema
    - `void removeOverlay(NodeExecutor edge)`
  - `NetworkPreflight.check(ClusterState, Network to): Preflight` uz `record Preflight(List<Problem> blockers, List<Problem> warnings, List<NodePlan> plan)`, `record Problem(String code, String node, String message)` i `record NodePlan(String node, List<String> services)`. Kodovi:
    - `NODE_UNREACHABLE`, `NO_WG_IP`, `DOCKER_TOO_OLD` (< 24)
    - `SWARM_FOREIGN` (node u swarmu kojemu `clusterId` nije zapisani `swarm.clusterId` iz git-a)
    - `SUBNET_OVERLAP` (pool ili overlay preklapa wg podmrežu, postojeću Dockerovu mrežu na nodeu (`docker network inspect`) ili rutu (`ip -4 route`))
    - `SERVICE_BUSY`, `MOVE_IN_PROGRESS`, `CONVERSION_IN_PROGRESS`, `MIGRATION_ACTIVE`
    - upozorenje `FIREWALL_DEFERRED` (node bez primijenjenog vatrozida: 4789/udp i 7946 mogli bi biti otvoreni prema internetu). Prebacivanje traži da ga admin izričito prihvati.
  - `NetworkSwitchService`:
    - `Preflight preflight(Network to)`
    - `String start(Network to, String expectedHead, List<String> acceptRisks, String user)` → id posla
    - `String resume(String expectedHead, String user)`
    - posao, kad je `to=swarm`:
      1. commit A pod RepoLockom: `cluster.yml` (`network: swarm`, `networkMigration`, `swarm.clusterId` nakon inita), prepisani composeovi i Caddyfile s dvostrukim upstreamima, poruka `mreža: prijelaz na swarm`
      2. `init` na edgeu i `ensureOverlay`
      3. Caddy na overlay i primjena (kratki prekid HTTP-a zapisan u planu)
      4. za svaki node redom (NodeOps): `join`, `docker compose up -d` servisa noda, zdravlje kontejnera i HTTPS proba kroz edge, mali commit `mreža: <node> prebačen` (`done`)
      5. završni commit bez `networkMigration`, s jednim upstreamom
    - posao, kad je `to=wireguard`:
      1. commit A: `network: wireguard`, composeovi bez overlaya, Caddyfile s wg upstreamima (rade odmah)
      2. po nodeu `up -d` pa `leave`
      3. na kraju edge: `removeOverlay` i `leave --force`
      4. završni commit
    - greška na nodeu: posao staje, `failedNode` i `error` idu u commit, uz pažnju `network-switch-failed`
    - pri pokretanju kontrolera s `networkMigration` bez posla: pažnja `network-switch-interrupted`, bez automatskog nastavka
  - `@Requires(CLUSTER_SETTINGS)`:
    - `GET /api/cluster/network/preflight?to=`
    - `POST /api/cluster/network {to, expectedHead, acceptRisks}` → `{jobId}`
    - `POST /api/cluster/network/resume {expectedHead}` → `{jobId}`
    - view-as 403
- **GUI:**
  - radio WireGuard / Swarm overlay
  - dijalog s rezultatom provjere (blokade crveno, upozorenja s kvačicom prihvaćanja) i planom po nodeu (servisi, kratki prekid po servisu)
  - potvrda upisom imena klastera
  - koraci posla (`JobSteps`)
  - banner dok traje ili nakon neuspjeha, s gumbima „Nastavi“ i „Vrati na …“

- [ ] **Step 1: Testovi (`RecordingExecutor`, `RepoLock`):**
  - `SwarmOpsTest.commandsExact`
  - `NetworkPreflightTest`: `preflightRejectsOverlappingPool`, `foreignSwarmRefused`, `ownSwarmAccepted`, `deferredFirewallNeedsAcceptedRisk`, `busyServiceBlocks`
  - `NetworkSwitchServiceTest`:
    - `oneCommitRewritesComposesCaddyAndCluster`
    - `appliesNodeByNodeUnderNodeOps` (redoslijed brava NodeOps → RepoLock; RepoLock se ne drži za SSH)
    - `stopsOnFailedNodeAndRecordsFailure`, `resumeContinuesFromPending`, `revertToWireguardFromPartialSwarm`
    - `joinTokenNeverInJobMessagesOrLogs`
    - `restartWithMigrationRaisesAttention`
    - `finalCommitRemovesMigrationAndDualUpstreams`
  - `NetworkResourceTest`: `viewAs403`, `staleHead409`, `unacceptedRisk422`
  - `NetworkSwitch.test.ts`: `blockersDisableConfirm`, `risksNeedCheckbox`, `typedNameRequired`, `resumeBannerShown`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`EndpointPolicies`).
- [ ] **Step 5: Commit:** `feat(net): prebacivanje WireGuard ↔ Swarm node po node, s povratkom`.

### Task 7: Agent način: kolektor šalje preko wg0 (rizično)

**Files:**
- Create:
  - `agent/AgentKeys.java`, `agent/AgentAuth.java`, `agent/AgentListener.java`, `agent/AgentEvents.java`
  - `agent/DockerEvent.java`, `adopt/NodeModeService.java` (uz postojeći `adopt/NodeService.java`)
- Modify:
  - `metrics/MetricsCollector.java` (`ingest`; u agent načinu SSH rezerva svakih `spaas.agent.ssh-fallback=10m`; `NodeHealth` dobiva `mode` i `agentLastPush`)
  - `deploy/ContainerStatusCache.java` (`void apply(String node, DockerEvent e)`)
  - `change/SshNodeExecutors.java` (`AGENT` se prihvaća; naredbe idu SSH-om)
  - `backup/BackupInstaller.java` (`.env` noda: `SPAAS_AGENT_URL`, `SPAAS_NODE`; ključ u `/etc/spaas/agent/key`)
  - `provision/ProvisionService.java` i `api/dto/AddNodeRequest.java` (`String nodeMode`: `ssh|agent`, zadano `ssh`)
  - `api/NodeResource.java` (`PUT /api/nodes/{n}/mode`)
  - `images/node/spaas-metrics` (push i događaji), `images/node/Dockerfile` (+ `openssl`)
  - `deploy/node/compose.yml` (mount `/etc/spaas/agent:ro`, okolina, tag 0.6.0); `deploy/edge/spaas/compose.yml` (port 7080)
  - `SpaasImages.java` (`NODE` 0.6.0 + sha), `application.properties` (`spaas.agent.*`), `NativeReflection.java`
- Test: `agent/AgentListenerTest.java`, `agent/AgentAuthTest.java`, `agent/AgentEventsTest.java`, `metrics/MetricsCollectorTest.java`, `metrics/CollectorScriptTest.java`, `api/NodeResourceTest.java`, `backup/NodeImageIT.java` (dopune)

**Interfaces:**
- Consumes: `SampleParser`, `MetricsStore`, `LatestMetrics` (plan 8); `AgeCrypto`/`Recipients` (tajne); `ClusterState`
- Produces:
  - `AgentKeys`: `byte[] key(String node)` (dešifrira `secrets/agent/<node>.age`, keš se briše promjenom HEAD-a), `static String generate()` (32 nasumična bajta, base64)
  - `AgentAuth.verify(String node, String ts, String signature, byte[] body, String remoteIp, long now): Result`:
    - `enum Result { OK, UNKNOWN_NODE, NOT_AGENT, IP_MISMATCH, STALE, BAD_SIGNATURE, REPLAY }`
    - potpis je `v1=<hex HMAC-SHA256(key, ts + "." + body)>`, timestamp do ±300 s
    - replay: LRU zadnjih 10 min po potpisu (najviše 10 000 zapisa)
    - usporedba u konstantnom vremenu
  - `AgentListener` (`@Startup`, `spaas.agent.enabled=true`, `spaas.agent.port=7080`): Vert.x `HttpServer` samo s dvije rute:
    - `POST /agent/v1/samples` (tijelo je gzip uzoraka iz plana 8, najviše 2 MiB)
    - `POST /agent/v1/events` (JSON lines, najviše 256 KiB)
    - zaglavlja `X-Spaas-Node`, `X-Spaas-Timestamp`, `X-Spaas-Signature`
    - odgovori: 204; 401 (svi neuspjesi autentikacije, isto tijelo `{"error":"unauthorized"}`); 409 replay; 413; 429 (više od 4 zahtjeva u sekundi po nodeu); sve ostalo 404
    - bez sesije, CSRF-a i GUI-ja
  - `MetricsCollector.ingest(String node, BufferedReader samples, String source): ReadResult`: izvučeno iz `readNode`, dijele ga SSH i agent. Kursor ide samo naprijed, a upis je idempotentan (`INSERT OR IGNORE`).
  - `record DockerEvent(long ts, String action, String containerId, String name, String project, String service, String health)`; `AgentEvents.accept(String node, List<DockerEvent>)` → `ContainerStatusCache.apply`
  - `@Requires(NODE_MANAGE, CLUSTER) PUT /api/nodes/{n}/mode {mode, expectedHead}` → `{commit, jobId, warnings}`:
    - jedan commit: `nodes/<n>.yml` (`mode`) i `secrets/agent/<n>.age` (agent) ili brisanje te datoteke (ssh)
    - posao (NodeOps): ključ na nod (stdin, 0600), novi `.env` noda, `docker compose up -d metrics`
    - 422 `AGENT_NOT_ON_EDGE`, `NO_WG_IP`
    - upozorenje `AGENT_PORT_PUBLIC` kad edge ima vatrozid `deferred`
  - kolektor (`spaas-metrics run`) s `SPAAS_AGENT_URL` i ključem:
    - interval je 5 s
    - nakon upisa uzorka šalje ga s `wget -q -T 5 --header … --post-file`, a kod 2xx briše datoteku (inače ostaje za SSH rezervu)
    - u pozadini radi `docker events --format '{{json .}}' --filter type=container --filter event=start --filter event=die --filter event=oom --filter event=health_status`, skuplja događaje 1 s pa ih šalje
    - HMAC se računa s `openssl dgst -sha256 -hmac`
  - `deploy/edge/spaas/compose.yml`: `ports: ["${SPAAS_AGENT_BIND:-0.0.0.0}:7080:7080"]`. Na edgeu koji je pripremio spaas DNAT filter (`BootstrapRenderer`) već pušta nove veze samo s wg0, a izvorna IP adresa se uvijek provjerava.

- [ ] **Step 1: Testovi:**
  - `AgentAuthTest`: `validSignature`, `constantTimeCompare`, `replayDetected`, `staleTimestamp`
  - `AgentListenerTest` (Vert.x klijent na slučajnom portu):
    - `validSampleIngested`
    - `wrongSignature401`, `ipMismatch401`, `sshModeNode401`
    - `replay409`, `oversized413`, `rateLimited429`
    - `unknownPath404`
    - `errorBodyNeverEchoesKey`
  - `MetricsCollectorTest`: `pushThenSshFallbackNoDuplicates`, `agentLastPushInHealth`, `sshFallbackIntervalInAgentMode`
  - `AgentEventsTest`: `dieMarksContainerDown`, `healthStatusUpdatesCache`
  - `CollectorScriptTest`: `pushesAndDeletesOnSuccess`, `keepsSampleOnFailure`, `signatureMatchesJava` (bash `openssl` potpis prolazi `AgentAuth`), `eventsBatchedPerSecond`
  - `NodeResourceTest`: `modeSwitchOneCommitWithEncryptedKey`, `edgeRefused422`, `switchBackRemovesSecretAndKeyFile`, `viewAs403`, `deferredEdgeWarnsPublicPort`
  - `ProvisionServiceTest.wizardAgentModeInstallsKey`
  - `NodeImageIT` za 0.6.0 (`openssl` postoji, kolektor radi u agent načinu prema lažnom primatelju)
- [ ] **Step 2–4:** RED, implementacija, GREEN (`SpaasImagesTest` daje novi sha; `EndpointPolicies`).
- [ ] **Step 5: Commit:** `feat(agent): metrike i događaji uživo preko wg0, način po nodeu`.

### Task 8: Agent u GUI-ju: čarobnjak, način noda, LED

**Files:**
- Modify:
  - `lib/nodes/NodeWizard.svelte` (radio „Način: samo SSH / agent“, zadano SSH; u pregledu „spaas agent: ključ noda + kolektor u načinu agenta“)
  - `lib/nodes/NodeSystem.svelte` („Način rada“ s prekidačem, potvrdom i upozorenjima)
  - `lib/nodes/NodeOverview.svelte` (četvrti LED na kućištu)
  - `routes/nodes/+page.svelte` (stupac i filter „način“)
  - `lib/nodes/nodes.ts`, `lib/api.ts`, katalozi prijevoda
- Test: `lib/nodes/nodes.test.ts`, `NodeWizard`/`NodeOverview` testovi (dopune)

**Interfaces:**
- Consumes: `PUT /api/nodes/{n}/mode`, `AddNodeRequest.nodeMode`, `NodeHealth.mode/agentLastPush` (Task 7)
- Produces: `modeLed(mode: 'ssh'|'agent', lastPush: string|null, now: number): 'ok'|'warn'|'off'`. SSH daje `off`; agent s pushem unutar 30 s `ok`; agent bez pusha dulje od 60 s ili nikad `warn`. Između 30 i 60 s ostaje prethodno stanje (`ok`).

- [ ] **Step 1: Testovi:** `modeLedStates`, `wizardSendsNodeMode`, `modeSwitchConfirmShowsWarnings`, `edgeHasNoAgentSwitch`, `nodesFilterByMode`, `viewAsDisablesSwitch`.
- [ ] **Step 2–4:** RED, implementacija, GREEN (`npm run check`).
- [ ] **Step 5: Commit:** `feat(gui): agent način u čarobnjaku, na nodeu i LED na kućištu`.

### Kontrolna točka 9a

- [ ] Puni unit suite, vitest i `svelte-check` (ne istovremeno). Rezultati idu u ledger.
- [ ] Kratko izvješće korisniku: native rezultat (memorija u mirovanju, što je ispravljeno), jezici, Swarm i agent. Zatim 9b.

---

# Plan 9b

### Task 9: Verzija formata repoa i migracije

**Files:**
- Create:
  - `repo/RepoFormat.java`, `repo/RepoMigration.java`, `repo/MigrationContext.java`, `repo/RepoMigrator.java`
  - `repo/RepoFormatGuard.java`, `repo/RepoFormatNewerException.java`, `repo/migrations/M1To2.java`
- Modify:
  - `change/CommitPush.java` (poziva `RepoFormatGuard.checkWritable()` prije svakog commita)
  - `sync/RepoWatcher.java` (noviji format: ne primjenjuje, pažnja)
  - `api/ErrorMapper.java` (409 `REPO_FORMAT_NEWER`), `attention/AttentionFeed.java`
  - `controller/src/main/docker/Dockerfile.native` (`ARG REPO_FORMAT=2`, labela `net.slavus.spaas.repo-format`)
- Test: `repo/RepoMigratorTest.java`, `repo/RepoFormatGuardTest.java`, `repo/DockerfileLabelTest.java`

**Interfaces:**
- Produces:
  - `RepoFormat.CURRENT = 2`; `static int of(ClusterConfig c)` (null → 1)
  - `interface RepoMigration { int from(); String title(); void apply(MigrationContext ctx); }`
  - `MigrationContext`: `Optional<byte[]> read(String path)`, `void write(String path, byte[] b)`, `void delete(String path)`, `List<String> list(String prefix)`
  - `M1To2`: `formatVersion: 2` u `cluster.yml`; u `nodes/*.yml` bez `mode` upisuje `mode: ssh`
  - `RepoMigrator`:
    - `@Startup` i nakon svakog uspješnog fetcha kad je format repoa manji od `CURRENT`
    - `MigrationResult migrate()`: jedan commit `spaas: format repoa N → M` s trailerom `Spaas-Repo-Format: N->M` (sve migracije lanca u istom commitu), push; greška daje pažnju `repo-format-migration-failed`, a repo ostaje netaknut
    - `boolean revertAfterRollback(String headBefore)`: vraća (`git revert`, jedan commit `spaas: vraćen format repoa nakon neuspjele nadogradnje`) commitove nakon `headBefore` s trailerom `Spaas-Repo-Format`, ali samo ako nijedan kasniji commit ne dira iste datoteke; inače `false`
    - `boolean done()` (za spremnost u Tasku 12)
  - `RepoFormatGuard.checkWritable()`: baca `RepoFormatNewerException` kad je format repoa veći od `CURRENT`. Kontroler tada radi samo za čitanje, uz pažnju `repo-format-newer` s uputom iz `docs/guide/upgrade.md`.

- [ ] **Step 1: Testovi:**
  - `RepoMigratorTest`:
    - `migratesInOneCommitWithTrailer`, `idempotent`
    - `chainAppliesInOrder` (sintetske migracije 1→2→3)
    - `failureLeavesRepoUntouched`
    - `revertAfterRollbackOnlyMigrationCommits`, `revertRefusedWhenLaterCommitsTouchSameFiles`
  - `RepoFormatGuardTest`: `newerFormatBlocksWrites409`, `watcherDoesNotApplyNewerFormat`
  - `DockerfileLabelTest.repoFormatArgEqualsCurrent`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(repo): verzija formata repoa i migracije`.

### Task 10: Distribucija imageova: registry, povlačenje, release (rizično)

**Files:**
- Create:
  - `deploy/ImageEnsure.java`
  - `.github/workflows/release.yml`
  - `dev/release-images.sh` (lokalno isto što radi workflow, za provjeru bez GitHuba)
- Modify:
  - `SpaasImages.java`: imena `<prefiks>/spaas-node:0.6.0`, `<prefiks>/spaas-caddy:0.6.0`, `CONTROLLER_REPO`; prefiks iz `spaas.images.prefix`, zadano `ghcr.io/slavus`
  - `backup/BackupInstaller.java` i `caddy/CaddyImageUpgrade.java` (koriste `ImageEnsure`)
  - `api/NodeResource.java` i `api/BackupResource.java`: instalacija `spaas-node` ide u posao, ne u HTTP zahtjev (odgođeno iz plana 3)
  - `deploy/node/compose.yml`, `deploy/edge/caddy/compose.yml`, `deploy/edge/spaas/compose.yml` (`image: ${SPAAS_CONTROLLER_IMAGE:?}`)
  - `controller/src/main/docker/Dockerfile.native` (`COPY deploy/ /work/deploy/` za instalaciju)
- Test: `deploy/ImageEnsureTest.java`, `SpaasImagesTest.java`, `api/NodeResourceTest.java`, `api/BackupResourceTest.java` (dopune), `backup/NodeImageIT.java`

**Interfaces:**
- Produces:
  - `ImageEnsure.ensure(NodeExecutor ex, String image, Supplier<Map<String, byte[]>> context, Consumer<String> log): Outcome` uz `enum Outcome { PRESENT, PULLED, BUILT }`:
    1. `docker image inspect` → `PRESENT`
    2. `docker pull` (timeout 5 min) → `PULLED`
    3. build iz ugrađenog konteksta (dosadašnji put) i tag s registry imenom → `BUILT`
    - greške svih koraka idu u jednu poruku
  - `POST /api/nodes` i `PUT /api/backup/target` vraćaju `jobId` posla instalacije umjesto da čekaju build
  - `release.yml` na tag `v*`:
    - `Dockerfile.native` (amd64 na `ubuntu-latest`, arm64 na `ubuntu-24.04-arm`), `images/node`, `images/caddy`
    - push na GHCR kao multi-arch manifest
    - tagovi: kontroler `<verzija>` i `latest`; node i caddy prema konstantama iz `SpaasImages` (skripta ih čita grepom)
    - release s `install.sh` i `SHA256SUMS`
  - `dev/release-images.sh <verzija> [--push]`: isto lokalno, samo za trenutnu arhitekturu; bez `--push` samo gradi i tagira
- **Pravila:**
  - Postojeći nodeovi sa `spaas/node:0.5.0` prelaze na novo ime kroz postojeće automatsko uvođenje (`CollectorRollout`, jedan po jedan, bez backupa u tijeku).
  - Stari image se ne briše (možda ga koristi nešto drugo).

- [ ] **Step 1: Testovi:**
  - `ImageEnsureTest`: `presentImageUsed`, `pullsWhenMissing`, `buildsWhenPullFails`, `pullTimeoutFallsBackToBuild`, `errorsCombined`
  - `SpaasImagesTest.prefixFromConfig`
  - `NodeResourceTest.addNodeDoesNotBuildInRequest`, `BackupResourceTest.targetPutReturnsJob`
  - `NodeImageIT` s novim imenom
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5:** `dev/release-images.sh 0.9.0` bez pusha prolazi lokalno; zatim se brišu samo imageovi koje je taj build stvorio (po tagu ili labeli; nikad globalni `docker image prune`/`docker builder prune`, vidi Task 1). `release.yml` se ne može pokrenuti lokalno; to se zapisuje u ostatke za prvi pravi release.
- [ ] **Step 6: Commit:** `feat(dist): imageovi iz registryja, instalacija noda u poslu, release workflow`.

### Task 11: Instalacija jednom naredbom i način postavljanja (rizično)

**Files:**
- Create:
  - `deploy/install/install.sh`
  - `init/ClusterInit.java` (logika iz `InitCommand.init`), `init/InitOptions.java`
  - `setup/SetupState.java`, `setup/SetupResource.java`, `setup/SetupService.java`
  - `routes/setup/+page.svelte`, `lib/setup.ts` (+ test)
- Modify:
  - `init/InitCommand.java` (`keygen`; `init` poziva `ClusterInit`)
  - `api/PublicResource.java` (`setupRequired`)
  - `deploy/edge/spaas/compose.yml` (`127.0.0.1:8080:8080`, komentar „datoteku održava spaas“, `env_file: .env`)
  - `routes/+layout.ts` / `+layout.svelte` (`setupRequired` → `/setup`)
  - `rbac/AuthorizationFilter.java` (`/api/setup/*` je `@Public`, uz vlastiti token)
- Test: `setup/SetupResourceTest.java`, `init/ClusterInitTest.java` (preseljeni `InitCommandTest`), `deploy/InstallScriptTest.java`, `lib/setup.test.ts`

**Interfaces:**
- Produces:
  - `install.sh [--yes] [--base-path /services] [--controller-image <ref>] [--images-archive <tar>] [--base-domain … --acme-email … --dns-provider … --repo … --tls internal]`:
    1. root i podržan OS (Ubuntu 22.04/24.04, Debian 12, Rocky/Alma 9), inače izlaz 2
    2. ako postoji `/opt/spaas/compose.yml`: samo provjera da kontroler radi i ispis stanja (izlaz 0, bez izmjena)
    3. Docker iz službenog repoa distribucije, samo ako ga nema; postojeći Docker se ne nadograđuje
    4. imageovi: `docker load -i` ili `docker pull`
    5. mreža `edge`, ako je nema; direktoriji; datoteke iz imagea kontrolera (`docker create` + `docker cp /work/deploy/…`). `deploy/edge/caddy` se kopira samo kad `<base>/caddy` ne postoji i portovi 80/443 su slobodni; inače se ispisuje put „Postojeći server“ (`docs/guide/install.md`).
    6. `docker compose run --rm controller keygen` → javni ključ ide jednom u `/root/.ssh/authorized_keys` (redak s komentarom `spaas-controller`); `sshd -T` mora dopuštati ključ za root, inače izlaz 4 s uputom
    7. bez zastavica `init`: token postavljanja (32 bajta, base64url) u `/opt/spaas/.env` (0600), `docker compose up -d`, čekanje spremnosti, ispis `ssh -L 8080:127.0.0.1:8080 root@<ip>` i `http://localhost:8080/setup#<token>`
    8. sa zastavicama: `docker compose run --rm controller init …`, Caddy i kontroler `up -d`, ispis deploy ključa
    - `SPAAS_ROOT` i `SPAAS_INSTALL_DRY_RUN=1` su samo za testove
  - `spaas keygen`: stvara `id_ed25519` ako ga nema i ispisuje javni ključ
  - `ClusterInit.run(InitOptions o, Path keysDir, Path stateDir, HostKeyProbe probe, PrintStream out): Result` uz `record Result(int exit, String commit, String sshPublicKey, String error)`. `InitCommand.init` je tanki omotač.
  - `SetupState`: `boolean required()` (nema repo URL-a ni u `spaas.repo-url` ni u `<state>/repo-url`, i nema `<state>/setup.done`); `boolean tokenMatches(String)` (konstantno vrijeme, token iz `SPAAS_SETUP_TOKEN`)
  - `@Public` pod `/api/setup`; svi traže zaglavlje `X-Spaas-Setup-Token`, daju 404 kad postavljanje nije potrebno i najviše 5 zahtjeva u minuti (429):
    - `GET /api/setup` → `{sshPublicKey, basePath, edgeAddress}`
    - `POST /api/setup/repo-probe {repo}` → `{hostKey, fingerprint}`
    - `POST /api/setup {baseDomain, acmeEmail, tls, dnsProvider, dnsValues, repo, repoHostKey, adminPassword, language}` → 202:
      - `ClusterInit` s potvrđenim host ključem; neuspjelo kloniranje zbog autentikacije daje 422 `REPO_AUTH` („dodaj deploy ključ“)
      - Caddy datoteke na edge preko SSH-a (`<base>/caddy/{compose.yml,.env,conf/Caddyfile}`) i `docker compose up -d`
      - lozinka admina, `language` kao zadani jezik klastera, `<state>/repo-url`, `<state>/setup.done`, audit
      - zatim `Quarkus.asyncExit(0)`; Docker ga ponovno pokreće u normalnom načinu
  - `GET /api/public` → `setupRequired` iz `SetupState`
  - GUI `/setup` (bez zaglavlja aplikacije): token iz fragmenta ide u zaglavlje i ne šalje se u URL-u.
    - koraci: 1 domena i TLS; 2 DNS; 3 git (otisak s potvrdom, deploy ključ s „kopiraj“, „provjeri“); 4 lozinka admina i jezik; 5 pregled
    - zatim čeka da `GET /api/public` vrati `setupRequired: false` i preusmjerava na prijavu

- [ ] **Step 1: Testovi:**
  - `SetupResourceTest`:
    - `notFoundWhenConfigured`, `wrongToken401`, `rateLimited429`
    - `setupWritesRepoUrlEdgeFilesAndPassword` (`RecordingExecutor`)
    - `repoAuthFailure422`, `tokenSingleUse`, `dnsValuesNeverInAuditOrLog`
  - `ClusterInitTest` (dosadašnji slučajevi `InitCommandTest`)
  - `InstallScriptTest` (bash sa zamjenskim `docker`, `sshd`, `systemctl` na `PATH`-u i `SPAAS_ROOT` u privremenom direktoriju):
    - `freshServerPlan`, `rerunIsNoop`
    - `existingCaddyNotTouched`, `foreignPort443SkipsCaddy`
    - `authorizedKeyAddedOnce`, `sshdWithoutRootKeyStops`, `unsupportedOsRefused`
    - `envFileMode0600`
  - `setup.test.ts`: `tokenFromFragmentToHeader`, `fingerprintMustBeConfirmed`, `waitsForRestart`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`sh -n deploy/install/install.sh`; `EndpointPolicies`).
- [ ] **Step 5: Commit:** `feat(install): instalacija jednom naredbom i čarobnjak postavljanja`.

### Task 12: Nadogradnja samog spaasa, s povratkom (rizično)

**Files:**
- Create:
  - `system/SpaasVersion.java`, `system/SelfUpgradeService.java`, `system/SelfUpgradeMarker.java`
  - `system/StartupReadiness.java`, `api/SystemResource.java`
  - `images/node/spaas-self-upgrade`
  - `lib/settings/SpaasUpgrade.svelte` (+ test)
- Modify:
  - `images/node/Dockerfile` (`COPY spaas-self-upgrade`, ista oznaka 0.6.0, novi sha)
  - `application.properties` (`quarkus.flyway.metrics.ignore-migration-patterns=*:future`, `quarkus.application.version`, `spaas.self.compose-dir=/opt/spaas`)
  - `attention/AttentionFeed.java` (`self-upgrade-rolled-back`, `self-upgrade-done` kao info 24 h)
  - `routes/settings/cluster/+page.svelte` (sekcija „Verzija spaasa“); katalozi prijevoda
- Test: `system/SelfUpgradeServiceTest.java`, `system/SelfUpgradeMarkerTest.java`, `system/StartupReadinessTest.java`, `system/SelfUpgradeScriptTest.java`, `lib/settings/SpaasUpgrade.test.ts`

**Interfaces:**
- Consumes: `RegistryClient`, `TagCache`, `TagScheme`, `ImageRef` (plan 6); `RepoMigrator.done()` i `revertAfterRollback` (Task 9); `SpaasImages.CONTROLLER_REPO` (Task 10); `JobService`, `NodeExecutors` (edge)
- Produces:
  - `SpaasVersion.current(): String`, `image(): String` (iz `SPAAS_CONTROLLER_IMAGE`)
  - `SelfUpgradeService`:
    - `Options options()`: trenutna verzija i noviji semver tagovi, bez pre-releasea
    - `Plan plan(String tag)`: koraci i blokade `JOBS_RUNNING`, `SERVICE_BUSY`, `NETWORK_MIGRATION_ACTIVE`, `DISK_LOW` (slobodno manje od 2× `spaas.db` + 200 MB), `NOT_NEWER`
    - `String start(String tag, String expectedHead, String user)`: posao:
      1. `docker pull` na edgeu i labela `net.slavus.spaas.repo-format`; manja od trenutnog formata daje 422 `REPO_FORMAT_OLDER`
      2. `VACUUM INTO <state>/upgrade/<id>/spaas.db`, kopija ključeva u `<state>/upgrade/<id>/keys/` (0700)
      3. zapis `<state>/self-upgrade.json` `{id, from, to, fromImage, toImage, headBefore, backupDir, status: "pending", startedAt, user}` i audit
      4. preko SSH-a na edgeu: `docker run -d --rm --name spaas-self-upgrade --network edge -v /var/run/docker.sock:/var/run/docker.sock -v <composeDir>:<composeDir> <SpaasImages.NODE> spaas-self-upgrade <composeDir> <id> <toImage>`
      5. posao završava porukom „kontroler se ponovno pokreće“
  - `spaas-self-upgrade <dir> <id> <image>`:
    - `flock` (drugi istovremeni poziv izlazi s 3); log u `<dir>/_data/state/upgrade/<id>/helper.log`
    - spremi stari `SPAAS_CONTROLLER_IMAGE` i `compose.yml`; novi `compose.yml` iz novog imagea (`/work/deploy/edge/spaas/compose.yml`); novi image u `.env`
    - `docker compose -p spaas up -d controller`, pa ispitivanje `http://spaas-controller-1:8080/q/health/ready` do `SPAAS_UPGRADE_TIMEOUT=300` s; uspjeh su 3 uzastopna `UP`, i tada status `done`
    - neuspjeh:
      1. `stop controller`
      2. vrati `.env` i `compose.yml`
      3. kopira backup `spaas.db` (briše `-wal` i `-shm`)
      4. `up -d` i ponovno čekanje spremnosti
      5. status `rolled-back` s razlogom, a zadnjih 50 redaka loga kontrolera ide u `failed.log`
    - dira samo servis `controller` projekta `spaas`
  - `SelfUpgradeMarker.onStart()`:
    - `pending` i verzija `to`: nakon spremnosti status `done` i audit
    - `rolled-back`: pažnja `self-upgrade-rolled-back` s razlogom, audit, `RepoMigrator.revertAfterRollback(headBefore)`
    - čuvaju se zadnja 3 direktorija `upgrade/`
  - `StartupReadiness` (`@Readiness`): DOWN dok Flyway i `RepoMigrator` nisu gotovi. Noviji format repoa je UP (samo za čitanje), da povratak može uspjeti.
  - `@Requires(CLUSTER_SETTINGS)`:
    - `GET /api/system/upgrade` → `{current, options, marker}`
    - `GET /api/system/upgrade/plan?tag=`
    - `POST /api/system/upgrade {tag, expectedHead}` → `{jobId}`
    - view-as 403
  - GUI „Verzija spaasa“:
    - trenutna verzija, dostupni tagovi, „Osvježi“
    - dijalog s planom i blokadama te upozorenjem „GUI je nedostupan oko minutu“
    - ekran čekanja koji ispituje `GET /api/public`
    - rezultat kao toast (Task 13) ili banner s razlogom povratka
- **Napomena:** nova verzija kontrolera može donijeti nove `SpaasImages.NODE` i `CADDY`. Njih uvode postojeći `CollectorRollout` i nadogradnja Caddyja (pažnja), ne pomoćni kontejner.

- [ ] **Step 1: Testovi:**
  - `SelfUpgradeServiceTest`:
    - `refusesWhileJobsRunning`, `refusesNotNewerTag`
    - `backupBeforeHelper` (redoslijed: pull, backup, zapis, pomoćni kontejner)
    - `helperCommandExact`, `olderRepoFormatImageRefused`, `viewAs403`
  - `SelfUpgradeMarkerTest`: `pendingBecomesDoneOnNewVersion`, `rolledBackRaisesAttentionAndRevertsFormat`, `keepsLastThreeBackups`
  - `StartupReadinessTest`: `downUntilMigrated`, `upWhenFormatNewer`
  - `SelfUpgradeScriptTest` (bash sa zamjenskim `docker` i `wget`):
    - `successKeepsNewImage`
    - `unhealthyRollsBackEnvComposeAndDb`
    - `secondRunLocked`
    - `neverTouchesOtherContainers` (zamjenski `docker` bilježi pozive)
  - `SpaasUpgrade.test.ts`: `planBlockersShown`, `waitsAndShowsResult`, `rolledBackBanner`
- [ ] **Step 2–4:** RED, implementacija, GREEN (`SpaasImagesTest` daje sha, `EndpointPolicies`).
- [ ] **Step 5: Commit:** `feat(system): nadogradnja samog spaasa s backupom i povratkom`.

### Task 13: Dorada sučelja: Ctrl+K, toastovi, zaglavlje, podnožje topologije

**Files:**
- Create:
  - `lib/palette.ts` (+ test), `lib/ui/CommandPalette.svelte`
  - `lib/toast.svelte.ts` (+ test), `lib/ui/Toasts.svelte`
- Modify:
  - `api/ServiceResource.java` (`/api/status`: `syncedAt`, `network`, `runtime`, `version`)
  - `routes/+layout.svelte` (gumb „traži ctrl K“, `Toasts`, `sync prije …`)
  - `lib/Topology.svelte` (podnožje)
  - pozivi toastova: `lib/ServiceControls.svelte` (start, stop, restart), Backup sada, drift (prihvati, pregazi), spremanja postavki, promjena jezika, početak i kraj „prikaži kao“, kopiranje
  - katalozi prijevoda
- Test: `api/ServiceResourceTest.java` (status), `lib/palette.test.ts`, `lib/toast.test.ts`, `routes/layout.test.ts`, `lib/topology.test.ts`

**Interfaces:**
- Consumes: `RepoWatcher.lastSyncAt()` (Task 4), `SpaasVersion.current()` (Task 12), `ago()` (Task 2)
- Produces:
  - `type PaletteItem = { label: string; href: string; kind: 'stranica'|'postavke'|'akcija'|'servis'|'node'; hint?: string }`
  - `buildItems(me: Me, status: Status, services: ServiceSummary[], nodes: string[]): PaletteItem[]`:
    - stavke iz mockupa (`openPalette`), samo one koje korisnik smije i vidi
    - stranice prema navigaciji; postavke prema pravima; „Novi servis“ uz `svc.create`
    - po servisu: servis, backup i logovi; nodeovi uz `node.view`
  - `filterItems(items, q): PaletteItem[]`: bez obzira na velika i mala slova i dijakritike (`normalize('NFD')`); prvo početak riječi, zatim sadržaj; najviše 12
  - `toast(title: string, detail?: string, kind?: 'ok'|'warn'|'err'): void`:
    - najviše 4 vidljiva
    - `ok` i `warn` nestaju za 5 s; `err` ostaje do zatvaranja (`role=alert`)
    - ostali su u `aria-live="polite"` regiji
  - `/api/status`:
    - `syncedAt`: ISO ili null, uz `node.view` ili `svc.view` na bilo čemu
    - `network`, `runtime: "docker"`, `version`
- **Ponašanje:**
  - Ctrl+K i Cmd+K otvaraju paletu s fokusom (`focusTrap`); strelice, Enter i Escape kao u mockupu.
  - Zaglavlje pokazuje `main @ <commit>` i `sync prije 40 s` (osvježava se svakih 5 s). `repoError` boji redak crveno.
  - Podnožje topologije: `mreža <b>wireguard</b>, runtime <b>docker</b>, edge <b>fsn01</b>`, uz poveznicu „uredi mrežu“ na `/settings/cluster#mreza` za `cluster.settings`.

- [ ] **Step 1: Testovi:**
  - `palette.test.ts`: `itemsFilteredByPerms`, `diacriticsInsensitive`, `prefixRankedFirst`, `ctrlKOpensAndEscCloses`, `arrowsAndEnterNavigate`
  - `toast.test.ts`: `okAutoHides`, `errStays`, `maxFour`
  - `layout.test.ts`: `syncAgoTicks`, `repoErrorRed`
  - `topology.test.ts`: `footerShowsNetworkRuntimeEdge`, `editLinkOnlyWithClusterSettings`
  - `ServiceResourceTest.statusHasSyncedAtNetworkRuntimeVersion`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(gui): paleta naredbi, toastovi, sinkronizacija u zaglavlju, podnožje topologije`.

### Task 14: Dokumentacija

**Files:**
- Create:
  - `README.md` (korijen: što je spaas, instalacija u jednom retku, poveznice)
  - `docs/guide/install.md`:
    - instalacija jednom naredbom, način postavljanja i SSH tunel
    - postojeći server (preseljeno iz `deploy/README.md`)
    - ručna instalacija bez skripte
  - `docs/guide/upgrade.md`: nadogradnja spaasa, povratak, ručni povratak (`.env`, `compose.yml`, `spaas.db` iz `upgrade/<id>`), `REPO_FORMAT_NEWER`
  - `docs/guide/manual-operation.md`: rad bez alata
    - gdje je što na edgeu i nodeovima; `docker compose` ručno; Caddyfile i ručni dio
    - WireGuard i Swarm ručno (`swarm leave`)
    - oporavak bez kontrolera: git + recovery ključ → tajne → restic
    - vraćanje backupa resticom ručno; ograničenja, npr. serije prometa po domeni pretpostavljaju jedan edge
  - `docs/guide/repo-format.md`: svaka datoteka repoa, polja `cluster.yml`, `nodes/*.yml` i `app.yml`, povijest `formatVersion`, kako nastaje migracija
  - `docs/guide/templates.md`: format predloška (kontejneri, labele, zadani način backupa, hookovi samo u dopuštenom obliku, tajne koje se generiraju), katalog i `index.yml` (`FORMAT_VERSION`)
  - `docs/guide/profiles.md`: shema profila, hookovi, suha proba, redoslijed profila
  - `docs/guide/network.md`: WireGuard i Swarm, portovi, prebacivanje i povratak, rizici vatrozida `deferred`
  - `docs/guide/agent.md`: agent način, port 7080, ključevi, SSH rezerva
  - `docs/guide/translations.md`: kako pregledati i ispraviti strojni prijevod, oznaka beta, `npm run i18n:missing`
  - Test: `docs/DocsConsistencyTest.java`
- Modify: `deploy/README.md` (kratko, s poveznicama na `docs/guide/`)

**Interfaces:**
- Consumes: `ClusterConfig`, `NodeConfig`, `ServiceSpec` (komponente recorda), `install.sh --help`, `Languages.SUPPORTED`
- Produces: `DocsConsistencyTest`:
  - `everyClusterYmlFieldDocumented`: svaka komponenta `ClusterConfig` i ugniježđenih recorda ima redak u `repo-format.md`
  - `everyInstallFlagDocumented`: zastavice iz `install.sh --help` su u `install.md`
  - `relativeLinksResolve`: sve relativne poveznice u `docs/guide/*.md` i `README.md` postoje

- [ ] **Step 1:** Test RED.
- [ ] **Step 2:** Dokumenti, na engleskom (odluka 9), kratki i provjerljivi: svaka naredba je iz koda ili testa, nijedna izmišljena.
- [ ] **Step 3:** GREEN.
- [ ] **Step 4: Commit:** `docs: instalacija, ručni rad, format repoa, predlošci, profili, mreža, agent, prijevodi`.

### Task 15: E2E

**Files:**
- Create:
  - `e2e/InstallUpgradeE2EIT.java`
  - `e2e/NetworkAgentE2EIT.java`
  - `controller/src/test/docker/upgrade/Dockerfile.bad` (`FROM` testnog imagea kontrolera, `ENTRYPOINT ["false"]`)
- Modify: `controller/src/main/docker/Dockerfile.jvm` (sređen za E2E: isti `/work/deploy`, labele i korisnik kao native)

**Interfaces:**
- Consumes: sve iz Taskova 2–14
- **Okruženje:**
  - Image kontrolera za E2E je **JVM** iz `target/quarkus-app` (`Dockerfile.jvm`) s `-Xmx256m`. Native build se ovdje ne ponavlja (odluka iz Taska 1; vidi pitanje 3).
  - Tagovi: `e2e-a`, `e2e-b` (isti sadržaj, druga labela verzije) i `e2e-bad`; pushaju se u `registry:2.8.3` u testnoj mreži.
  - Prije pokretanja `df -h /home` (≥ 3 GB) i `df -h /var`; nakon testa brišu se testni imageovi i volumeni.

- [ ] **Step 1: `InstallUpgradeE2EIT`** (jedan dind „server“ iz `Dockerfile.wg`, bare repo preko `ssh://` na drugom dind kontejneru):
  1. `installFromScratch`: `install.sh --yes --images-archive …`; `GET /api/public` daje `setupRequired: true`.
  2. `setupWizard`: `POST /api/setup` s tokenom (`tls internal`) → kontroler se ponovno pokrene i prijava admina radi. `https://spaas.<baza>` kroz Caddy (`--resolve`, `-k`) vraća GUI.
  3. `languageSwitch`:
     - `PUT /api/auth/lang ar` → `me.lang = ar`
     - `PUT /api/cluster/settings defaultLanguage=de` → `GET /api/public` daje `de`
     - statički chunk kataloga `ar` se poslužuje
  4. `selfUpgradeSucceeds`: servis stvoren prije nadogradnje; nadogradnja na `e2e-b` → `version` je b, zapis `done`, servis i dalje postoji.
  5. `selfUpgradeRollsBack`: nadogradnja na `e2e-bad` → u 6 min radi b, zapis `rolled-back`, pažnja `self-upgrade-rolled-back`, servis postoji, format repoa nepromijenjen.
  6. `installRerunIsNoop`: drugi `install.sh` ne mijenja ID-eve kontejnera ni sadržaj `/opt/spaas`.
- [ ] **Step 2: `NetworkAgentE2EIT`** (edge i dva dind noda na wg0, kao `MultiNodeE2EIT`; po jedan izloženi servis na svakom nodeu):
  1. `switchToSwarm`:
     - pozadinska petlja zahtjeva kroz Caddy ne vidi prekid dulji od 15 s po servisu (rekreiranje kontejnera)
     - `spaas-overlay` postoji, a izloženi kontejneri su na njemu
     - `networkMigration` je nestao
  2. `switchBackToWireguard`: svi nodeovi su `inactive` u swarmu, overlaya nema, a composeovi su bajt po bajt isti kao prije koraka 1.
  3. `agentMetrics`:
     - node1 u agent načinu → u 30 s `agentLastPush` je postavljen, a točke su na 5 s
     - zaustavljen push (prekinut `wget` primatelj) → SSH rezerva pokupi zaostatak bez duplikata
     - `docker kill` kontejnera servisa → `ContainerStatusCache` ga vidi kao `down` u 10 s
  4. `agentForgery`: zahtjev s node2 s imenom node1 → 401, ništa nije upisano.
- [ ] **Step 3:** Oba IT-a zeleno. Pronađene greške proizvoda ispravljaju se u vlasničkom zadatku, uz test.
- [ ] **Step 4: Commit:** `test(e2e): instalacija, postavljanje, jezik, nadogradnja s povratkom, Swarm i agent`.

---

## Završna provjera i spajanje

- [ ] Puni unit suite, vitest, `svelte-check` (ne istovremeno).
- [ ] Svi E2E: `InstallUpgradeE2EIT`, `NetworkAgentE2EIT`, `MonitoringE2EIT`, `UsersRbacE2EIT`, `UpgradeMoveE2EIT`, `ServiceLifecycleE2EIT`, `BackupE2EIT`, `MultiNodeE2EIT` i `NodeImageIT`, svaki u svom JVM-u.
- [ ] `NativeReflectionCoverageTest` i `NativeSmokeGetsTest` zeleno (native za kod plana 9 je pokriven samo time, osim ako korisnik odobri drugi build; pitanje 3).
- [ ] Završni review u tri dijela (vidi Postupak), jedan krug ispravaka po dijelu.
- [ ] `docs/superpowers/plans/2026-11-16-spaas-09-dorada-ostaci.md`: odluke, odgođeno i što treba provjeriti na pravim serverima:
  - prvi pravi GitHub release i GHCR
  - `install.sh` na čistom Hetzner Ubuntu i Rocky serveru (instalacija Dockera nije pokrivena E2E-om)
  - Swarm na pravim Hetzner nodeovima (MTU, firewalld, nftables)
  - pregled strojnih prijevoda
- [ ] Spajanje na `main` i izvješće korisniku.

## Pokrivenost (roadmap plan 9 → zadaci)

| Stavka roadmapa | Zadaci |
|---|---|
| 1. Prijevodi: 12 jezika i beta, `Intl`, RTL, jezik u izborniku i na prijavi, zadani jezik klastera | 2, 3, 4 (zadani jezik), 15 |
| 2. Swarm: overlay, prekidač u Postavke → Klaster, jedan commit, node po node | 5, 6, 15 |
| 3. Agent: metrike i događaji preko wg0, izbor u čarobnjaku, LED | 7, 8, 15 |
| 4. Postavke → Klaster: domena, git, DNS, runtime | 4 (+ mreža 6, verzija 12) |
| 5. Instalacija, verzija formata repoa i migracije, vlastita nadogradnja | 9, 10, 11, 12, 15 |
| 6. Dorada: Ctrl+K, sinkronizacija u zaglavlju, toastovi, podnožje topologije | 13 |
| 7. Dokumentacija | 14 |
| Native image (odgođeno iz planova 1, 7, 8) | 1 |

## Pitanja za korisnika (sve ima zadanu vrijednost; plan radi i bez odgovora)

1. **GitHub i registry:** zadano je repo `github.com/slavus/spaas` i imageovi `ghcr.io/slavus/spaas-{controller,node,caddy}`, amd64 i arm64. Ako je vlasnik ili ime drugačije, mijenja se samo `spaas.images.prefix` i `release.yml`.
2. **Jezik dokumentacije:** zadano je engleski (`docs/guide/`, `README.md`), jer je spaas open source. Hrvatski ostaje u GUI-ju kao zadani jezik i u planovima.
3. **Drugi native build:** Task 1 gradi native jednom. Kod plana 9 (agent na Vert.x, način postavljanja, nadogradnja) u nativeu brane samo statički testovi registracija. Zadano je bez drugog builda; uz tvoje odobrenje ide još jedan build na kraju 9b, istim postupkom.
4. **Pristup čarobnjaku postavljanja:** zadano je samo kroz SSH tunel na `127.0.0.1:8080`, bez javnog porta. Alternativa je privremeni javni port s tokenom.
