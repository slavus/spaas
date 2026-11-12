# spaas: dizajn

Datum: 2026-11-08
Status: nacrt za odobrenje

Oznake u dokumentu:
- **(odluka korisnika)**: korisnik je to izričito odlučio.
- **(moja odluka)**: odluku je donio Claude tijekom razgovora; korisnik je može promijeniti.
- **(graditelju)**: namjerno ostavljeno onome tko gradi.

Klikabilni prototip (baca se, služi samo kao referenca izgleda i tokova):
`.superpowers/brainstorm/430703-1794145662/content/prototip-v2.html`

---

## 1. Svrha

Danas se aplikacije na nodeovima vode ručno: SSH, uređivanje Caddyfilea, kopiranje `compose.yml` po mapama. Nigdje nema povijesti promjena ni jednog mjesta s kojeg se vidi stanje. spaas je "Kubernetes za siromašne": mala platforma koja servise drži u docker compose datotekama na nodeovima, izlaže ih kroz jedan Caddy s wildcard certifikatom, cijelu konfiguraciju vodi u gitu i daje pregledan GUI s nadzorom, backupom i nadogradnjama.

Uspjeh znači: novi node i novi servis dižu se iz GUI-ja bez ručnog SSH-a. Svaka promjena ima commit. Backup i povratak rade za svaki servis. Ako alat ne radi, sve se i dalje može napraviti ručno, s istim datotekama.

## 2. Ciljevi, ne-ciljevi, anti-ciljevi

**Ciljevi**
- Upravljanje servisima kroz docker compose na proizvoljnom broju nodeova (10 do 100) **(odluka korisnika)**.
- Jedan Caddy kao reverse proxy s wildcard certifikatom (DNS-01). Nijedan servis ne otvara port prema internetu **(odluka korisnika)**.
- Git kao trajni zapis. GUI je glavni, svaka promjena iz GUI-ja je commit, a YAML se može mijenjati i ručno **(odluka korisnika)**.
- Backup prije svake nadogradnje. Online backup za uobičajene baze (Postgres i dr.) **(odluka korisnika)**.
- Priprema noda i instalacija servisa obavljaju svu početnu konfiguraciju: SSH ključevi, fail2ban, paketi, profili s dodatnim paketima, EPEL na RHEL obitelji, ažuriranja OS-a **(odluka korisnika)**.
- Korisnici, uloge i prava; lokalna baza i LDAP su obavezni **(odluka korisnika)**.
- Lokalizacija: hrvatski i najvažniji svjetski jezici **(odluka korisnika)**.
- Lijep, moderan, "geeky" GUI koji ne izgleda kao da ga je napravio AI **(odluka korisnika)**.
- Minimalna potrošnja resursa **(odluka korisnika)**.
- Podrška i za nove servere i za preuzimanje postojećih servera na kojima servisi već rade, bez rušenja onoga što radi **(odluka korisnika)**.
- Open source, namijenjeno i drugima na korištenje **(odluka korisnika)**. Prva stvarna upotreba je na Hetzneru **(odluka korisnika)**.
- Što više komponenti platforme radi u kontejnerima. Na hostu ostaje samo ono što mora biti tamo **(odluka korisnika)**.

**Ne-ciljevi (za sada)**
- Podman i k3s kao runtime. Arhitektura ih mora predvidjeti, ali se ne grade **(odluka korisnika)**.
- Automatsko premještanje servisa kad node padne, repliciranje servisa, autoscaling.
- Servis za prijavu (SSO, Keycloak i slično) kao dio platforme **(odluka korisnika)**.
- Više edge nodeova i HA Caddyja. Predvidjeti, ne graditi.
- Servisi koji se protežu preko više nodeova (npr. Garage klaster s replikacijom).

**Anti-ciljevi (promašaj čak i ako radi)**
- Stanje koje postoji samo u bazi alata i ne može se pročitati ni popraviti ručno na nodu ili u gitu.
- Teška infrastruktura za sam alat: Prometheus, Kubernetes, baza kao zaseban servis, JVM koji troši stotine MB.
- Tajne u gitu u čistom tekstu, ili node koji može pročitati tajne tuđih servisa.
- GUI koji izgleda kao generički SaaS predložak.

## 3. Pojmovi

| Pojam | Značenje |
|---|---|
| Klaster | Skup nodeova kojima upravlja jedan kontroler i jedan git repo. |
| Node | Linux poslužitelj s Dockerom; pristup SSH-om, ključem. |
| Edge node | Node na kojem radi Caddy. Jedan po klasteru. |
| Kontroler | spaas binary s GUI-jem i API-jem. Jedan po klasteru. |
| Agent | Isti spaas binary u načinu `agent` na nodeu. Opcionalan po nodeu. |
| Servis | Jedan `compose.yml`: aplikacija i sve što joj treba (baza, cache, worker). Zamjenjuje riječ "aplikacija" posvuda **(odluka korisnika)**. |
| Kontejner | Jedan servis unutar compose datoteke. |
| Profil | YAML recept za pripremu noda (paketi, sshd, fail2ban, sysctl...). |

## 4. Arhitektura

```
                      internet :443
                           │
                ┌──────────▼───────────┐
                │ edge node (fsn01)     │
                │  caddy (compose)      │◄── wildcard *.apps.example.hr (DNS-01)
                │  spaas kontroler      │──► git repo (remote)
                │  (systemd, native)    │──► restic cilj (offsite)
                └──────────┬───────────┘
                     wg0 (zvijezda)
        ┌──────────────────┼──────────────────┐
   ┌────▼─────┐       ┌────▼─────┐       ┌────▼─────┐
   │ node     │       │ node     │  ...  │ node     │
   │ /services│       │ /services│       │ /services│
   │ agent?   │       │ agent?   │       │ agent?   │
   └──────────┘       └──────────┘       └──────────┘
```

- **Na edge nodeu po zadanom nema običnih servisa**, jer se tamo nalaze kontroler, age ključ klastera i DNS token. Edge je u čarobnjaku isključen iz preporuke za smještaj. Admin to može svjesno uključiti, npr. za mali klaster, a GUI ga tada upozori **(moja odluka)**.
- **Komponente u kontejnerima (odluka korisnika: što više u kontejnerima).** Sve komponente platforme su Docker imageovi i rade kao compose projekti:

  | Image | Gdje | Uloga |
  |---|---|---|
  | `spaas/controller` | edge | GUI i API |
  | `spaas/node` | svaki node | rasporedi backupa i provjera; u agent načinu i metrike i naredbe |
  | `spaas/caddy` | edge | xcaddy s DNS pluginom |
  | `spaas/tools` | svaki node | restic, rsync, sqlite3, zstd, jq; kontejner koji se pokreće i briše za backup i vraćanje |

  Na hostu ostaje samo: Docker, WireGuard (kernel modul i `wg-quick`), sshd, fail2ban, vatrozid, chrony, automatska sigurnosna ažuriranja i alati iz profila za admina.
