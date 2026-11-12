# spaas plan 8: Nadzor — implementacijski plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Kontroler skuplja metrike nodeova (`/proc`), kontejnera (`docker stats`) i prometa (Caddy `/metrics` s `per_host`) bez Prometheusa i čuva ih u SQLiteu: 24 h u punoj rezoluciji i 90 dana petominutnih prosjeka. Iz njih nastaju stranica Promet, dodaci na Pregledu, grafovi servisa i nodeova, disk po servisu i pragovi od 75 % u jednom popisu „treba pažnju“. Stavke pažnje šalju se e-mailom (SMTP) i generičkim webhookom. Logovi servisa mogu se pratiti uživo, s filterom po kontejneru i tekstu.

**Architecture:**
- **Uzorkovanje na nodeu, čitanje u paketima (odluka ovog plana).** Na svakom nodeu radi novi kontejner `spaas-metrics` iz istog imagea `spaas/node`. Svakih 15 s zapisuje jedan tekstni uzorak (`/proc`, `df`, `docker ps`/`docker stats`, a na edgeu i agregirani Caddy `/metrics`) u `/var/lib/spaas/metrics/<ts>.smp`. Kontroler svakih 60 s jednim SSH pozivom po nodeu pokupi nove uzorke i potvrdi stare (kursor u bazi). Spec traži 15 s u SSH načinu. Ovako rezolucija ostaje 15 s, a SSH ide jednom u minuti. Svaki `SshNodeExecutor` otvara vlastiti `SshClient` i radi rukovanje, pa bi 100 nodeova svakih 15 s značilo ~7 rukovanja u sekundi uz heap od 256 MB. Isti uzorak hrani `ContainerStatusCache` i keš RAM-a u `NodeService`, pa njihovi zasebni SSH pozivi otpadaju dok metrike stižu. Ukupan broj SSH poziva zato ne raste. Agent (plan 9) šalje isti format uzoraka preko wg0.
- **Caddy `/metrics` se ne objavljuje.** Admin API ostaje `admin localhost:2019` unutar kontejnera `caddy` (već u `CaddyfileRenderer`, uz `metrics { per_host }`). Kolektor na edgeu ga čita s `docker compose -f <caddy compose> exec -T caddy wget -qO- http://127.0.0.1:2019/metrics`. Već na nodeu `awk` ga svodi na zbrojeve po hostu (`code`, `le`), pa uzorak ostaje mali. Caddy (2.11.9) pod `_other` skuplja samo dio nekonfiguriranih hostova: na HTTPS poslužitelju bilježi i domene koje klijenti s interneta pošalju (SNI, zaglavlje Host), pa broj hostova sam po sebi nema granicu (ispravak nakon grupnog reviewa A). Zato se hostovi koji nisu domene stranica iz Caddyfilea svode pod `_other` dvaput: na nodeu (kolektor, domene iz Caddyfilea edgea) i na kontroleru (`ConfiguredHosts`: domene iz `caddy/Caddyfile` na HEAD-u, `SampleParser` s tim skupom). Uzorak s više od 2000 različitih hostova nakon toga nema prometa.
- **Pohrana** je zasebna SQLite baza `metrics.db`, kao imenovani datasource `metrics` s vlastitim Flyway migracijama u `db/metrics/`. Tako pisanje metrika ne drži zaključanu glavnu bazu (`audit`, sesije), a datoteka se može obrisati bez gubitka stanja. Tablice su široke (jedan redak po entitetu i trenutku, `WITHOUT ROWID`). Brzine se računaju pri upisu iz razlika brojača. Rollup svakih 5 min puni `*_5m` i briše sirove retke starije od 24 h i petominutne starije od 90 dana. Upit nikad ne vraća više od 360 točaka po seriji.
- **Pažnja i obavijesti:** novi `AttentionFeed` na poslužitelju skuplja sve izvore (drift, neuspjela primjena, pažnja servisa, nodeova i klastera, pragovi, certifikati). Iz njega se poslužuje `GET /api/attention`, filtriran po pravima, a `Notifier` šalje promjene. Pragovi i postavke obavijesti su u `cluster/monitoring.yml`. Tajne (SMTP lozinka, URL i tajna webhooka) su u `secrets/notify.age`.
- **Logovi uživo** idu preko SSE-a (Quarkus REST, `Multi<LogEvent>` s `@RestStreamElementType(APPLICATION_JSON)`, provjereno u Context7 `/quarkusio/quarkus`). Iza njega je SSH kanal s `docker compose logs -f`. Prava se ponovno provjeravaju svakih 10 s i tok se prekida kad ih korisnik izgubi.

**Tech Stack:** kao u planovima 1–7 (Java 25, Quarkus, SvelteKit sa Svelte 5, SQLite/Flyway, Apache MINA SSHD). Nove ovisnosti:
- `io.quarkus:quarkus-mailer` (verzija iz Quarkus BOM-a). Koristi se samo Vert.x `MailClient.create(vertx, MailConfig)` s postavkama iz `monitoring.yml`, ne statički `quarkus.mailer.*` (Context7 `/quarkusio/quarkus`, „Using the underlying Vert.x Mail Client“).
- Grafovi su bez biblioteke: vlastite SVG komponente u stilu mockupa (`chart()`/`spark()` u prototipu, dither uzorak, isprekidana linija praga). uPlot (~50 kB, canvas) ne može dati taj izgled, a SVG komponenta ima nekoliko kB.
- Novi image `spaas/node:0.5.0` (skripta `spaas-metrics`, bez novih paketa: `gzip`, `base64` i `awk` već su u alpine/coreutils).
- U E2E-u: `axllent/mailpit` i `mendhak/http-https-echo` kao primatelji, zakucane točne verzije (provjeriti tagove na Docker Hubu pri implementaciji).

**Spec:** `docs/superpowers/specs/2026-11-08-spaas-design.md`:
- §16: nadzor (izvori, uzorkovanje, pohrana, „treba pažnju“, obavijesti)
- §17: Pregled, detalj servisa (kartica Pregled: grafovi, kontejneri, disk; kartica Logovi), Nodeovi, detalj noda (grafovi 24 h, disk po servisu), Promet, Postavke
- §4: `spaas/node` na svakom nodeu (u agent načinu i metrike)
- §9: Caddy admin API samo na localhostu