- **Kontroler** radi u kontejneru na edge nodeu, kao compose projekt `/services/spaas` **(moja odluka)**. Volumeni su `_data/state` (SQLite, git radna kopija) i `_data/keys` (age ključ, SSH ključ, 0600). Kontroler pristupa nodeovima SSH-om, a lokalnom Dockeru preko socketa. GUI je dostupan kroz Caddy na npr. `spaas.<bazna domena>`. Native image (GraalVM/Mandrel) na distroless bazi drži image malim i potrošnju RAM-a niskom.
- Kontroler upravlja nodeovima **preko SSH-a** (zadano) ili **preko agenta**, a način se bira po nodeu **(odluka korisnika: oba)**. Oba načina izvode iste operacije.
- Kontejner `spaas/node` radi na svakom nodeu u oba načina:
  - **SSH način:** samo izvršava zakazane poslove (backup, provjera drifta, provjera profila).
  - **Agent način:** uz to šalje metrike i događaje u stvarnom vremenu preko wg0 i prima naredbe.

  Ima pristup Docker socketu i `/proc`, `/services` i `/backups` hosta (read-only gdje može) i ograničen je na 64 MB.
- Na nodeovima se koristi `docker compose` CLI, a ne udaljeni Docker API, tako da je svaka akcija ista naredba koju bi admin pokrenuo ručno **(moja odluka)**.
- **Runtime** je iza sučelja (pokreni, zaustavi, primijeni, logovi, statistika, pull). Sada postoji samo Docker implementacija; Podman i k3s dolaze kasnije **(odluka korisnika)**.
- **Mreža** je iza sučelja "mrežni provider" (vidi 8).

## 5. Git repozitorij

Jedan repo po klasteru. Predložena struktura **(moja odluka)**:

```
cluster.yml                 # ime, bazna domena, mreža, edge node, zadani jezik, DNS provider
cluster/rbac.yml            # uloge, dodjele, LDAP mapiranja (bez lozinki)
nodes/<node>.yml            # adresa, wg IP, oznake, profili, način (ssh|agent), host ključ (javni)
wireguard/peers/<node>.pub  # javni WG ključevi
profiles/<profil>.yml       # recepti za pripremu noda
profiles/hooks/*.sh         # vlastite skripte nakon profila
bootstrap/{rhel,debian}.sh  # generirane idempotentne skripte (commitane, mogu se pokrenuti ručno)
caddy/Caddyfile             # generirano + ručni dio
services/<servis>/compose.yml
services/<servis>/app.yml   # domena, izloženi kontejner, oznake, plan backupa, admini
services/<servis>/.env.age  # šifrirane varijable
secrets/restic/<servis>.age
secrets/s3/<node>.age
secrets/caddy.age           # DNS API token
secrets/ldap.age            # LDAP bind lozinka
```

`app.yml` primjer:

```yaml
name: nextcloud
node: hel10
labels: { tim: office }
domain: cloud.apps.example.hr
expose: { container: app, port: 80 }
backup:
  mode: app-stop            # online | app-stop | full-stop
  schedule: "0 3 * * *"
  keep: { local: 3, daily: 7, weekly: 4, monthly: 6 }
  verify: weekly
  pre:  ["docker compose exec -T app php occ maintenance:mode --on"]
  post: ["docker compose exec -T app php occ maintenance:mode --off"]
admins: [ana]
```

## 6. Na nodeu

```
/services/<servis>/compose.yml   # isto kao u gitu
/services/<servis>/app.yml
/services/<servis>/.env          # 0600 root, dešifrirano iz .env.age
/services/<servis>/_data/<dir>/  # SVI podaci servisa, po kontejneru
/backups/<servis>/<vrijeme>/     # lokalne snimke
/etc/spaas/                      # restic lozinke servisa na ovom nodeu, agent konfiguracija
```

Bazna putanja se može podesiti po klasteru i po nodeu, a zadana je `/services` **(moja odluka)**. Na preuzetim serverima može ostati postojeća, npr. `/apps`. Struktura ispod nje je uvijek ista.

## 7. Model servisa i pravila za compose

Svaki `compose.yml` kojim upravlja spaas mora poštovati ova pravila. Alat ih nameće pri kreiranju i provjerava pri spremanju:

1. Svi volumeni su bind mountovi pod `./_data/<dir>`. Imenovani volumeni se pri uvozu prepisuju u bind mountove.
2. Nema `ports:` prema javnim adresama. Jedina iznimka je WireGuard način, gdje izloženi kontejner objavljuje port **samo na wg IP-u noda** (vidi 8).
3. Mreže: `internal` (samo unutar servisa) za sve kontejnere; `edge` (external) samo za izloženi kontejner.
4. `env_file: .env` na svim kontejnerima.
5. `deploy.resources.limits` (cpus, memory) na svakom kontejneru.
6. Labela `spaas.backup: postgres|mariadb|redis|sqlite|files|none` na svakom kontejneru; za sqlite i `spaas.backup.sqlite: <putanja>`.
7. `restart: unless-stopped`.

Kad se zalijepi vlastiti compose (uvoz), alat: prebaci volumene u `_data`, ukloni objavljene portove, prvi kontejner s portom proglasi izloženim, doda mreže, prepozna baze po imenu imagea i doda labele, a `environment` premjesti u `.env`. Ključevi koji sadrže PASS, SECRET, KEY ili TOKEN postaju tajne.

**Predlošci servisa** za početak: gitea, n8n, nextcloud, wordpress, uptime-kuma, garage, postgres (samostalno), vlastiti compose. Predložak definira kontejnere, labele, zadani način backupa, hookove i tajne koje se generiraju.

**Instalacija servisa** (u ovom redoslijedu):
1. `mkdir` za `_data/<dir>` s ispravnim vlasnikom (npr. 999 za postgres).
2. Na RHEL obitelji SELinux oznaka `container_file_t` (ili `:Z` na volumenima) **(graditelju: odabrati jedno)**.
3. Generiranje tajni u `.env` (0600) i `.env.age` u git.
4. `restic init` za repozitorij servisa s vlastitom lozinkom.
5. `docker compose pull`.
6. Prvo se pokreću kontejneri baza i čeka se da budu healthy, zatim ostali.
7. Health check, Caddy reload, provjera HTTPS-a.
8. Prvi backup, commit.

## 8. Mreža

Bira se po klasteru **(odluka korisnika: oba načina)**.

**WireGuard (zadano)**
- Topologija **zvijezda**: svaki node ima peer samo prema edge nodeu. Servisi na različitim nodeovima ne razgovaraju izravno, jer je baza unutar istog composea kao aplikacija **(korisnik potvrdio zaključak)**.
- Podmreža `10.10.0.0/24` (ili veća za više od 250 nodeova) **(graditelju)**.
- Na edge nodeu Caddy dolazi do lokalnih servisa preko docker mreže `edge` (ime kontejnera).
- Na ostalim nodeovima izloženi kontejner objavljuje `"<wg_ip>:<host_port>:<port>"`. Alat dodjeljuje host portove iz raspona (npr. 18000+) i zapisuje ih u `app.yml` **(moja odluka)**.
- Privatni WG ključ generira se na nodeu i ne napušta ga; u git ide samo javni.

**Swarm overlay (opcija)**
- Swarm služi samo za mrežu, ne za orkestraciju. Postoji `attachable` overlay mreža `edge`, servisi ostaju obični `docker compose`, a Caddy dolazi do njih po imenu.
- VXLAN ide preko wg0, tako da je promet između nodeova šifriran **(moja odluka)**.
- Promjena načina mreže prepisuje compose datoteke svih izloženih servisa i Caddyfile u jednom commitu, a primjenjuje se node po node.

## 9. Caddy

- Caddy radi na edge nodeu u vlastitom composeu, s vlastitim buildom (xcaddy) koji uključuje DNS plugin za odabranog providera (npr. `caddy-dns/cloudflare`, `caddy-dns/hetzner`) zbog wildcard certifikata preko DNS-01.
- **Caddyfile je izvor istine** i nalazi se u gitu, jer ga čovjek može pročitati i ručno popraviti **(odluka korisnika: "konf je u Caddyfile")**. Ima dva dijela: generirani (rute iz `app.yml`) i ručni ispod oznake `# --- ručno ---`, koji alat ne dira.
- Primjena: `caddy reload` (ili admin API `/load` s Caddyfile adapterom). Admin API sluša **samo na localhostu**. Postojeći `compose.yaml` u repou objavljuje 2019 prema van, i to treba ukloniti.
- Metrike: `metrics` s `per_host` u globalnim opcijama. Kontroler čita `/metrics` i računa req/s, p95 i postotak 5xx po domeni. **(graditelju: potvrditi točan naziv opcije i metrika u dokumentaciji Caddyja 2.10)**
- U GUI-ju se prikazuje koliko još vrijedi wildcard certifikat.

## 10. Tok promjena i drift

1. **Promjena iz GUI-ja:** promijene se datoteke u radnoj kopiji repoa, napravi se commit (autor je prijavljeni korisnik) i push, pa primjena na nodeu (`docker compose up -d` ili reload Caddyja). Opcija "samo commitaj" preskače primjenu.
2. **Ručni push u repo:** kontroler to prepoznaje preko webhooka ili pollinga (zadano 60 s), pa primjenjuje promijenjene servise i nodeove.
3. **Ručna izmjena na nodeu:** periodična provjera (zadano 5 min) uspoređuje hash datoteka na nodeu (`compose.yml`, `app.yml`, `.env`) s gitom. Razlika postaje **drift**, vidljiv u GUI-ju s diffom i dvije akcije:
   - **Prihvati u git:** stanje s noda postaje commit.
   - **Pregazi:** na node se vraća verzija iz gita i radi se `docker compose up -d`.
4. Isti mehanizam vrijedi i za stanje noda u odnosu na profile (vidi 13).

Ako između promjene iz GUI-ja i ručnog pusha dođe do konflikta, **(graditelju)**: predlažem da GUI odbije spremanje ako je HEAD u međuvremenu promijenjen te traži osvježavanje.

## 11. Backup

### Generički format (isti za svaki servis)

```
/backups/<servis>/<vrijeme>/
├── manifest.json     # git commit, digesti imageova, strategija po kontejneru, sha256 svih datoteka
├── config/           # compose.yml, app.yml, .env.age iz gita za taj commit
├── db/               # logički dumpovi baza
└── data/             # kopije _data/<dir>
```

Nakon lokalne snimke radi se `restic backup` na offsite lokaciju. Lokalno se čuva zadnjih N snimki, a offsite dnevne, tjedne i mjesečne (zadano 3 lokalno, 7/4/6 offsite).

### Načini (po servisu)

| Način | Što radi | Zastoj |
|---|---|---|
| online | Baze se dumpaju dok rade, datoteke se kopiraju dok servis radi | nema |
| app-stop | Zaustave se aplikacijski kontejneri; baze rade i dumpaju se; kopija datoteka; start | kratki, samo aplikacija |
| full-stop | `docker compose stop`, hladna kopija cijelog `_data`, start. Generički, radi za sve. | cijeli servis |

Zadani način daje predložak. Za nepoznati compose zadano je `full-stop`.

### Strategije po kontejneru (labela `spaas.backup`)

| Strategija | Prepoznaje se po | Backup | Vraćanje |
|---|---|---|---|
| postgres | image `postgres*` | `pg_dump -Fc` (po bazi) + `pg_dumpall --globals-only`, online | `pg_restore --clean --if-exists` |
| mariadb | `mariadb*`, `mysql*` | `mariadb-dump --single-transaction --routines --triggers --all-databases` | `mariadb < dump` |
| redis | `redis*`, ako uloga nije cache | `BGSAVE`, čekanje na `LASTSAVE`, kopija `dump.rdb` | kopija natrag dok je redis zaustavljen |
| sqlite | labela `spaas.backup.sqlite` | `sqlite3 <db> ".backup ..."` iz pomoćnog kontejnera nad istim volumenom | zamjena datoteke |
| files | aplikacija s `_data` | `rsync -a` u `data/` | `rsync -a --delete` natrag |
| none | worker, cache | ništa | - |

Dumpovi se rade kroz `docker compose exec -T <kontejner>` i streamaju izvan kontejnera, a vjerodajnice se čitaju iz `.env`.

### Gdje se backup izvršava
Backup **mora raditi i kad kontroler ne radi** **(moja odluka)**. Zato kontroler iz `app.yml` generira skriptu `/etc/spaas/backup/<servis>.sh` na nodeu servisa, a raspored izvršava kontejner `spaas/node` na tom nodeu, i u SSH i u agent načinu. Skripta koristi `docker compose exec` za dumpove i jednokratni kontejner `spaas/tools` za rsync i restic. Admin je može pokrenuti i ručno, bez alata: `sh /etc/spaas/backup/<servis>.sh`.

Kontroler samo čita rezultate (status, `manifest.json`) i pokreće ručne backupe tako da pozove istu skriptu. Kad kontroler ne radi, backupi idu dalje, a rezultati se pokupe kad se vrati.

`restic check` i `forget --prune` pokreće kontroler (vidi Restic).

### Ostalo
- **Hookovi** `pre` i `post` po servisu (npr. maintenance mode Nextclouda).
- **Zaključavanje:** samo jedan backup po servisu odjednom (`flock`), a nadogradnja čeka backup.
- **Raspored:** cron izraz po servisu, sa slučajnim pomakom do 10 min da ne krenu svi nodeovi odjednom.
- **Provjera:** jednom tjedno zadnji backup se vrati u privremenu kopiju servisa, prođe health check i kopija se obriše. Zadano je uključeno za servise s bazom. Uz to se iz kontrolera tjedno radi `restic check --read-data-subset=5%`, a mjesečno `forget --prune`.
- **Neuspjeh:** servis se pojavljuje u "treba pažnju". Dva propuštena backupa zaredom znače upozorenje.
- **Vraćanje:** bira se opseg (sve / samo baze / samo datoteke) i cilj (preko postojećeg / kao kopija `<servis>-restore` na odabranom nodeu, bez domene). Prije vraćanja preko postojećeg radi se sigurnosna snimka trenutnog stanja, a vraćanje se potvrđuje upisom imena servisa. Restore odbija snimku kojoj se ne slažu kontrolni zbrojevi.