**Ulaz:**
- `docs/superpowers/plans/2026-11-11-spaas-plan-5-9-roadmap.md`, odjeljak „Plan 8“, stavke 1–8
- mockup `.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`:
  - `chart`, `spark`, `meter`, `mrow`: grafovi i očitanja (#117)
  - `vTraffic`: Promet (#2, #100)
  - `vHome`: najopterećeniji nodeovi, top 5 domena, req/s, „osvježeno prije 15 s“ (#15, #16, #19, #20)
  - `topoView`: req/s na žici, mini metrike, crveni okvir, certifikat u Caddy kutiji (#16, #19)
  - `svcOverview`: CPU, RAM, zahtjevi s p95, kontejneri prema limitu, `_data` (#24, #33, #36, #38)
  - `vNodes`/`drawNodes`, `nodeOverview`: stupci CPU, RAM i disk, sortiranje po opterećenju, rack mjerači sa sparklineom, grafovi 24 h, servisi s `_data` (#64, #74, #75)
  - `attention()`: jedan popis (#12)
  - `svcLogs`, `logLine`, `.logbox .t/.w/.e`: „prati“, filter po kontejneru i tekstu, boje razina (#52)
  - obavijesti (#116)
- odgođene stavke koje ovaj plan preuzima:
  - plan 5: „Metrike i veličine na disku: plan 8“ (Taskovi 3, 4, 7, 12)
  - plan 7: „obavijesti o pažnji (plan 8)“ (Task 8)
  - planovi 1–7: Caddy admin API samo na localhostu; `/metrics` se čita kroz edge, a 2019 se nikad ne objavljuje (Task 3)

**Putanje:** Java izvori su relativni na `controller/src/main/java/net/slavus/spaas/`, Java testovi na `controller/src/test/java/net/slavus/spaas/`, GUI na `controller/src/main/webui/src/`. Migracije glavne baze su u `controller/src/main/resources/db/migration/`; zadnja je `V31__ldap_external_only.sql`, pa ovaj plan uzima `V32`. Ako je broj u međuvremenu zauzet, uzima se sljedeći slobodni. Migracije baze metrika su u `controller/src/main/resources/db/metrics/` i počinju od `V1`.

**Naredbe:**
- Java unit: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Klasa> -DargLine=-Xmx1g -Dquarkus.http.test-port=0`
- E2E: `MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Klasa> -DargLine=-Xmx1g -Dquarkus.http.test-port=0`
- GUI: `npm --prefix controller/src/main/webui test -- <datoteka>` i `npm --prefix controller/src/main/webui run check`

## Postupak (odluka korisnika)

Lakši postupak, izvršavanje kroz subagente: implementacija s testovima (TDD, zabilježen RED) za svaki zadatak.
- **Zaseban review (rizični zadaci):**
  - 3: kolektor na nodeovima (novi kontejner na preuzetim serverima, mountovi, image)
  - 4: čitanje preko SSH-a (opterećenje, memorija, kursor)
  - 8: obavijesti (vanjski SMTP i webhook, SSRF, tajne, oluja poruka)
  - 9: logovi uživo (autorizacija toka, gubitak prava, granice)
- **Grupni review, jedan krug ispravaka:** skupina A = 1, 2; skupina B = 5, 6, 7; skupina C = 10, 11, 12, 13 (GUI).
- **E2E (14)** je zadnji zadatak. Nakon njega ide završni review u tri dijela: (a) prikupljanje i pohrana (1–4), (b) pažnja, obavijesti, logovi i API (5–9), (c) GUI (10–13).

Redoslijed: 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10 → 11 → 12 → 13 → 14. Task 9 ne ovisi ni o čemu iz ovog plana i može ići bilo kad. GUI zadaci idu nakon Taska 7, a Task 13 nakon Taskova 8 i 9.

## Global Constraints

- **Ograničenja iz planova 1–7 vrijede i dalje:** Java 25; TDD sa zabilježenim RED; Edit/Write umjesto heredoca i skripti za izmjene datoteka.
- **Nema tajni u gitu u čistom tekstu.** SMTP lozinka, URL webhooka i tajna za potpis su samo u `secrets/notify.age` (`.env` oblik: `SMTP_PASSWORD=`, `WEBHOOK_URL=`, `WEBHOOK_SECRET=`). URL webhooka je tajna jer Slack i Telegram u njemu nose token. API ih nikad ne vraća; vraća samo `set: true|false` i host webhooka. Ne pišu se u log, audit, poruku posla, `notify_log` ni u poruke grešaka.
- **Admin vjerodajnice backupa nikad na nodeovima.** Kolektor dobiva samo ono što `spaas-node` već ima.
- **Strogi host ključevi, bez TOFU.** Čitanje metrika, certifikata i tok logova idu kroz postojeće `NodeExecutors` s provjerom host ključa.
- **Caddy admin API sluša samo na localhostu** (`admin localhost:2019` unutar kontejnera). `/metrics` se čita isključivo s `docker compose exec` u kontejner `caddy` na edgeu. Ne dodaju se `ports`, mreža, `metrics` site blok ni drugi slušatelj.
- **Nikad ne srušiti servise koji rade na preuzetim serverima.** Kolektor je zaseban compose servis u projektu `spaas-node` (`mem_limit: 96m`, `cpus: 0.25`, `nice`), s mountovima samo za čitanje osim vlastitog direktorija uzoraka. Ne restarta, ne zaustavlja i ne mijenja nijedan tuđi kontejner. Uvođenje kolektora (`docker compose up -d`) dira samo kontejnere projekta `spaas-node`.
- **Brave:** redoslijed NodeOps → RepoLock. Čitanje metrika i tok logova ne zauzimaju NodeOps i ne drže RepoLock. Spremanje `monitoring.yml` i `notify.age` je jedan commit pod jednim `RepoLock.run`. Mrežni pozivi (SMTP, webhook, SSH) uvijek su izvan RepoLocka.
- **Svaki endpoint ima `@Requires`, `@AnyUser` ili `@Public`.** Nakon svake nove metode resursa `EndpointCoverageTest` regenerira `target/EndpointPolicies.java`, a on se kopira u `rbac/EndpointPolicies.java`.
- **Čitanja su filtrirana po pravima:** metrike servisa i tok logova traže `svc.view`, odnosno `svc.logs` na servisu (nevidljiv servis daje 404). Nodeovi, Promet i certifikati traže `node.view` na klasteru, a postavke nadzora i probne poruke `cluster.settings`. Popis pažnje filtrira se po stavci.
- **„Prikaži kao“ je samo za čitanje.** Grafovi i tok logova rade s pravima gledanog korisnika. `PUT /api/monitoring` i `POST /api/monitoring/test` daju 403 `VIEW_AS_READ_ONLY`.
- **Memorija:** kontroler u produkciji radi s `-Xmx256m`. U heapu je samo zadnji uzorak po entitetu i prethodni brojači za izračun brzina. Jedno čitanje noda donosi najviše 40 uzoraka; ostatak se čita odmah zatim, u sljedećem krugu. Upit vraća najviše 360 točaka po seriji. Sirovi izlaz se obrađuje redak po redak. SQLite predmemorija baze metrika je `cache_size=-8000` (8 MB, izvan heapa).
- **Kardinalnost:** odvojene granice, najviše `spaas.metrics.max-series=5000` aktivnih serija kontejnera i `spaas.metrics.max-host-series=2000` aktivnih serija hostova (aktivna = podaci u zadnja 24 h; starije ostaju za upite do 90 dana). Preko toga se nove serije ne stvaraju i pojavljuje se pažnja `metrics-cardinality` (info). Hostovi su samo konfigurirane domene (stranice u Caddyfileu); sve ostalo, i ono što Caddy bilježi za klijente s interneta, je `_other`.
- **Tekst za korisnika** ide samo u `src/lib/i18n/hr.json`. Poruke grešaka i obavijesti su na hrvatskom.
- **Native image:** svi novi DTO-i i zapisi koji idu u JSON registriraju se u `NativeReflection.java` (kao u planu 7). Vert.x Mail mora raditi u native imageu (ide na popis za provjeru).
- **Testovi pod ograničenjem memorije:** `MAVEN_OPTS=-Xmx768m`, `-DargLine=-Xmx1g`, `-Dquarkus.http.test-port=0`. Bez Dockera i Mavena izvan navedenih naredbi.
- **E2E** koristi dind nodeove kao `e2e/MultiNodeE2EIT.java` i `e2e/UsersRbacE2EIT.java` (`QuarkusTestResourceLifecycleManager`, `src/test/docker/node/Dockerfile.wg`).
- **Svaka izmjena u `images/node`** traži novi tag (`SpaasImages.NODE` = `spaas/node:0.5.0`, isti tag u `deploy/node/compose.yml`) i novi `NODE_CONTEXT_SHA256` (`SpaasImagesTest` ga ispiše).
- **Grafovi:** prije Taska 10 implementer učitava skill `dataviz`, ali samo zbog pravila o osima, prazninama i pristupačnosti. Paleta i vizualni jezik su iz spec §17 (tinta `#1b232d`, upozorenje `#ff5b1f`, greška `#d63c3c`, dither ispuna). Animacija nema (§17: jedina animacija je tok prometa na shemi).

## Review Focus

1. **Brojač se resetira ili ide unatrag** (reload ili restart Caddyja, restart kontejnera, `/proc/stat` nakon restarta noda). Brzina nikad ne smije biti negativna ni skočiti na milijune req/s. Negativna razlika znači reset: taj interval se preskače. Test `counterResetSkipsInterval` je u Tasku 2.
2. **Kontroler nije radio satima ili node ima pomaknut sat.** Zaostatak se čita u dijelovima po 40 uzoraka bez rasta heapa i bez duplikata (ponovljeno čitanje je idempotentno). Uzorak iz budućnosti (više od 60 s) se odbacuje uz pažnju `clock-skew`. Testovi `backlogReadInChunks`, `replayIsIdempotent` i `futureSampleRejectedWithAttention` su u Tasku 4.
3. **Korisnik izgubi pravo dok prati logove** (oduzeta uloga, odjava, istekla sesija, kraj „prikaži kao“, promjena oznake tima). Tok staje unutar jednog intervala provjere (10 s) uz događaj `end` s razlogom `forbidden`, a udaljeni `docker compose logs -f` se gasi. Testovi `streamEndsOnRoleRevoked`, `streamEndsOnLogout` i `remoteProcessKilledOnCancel` su u Tasku 9.
4. **Oluja obavijesti ili nedostupan primatelj.** Prag koji titra oko 75 % šalje jednu poruku (histereza i trajanje), a 30 novih stavki odjednom ide u jednu zbirnu poruku. Nedostupan webhook se ponavlja s odgodom i nakon toga daje pažnju `notify-failed`. Poruka greške nikad ne sadrži URL ni tajnu. Testovi `flappingThresholdNotifiesOnce`, `manyItemsOneDigest`, `receiverDownRetriesThenAttention` i `errorNeverContainsWebhookUrl` su u Tasku 8.
5. **Node bez kolektora ili sa starim imageom** (neuspjela instalacija, preuzeti server prije ponovne instalacije, `spaas-metrics` ne radi). Takav node ne smije biti „nedostupan“ i ne smije slati obavijesti. Dobiva pažnju `metrics-unavailable` (info), a stari izvori (`docker ps`, `/proc/meminfo`) i dalje rade. Testovi `nodeWithoutCollectorIsUnavailableNotUnreachable` i `fallbackPollingWhenNoSamples` su u Tasku 4.

---

### Task 1: Baza metrika i `MetricsStore`

**Files:**
- Create:
  - `controller/src/main/resources/db/metrics/V1__metrics.sql`
  - `metrics/MetricsDb.java` (imenovani datasource `metrics`)
  - `metrics/MetricsStore.java`
  - `metrics/Points.java`, `metrics/Range.java`
- Modify: `controller/src/main/resources/application.properties` (`quarkus.datasource.metrics.*`, `quarkus.flyway.metrics.*`, `%test` URL `target/test-metrics.db`)
- Test: `metrics/MetricsStoreTest.java`

**Interfaces:**
- Produces:
  - shema (`V1__metrics.sql`):
    ```sql
    series(id INTEGER PRIMARY KEY, kind TEXT NOT NULL CHECK (kind IN ('node','ctr','host')), key TEXT NOT NULL,
           node TEXT, service TEXT, container TEXT, last_ts INTEGER NOT NULL, UNIQUE(kind, key))
    node_raw(sid, ts, cpu REAL, mem_used INTEGER, mem_total INTEGER, disk_used INTEGER, disk_total INTEGER,
             rx_bps REAL, tx_bps REAL, load1 REAL, PRIMARY KEY (sid, ts)) WITHOUT ROWID   -- i node_5m
    ctr_raw(sid, ts, cpu REAL, mem INTEGER, PRIMARY KEY (sid, ts)) WITHOUT ROWID          -- i ctr_5m
    host_raw(sid, ts, rps REAL, e5 REAL, p95_ms REAL, PRIMARY KEY (sid, ts)) WITHOUT ROWID -- i host_5m
    du(node TEXT, kind TEXT CHECK (kind IN ('data','backups')), service TEXT, bytes INTEGER, ts INTEGER,
       PRIMARY KEY (node, kind, service))
    cursor(node TEXT PRIMARY KEY, last_ts INTEGER NOT NULL)
    ```
    Značenje stupaca: `ts` u sekundama (UTC epoch); `cpu` noda u % svih jezgri; `cpu` kontejnera u % jedne jezgre (kao `docker stats`); `e5` je 5xx u sekundi; `p95_ms` je null kad nema zahtjeva. Ključ serije: node = ime noda; kontejner = `<node>/<ime kontejnera>`; host = domena.
  - `record NodePoint(String node, long ts, double cpu, long memUsed, long memTotal, long diskUsed, long diskTotal, double rxBps, double txBps, double load1)`
  - `record CtrPoint(String node, String service, String container, String name, long ts, double cpu, long mem)`. `service` je null za kontejnere koji nisu spaas servis; oni se ne pohranjuju.
  - `record HostPoint(String host, long ts, double rps, double e5, Double p95Ms)`
  - `enum Range { H1, H24, D7, D30, D90 }`
    - `static Range parse(String)`: `1h`, `24h`, `7d`, `30d`, `90d`; ostalo daje 400 `RANGE_INVALID`
    - `Duration length()`
  - `record Points(long from, long step, List<Double> values)`: `values[i]` je za `from + i*step`, null znači prazninu.
  - `MetricsStore`:
    - `int insert(List<NodePoint> n, List<CtrPoint> c, List<HostPoint> h)`: jedna transakcija, `INSERT OR IGNORE`; vraća broj odbačenih zbog kardinalnosti
    - `Map<String, Points> node(String node, Range r, long now)`: ključevi `cpu`, `mem`, `disk`, `rx`, `tx` (mem i disk u %)
    - `Map<String, Points> containers(String service, Range r, long now)`: `cpu` i `mem` zbrojeni po servisu, uz `cpu:<kontejner>` i `mem:<kontejner>`
    - `Map<String, Points> host(String host, Range r, long now)`: `rps`, `e5`, `p95`
    - `Map<String, Points> hostsTotal(Range r, long now)`: `rps` i `e5pct` preko svih hostova
    - `Map<String, List<Double>> sparks(String kind, Collection<String> keys, long now)`: zadnjih 60 min u 30 točaka, za tablice
    - `void putDu(String node, String kind, Map<String, Long> bytesByService, long ts)`: zamjenjuje sve retke noda i vrste
    - `Map<String, Long> du(String node, String kind)`
    - `OptionalLong cursor(String node)`, `void setCursor(String node, long ts)`
    - `void rollup(long now)`: puni `*_5m` za sve završene petominutne odsječke koji još nisu upisani (prosjek, a za `p95_ms` maksimum odsječka); briše `*_raw` starije od 24 h i `*_5m` starije od 90 dana; briše serije bez podataka 90 dana
- **Pravila koja testovi ne određuju sami:** upit za raspon unutar zadnja 24 h čita `*_raw`, inače `*_5m`. `step` je najmanji višekratnik izvorne rezolucije (15 s ili 300 s) uz koji ima najviše 360 točaka; agregira se s `GROUP BY ts / step` (prosjek). `PRAGMA journal_mode=WAL` i `cache_size=-8000` postavljaju se pri otvaranju veze.

- [ ] **Step 1: Testovi (`MetricsStoreTest`, privremena datoteka baze):**
  - `insertIsIdempotent`: dva puta isti `NodePoint` daje jedan redak
  - `rangeUpTo24hUsesRaw`, `rangeOver24hUses5m`
  - `atMost360Points`: 24 h po 15 s (5760 točaka) daje `values.size() <= 360`, a `step` je 240
  - `gapsAreNull`: rupa od 10 min daje null vrijednosti, ne nule
  - `rollupAveragesAndKeepsMaxP95`: četiri točke `p95` 10, 20, 30, 400 daju `p95 = 400`; `rps` 1, 2, 3, 4 daje 2.5
  - `rollupIsIdempotent`, `pruneRawAfter24hAnd5mAfter90d`
  - `cardinalityLimitDropsNewSeries`: uz `maxSeries = 2` treći kontejner se ne upisuje, a `insert` vraća 1
  - `duReplacesNodeRows`: drugi `putDu` bez servisa `a` ga briše
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(metrics): baza metrika, pohrana i rollup`.

### Task 2: Parser uzoraka i izračun brzina

Čisti kod bez baze i mreže. Isti parser kasnije koristi agent (plan 9).

**Files:**
- Create: `metrics/Sample.java`, `metrics/SampleParser.java`, `metrics/PromText.java`, `metrics/CaddyCounters.java`, `metrics/Rates.java`, `metrics/DockerUnits.java`
- Test: `metrics/SampleParserTest.java`, `metrics/PromTextTest.java`, `metrics/RatesTest.java`, fixture-i u `controller/src/test/resources/metrics/` (`sample-node.smp`, `sample-edge.smp`, `caddy-2.11-raw.txt`)

**Interfaces:**
- Produces:
  - format uzorka (tekst, jedan ili više uzoraka zaredom):
    ```
    @sample <ts> <verzija=1>
    @stat        prvi redak /proc/stat ("cpu  user nice system idle iowait irq softirq steal")
    @load        /proc/loadavg
    @mem         MemTotal i MemAvailable iz /proc/meminfo
    @df          df -P -B1 (mount, ukupno, zauzeto) za /host, /host<SPAAS_BASE> i /host/backups
    @net         /proc/net/dev
    @ps          docker ps -a: ID \t ime \t stanje \t projekt \t compose servis
    @stats       docker stats --no-stream: ID \t CPUPerc \t MemUsage
    @caddy       (samo edge) Prometheus tekst, već zbrojen po (host, code) i (host, le)
    @du <ts>     (svakih 30 min) bajtovi \t data|backups \t servis
    @end
    ```
  - `record Sample(long ts, CpuTimes cpu, double load1, long memTotal, long memAvailable, List<Fs> fs, Map<String, NetDev> net, List<Ps> ps, Map<String, CtrStat> stats, CaddyCounters caddy, Du du)`. `caddy` i `du` mogu biti null.
    - `record CpuTimes(long busy, long total)`
    - `record Fs(String mount, long total, long used)`
    - `record NetDev(long rx, long tx)`
    - `record Ps(String id, String name, String state, String project, String service)`
    - `record CtrStat(double cpuPct, long memBytes)`
    - `record Du(long ts, Map<String, Long> data, Map<String, Long> backups)`
  - `SampleParser.parse(BufferedReader in, Consumer<Sample> out)`: obrađuje redak po redak. Uzorak bez `@end` ili s nepoznatom verzijom se preskače. Nepoznata sekcija se preskače, kao i oštećen redak, uz brojač `skippedLines()`.
  - `PromText.forEach(String line, BiConsumer<Metric, Double>)` uz `record Metric(String name, Map<String,String> labels)`. Podržava escape u labelama (`\"`, `\\`, `\n`), a komentare i `NaN`/`+Inf` vrijednosti ne javlja.
  - `CaddyCounters`: `Map<String, Host>` uz `record Host(double total, double e5, double[] le, double[] buckets)`. Gradi se od linija `caddy_http_request_duration_seconds_count` i `_bucket` s labelom `host`, s zbrajanjem preko svih ostalih labela (sirov i već zbrojen tekst daju isto).
  - `Rates`:
    - `static Optional<NodePoint> node(String node, Sample prev, Sample cur)`: CPU % = Δbusy/Δtotal·100; mem = total − available; disk je datotečni sustav s najvećim postotkom iz `fs`; mreža zbraja sučelja osim `lo`, `docker*`, `br-*` i `veth*`
    - `static List<HostPoint> hosts(CaddyCounters prev, CaddyCounters cur, long dt, long ts)`: p95 je linearna interpolacija unutar kante (kao `histogram_quantile`); null kad je Δtotal 0
    - `static List<CtrPoint> containers(String node, Sample cur, Function<Ps, String> serviceOf)`
  - `DockerUnits.bytes(String)`: `12.5MiB`, `1GiB`, `980kB`, `0B` → bajtovi
- **Pravila:**
  - Δ manji od 0 (reset) ili `dt` 0 ili veći od 120 s: interval se preskače (`Optional.empty()`, odnosno bez točke za taj host).
  - Host `_other` se zadržava kao zaseban redak.

- [ ] **Step 1: Testovi:**
  - `parsesNodeSampleFixture`: vrijednosti iz `sample-node.smp`
  - `incompleteSampleSkipped`: zadnji uzorak bez `@end` se preskače
  - `unknownSectionIgnored`
  - `promLabelEscapes`
  - `caddyRawAndAggregatedEqual`: `caddy-2.11-raw.txt` i ista stvar zbrojena `awk`om (iz Taska 3, kopija u fixture) daju jednak `CaddyCounters`
  - `cpuPercentFromDeltas`
  - `counterResetSkipsInterval`: `/proc/stat` i Caddy brojač manji od prethodnog ne daju točku
  - `p95Interpolated`: kante `0.05:90, 0.1:100` uz 100 zahtjeva daju p95 = 75 ms
  - `noRequestsP95Null`
  - `dockerUnits`
  - `diskIsFullestFilesystem`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(metrics): parser uzoraka, Prometheus tekst i brzine`.

### Task 3: Kolektor `spaas-metrics` na nodeovima (rizično)

**Files:**
- Create: `images/node/spaas-metrics` (bash, `0755`)
- Modify:
  - `images/node/Dockerfile` (`COPY spaas-metrics /usr/local/bin/`)
  - `deploy/node/compose.yml` (servis `metrics`, tag `0.5.0`)
  - `SpaasImages.java` (`NODE = "spaas/node:0.5.0"`, novi `NODE_CONTEXT_SHA256`)
  - `backup/BackupInstaller.java`: `.env` noda dobiva `SPAAS_METRICS_INTERVAL` i `SPAAS_METRICS_DU_INTERVAL`, a na edgeu i `SPAAS_CADDY_COMPOSE=<basePath>/<caddyDir>/compose.yml`
- Test: `metrics/CollectorScriptTest.java`, `backup/BackupInstallerTest.java` (dopuna), `SpaasImagesTest` (novi hash)

**Interfaces:**
- Produces:
  - servis u `deploy/node/compose.yml`:
    ```yaml
    metrics:
      image: ${SPAAS_NODE_IMAGE:-spaas/node:0.5.0}
      container_name: spaas-metrics
      command: ["spaas-metrics", "run"]
      restart: unless-stopped
      network_mode: host          # /proc/net/dev je mreža hosta; nema portova
      mem_limit: 96m
      cpus: 0.25
      security_opt: ["label=disable"]   # čitanje / na SELinux hostu; docker.sock je ionako root
      environment: { TZ, SPAAS_BASE, SPAAS_METRICS_INTERVAL, SPAAS_METRICS_DU_INTERVAL, SPAAS_CADDY_COMPOSE }
      volumes:
        - /var/run/docker.sock:/var/run/docker.sock
        - /:/host:ro,rslave
        - /var/lib/spaas/metrics:/var/lib/spaas/metrics
    ```
  - `spaas-metrics run`:
    - svakih `SPAAS_METRICS_INTERVAL` sekundi (zadano 15, najmanje 5) piše uzorak iz Taska 2 u `<ts>.smp.tmp`, pa ga s `mv` preimenuje u `<ts>.smp`
    - sve naredbe idu kroz `nice -n 19` i `timeout 10`
    - `du -sb` ide svakih `SPAAS_METRICS_DU_INTERVAL` sekundi (zadano 1800) nad `$SPAAS_BASE/*/_data` i `/host/backups/*`
    - Caddy (samo kad je `SPAAS_CADDY_COMPOSE` postavljen): `docker compose -f "$SPAAS_CADDY_COMPOSE" exec -T caddy wget -qO- http://127.0.0.1:2019/metrics | awk …` zbraja `_count` po (host, code) i `_bucket` po (host, le), uz `caddy_reverse_proxy_upstreams_healthy`
    - briše uzorke starije od 6 h i najstarije iznad 64 MB ukupno
    - greška jedne sekcije ne ruši uzorak: sekcija ostaje prazna, a greška ide u `@err <sekcija> <poruka>` (prvih 200 znakova)
  - `spaas-metrics read <after>`:
    - briše `*.smp` s `ts <= after`
    - ispisuje redak `spaas-metrics 1 <preostalo>`, a zatim jedan redak `base64 -w0` od `gzip -c` spojenih (najviše 40) uzoraka s `ts > after`, uzlazno
    - bez direktorija ili uzoraka: `spaas-metrics 1 0` i prazan redak
    - kontroler ga poziva kao `docker exec spaas-metrics spaas-metrics read <after>`, pa ne ovisi o alatima na hostu
  - `BackupInstaller.METRICS_CONTAINER = "spaas-metrics"`
- **Pravila:** skripta ne poziva ništa što mijenja kontejnere (`stop`, `restart`, `rm`, `kill`, `up`). Test to provjerava pretragom teksta skripte. Uvođenje novog taga ide postojećim putem `installNode` (`docker compose -p spaas-node up -d`), koji dira samo projekt `spaas-node`.

- [ ] **Step 1: Testovi:**
  - `CollectorScriptTest` (lokalni `bash` i `awk` preko `ProcessBuilder`; preskače se s `Assumptions` kad ih nema):
    - `awkAggregatesCaddyByHostCodeLe`: `caddy-2.11-raw.txt` daje fixture iz Taska 2
    - `readDeletesAckedAndPrintsAtMost40`: 50 uzoraka u privremenom direktoriju, `read 10` briše 10 i vraća 40 uz `preostalo` 0
    - `readOutputParsesWithSampleParser`
    - `scriptNeverMutatesContainers`
    - `bashSyntax` (`bash -n`, kao `ScriptSyntax`)
  - `BackupInstallerTest`:
    - `nodeEnvHasMetricsInterval`
    - `edgeEnvHasCaddyCompose`
    - `nonEdgeHasNoCaddyCompose`
    - `composeHasMetricsServiceWithoutPorts`: servis `metrics` nema `ports` ni `privileged`, a svi mountovi osim `/var/lib/spaas/metrics` i docker.sock su `ro`
  - `SpaasImagesTest`: novi hash konteksta
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(node): kolektor metrika spaas-metrics u spaas/node 0.5.0`.

### Task 4: Čitanje uzoraka preko SSH-a i upis (rizično)

**Files:**
- Create: `metrics/MetricsCollector.java`, `metrics/LatestMetrics.java`, `metrics/CertExpiry.java`
- Modify:
  - `deploy/ContainerStatusCache.java` (`feed(String node, List<Sample.Ps> ps, long ts)`; `refresh()` preskače node čiji je zadnji `feed` mlađi od 3 min)
  - `adopt/NodeService.java` (keš memorije uzima `LatestMetrics` kad je uzorak mlađi od 3 min)
  - `application.properties` (`spaas.metrics.*`)
- Test: `metrics/MetricsCollectorTest.java`, `metrics/CertExpiryTest.java`

**Interfaces:**
- Consumes: `MetricsStore` (Task 1), `SampleParser`, `Rates` (Task 2), format `read` (Task 3), `NodeExecutors`, `ClusterState`, `ComposeCmd.isAdopted`.
- Produces:
  - svojstva: `spaas.metrics.enabled=true`, `spaas.metrics.sample-interval=15`, `spaas.metrics.read-interval=60s`, `spaas.metrics.read-concurrency=4`, `spaas.metrics.max-series=5000`
  - `MetricsCollector`:
    - `@Scheduled(every = "5s", concurrentExecution = SKIP)` bira nodeove kojima je čitanje dospjelo. Prvo čitanje noda pomaknuto je za stabilan pomak iz imena (raspodjela kroz interval). Nodeovi se čitaju paralelno, najviše `read-concurrency` istodobno.
    - `ReadResult readNode(String node)`: `docker exec spaas-metrics spaas-metrics read <cursor>`, dekodiranje, `SampleParser` u toku (bez cijelog teksta u heapu nakon dekodiranja), `Rates`, `MetricsStore.insert`, pa tek onda `setCursor`. Kad je `preostalo > 0`, isti node se čita ponovno u sljedećem ticku (5 s).
    - `record ReadResult(int samples, int remaining, String error)`
    - `Map<String, NodeHealth> health()` uz `record NodeHealth(Instant lastOk, int failures, String state, Long skewSeconds)`. `state`: `ok`; `no-collector` (SSH radi, ali `spaas-metrics` ne postoji ili ne radi); `unreachable` (3 uzastopne SSH greške); `stale` (nema uzorka 5 min dok SSH radi; za pažnju se tretira kao `no-collector`). `skewSeconds` je postavljen dok se uzorci odbacuju kao uzorci iz budućnosti.
    - `long droppedSeries()`: broj serija koje `MetricsStore.insert` nije stvorio zbog granice (zadnji sat)
  - `LatestMetrics` (`@ApplicationScoped`, samo heap):
    - `Optional<NodeNow> node(String)` uz `record NodeNow(long ts, double cpu, double memPct, double diskPct, List<Sample.Fs> fs, long memTotal, long memAvailable)`
    - `Map<String, CtrNow> containers(String service)` uz `record CtrNow(String container, double cpu, long mem, String state)`
    - `Map<String, HostNow> hosts()` uz `record HostNow(double rps, double e5, Double p95Ms)`, po zadnjoj minuti
    - `double cpuAvg(String node, Duration window)`: iz `MetricsStore` (za pragove)
  - `CertExpiry`:
    - jednom na sat (i pri pokretanju s odgodom od 2 min) na edgeu izvodi `docker compose -f <caddy compose> exec -T caddy sh -c 'find /data/caddy/certificates -name "*.crt" | head -n 500 | while read f; do echo "@cert $f"; cat "$f"; done'`
    - parsira prvi certifikat svake datoteke (`CertificateFactory`)
    - `Map<String, Instant> notAfter()`: ključ je svaki DNS SAN (i `*.domena`)
    - `OptionalLong daysLeft(String domain)`: točno ime ima prednost pred wildcardom
- **Pravila:**
  - Uzorak s `ts > now + 60 s` se odbacuje, a node dobiva `clock-skew`. Uzorak stariji od 24 h se odbacuje bez upisa (samo se kursor pomiče).
  - Prethodni `Sample` po nodeu i prethodni `CaddyCounters` drže se u heapu. Prvi uzorak nakon pokretanja služi samo kao baza.
  - Kontejner pripada servisu kad mu je compose projekt ime servisa ili `adoption().project()` usklađenog preuzetog servisa na tom nodeu (isto pravilo kao `ContainerStatusCache.project`).
  - Čitanje ne zauzima NodeOps. Zauzet node se i dalje čita jer je samo za čitanje, ali se tada ne hrani `ContainerStatusCache` (kao danas).
  - `%test`: `spaas.metrics.enabled=false` (scheduler je ionako isključen); testovi zovu `readNode` izravno.

- [ ] **Step 1: Testovi (`RecordingExecutor` sa skriptiranim izlazom `read`):**
  - `readStoresAndAdvancesCursor`
  - `cursorNotAdvancedWhenInsertFails`
  - `replayIsIdempotent`: isti paket dvaput daje iste retke
  - `backlogReadInChunks`: `preostalo 100` daje ponovno čitanje u sljedećem ticku, a heap drži najviše jedan paket
  - `futureSampleRejectedWithAttention`
  - `threeFailuresMakeUnreachable`, `oneSuccessResetsFailures`
  - `nodeWithoutCollectorIsUnavailableNotUnreachable`: `docker exec` vrati „No such container“ i stanje je `no-collector`
  - `fallbackPollingWhenNoSamples`: bez `feed` 3 min `ContainerStatusCache.refresh` opet radi `docker ps`
  - `feedsContainerStatusCache`
  - `adoptedProjectMapsToService`
  - `readsAreSpreadOverInterval`: 60 nodeova uz `read-interval` 60 s daje najviše 6 čitanja po ticku od 5 s
  - `CertExpiryTest`: `wildcardAndExactDomain`, `garbageFileSkipped`, `edgeUnavailableKeepsLastKnown`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(metrics): čitanje uzoraka s nodeova, certifikati, manje SSH poziva`.

### Task 5: `cluster/monitoring.yml`, pragovi i pažnja nodeova

**Files:**
- Create: `metrics/MonitoringConfig.java`, `metrics/MonitoringYaml.java`, `metrics/Thresholds.java`, `metrics/MetricsAttention.java`
- Modify:
  - `repo/RepoPaths.java` (`monitoringYml()` = `cluster/monitoring.yml`, `notifySecret()` = `secrets/notify.age`)
  - `provision/NodeAttention.java` (`issues(node)` dodaje stavke iz `MetricsAttention`)
- Test: `metrics/MonitoringYamlTest.java`, `metrics/MetricsAttentionTest.java`

**Interfaces:**
- Produces:
  - `cluster/monitoring.yml` (datoteke nema = zadane vrijednosti; neispravna datoteka ne ruši `ClusterState.load`, nego daje zadane pragove i pažnju klastera `monitoring-invalid`):
    ```yaml
    thresholds: { cpu: 75, mem: 75, disk: 75, diskCritical: 90, cpuWindowMinutes: 5 }
    nodes: { backup01: { disk: 90 } }          # nadjačavanje po nodeu
    notify:
      minSeverity: error                        # error | warn | off
      kinds: [node-cpu, node-mem, node-disk, cert-expiring, backup-late]   # i ove, bez obzira na težinu
      repeatHours: 24                           # 0 = bez podsjetnika
      resolved: true
      email: { host: smtp.example.hr, port: 587, security: starttls, user: spaas, from: spaas@example.hr, to: [ops@example.hr] }
      webhook: { format: generic }              # generic | text; URL je u secrets/notify.age
      allowHosts: []                            # interni primatelji (zaobilaze provjeru javne adrese)
    ```
  - `record MonitoringConfig(Thresholds thresholds, Map<String, Thresholds> nodes, Notify notify)`
    - `record Thresholds(int cpu, int mem, int disk, int diskCritical, int cpuWindowMinutes)`; svi postoci su 1–100, a `diskCritical >= disk`
    - `record Notify(String minSeverity, List<String> kinds, int repeatHours, boolean resolved, Email email, Webhook webhook, List<String> allowHosts)`
    - `record Email(String host, int port, String security, String user, String from, List<String> to)`; `security` je `starttls`, `tls` ili `none`
    - `record Webhook(String format)`
    - `Thresholds forNode(String node)`
  - `MonitoringYaml.parse(byte[])` (baca `MonitoringInvalidException(String)`) i `write(MonitoringConfig)` sa stabilnim redoslijedom
  - `MetricsAttention.issues(String node) -> List<NodeAttention.Issue>`:
    - `node-cpu` (warn): prosjek zadnjih `cpuWindowMinutes` iznad praga
    - `node-mem` (warn): zadnja dva uzorka iznad praga
    - `node-disk`: warn iznad `disk`, error iznad `diskCritical`; poruka navodi mount i postotak
    - `node-unreachable` (error), `metrics-unavailable` (info), `clock-skew` (warn): iz `MetricsCollector.health()`
    - `cert-expiring` ide samo na edge node: warn ispod 14 dana, error ispod 3 dana; poruka navodi domenu i broj dana
  - histereza: stavka praga nestaje tek kad vrijednost padne ispod `prag − 5`
  - poruke (točan tekst): `CPU {n} % (prosjek {m} min, prag {p} %)`, `RAM {n} % (prag {p} %)`, `disk {mount} {n} % (prag {p} %)`, `node ne odgovara na SSH od {vrijeme}`, `metrike nisu dostupne (spaas-metrics ne radi)`, `sat noda odstupa {s} s`, `certifikat {domena} istječe za {d} dana`

- [ ] **Step 1: Testovi:**
  - `missingFileGivesDefaults`, `invalidFileGivesDefaultsAndAttention`
  - `nodeOverride`, `diskCriticalBelowDiskRejected`, `writeIsStable`
  - `cpuUsesWindowAverage`: jedan skok od 100 % u prozoru od 5 min ne daje stavku
  - `memNeedsTwoSamples`
  - `diskWarnThenError`
  - `hysteresisClearsBelowThresholdMinus5`: 76 → 73 i stavka ostaje; 69 i nestaje
  - `certExpiringOnEdgeOnly`
  - `unreachableIsError`
- [ ] **Step 2–4:** RED, implementacija, GREEN.
- [ ] **Step 5: Commit:** `feat(metrics): monitoring.yml, pragovi i pažnja nodeova`.

### Task 6: `AttentionFeed` — jedan popis „treba pažnju“ iz svih izvora

Danas GUI sam spaja drift, servise i nodeove (`lib/home.ts` `attentionItems`). Obavijestima treba isti popis na poslužitelju.

**Files:**
- Create: `attention/AttentionFeed.java`, `attention/AttentionItem.java`, `attention/ServiceAttention.java`, `api/AttentionResource.java` (dopuna postojećeg)
- Modify: `api/ServiceResource.java` (privatni `attention(name, spec)` i `clusterAttention()` prelaze u `ServiceAttention` i `AttentionFeed`; ponašanje se ne mijenja)
- Test: `attention/AttentionFeedTest.java`, `api/AttentionResourceTest.java`

**Interfaces:**
- Consumes: `DriftService.list()`, `ApplyStatus`/`RepoWatcher.pendingServices()`, `ServiceAttention`, `NodeAttention.all()` (s pragovima iz Taska 5), `Breakglass`, `LdapSync`, `UserSshKeys`, `ClusterKeyRotation`, `UpgradeCheckService.hints`, `Access`.
- Produces:
  - `record AttentionItem(String key, String source, String kind, String severity, String subject, String node, String driftKind, String message, Instant since)`
    - `source`: `drift`, `apply`, `service`, `node`, `cluster` ili `upgrade`
    - `key` je stabilan: `source:kind:subject` (za drift i `:driftKind`). Na njemu stoje deduplikacija obavijesti i `since`.
    - `since` je trenutak kad je `AttentionFeed` prvi put vidio ključ; drži se u heapu, a pri pokretanju je to vrijeme pokretanja
  - `AttentionFeed`:
    - `List<AttentionItem> all()`: sustavni pogled za obavijesti, bez filtra; predmemorija 15 s
    - izvor `cluster` dobiva i nove stavke: `notify-failed` (Task 8), `monitoring-invalid` (Task 5) i `metrics-cardinality` (info, iz `MetricsCollector.droppedSeries() > 0`)
    - `List<AttentionItem> visible(Access a)`: servisne stavke uz `svc.view`; `node`, `drift` noda i Caddyja, `upgrade` i `metrics-cardinality` uz `node.view` na klasteru; `cluster` uz `users.manage` (kao danas), osim `notify-failed` i `monitoring-invalid`, koje traže `cluster.settings`
    - redoslijed: težina (error, warn, info), zatim izvor kao u `attentionItems`, zatim subjekt
  - `GET /api/attention` (`@AnyUser`, filtrirano) vraća `List<AttentionItem>`. Postojeći `/api/attention/nodes*` ostaju.

- [ ] **Step 1: Testovi:**
  - `feedHasAllSources`: drift, neuspjela primjena, backup servisa, node disk, breakglass i nadogradnje
  - `keysStableAcrossCalls`, `sinceKeptWhileItemPresent`
  - `viewerSeesOnlyOwnServiceItems`: korisnik s `svc.view` samo na `a` ne vidi stavke servisa `b`, noda ni klastera
  - `notifyFailedNeedsClusterSettings`
  - `viewAsSeesViewedUsersItems`
  - `serviceSummaryAttentionUnchanged`: postojeći testovi `ServiceResource` i dalje prolaze
  - endpoint u `EndpointPolicies`
- [ ] **Step 2–4:** RED, implementacija, GREEN. Regeneriraj `EndpointPolicies`.
- [ ] **Step 5: Commit:** `feat(attention): jedan popis pažnje na poslužitelju`.

### Task 7: API metrika

**Files:**
- Create: `api/MetricsResource.java`, `metrics/MetricsViews.java`, DTO-i u `api/dto/` (`NodeMetricsView`, `ServiceMetricsView`, `TrafficView`, `OverviewMetrics`)
- Modify: `rbac/EndpointPolicies.java` (regenerirano), `NativeReflection.java`
- Test: `api/MetricsResourceTest.java`

**Interfaces:**
- Consumes: `MetricsStore`, `LatestMetrics`, `CertExpiry`, `MetricsCollector.health()`, `ClusterState` (servisi, domene, limiti iz composea preko `ComposeFile.cpusLimit/memoryLimitMb`, upstreami preko `caddy/Upstreams`).
- Produces (svi `range` parametri su iz `Range`, zadano `24h`):
  - `GET /api/metrics/overview` (`node.view`, CLUSTER) → `OverviewMetrics(double rps, double e5pct, List<NodeLoad> busiest, List<RouteRow> top5, Map<String, Long> certDays, Map<String, NodeLoad> nodes, long ts)`
    - `record NodeLoad(String node, Double cpu, Double mem, Double disk, String state)`
    - `busiest` je 6 nodeova po `max(cpu, mem, disk)`
    - `top5` je po req/s u zadnjih 60 min
  - `GET /api/metrics/nodes` (`node.view`) → `Map<String, NodeLoad>` i sparkovi `cpu`/`mem`/`disk` za 60 min, za popis i topologiju
  - `GET /api/metrics/nodes/{name}?range=` (`node.view`) → `NodeMetricsView(NodeLoad now, Map<String, Points> series, List<Sample.Fs> fs, long memTotal, double rxBps, double txBps, List<ServiceOnNode> services)`
    - `record ServiceOnNode(String service, double cpu, long mem, Double cpuLimit, Long memLimit, Long dataBytes, Long backupBytes)`
  - `GET /api/metrics/services/{name}?range=` (`svc.view`, SERVICE) → `ServiceMetricsView(Map<String, Points> series, List<ContainerNow> containers, Long dataBytes, Long backupBytes, String domain, HostNow traffic)`
    - `series` ima `cpu`, `mem`, a za izloženi servis i `rps` i `p95`
    - `record ContainerNow(String container, String state, double cpu, long mem, Double cpuLimit, Long memLimit)`
  - `GET /api/metrics/traffic?range=` (`node.view`) → `TrafficView(Map<String, Points> totals, List<RouteRow> routes, Map<String, Long> certDays, String edge)`
    - `record RouteRow(String domain, String service, String container, String upstream, Boolean upstreamHealthy, double rps, Double p95Ms, double e5pct, List<Double> spark)`
    - u `routes` su servisi s domenom, vanjske rute (plan 5) i `_other`
- **Pravila:** nepoznat node ili servis daje 404. Nevidljiv servis daje 404 preko `@Requires(SERVICE)`. Kad nema podataka, vrijednosti su null, ne nula.

- [ ] **Step 1: Testovi:**
  - `overviewNeedsNodeView`: `viewer` bez `node.view` dobiva 403
  - `serviceMetricsHiddenServiceIs404`
  - `serviceMetricsHasContainerLimits`: limit iz composea (`cpus: 0.5`, `mem_limit: 256m`) je u `ContainerNow`
  - `trafficRoutesIncludeExternalRoutesAndOther`
  - `busiestSortedByMaxOfThree`
  - `rangeInvalidIs400`
  - `noDataIsNullNotZero`
  - endpointi u `EndpointPolicies`
- [ ] **Step 2–4:** RED, implementacija, GREEN. Regeneriraj `EndpointPolicies`.
- [ ] **Step 5: Commit:** `feat(api): metrike za Pregled, nodeove, servise i Promet`.

### Task 8: Obavijesti — SMTP i generički webhook (rizično)

**Files:**
- Create:
  - `notify/Notifier.java`, `notify/NotifyState.java`, `notify/EmailChannel.java`, `notify/WebhookChannel.java`, `notify/NotifyGuard.java`, `notify/NotifySecrets.java`, `notify/Message.java`
  - `api/MonitoringResource.java`
  - `controller/src/main/resources/db/migration/V32__notify.sql`
- Modify: `controller/pom.xml` (`quarkus-mailer`), `NativeReflection.java`, `rbac/EndpointPolicies.java`
- Test: `notify/NotifierTest.java`, `notify/NotifyGuardTest.java`, `notify/WebhookChannelTest.java`, `notify/EmailChannelTest.java`, `api/MonitoringResourceTest.java`

**Interfaces:**
- Consumes: `AttentionFeed.all()` (Task 6), `MonitoringConfig` (Task 5), `AgeIdentity`/`AgeCrypto`, `RepoLock`, `ChangeService` commit kao za `secrets/ldap.age` (plan 7), `Audit`.
- Produces:
  - `V32__notify.sql`:
    ```sql
    notify_state(key TEXT PRIMARY KEY, kind TEXT, subject TEXT, severity TEXT, message TEXT,
                 first_seen INTEGER, resolved_at INTEGER)                      -- viđeno
    notify_sent(channel TEXT, key TEXT, severity TEXT, last_sent INTEGER,
                PRIMARY KEY (channel, key))                                    -- primljeno po kanalu (+ #snapshot)
    notify_channel(channel TEXT PRIMARY KEY, failures INTEGER, next_at INTEGER, reason TEXT)  -- kanal ne radi
    notify_log(id INTEGER PRIMARY KEY, ts INTEGER, channel TEXT, event TEXT, items INTEGER, ok INTEGER, error TEXT)
    ```
    (Ispravak nakon reviewa Taska 8: stanje slanja je po kanalu, a odgoda i greška kanala su u bazi i nakon restarta.)
  - `Notifier` (`@Scheduled(every = "60s")`):
    - stavka je za obavijest kad je `severity >= minSeverity` ili je `kind` u `kinds`
    - **otvaranje:** nova stavka šalje se kad je viđena u dvije uzastopne procjene (najmanje 60 s); prag ima još i vlastito trajanje iz Taska 5
    - **eskalacija:** poslana stavka koja postane teža (warn → error) šalje se ponovno kao `escalated`; lakša težina i druga poruka ne šalju ništa
    - **podsjetnik:** svakih `repeatHours`
    - **riješeno:** kad nestane, ako je `resolved: true`
    - stanje slanja je po kanalu: kanal koji je bio nedostupan ili na satnoj granici dobiva sve propušteno u prvoj sljedećoj poruci
    - sve promjene jedne procjene idu u jednu poruku po kanalu (zbirna poruka)
    - najviše 20 poruka na sat po kanalu; višak se spaja u jednu poruku sa sljedećim satom
    - prvo uključivanje kanala (nema oznake u `notify_sent`) šalje jednu zbirnu poruku s trenutnim stanjem; restart kontrolera ne šalje ništa ponovno
    - neuspjelo slanje se ponavlja nakon 1, 5 i 15 min. Nakon toga ide pažnja klastera `notify-failed` (warn) s kanalom i kratkim razlogom (ostaje i nakon restarta), a stanje stavki se ne označava kao poslano. Greška same procjene (npr. `notify.age` se ne može dešifrirati) daje `notify-failed` s ref `secrets` ili `notifier`
  - `record Message(String cluster, String event, List<AttentionItem> items, Instant sentAt)`; `event` je `open`, `escalated`, `reminder`, `resolved` ili `test`
    - naslov e-maila: `[spaas {klaster}] {n} stavki treba pažnju` (ili `riješeno`)
    - tijelo je običan tekst, jedna stavka po retku: `{težina} {subjekt}: {poruka}`, uz poveznicu na GUI kad je `baseDomain` poznat
  - `WebhookChannel`:
    - POST JSON. `generic` šalje `{cluster, event, items:[{key, kind, severity, subject, message, since, event}], sentAt}`, a `text` šalje `{"text": "..."}` (Slack, Mattermost; Telegram s `chat_id` u URL-u)
    - `since` je trenutak kad je kontroler prvi put vidio stavku u ovom pokretanju (heap `AttentionFeed`): nakon restarta kontrolera kreće ispočetka. Za trajanje problema primatelj treba prvu poruku `open` za taj `key`, ne `since`
    - nakon pokretanja kontrolera prvih 5 min nestanak stavki se ne broji (izvori se pune), a „riješeno“ ide tek kad stavke nema barem 5 min
    - zaglavlja `X-Spaas-Event`, `X-Spaas-Timestamp` (epoch sekunde) i, kad je `WEBHOOK_SECRET` postavljen, `X-Spaas-Signature: sha256=<hex HMAC-SHA256(tajna, timestamp + "." + tijelo)>` (potpis pokriva vrijeme u oba formata; primatelj odbija stare zahtjeve)
    - u formatu `text` su `&`, `<` i `>` zamijenjeni s `&amp;`, `&lt;` i `&gt;` (oznake Slacka i Mattermosta)
    - Vert.x `HttpClient` sa `RequestOptions.setServer(<adresa koju je provjerio NotifyGuard>)`, pa `Host` i SNI ostaju ime, a ponovno razrješavanje (DNS rebinding) ne može promijeniti cilj
    - bez praćenja preusmjeravanja; veza 5 s, ukupno 10 s
    - tijelo odgovora se ne čita dalje od statusa
  - `EmailChannel`: Vert.x `MailClient.create(vertx, MailConfig)` s postavkama iz `monitoring.yml` i lozinkom iz `notify.age`; `starttls` je `REQUIRED`. Veza ide na adresu koju je provjerio `NotifyGuard` (`hostname` = ta adresa), a certifikat se provjerava sustavnim CA-ovima i po imenu iz `monitoring.yml` (vlastiti `X509ExtendedTrustManager`, SAN); SNI se zato ne šalje
  - `NotifyGuard.check(String host, int port, String scheme, List<String> allowHosts, String wgSubnet) -> InetAddress` (baca 422 `NOTIFY_TARGET_NOT_ALLOWED`):
    - host iz `allowHosts` prolazi, osim na loopback, `0.0.0.0/8`, link-local (`169.254/16`, `fe80::/10`) i `fd00:ec2::254`, koji nisu dopušteni nikad (loopback samo u testovima, `spaas.notify.allow-loopback`)
    - inače: samo `https` (webhook), odnosno SMTP portovi 25, 465, 587 i 2525
    - sve razriješene adrese moraju biti javne. Odbijaju se loopback, privatne, link-local (i `169.254.169.254`), CGNAT `100.64/10`, wg podmreža klastera, `host.docker.internal`, `0.0.0.0/8`, IPv6 ULA i mapirane adrese. Pravila se dijele s `backup/ProbeGuard` (izdvojiti zajednički `net/PublicAddress.isPublic(InetAddress, String wgSubnet)`).
  - `NotifySecrets`: čitanje i pisanje `secrets/notify.age` (`.env` oblik); `null` = zadrži, `""` = obriši
  - REST (`MonitoringResource`):
    - `GET /api/monitoring` (`cluster.settings`) → `{head, config, error, secrets: {smtpPassword: bool, webhookUrl: bool, webhookHost: String|null, webhookSecret: bool, error}}` (ključ obavijesti u JSON-u je `notifications`, u YAML-u `notify`)
    - `PUT /api/monitoring` (`cluster.settings`) `{config, smtpPassword?, webhookUrl?, webhookSecret?, expectedHead?}`:
      - `expectedHead` različit od HEAD-a daje 409 (GUI ga uvijek šalje)
      - provjerava `NotifyGuard` za webhook i SMTP host kad su se odredište ili `allowHosts` promijenili
      - nečitljiv `notify.age` se popravlja samo upisom (ili brisanjem) sve tri tajne
      - jedan commit `monitoring.yml` + `notify.age` pod `RepoLock`
      - audit `postavke nadzora` (bez vrijednosti; navodi promjenu `allowHosts` i SMTP bez TLS-a)
    - `POST /api/monitoring/test {channel: "email"|"webhook"}` (`cluster.settings`):
      - šalje poruku `event: test`
      - najviše jednom u 10 s po kanalu (429 `NOTIFY_TEST_THROTTLED`); nepostavljen kanal ne troši granicu, a probni redovi u `notify_log` imaju vlastitu granicu (100)
      - audit `probna obavijest`
      - vraća `{ok, error}`; `error` je klasa greške i SMTP ili HTTP status, nikad tijelo odgovora, URL ni tajna
    - `GET /api/monitoring/log` (`cluster.settings`) → zadnjih 100 redaka `notify_log`; čuva se najviše 1000 redaka

- [ ] **Step 1: Testovi:**
  - `NotifierTest` (lažni kanali, lažni sat):
    - `newItemSentAfterSecondEvaluation`
    - `flappingThresholdNotifiesOnce`
    - `manyItemsOneDigest`
    - `reminderAfterRepeatHours`
    - `resolvedSentWhenGone`
    - `restartDoesNotResend`
    - `firstEnableSendsOneSnapshot`
    - `rateLimit20PerHour`
    - `receiverDownRetriesThenAttention`
    - `warnNotSentUnlessKindListed`
  - `NotifyGuardTest`: `metadataAddressRefused`, `privateRefusedUnlessAllowed`, `wgSubnetRefused`, `httpRefusedForPublicWebhook`, `smtpPortOutsideListRefused`, `mixedPublicPrivateResolutionRefused`
  - `WebhookChannelTest` (lokalni Vert.x poslužitelj u testu, uz `allowHosts: [localhost]`):
    - `signatureIsHmacOfBody`, `textFormat`
    - `redirectNotFollowed`, `timeoutAfter10s`
    - `errorNeverContainsWebhookUrl`: URL s tokenom u putanji ne pojavljuje se u `error`, `notify_log` ni logu
  - `EmailChannelTest`: lažni SMTP (`MailClient` iza sučelja `MailSender`), `starttlsRequired`, `passwordNotInError`
  - `MonitoringResourceTest`:
    - `getNeverReturnsSecrets`
    - `putKeepsSecretOnNull`
    - `putIsOneCommitWithAgeFile`
    - `putRefusesPrivateWebhook`
    - `viewAsCannotPut`
    - `testThrottled`
    - `auditHasNoValues`
- [ ] **Step 2–4:** RED, implementacija, GREEN. Regeneriraj `EndpointPolicies`.
- [ ] **Step 5: Commit:** `feat(notify): obavijesti e-mailom i webhookom za stavke pažnje`.

### Task 9: Logovi uživo — SSE tok s provjerom prava (rizično)

**Files:**
- Create: `logs/LogStreams.java`, `logs/LogEvent.java`, `logs/StreamAuth.java`, `rbac/GrantsResolver.java`
- Modify:
  - `node/NodeExecutor.java` (`stream`), `node/SshNodeExecutor.java`, `dev/DevNodeExecutors.java`
  - test `testsupport/RecordingExecutor.java`
  - `rbac/Access.java` (izračun prava ide kroz `GrantsResolver`, bez promjene ponašanja)
  - `api/ServiceResource.java` (novi endpoint), `rbac/EndpointPolicies.java`, `NativeReflection.java`
- Test: `logs/LogStreamsTest.java`, `logs/StreamAuthTest.java`, `node/SshNodeExecutorStreamTest.java` (MINA testni sshd, kao postojeći testovi izvršitelja)

**Interfaces:**
- Consumes: `ComposeCmd` (prefiks naredbe servisa), `ComposeFile.containers()`, `SessionStore.principal(token)`, `RbacState`, `SessionFilter.COOKIE`.
- Produces:
  - `NodeExecutor.stream(String command) -> LineStream` (zadano `UnsupportedOperationException`):
    - `interface LineStream extends AutoCloseable { BufferedReader reader(); void close(); }`
    - `close()` zatvara kanal i šalje signal `KILL` (MINA `ChannelExec.signal`, uz zatvaranje sesije kao rezervu)
  - `GrantsResolver.grants(Principal p) -> Grants`: ista logika kao danas `Access.grants()` (breakglass, „prikaži kao“ samo dok stvarni korisnik ima `users.manage`, LDAP grupe iz predmemorije)
  - `StreamAuth.allowed(String sessionToken, String service, Perm perm) -> boolean`: sesija postoji i nije istekla, a `GrantsResolver` daje `perm` na servisu
  - endpoint `GET /api/services/{name}/logs/stream?container=&tail=100`:
    - `@Requires(SVC_LOGS, SERVICE)`
    - `@RestStreamElementType(MediaType.APPLICATION_JSON)`, vraća `Multi<LogEvent>`
    - `container` mora biti kontejner iz composea servisa (inače 404); `tail` je 0–1000
  - `record LogEvent(String type, String c, String ts, String text, long dropped, String reason)`:
    - `type` je `line`, `gap`, `ping` ili `end`
    - `reason` za `end`: `forbidden`, `timeout`, `exited`, `node-unavailable` ili `limit`
  - `LogStreams`:
    - naredba: `exec timeout 1800 <compose prefiks> logs -f --no-color --timestamps --tail <n> [<kontejner>]`; `timeout` jamči da udaljeni proces ne nadživi tok ni kad se kanal ne zatvori uredno
    - čitanje u virtualnoj niti
    - redak se reže na 8 KB; prefiks `ime-kontejnera | ` daje `c`, a vremenska oznaka daje `ts`
    - najviše 200 redaka u sekundi, a višak daje jedan `gap` s brojem preskočenih
    - `ping` svakih 15 s, da se zatvoren preglednik otkrije pri pisanju
    - `StreamAuth` svakih `spaas.logs.recheck=10s`; bez prava ide `end` s `forbidden` i zatvaranje
    - `spaas.logs.max-duration=30m` daje `end` s `timeout`
    - granice: `spaas.logs.max-streams=10` ukupno i `spaas.logs.max-streams-per-user=3` daju 429 `LOG_STREAMS_LIMIT` prije otvaranja SSH-a
    - otkazivanje (`Multi` cancel ili zatvaranje veze) zatvara `LineStream` i izvršitelja
    - audit `praćenje logova` (korisnik, servis, kontejner) pri otvaranju
  - u načinu „prikaži kao“ tok je dopušten s pravima gledanog korisnika (samo čitanje)

- [ ] **Step 1: Testovi:**
  - `LogStreamsTest` (`RecordingExecutor` sa skriptiranim recima):
    - `linesParsedWithContainerAndTs`
    - `unknownContainer404`
    - `rateLimitEmitsGap`
    - `longLineTruncated`
    - `streamEndsOnRoleRevoked`
    - `streamEndsOnLogout`
    - `streamEndsWhenViewAsEnds`
    - `perUserLimit429`, `globalLimit429`
    - `timeoutAfterMaxDuration`
    - `cancelClosesExecutor`
    - `nodeDownSendsEnd`
  - `StreamAuthTest`: `expiredSessionDenied`, `teamLabelChangeDenies`
  - `SshNodeExecutorStreamTest`: `remoteProcessKilledOnCancel` (testni sshd: nakon `close()` proces `sleep 600` više ne postoji), `readerGetsLinesBeforeExit`
  - `AuthorizationTest` (postojeći): endpoint bez `svc.logs` daje 403, a nevidljiv servis 404
- [ ] **Step 2–4:** RED, implementacija, GREEN. Regeneriraj `EndpointPolicies`.
- [ ] **Step 5: Commit:** `feat(logs): praćenje logova uživo preko SSE-a s provjerom prava`.

### Task 10: GUI — komponente grafova i stranica Promet

**Files:**
- Create:
  - `lib/charts/LineChart.svelte`, `lib/charts/Sparkline.svelte`, `lib/charts/scale.ts`
  - `lib/metrics.ts`, `lib/live.svelte.ts`
  - `routes/traffic/+page.svelte`
- Modify: `lib/api.ts` (tipovi i pozivi iz Taskova 6–8), `routes/+layout.svelte` (stavka `nav.promet` uz `node.view`), `lib/i18n/hr.json`
- Test: `lib/charts/charts.test.ts`, `lib/metrics.test.ts`, `routes/traffic/page.test.ts`

**Interfaces:**
- Consumes: `GET /api/metrics/traffic` (Task 7).
- Produces:
  - `LineChart.svelte` props: `{ points: Points; unit: string; max?: number; hot?: number; tone?: 'ink' | 'err'; height?: number; label: string }`
    - SVG kao `chart()` u mockupu: tri vodoravne crte, dither ispuna, isprekidana narančasta linija `hot`
    - praznine (null) prekidaju liniju
    - oznake vremena iz `Intl` (`-24 h`, `-12 h`, `sada`)
    - na hover okomita crta i očitanje vrijednosti i vremena; tipkovnica (strelice) radi isto
    - `role="img"` i `aria-label` sa sažetkom (zadnja, najveća i prosječna vrijednost)
  - `Sparkline.svelte` props: `{ values: (number | null)[]; tone?: 'ink' | 'err'; width?: number; height?: number }`
  - `scale.ts`:
    - `niceMax(values, floor = 1): number`
    - `segments(points, w, h, max): string[]` (jedna polilinija po neprekinutom dijelu)
    - `timeLabels(range, now): string[]`
  - `metrics.ts`: `fmtRate`, `fmtBytes`, `fmtMs`, `fmtPct`, `hot(v, prag = 75)`; tipovi `Points`, `NodeLoad`, `RouteRow`, `TrafficView`, `OverviewMetrics`, `NodeMetricsView`, `ServiceMetricsView`, `AttentionItem`
  - `live.svelte.ts`: `poll(fn: () => Promise<void>, ms: number): () => void`
    - pauza dok je `document.hidden`; nastavak odmah kad tab postane vidljiv
    - bez preklapanja poziva
    - odjava pri uništenju komponente
  - stranica `/traffic` (mockup `vTraffic`):
    - zaglavlje: ukupno req/s, broj ruta, certifikat bazne domene „još N dana“ (narančasto ispod 14)
    - grafovi „Zahtjeva/s“ i „5xx“ (%) za odabrani raspon (`24h` zadano; `1h`, `7d`, `30d`, `90d`)
    - tablica ruta: domena, servis i kontejner, upstream (LED zdravlja kad je poznato), req/s, p95, 5xx (crveno iznad 1 %), sparkline 60 min; klik vodi na servis
    - osvježavanje svakih 15 s
    - bez `node.view`: `<Deny perm="node.view" />`

- [ ] **Step 1: Testovi:**
  - `charts.test.ts`: `gapSplitsLine`, `niceMaxRounds`, `hotLineDrawn`, `ariaSummary`, `keyboardMovesCursor`
  - `metrics.test.ts`: formatiranja (`hr` lokalizacija)
  - `live`: `pausesWhenHidden`, `noOverlap`
  - `routes/traffic/page.test.ts`: `rendersRoutesSortedByRps`, `fiveXxRedAboveOnePercent`, `certDaysWarnBelow14`, `denyWithoutNodeView`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `npm run check` bez grešaka.
- [ ] **Step 5: Commit:** `feat(gui): grafovi i stranica Promet`.

### Task 11: GUI — Pregled: opterećenje, promet, topologija, jedan popis pažnje

**Files:**
- Modify:
  - `routes/+page.svelte`
  - `lib/home.ts`: postojeće sučelje `AttentionItem` preimenuje se u `HomeAttention` (da se ne sudari s tipom poslužitelja iz `lib/metrics.ts`), a `attentionItems(drifts, services, nodeIssues)` postaje `fromServer(items: AttentionItem[]): HomeAttention[]`, uz isti `href` po vrsti. Spajanje na klijentu se uklanja.
  - `lib/Topology.svelte`, `lib/topology.ts`
  - `lib/i18n/hr.json`
- Test: `lib/home.test.ts` (prilagođen), `lib/topology.test.ts` (dopuna), `routes/layout.test.ts` ili novi `routes/page.test.ts`

**Interfaces:**
- Consumes: `GET /api/attention` (Task 6), `GET /api/metrics/overview` (Task 7), `poll` (Task 10).
- Produces:
  - Pregled (mockup `vHome`) za korisnika s `node.view`:
    - kutija Klaster dobiva „Zahtjeva/s“ i „RAM“ (zauzeto / ukupno)
    - „Treba pažnju“ iz `GET /api/attention`, s podnožjem „osvježeno prije N s“
    - „Najopterećeniji nodeovi“: 6 redaka s CPU, RAM i disk mjeračima (`Meter`, narančasto iznad 75) i poveznicom „svi nodeovi“
    - „Promet“: top 5 domena za 60 min (req/s, p95, 5xx, sparkline) i poveznica „sav promet“
  - topologija:
    - na žici internet → Caddy piše ukupni req/s
    - Caddy kutija ima „cert *.{baza} N d“
    - node ima dvije mini trake (CPU, RAM); okvir je crven kad je node `unreachable` ili ima stavku praga (error), a narančast za warn
    - filter „treba pažnju“ uključuje i nodeove s takvim stavkama
  - osvježavanje: `overview` i `attention` svakih 15 s kroz `poll`; topologija se ne crta ispočetka (ključevi u `#each`)
  - korisnik bez `node.view` i dalje vidi „Moji servisi“ (plan 7); njegov popis pažnje dolazi iz istog endpointa, filtriran

- [ ] **Step 1: Testovi:**
  - `attentionFromServerKeepsHrefs`: drift, backup, nadogradnja i node vode na iste putanje kao prije
  - `busiestSixWithMeters`, `topFiveDomains`
  - `topologyNodeRedWhenUnreachable`, `topologyWireShowsRps`, `caddyBoxShowsCertDays`
  - `pollStopsOnDestroy`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `npm run check`.
- [ ] **Step 5: Commit:** `feat(gui): Pregled s opterećenjem, prometom i jednim popisom pažnje`.

### Task 12: GUI — grafovi servisa, nodeovi i disk po servisu

**Files:**
- Create: `lib/services/ServiceMetrics.svelte`, `lib/nodes/NodeMetrics.svelte`
- Modify:
  - `routes/services/[name]/+page.svelte` (kartica Pregled)
  - `lib/services/DiskTree.svelte` (veličine `_data` i backupa)
  - `routes/nodes/+page.svelte` (stupci CPU, RAM % i Disk, sortiranje „opterećenje“, „ime“ i „slobodan RAM“)
  - `lib/nodes/NodeOverview.svelte`
  - `lib/i18n/hr.json`
- Test: `lib/services/metrics.test.ts`, `lib/nodes/nodes.test.ts` (dopuna), `routes/nodes/node.test.ts` (dopuna)

**Interfaces:**
- Consumes: `GET /api/metrics/services/{name}`, `GET /api/metrics/nodes`, `GET /api/metrics/nodes/{name}` (Task 7), `LineChart`, `Sparkline` (Task 10).
- Produces:
  - **servis** (mockup `svcOverview`):
    - tri grafa: „CPU, servis“ (% od zbroja limita), „RAM, servis“ (`hot` na 90 % limita) i „Zahtjevi“ (req/s, a u zaglavlju p95). Neizloženi servis umjesto grafa zahtjeva ima „nije izložen“.
    - tablica kontejnera dobiva stupce „CPU / limit“ i „RAM / limit“ (`Meter`; bez limita samo vrijednost)
    - `DiskTree` pokazuje veličinu `_data` i backupa, uz „izmjereno prije N min“
    - osvježavanje svakih 15 s, raspon `1h` / `24h` / `7d`
  - **popis nodeova** (mockup `drawNodes`):
    - stupci CPU, RAM i Disk s mjeračima
    - LED je narančast kad je bilo što iznad praga, a crven kad je node `unreachable`
    - zadano sortiranje je po opterećenju
    - podaci iz `GET /api/metrics/nodes`; popis ne čeka metrike
  - **detalj noda** (mockup `nodeOverview`):
    - rack kućište s tri mjerača (CPU s brojem jezgri, RAM u G, disk u G), svaki sa sparklineom 60 min i narančastim iznad 75 %
    - grafovi „CPU, zadnja 24 h“ i „RAM, zadnja 24 h“ s linijom praga
    - mreža (rx i tx) u podacima noda
    - tablica „servisi na nodu“: CPU, RAM, `_data` i backup
    - stanje `no-collector` daje napomenu „metrike nisu dostupne (spaas-metrics ne radi), ponovi instalaciju spaas-node“ s gumbom postojećeg posla instalacije uz `node.manage`

- [ ] **Step 1: Testovi:**
  - `serviceChartsHideRequestsWhenNotExposed`
  - `containerMeterAgainstLimit`, `containerWithoutLimitShowsValueOnly`
  - `diskTreeShowsSizes`
  - `nodesSortedByLoad`, `nodeLedOrangeAboveThreshold`
  - `nodeOverviewNoCollectorNote`
  - `nodeServicesTableHasData`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `npm run check`.
- [ ] **Step 5: Commit:** `feat(gui): grafovi servisa i nodeova, disk po servisu`.

### Task 13: GUI — logovi uživo i Postavke → Nadzor

**Files:**
- Create: `lib/logs.ts`, `routes/settings/monitoring/+page.svelte`
- Modify:
  - `lib/ServiceLogs.svelte`
  - `routes/settings/+layout.svelte` (kartica „Nadzor“ uz `cluster.settings`)
  - `lib/api.ts`, `lib/i18n/hr.json`
- Test: `lib/logs.test.ts`, `routes/settings/monitoring/page.test.ts`, `lib/ServiceLogs.test.ts`

**Interfaces:**
- Consumes: SSE iz Taska 9, `GET/PUT /api/monitoring`, `POST /api/monitoring/test`, `GET /api/monitoring/log` (Task 8).
- Produces:
  - `logs.ts`:
    - `level(text): 'e' | 'w' | 'i'`: `ERROR|ERR|FATAL|CRIT|panic|Exception` daje `e`, a `WARN|WARNING` daje `w`; ne razlikuje velika i mala slova i gleda prvih 200 znakova
    - `matches(line, query)`: podniz bez obzira na velika i mala slova
    - `Ring` s najviše 2000 redaka
  - `ServiceLogs.svelte` (mockup `svcLogs`):
    - traka: izbor kontejnera („svi kontejneri“ i popis), kvačica „prati“, polje „filtriraj…“
    - „prati“ otvara `EventSource` na `/api/services/{s}/logs/stream?container=&tail=200`; bez kvačice ostaje dosadašnji `GET …/logs` uz osvježavanje na zahtjev
    - tamni `logbox` s bojama `.t` (vrijeme), `.w`, `.e` i `.sv` (kontejner)
    - automatsko pomicanje na dno dok je korisnik na dnu
    - filter se primjenjuje na prikaz, bez ponovnog spajanja
    - `gap` daje redak „… preskočeno N redaka“
    - `end` zatvara `EventSource` i pokazuje razlog: `forbidden` „Nemaš više pravo na logove ovog servisa“, `timeout` „Praćenje je prekinuto nakon 30 min“ uz gumb „nastavi“, `limit` i `node-unavailable` također
    - 429 pri otvaranju pokazuje „previše otvorenih praćenja“
    - ispod je redak „isto kao: ssh {node} docker compose … logs -f“
    - prelazak na drugu karticu ili servis zatvara tok
  - **Postavke → Nadzor:**
    - pragovi CPU, RAM, disk i kritični disk kao klizači (spec §17: klizači samo za ono što se podešava), prozor CPU-a i nadjačavanja po nodeu (tablica)
    - obavijesti: najniža težina, vrste (kvačice), podsjetnik u satima, „javi kad je riješeno“
    - e-mail: host, port, sigurnost, korisnik, lozinka (samo za pisanje, „postavljeno“ ili „nije postavljeno“), od, primatelji
    - webhook: URL (samo za pisanje, prikazuje se samo host), format, tajna (samo za pisanje)
    - „dopušteni interni primatelji“
    - spremanje je commit (kao LDAP); greška `NOTIFY_TARGET_NOT_ALLOWED` stoji kod polja
    - gumbi „Pošalji probni e-mail“ i „Pošalji probni webhook“ pokazuju rezultat
    - tablica „zadnja slanja“ iz `log`
    - u načinu „prikaži kao“ sve je samo za čitanje

- [ ] **Step 1: Testovi:**
  - `logs.test.ts`: `levels`, `filterCaseInsensitive`, `ringKeeps2000`
  - `ServiceLogs.test.ts` (lažni `EventSource`): `followAppendsLines`, `endForbiddenShowsMessageAndCloses`, `containerChangeReconnects`, `gapLine`, `unmountCloses`
  - `page.test.ts`: `secretsWriteOnly`, `webhookShowsHostOnly`, `testButtonShowsResult`, `targetNotAllowedOnField`, `readOnlyInViewAs`
- [ ] **Step 2–4:** RED, implementacija, GREEN; `npm run check`.
- [ ] **Step 5: Commit:** `feat(gui): logovi uživo i postavke nadzora`.

### Task 14: E2E — metrike, Promet, pragovi, obavijesti i logovi uživo

**Files:**
- Create: `e2e/MonitoringE2EIT.java`
- Test: isto

**Okolina:**
- dva dind noda (`Dockerfile.wg`, kao `MultiNodeE2EIT`): edge s Caddyjem i radni node `n1`
- `axllent/mailpit` (SMTP 1025, API 8025) i `mendhak/http-https-echo` (HTTP 8080) u testnoj mreži, zakucane verzije
- profil:
  - `spaas.metrics.sample-interval=5`, `spaas.metrics.read-interval=5s`, `spaas.metrics.enabled=true` i scheduler uključen samo za `MetricsCollector`, `CertExpiry` i `Notifier` (kao što drugi E2E-ovi uključuju svoje)
  - `SPAAS_METRICS_DU_INTERVAL=10` kroz svojstvo instalacije
  - `spaas.logs.recheck=2s`
  - `Notifier` svakih 5 s
- servis `web` (nginx, kao u `ServiceLifecycleE2EIT`) s domenom na `n1`, `mem_limit: 128m`; drugi servis `other` bez domene; vanjska ruta `bad` prema zatvorenom portu na `n1` (Caddy vraća 502)

**Scenarij (`@Order`):**
1. Na oba noda radi kontejner `spaas-metrics` (`docker ps` u dindu). Na edgeu ne postoji objavljen port 2019 (`docker port` Caddyja i `ss -ltn` na hostu edgea ga nemaju).
2. Promet: 200 zahtjeva na `web` i 20 na `bad`, kroz edge (TLS `internal`, SNI i `Host`).
3. U ≤ 90 s `GET /api/metrics/traffic?range=1h`:
   - redak `web` ima `rps > 0` i `p95Ms` različit od null; `bad` ima `e5pct > 0`
   - `totals.rps` ima barem jednu vrijednost veću od 0
   - `certDays` za domenu `web` je veći od 0
4. `GET /api/metrics/nodes`: oba noda imaju `cpu`, `mem` i `disk`. `GET /api/metrics/nodes/n1?range=1h` ima barem 3 točke `cpu`, a u `services` je `web` s `dataBytes > 0`. `GET /api/metrics/services/web?range=1h` ima kontejner s `mem > 0` i `memLimit` 128 MiB. `GET /api/metrics/overview` ima `web` u `top5`.
5. Obavijesti:
   - `PUT /api/monitoring` s pragom `disk: 1`, e-mailom na mailpit i webhookom `http://echo:8080/hook`, uz `allowHosts: [echo, mailpit]`, tajnu webhooka i `kinds` s `node-disk`
   - `GET /api/attention` u ≤ 60 s ima `node-disk` za oba noda
   - echo je primio točno jedan POST `event: open` s obje stavke i ispravnim `X-Spaas-Signature` (provjera HMAC-a iz zapisa echa)
   - mailpit API ima jednu poruku s naslovom koji sadrži „treba pažnju“
   - nakon još tri procjene nema novih poruka
   - prag se vraća na 75; webhook prima `event: resolved`
6. SSRF: `PUT /api/monitoring` s webhookom `http://169.254.169.254/latest` ili `http://localhost:8080/` daje 422 `NOTIFY_TARGET_NOT_ALLOWED`, a s `https://10.0.0.5/` također. `notify.age` i `monitoring.yml` u gitu nemaju URL ni tajnu u čistom tekstu.
7. Logovi uživo:
   - korisnik `ana` dobiva ulogu `viewer` na `service:web` (API iz plana 7)
   - SSE tok `ana` na `web` (`java.net.http`, cookie sesije); zahtjev na `/e2e-trag` daje događaj `line` s tim tekstom u ≤ 10 s
   - tok `ana` na `other` daje 404, a četvrti istodobni tok `ana` daje 429
   - admin u načinu „prikaži kao“ `ana` otvara tok na `web`, a na `other` dobiva 404
   - oduzimanje uloge `ana` daje događaj `end` s `forbidden` na otvorenom toku u ≤ 5 s; na `n1` više nema procesa `docker compose … logs -f` (`ps` u dindu)
8. Nedostupan node: `docker pause` dind kontejnera `n1`; u ≤ 60 s `GET /api/attention` ima `node-unreachable` (error) i echo prima `open` s tom stavkom. Nakon `docker unpause` dolazi `resolved`, a metrike `n1` se nastavljaju bez rupe veće od vremena pauze (zaostatak se čita s noda).

- [ ] **Step 1: Napiši test.**
- [ ] **Step 2: Pokreni:** `… verify -DskipITs=false -Dit.test=MonitoringE2EIT -DargLine=-Xmx1g -Dquarkus.http.test-port=0`. Očekivano: PASS. Greška proizvoda se popravlja u kodu s unit testom koji je reproducira, a ne u E2E-u.
- [ ] **Step 3: Regresija:** `ServiceLifecycleE2EIT`, `MultiNodeE2EIT`, `UsersRbacE2EIT`, `UpgradeMoveE2EIT` i `BackupE2EIT` prolaze. Testovi koji broje kontejnere na nodeu moraju zanemariti projekt `spaas-node` (sad su u njemu dva kontejnera).
- [ ] **Step 4: Commit:** `test(e2e): metrike, Promet, pragovi, obavijesti i logovi uživo`.

---

## Pokrivenost (self-review)

- **Roadmap plan 8:**
  - 1 (prikupljanje, SQLite 24 h i 90 dana, bez Prometheusa): Taskovi 1–4
  - 2 (Promet): Taskovi 7 i 10
  - 3 (Pregled): Taskovi 7 i 11
  - 4 (Servis): Taskovi 7 i 12
  - 5 (Nodeovi): Taskovi 7 i 12
  - 6 (Pažnja 75 %, jedan popis): Taskovi 5, 6 i 11
  - 7 (Obavijesti): Taskovi 8 i 13
  - 8 (Logovi uživo): Taskovi 9 i 13
- **Spec:**
  - §16:
    - izvori `/proc`, Docker stats i Caddy: Taskovi 2–4
    - zdravlje: postojeći health checkovi i WG handshake ostaju u `NodeAttention`, a nedostupan node je iz Taska 4
    - 15 s: Task 3
    - pohrana: Task 1
    - popis pažnje: Taskovi 5 i 6
    - obavijesti za neuspjeli backup, nedostupan node i neuspjelu nadogradnju (`minSeverity: error` ih pokriva; `backup-failed`, `upgrade-failed` i `node-unreachable` su error): Task 8
  - §17: Pregled, Servis, Nodeovi, Promet, Postavke i Logovi: Taskovi 10–13
  - §9 (admin API samo na localhostu): Task 3 i korak 1 u Tasku 14
- **Ledger:**
  - plan 5 (metrike i veličine na disku): Taskovi 3, 4, 7 i 12
  - plan 7 (obavijesti o pažnji): Task 8
  - SSH opterećenje: `ContainerStatusCache` i memorija noda dobivaju podatke iz uzoraka (Task 4)
- **Nije u planu 8:**
  - agent način (5 s, push preko wg0) je plan 9; format uzorka i `SampleParser` su spremni za njega
  - prijevodi GUI-ja (plan 9)
  - upozorenja o potrošnji kontejnera prema limitu kao stavke pažnje: GUI ih samo boji, a spec traži pragove samo za nodeove
  - zadržavanje `notify_log` dulje od 1000 redaka
- **Treba provjeriti na pravim serverima:**
  - `spaas-metrics` na Rocky (SELinux, `label=disable`, mount `/:/host:ro,rslave`) i Ubuntu
  - SSE kroz pravi Caddy edge (flush `text/event-stream`)
  - Vert.x Mail i Vert.x HttpClient s `setServer` u native imageu
  - veličina `metrics.db` nakon 90 dana na klasteru sa 100+ nodeova