### Restic
- **Jedan repozitorij po servisu** (`<cilj>/spaas/<servis>`), svaki s vlastitom lozinkom **(moja odluka)**. Gubi se deduplikacija između servisa, ali se dobiva izolacija.
- Svaki node ima S3 ključ ograničen na prefikse svojih servisa. **Ključeve u v1 admin stvara ručno** kod svog providera i unosi ih u GUI (obrazac po nodeu). Automatsko stvaranje ključeva je kasnije, i to najprije za Garage **(moja odluka)**.
- `forget --prune` i `check` pokreće kontroler s posebnim ključem koji ima pravo brisanja. Ključevi na nodeovima mogu samo dodavati (gdje cilj to podržava) **(moja odluka)**.
- Snimka se na drugi node (kopija vraćanja na drugom nodeu, premještanje servisa) dohvaća ključem klastera **samo za čitanje** (`secrets/backup-reader.age`, npr. S3 GetObject i ListBucket na `spaas/*`), koji ide samo privremeno na ciljni node. Administratorski ključ nikad ne ide na node; bez ključa za čitanje kopija na drugi node i premještanje se odbijaju (`BACKUP_READER_MISSING`). Za SFTP vrijedi ključ ciljnog noda (plan 6).
- Podržani ciljevi: S3, SFTP (od plana 4; do tada se odbija), `rest-server --append-only` (preporuka protiv ransomwarea), S3 s object lockom.
- Garage može biti obični servis u klasteru za interne potrebe. Backup na Garage u istom klasteru nije offsite i GUI to mora jasno reći.

## 12. Nadogradnje servisa

- Nadograđuje se pojedini kontejner unutar servisa: bira se kontejner i novi tag iz registryja.
- Koraci:
  1. Backup cijelog servisa u njegovom načinu (može se isključiti).
  2. `docker compose pull <k>`, zatim `docker compose up -d <k>`.
  3. Health check.
  4. Commit; u povijesti je zapisano koji backup pripada tom commitu.
- **Povratak** iz povijesti ("vrati na stanje prije") vraća stari tag i podatke iz backupa povezanog s tim commitom.
- **Postgres, nova glavna verzija** (npr. 15 na 16):
  1. `pg_dumpall` sa starom verzijom.
  2. Stop.
  3. Stari `_data/pg` se preimenuje i čuva 7 dana.
  4. Nova verzija se pokreće s praznim direktorijem.
  5. Vraća se dump.

  GUI upozorava na zastoj i daje procjenu trajanja. `pg_upgrade` je za kasnije.

## 13. Priprema noda i ažuriranja OS-a

### Dodavanje noda (čarobnjak)
1. **Pristup:** adresa, korisnik, jednokratna lozinka ili ključ koji je već na nodeu. Prepoznaje se distribucija (`/etc/os-release`) i hardver. Zapisuje se otisak host ključa.
2. **Profili:** `base` je obavezan; ostali se biraju. Mogu se dodati paketi i vlastita skripta samo za taj node. Prikazuje se generirana skripta.
3. **Pokretanje:** koraci se izvršavaju i prikazuju jedan po jedan:
   1. Ključevi u `authorized_keys`, hostname, UTC.
   2. Repozitoriji (EPEL i CRB na RHEL obitelji, Docker CE).
   3. Prvo ažuriranje sustava.
   4. Paketi iz profila.
   5. Docker s `daemon.json`.
   6. Ojačavanje sshd-a. Nova sesija se testira prije reloada, da se ne izgubi pristup.
   7. fail2ban i vatrozid.
   8. WireGuard.
   9. sysctl, journald, chrony i automatska sigurnosna ažuriranja.
   10. SELinux oznake (RHEL obitelj).
   11. Mape i compose projekt `spaas/node`.
   12. Mreža `edge` i provjera WG handshakea.
   13. Commit.

### Preuzimanje postojećeg servera (odluka korisnika: i stari i novi)
Preuzimanje je poseban način čarobnjaka. Načela:
- Ništa se ne mijenja bez izričite potvrde za taj korak.
- Svaka promijenjena datoteka sprema se u `/etc/spaas/adopt-backup/<vrijeme>/`, a svaki korak ima povratak.

Koraci:
1. **Otkrivanje (samo čitanje).** Prikuplja se:
   - OS i verzija Dockera
   - compose projekti (`docker compose ls`, labela `com.docker.compose.project.working_dir`)
   - samostalni kontejneri, imenovani volumeni i bind mountovi
   - objavljeni portovi i postojeći Caddyfile ili drugi reverse proxy
   - stanje vatrozida, `sshd_config`, `authorized_keys`, slobodni disk

   Rezultat je izvještaj s planom: što će se promijeniti i čime to prijeti radu postojećih servisa.
2. **Uvoz bez promjena.** Postojeće compose datoteke i Caddyfile ulaze u git kakvi jesu. Servisi dobivaju stanje **„preuzet, nije usklađen“**: vide se, nadziru, imaju logove i restart, ali alat ih još ne prepisuje. Postojeći Caddy blokovi idu u ručni dio Caddyfilea.
3. **Postupno ojačavanje noda**, svaki korak zasebno potvrđen:
   - ključevi se dodaju, a postojeći se ne brišu
   - fail2ban
   - vatrozid se najprije uključuje u načinu revizije i popisuje portove koje postojeći servisi koriste; tek nakon potvrde ide `deny`
   - isključivanje prijave lozinkom
   - pri preuzimanju nema prisilnog punog ažuriranja OS-a
4. **Usklađivanje servisa jedan po jedan.** Postupak:
   1. Backup.
   2. Seljenje imenovanih volumena u `_data`, uz zaustavljanje i kopiju.
   3. Labele i limiti.
   4. Prelazak prometa: nova Caddy ruta se testira dok stari objavljeni port još radi, a tek onda se port uklanja.

   Rezultat je servis po pravilima iz 7. Do usklađivanja servis može ostati u starom stanju neograničeno dugo.
5. **Novi Caddy** zamjenjuje stari proxy tek kad su sve rute prenesene ili prebačene u ručni dio.

### Profili
YAML u `profiles/`; spajaju se redom, a kasniji nadjačava ranije. Iz njih se generira idempotentna shell skripta po obitelji distribucije. Ta se skripta commita i može se pokrenuti ručno **(moja odluka: shell skripte umjesto Ansiblea, zbog minimalnih ovisnosti i ručnog rada; graditelj može predložiti drugačije)**.

- **base (obavezan):**
  - Paketi na hostu: ca-certificates, curl, wireguard-tools, fail2ban, chrony; na RHEL-u dnf-automatic, firewalld i policycoreutils-python-utils; na Debianu unattended-upgrades, nftables i needrestart. Restic, rsync, sqlite3, jq i zstd za backup su u imageu `spaas/tools`, ne na hostu (vidi 4).
  - Docker `daemon.json`: `log-driver: local` s max-size 20m i 3 datoteke, `live-restore: true`, `userland-proxy: false`.
  - sshd: `PasswordAuthentication no`, `KbdInteractiveAuthentication no`, `PermitRootLogin prohibit-password`, `MaxAuthTries 3`.
  - fail2ban: jail `sshd` (maxretry 5, findtime 10m, bantime 1h, `bantime.increment`, maxtime 1w) i `recidive`; backend systemd; ignoreip za WG podmrežu i admin IP-jeve.
  - Vatrozid: deny; dopušteno 22/tcp i 51820/udp.
  - sysctl: swappiness 10, overcommit_memory 1, inotify watches, somaxconn.
  - journald 500M, UTC, chrony.
  - Automatska ažuriranja: samo sigurnosna, bez automatskog restarta.
  - SELinux ostaje enforcing.
- **tools:** fish (shell za root), htop, btop, ncdu, nmon, tmux, vim, iotop, sysstat, mtr, tcpdump, lsof, strace, ripgrep, tree, unzip, git, smartmontools, bind-utils ili dnsutils, fd-find. Uz to MOTD s nodeom i servisima te fish skraćenice (`dc`, `sv`).
- **edge:** 80/tcp, 443/tcp i 443/udp; `net.core.rmem_max` i `wmem_max` 7500000 (HTTP/3).
- **db:** transparent hugepages `never`, dirty ratio, `noatime` za `/services`.
- **small** (16 G ili manje): zram 50%, journald 200M, `max-concurrent-downloads: 2`.
- Predloženo, nije uključeno: aide ili rkhunter, auditd, logwatch.

Podržane distribucije za v1: Ubuntu 22.04 i 24.04, Debian 12, Rocky Linux 9, AlmaLinux 9, RHEL 9 **(moja odluka)**.

**Odstupanje noda od profila** provjerava se svakih 6 h (npr. uklonjen paket, promijenjen sshd_config). U GUI-ju se prikazuje uz akciju "primijeni profil ponovno". Postoji i "suha proba" koja pokazuje razlike bez promjena.

### SSH ključevi
- **Kontroler** ima vlastiti ključ `spaas-control`.
- **Admini i operateri klastera:** njihovi javni ključevi raspoređuju se na sve nodeove. Kad korisnik izgubi ulogu, ključ se uklanja.
  - Ključ je u gitu (`cluster/user-keys/<korisnik>.pub`, javni ključ). Postavlja ga sam korisnik (izbornik korisnika → „Moj SSH ključ“) ili admin (Postavke → Korisnici). Provjera je ista kao za ključeve klastera: jedan redak, bez opcija, ed25519, ecdsa ili RSA od 3072 bita. Opozvan ključ i ključ koji se već koristi se odbijaju.
  - Na nodeove ide ključ korisnika koji ima `node.manage` na cijelom klasteru i nije onemogućen. Za LDAP korisnika vrijede grupe iz zadnje prijave ili potvrđene sinkronizacije, i to samo dok je LDAP uključen i radi periodička sinkronizacija (`syncMinutes` > 0). Bez nje se korisnik uklonjen u LDAP-u ne bi otkrio, pa njegov ključ nije na nodeovima, novi se ne može postaviti (422), a klaster ima pažnju `user-keys-ldap-sync-off`. Pretraga grupa koja ne uspije ili je nepotpuna je greška LDAP-a; nikad se ne spremaju prazne ni djelomične grupe. Redak je u bloku spaas iza ključeva klastera, s komentarom `spaas-user:<korisnik>`. Retke izvan bloka spaas nitko ne dira.
  - Odluka je po korisniku: dopušteno, odbijeno ili bez odluke. Odbijeno se uklanja uvijek: nema ključa u gitu, ključ je opozvan, račun je onemogućen ili obrisan, LDAP korisnik je onemogućen ili nepoznat, nema prava. Bez odluke je samo korisnik čija se prava ne mogu izračunati (npr. `rbac.yml` nije ispravan). Njegov postojeći redak ostaje ako je jednak ključu u gitu, ali se ne dodaje na nodeove na kojima ga nema. LDAP koji ne radi ne mijenja ništa.
  - Ključevi korisnika ne ulaze u `bootstrap/<n>.sh`. Skripta noda (primjena profila, pregazi drift, priprema, korak keys ili profila preuzetog servera) zamjenjuje blok, a kontroler odmah nakon nje ponovno upisuje ključeve korisnika. Ručno pokrenutu skriptu ispravlja satna provjera. Provjera profila (`--check`) na nodeu ne gleda retke `spaas-user:*`, nego ih kontroler uspoređuje s očekivanima: redak korisnika koji ne smije biti na nodeu je odstupanje koraka keys. Usklađivanje radi pri promjeni `rbac.yml` ili `cluster/user-keys/` (i pushem mimo kontrolera), LDAP sinkronizaciji, promjeni ključa ili korisnika, nakon skripte noda i svaki sat. Satna provjera ne čeka zauzeti node.
  - Kad uklanjanje s noda ne uspije (node nedostupan ili zauzet), node dobiva pažnju `user-key-pending` dok sljedeći upis ne uspije. Ostali nodeovi se upisuju normalno. Node bez bloka spaas dobiva pažnju `user-key-skipped`.
- **Host ključevi nodeova** (javni) zapisani su u `nodes/<node>.yml` i provjeravaju se pri svakom spajanju.

### Ažuriranja OS-a
- Prikaz po nodeu:
  - broj dostupnih i sigurnosnih ažuriranja
  - treba li restart (`needs-restarting -r` na RHEL obitelji, `/var/run/reboot-required` na Debianu)
  - repozitoriji, kernel, zadnji restart
- **Ažuriranje jednog noda:**
  1. Opcionalni backup servisa na nodeu.
  2. `dnf -y upgrade --refresh` ili `apt-get update && apt-get -y full-upgrade`.
  3. Restart prema politici: samo ako treba, nikad, ili u prozoru.
  4. Čekanje SSH-a ili agenta i WG handshakea.
  5. Health check svih servisa na nodeu.
- **Postupno ažuriranje više nodeova:** zadano jedan po jedan. Prvo idu nodeovi bez servisa, a edge zadnji. Postupak staje ako neki servis ne prođe health check.

## 14. Tajne

- **age ključ klastera** je u volumenu kontrolera (`/services/spaas/_data/keys/age.key`, 0600) i nije u gitu.
- **Šifriranje:** sve `.age` datoteke šifrirane su za ključ klastera i za **recovery ključeve** admina (npr. YubiKey preko age-plugin-yubikey i papirnati ključ u sefu).
- **Nodeovi nikad ne dobivaju age ključ.** Dobivaju samo dešifrirane tajne svojih servisa: `.env` i restic lozinku. Provaljeni node otkriva samo svoje servise.
- **Oporavak bez kontrolera:** git repo + recovery ključ daju sve konfiguracije i tajne, uključujući restic lozinke, a od njih se vraćaju svi backupi.

**Tablica tajni:**

| Tajna | U gitu | Gdje se koristi |
|---|---|---|
| `.env` servisa | `services/*/.env.age` | samo node servisa |
| restic lozinka | `secrets/restic/<servis>.age` | samo node servisa |
| S3 ključ za backup | `secrets/s3/<node>.age` | node, samo njegovi prefiksi |
| DNS API token | `secrets/caddy.age` | samo edge |
| LDAP bind lozinka | `secrets/ldap.age` | samo kontroler |
| WG privatni ključ | ne | ostaje na nodeu |
| `spaas-control` SSH ključ | ne | kontroler |

**Ostalo:**
- **Rotacija:** po tajni; za ključ klastera ponovno se šifrira sve u jednom commitu.
- **GUI za `.env`:**
  - tablica ili tekst
  - tajne su skrivene; prikaz traži pravo i bilježi se u audit log
  - generiranje nasumične vrijednosti
  - uvoz iz zalijepljenog `.env`
  - u povijesti se vidi samo koji se ključ promijenio, nikad vrijednost

**(graditelju):** age iz Jave preko biblioteke ili pozivom `age` binaryja.

## 15. Korisnici, uloge, prava

- **Lokalni korisnici** žive u bazi kontrolera: lozinka argon2id, TOTP obavezan za lokalne račune. Postoji lokalni račun `breakglass` koji radi i kad LDAP ne radi.
- **LDAP:**
  - postavke: URL (ldaps), bind DN, base, filter, atributi korisnika, base grupa i atribut članstva
  - sinkronizacija svakih 15 min i pri prijavi
  - test veze i test pojedinog korisnika (koje bi uloge dobio)
  - korisnici se ne kopiraju; prijava ide na LDAP. Kontroler pamti samo poznate korisnike (barem jednom prijavljene) i njihove grupe, bez lozinki, za sinkronizaciju, popis i „prikaži kao“. Imena su malim slovima; `spaas`, `sustav` i `breakglass` (u bilo kojem obliku) nikad ne idu kroz LDAP, a lokalni račun istog imena ima prednost. Lokalni račun ima prednost bez obzira na velika i mala slova: ime koje odgovara lokalnom računu (npr. `ADMIN` za `admin`) nikad ne ide u LDAP, a LDAP korisnik istog imena kao lokalni račun se odbija. U popisu poznatih LDAP korisnika su i oni koji se prijavljuju bez ijedne uloge (prijava se odbije, ali zapis ostaje za pregled i dodjelu). Dodjele u rbac.yml za LDAP korisnike pišu se malim slovima (kao uid iz LDAP-a); drugi oblik slova ne odgovara nijednom LDAP korisniku, a API takvo ime ne prihvaća. Ispad LDAP-a ne broji se u ograničenje pokušaja prijave, a ograničenje po adresi ne vrijedi za breakglass. Grupe pročitane pri prijavi odmah vrijede i u ostalim otvorenim sesijama tog korisnika.
  - LDAP je uvijek postojeći vanjski poslužitelj (LDAP ili AD); spaas nema ugrađeni LDAP servis. Postavke: URL, CA certifikat (PEM), bind DN i bind lozinka (u `secrets/ldap.age`), base DN i filtar korisnika, atributi imena, prikaznog imena i maila, base DN grupa i atribut članstva, mapiranja grupa na uloge, interval sinkronizacije, test veze i test korisnika.
  - veza: `ldaps://` ili `ldap://` sa StartTLS-om, uvijek s provjerom certifikata i imena hosta (CA iz postavki ili sistemski truststore, provjera imena kao za HTTPS). Nešifrirani `ldap://` bez StartTLS-a dopušta samo svojstvo `spaas.ldap.allow-plain`, uključeno samo u profilima razvoja i testova (`%dev`, `%stack`, `%test`); za razvoj `dev/stack` diže openldap. Na mreži `edge` nisu dopušteni `aliases`, `hostname`, `links` ni ključevi servisa oblika imena drugog kontejnera (`<servis>-<kontejner>-<n>`, `caddy`, `spaas`), da nijedan kontejner ne preuzme upstream Caddyja ili kontrolera. Spajanje 5 s, operacija 10 s, cijela prijava najviše 15 s, sinkronizacija najviše 5 min. Nova adresa ili povjerenje (URL, CA, StartTLS) ne dobiva spremljenu bind lozinku: treba je upisati ponovno, a postojeće LDAP sesije se opozivaju; isto i kad se LDAP isključi bilo kojim putem (GUI, git), i kad se to dogodilo dok kontroler nije radio.
  - nedostupan LDAP: LDAP prijava i, dok LDAP ne odgovori (prijava, sinkronizacija ili test), i neuspjela lokalna prijava dobivaju isti odgovor 503 („LDAP nije dostupan; lokalni računi (breakglass) rade“), pa odgovor ne otkriva je li ime lokalno. Nakon greške veze LDAP se 15 s ne pokušava. Ostaje vremenska razlika prvog pokušaja (čekanje na timeout).
  - sinkronizacija: greška ili nijedan pronađeni korisnik ne mijenja ništa i daje pažnju `ldap-sync-failed`. Korisnik kojeg pretraga po imenu ne nađe onemogućuje se (i gubi sesije) tek kad BASE pretraga na zapamćeni DN potvrdi da zapisa nema ili više ne odgovara filtru; korisnik s novim DN-om je druga osoba (onemogućuje se; nova prijava tog imena odbija se dok administrator ne obriše starog korisnika u Postavke → Korisnici, pa ne nasljeđuje dodjele). Kad bi se onemogućilo više od max(2, 10 %) aktivnih korisnika, ne mijenja se ništa dok administrator ne potvrdi prisilnu sinkronizaciju (audit). Nove grupe vrijede i u otvorenim sesijama. Uz `syncMinutes: 0` nema sinkronizacije: uklonjeni korisnik se ne može prijaviti, ali postojeće sesije traju do isteka (najviše 12 h).
  - onemogućeni računi: filtar korisnika treba ih isključiti, npr. AD `(&(objectClass=user)(!(userAccountControl:1.2.840.113556.1.4.803:=2)))`, OpenLDAP s ppolicy `(&(objectClass=inetOrgPerson)(!(pwdAccountLockedTime=*)))`; tada ih i sinkronizacija onemogućuje.
- **Uloge** su skup prava. Ugrađene su Admin klastera (zaključana), Operater, Vlasnik servisa, Developer i Čitač, a mogu se dodati i vlastite. Pravo daje admin klastera ili vlasnik servisa.
- **Prava:**
  - servisi: pregled, logovi, start/stop/restart, compose i postavke, nadogradnja, izmjena .env, čitanje tajni, backup, vraćanje, kreiranje, brisanje, dodjela pristupa
  - infrastruktura: pregled nodeova i prometa, upravljanje nodeovima
  - klaster: postavke, korisnici/uloge/LDAP, audit log
- **Opseg se zadaje pri dodjeli:**
  - cijeli klaster
  - jedan servis
  - oznaka servisa (npr. `tim=office`)

  Prava za infrastrukturu i klaster vrijede samo kad je opseg cijeli klaster. Ugrađene uloge Admin klastera i Operater dodjeljuju se samo na cijelom klasteru (na servisu ili oznaci `rbac.yml` nije ispravan, API daje 422).
- **Izvori dodjele:** izravno na korisnika, ili preko LDAP grupe mapirane na ulogu i opseg.
- **Što je gdje:**
  - uloge, dodjele i LDAP mapiranja: `cluster/rbac.yml` u gitu, bez lozinki
  - korisnici i lozinke: baza kontrolera
- **Audit log** je u bazi kontrolera, a ne u gitu, jer bilježi i čitanja: prikaz tajni, prijave, vraćanja, restartove.
- **Korisnik bez ijedne uloge** ne može se prijaviti.
- **GUI se prilagođava pravima:** skrivaju se izbornici i gumbi, a polja bez prava za izmjenu su samo za čitanje. Korisnik bez prava na nodeove na Pregledu vidi samo "Moji servisi".
- **Granica prava „čitanje tajni“ (`svc.secrets`):** štiti samo put kroz API i GUI (vrijednosti tajni se ne vraćaju, oznaka tajne se ne skida bez tog prava). Tko ima `svc.deploy`, može promijeniti compose tako da kontejner ispiše svoju okolinu, a s `svc.logs` to i pročitati. Uloga Developer (`svc.deploy` i `svc.logs` bez `svc.secrets`) zato tajne servisa praktično može saznati. Tajne koje dev ne smije znati ne pripadaju servisu na kojem ima `svc.deploy`.
- **Kartica Pristup servisa:** uz `svc.view` vidi se tko ima pristup servisu iz svih izvora (izravno, oznaka, LDAP grupa, `app.yml`, uključujući admine klastera i DN-ove grupa). Uz `svc.access` dodjela uloge na servis nudi popis svih aktivnih korisnika (ime i izvor) i ulogâ koje dodjeljivač smije dati; to je namjerno (bez popisa se ne može izabrati korisnik), pa tko ima `svc.access` na bilo kojem servisu vidi imena svih korisnika. Dodjeljivač ne može dati ni oduzeti ulogu s pravom koje sam na servisu nema; provjera se ponavlja pod bravom repoa prije commita.
- **`users.manage` je jednako adminu klastera.** Tko ga ima, mijenja `cluster/rbac.yml` (uloge i dodjele), pa sebi može dati bilo koje pravo. Zato „Prikaži kao“ (uz `users.manage`) smije prikazati i korisnika s više prava od gledatelja: to ne daje ništa što gledatelj ionako ne može dobiti. „Prikaži kao“ vrijedi samo dok gledatelj ima `users.manage`; čim ga izgubi, prava sesije su prazna, a način se gasi.
- **Neispravan `rbac.yml`** (ručni push, sukob spajanja) popravlja breakglass u GUI-ju: tekst datoteke čita se i sprema kroz `GET/PUT /api/rbac/raw`, s istom provjerom kao pri čitanju i kao commit iz GUI-ja, uz audit. Za oporavak nije potreban pristup gitu.
- **Audit log i arhiviranje:**
  - lanac sažetaka (`prev_hash`, `hash`) otkriva izmjenu i brisanje reda, ali sam nema ključ. Zato kontroler svaki sat (i pri pokretanju) zapisuje u svoj log sidro „zadnji id, sažetak, broj redova“. Prepisan lanac ili odrezan kraj tada se ne slažu s ranijim sidrima u logu (journald ili log kontejnera, koji se čuvaju izvan baze).
  - provjera lanca u GUI-ju je inkrementalna (od zadnjeg provjerenog reda); cijela provjera ide pri pokretanju i na zahtjev (`?full=true`).
  - za dugotrajno čuvanje admin povremeno izvozi audit (pregled ili kopija baze) na mjesto izvan noda kontrolera; okidači baze odbijaju `UPDATE`, `DELETE` i umetanje reda s već korištenim id-om.

## 16. Nadzor

- **Izvori:**
  - node: `/proc` (CPU, RAM, disk, mreža)
  - kontejneri: Docker stats
  - promet: Caddy `/metrics`
  - zdravlje: health checkovi servisa i WG handshake
- **Uzorkovanje:** svakih 15 s u SSH načinu i 5 s u agent načinu **(moja odluka)**.
- **Pohrana** u SQLite na kontroleru:
  - puna rezolucija 24 h
  - prosjeci od 5 min čuvaju se **90 dana** **(odluka korisnika)**
- **"Treba pažnju"** pokriva:
  - drift
  - neuspjeli backup
  - node iznad 75% CPU-a, RAM-a ili diska
  - stari WG handshake
  - sigurnosna ažuriranja
  - potreban restart
  - odstupanje noda od profila
  - dostupne nadogradnje (informativno)
- **Obavijesti:** e-mail (SMTP) i generički webhook (preko kojeg rade Slack, Telegram itd.) za neuspjeli backup, nedostupan node i neuspjelu nadogradnju **(moja odluka; korisnik nije odgovorio)**.

## 17. GUI

### Vizualni jezik (iz odabranih mockupa)
- **Svijetla paleta:**

  | Uloga | Boja |
  |---|---|
  | pozadina | `#dde1e5` |
  | paneli | `#fbfcfd` |
  | tinta | `#1b232d` |
  | upozorenje | `#ff5b1f` |
  | u redu | `#1f9d6b` |
  | drift | `#e8a13a` |

  Tamni "ekran" (`#16202b`) koristi se za topologiju, kod i logove.
- **Tipografija:** JetBrains Mono za sve; Barlow Condensed za velike brojeve i naslove stranica.
- **Okviri:** debeli (2px), s naslovom urezanim u gornji rub (fieldset/legend). Ispod okvira i gumba je rasterska (dither) sjena.
- **Klizači samo za ono što se podešava** (limiti, retencija). Očitanja su trake bez ručke **(odluka korisnika)**.
- **Promjene i tablice:** stanje koraka u stilu `[x] [>] [ ]`, tablice s isprekidanim razdjelnicima, kartice spojene s okvirom.
- **Animacije:** jedina je tok prometa na shemi; poštuje `prefers-reduced-motion`.
- **Ctrl+K** otvara paletu naredbi.

### Ekrani
- **Pregled:**
  - topologija: internet, Caddy, wg0, nodeovi, servisi, kontejneri **(odluka korisnika)**
    - uloge kontejnera se razlikuju bojom, a izloženi kontejner je označen
    - filteri: svi / izloženi / treba pažnju
    - nodeovi bez servisa skupljeni su u jedan red
  - klaster, treba pažnju, najopterećeniji nodeovi, promet, povijest
- **Servisi:** popis s filterima.
- **Detalj servisa** ima kartice:
  - Pregled: grafovi, kontejneri, Caddy ruta, disk
  - Compose: editor, commit
  - .env
  - Nadogradnja
  - Backup: način, strategije, hookovi, raspored, retencija, provjera, koraci, izgled snimke, snimke, vraćanje
  - Logovi
  - Postavke: domena, izloženi kontejner, oznaka tima, limiti po kontejneru, premještanje, brisanje
  - Pristup
- **Novi servis:** čarobnjak u četiri koraka: predložak ili vlastiti compose, osnovno, smještaj (preporuka po slobodnom RAM-u), pregled (compose, Caddy, koraci backupa, koraci instalacije, commit).
- **Nodeovi:** popis za 100+ nodeova s filterima, sortiranjem i stupcem ažuriranja. Uz to dodavanje noda i postupno ažuriranje OS-a.
- **Detalj noda** ima kartice: Pregled (rack kućište, grafovi 24 h, servisi, disk po servisu), Sustav i ažuriranja, Sigurnost (provjere, SSH ključevi, fail2ban s uklanjanjem zabrane), Profil.
- **Backupi:** pregled po servisu, tablica strategija, odredišta, pravila.
- **Povijest:** timeline s diffom, drift s akcijama, vraćanje.
- **Promet:** grafovi, rute, upstreami.
- **Postavke:** Klaster (mreža, runtime, jezik, domena, git, DNS), Profili nodeova (YAML editor, suha proba), Backup odredišta, Tajne, Korisnici, Uloge i prava (matrica), LDAP, Audit log.
- **Prijava:** odabir jezika i automatsko prepoznavanje lokalnog ili LDAP računa.

### Lokalizacija
- **Jezici:** hrvatski, engleski, kineski, hindski, španjolski, francuski, arapski (RTL), portugalski, ruski, njemački, japanski, talijanski **(odluka korisnika: "najbitniji svjetski jezici + hrvatski"; popis je moja odluka)**.
- Katalozi poruka po jeziku, a zadani jezik je hrvatski. Hrvatski i engleski pišu se ručno; ostali jezici u v1 su strojni prijevod iz engleskog i u GUI-ju su označeni kao "beta" dok ih ne pregleda izvorni govornik **(moja odluka)**.
- **Odabir jezika:** zadano iz preglednika; svaki korisnik može odabrati svoj, a klaster ima zadani.
- **Formatiranje:** datumi, brojevi i relativna vremena idu kroz `Intl`.
- **RTL:** za arapski se cijeli layout zrcali, osim koda i logova.

## 17a. Hetzner kao prva platforma
Prva stvarna upotreba je na Hetzneru **(odluka korisnika)**. U v1 to znači:
- **DNS-01** za wildcard certifikat preko Hetzner DNS API-ja (Caddy DNS plugin). **(graditelju: provjeriti koji je plugin trenutno ispravan, jer Hetzner seli DNS u Cloud API)**
- **Ciljevi za backup:** Hetzner Object Storage (S3) i Hetzner Storage Box (restic preko SFTP-a).
- **Distribucije:** testiraju se prvo slike koje Hetzner nudi (Ubuntu 24.04, Debian 12, Rocky 9, Alma 9).
- **Mreža:** mješavina Cloud i dedicated servera radi preko WireGuarda, bez oslanjanja na Hetzner privatne mreže. Za čisto Cloud klastere privatna mreža može biti kasnija opcija mrežnog providera **(moja odluka)**.
- **Stvaranje servera** preko hcloud API-ja nije u v1. Node se dodaje kad server već postoji **(moja odluka)**.

## 17b. Open source
- Ništa specifično za jednu organizaciju nije zakucano (domene, putanje, nazivi). Sve je u `cluster.yml`.
- **Instalacija:** jedna naredba na prvom (edge) serveru (`curl … | sh` ili `docker run spaas/controller init`). Ona instalira Docker, podiže kontroler i Caddy i otvara čarobnjak u pregledniku.
- **Nadogradnja samog spaasa** je promjena taga imagea, kroz isti tok nadogradnje kao i za servise. Format repoa ima verziju i migracije.
- **Dokumentacija:** instalacija, ručni rad bez alata (gdje je što i kako se popravlja), format repoa, pisanje predložaka i profila.
- **Prijevodi:** zajednica može pregledavati i ispravljati strojne prijevode.
- Bez telemetrije.
- Licenca **(otvoreno: odluka korisnika kasnije)**.

## 18. Tehnologije

| Dio | Izbor |
|---|---|
| Kontroler i agent | Java 25, **Quarkus**, native build (GraalVM/Mandrel), jedan image, distroless baza **(odluka korisnika: Quarkus; image moja odluka)** |
| GUI | **Svelte** (SvelteKit, statički adapter), ugrađen u binary **(odluka korisnika)** |
| Baza kontrolera | SQLite **(moja odluka)** |
| Git | JGit **(moja odluka)** |
| SSH | Apache MINA SSHD **(moja odluka)** |
| Na nodeovima | Docker i compose, WireGuard i fail2ban na hostu; restic i alati u imageu `spaas/tools` |
| Caddy | xcaddy build s DNS pluginom; Caddyfile |

**Ciljana potrošnja resursa:** kontroler ispod 150 MB RAM-a u mirovanju, agent ograničen na 64 MB (`MemoryMax=64M`). Nema Prometheusa ni zasebne baze.

## 19. Postojeći kod u repou

U mapi već postoji rani spike: Spring Boot 3.4.5 s OpenFeign klijentom za Caddy admin API, Java klasama generiranim iz Caddy JSON sheme (jsonschema2pojo, `src/schema/caddy_schema.json`), Testcontainers testom i vlastitim Caddy buildom (`github.com/slavus/caddy-json-schema`, a `caddy-dns/hetzner` je zakomentiran). Ovaj dizajn pretpostavlja Quarkus i Caddyfile kao izvor istine. Od spikea se zadržava samo ideja vlastitog Caddy builda (xcaddy `Dockerfile`, s DNS pluginom). Spring Boot, OpenFeign i klase generirane iz JSON sheme se ne prenose **(moja odluka)**.

## 20. Što je ostavljeno graditelju
- Format i shema `cluster.yml`, `nodes/*.yml` i `profiles/*.yml` u detalje.
- Protokol između agenta i kontrolera (preporuka: HTTPS ili gRPC preko wg0, s međusobnom autentikacijom).
- Java biblioteka ili binary za age.
- SELinux: `chcon` ili `:Z` na volumenima.
- Rješavanje konflikta između GUI-ja i ručnog pusha (vidi 10).
- Točne Caddy metrike i opcije (provjeriti u dokumentaciji).
- Podmreža i raspon portova za WireGuard.
- Redoslijed izgradnje. Prijedlog:
  1. git, servisi i Caddy na jednom nodeu, uključujući preuzimanje postojećeg servera (korisnik ima dva takva)
  2. backup
  3. više nodeova i WireGuard
  4. priprema noda i profili
  5. korisnici i LDAP
  6. agent
  7. lokalizacija
  8. Swarm

## 21. Otvorena pitanja
- Licenca (prije prvog javnog izdanja).

Riješeno nakon provjere graditelja:
- **Preuzimanje postojećih servera:** podržano (13).
- **Open source i Hetzner kao prva platforma:** 17a, 17b.
- **Što više u kontejnerima:** 4.
- **Backup bez kontrolera:** 11.
- **S3 ključevi:** stvaraju se ručno u v1 (11).
- **Edge node bez običnih servisa:** po zadanom (4).
- **Prijevodi:** hrvatski i engleski ručno, ostali strojno, označeni kao beta (17).
