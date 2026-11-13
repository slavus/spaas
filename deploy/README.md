# Instalacija na edge node

Edge node nosi Caddy (`/services/caddy`) i spaas kontroler (`/opt/spaas`), svaki kao vlastiti compose projekt.
Kontroler je namjerno **izvan bazne putanje servisa** (`/services`, na postojećem serveru npr. `/apps`): ono što
je ispod bazne putanje upravlja spaas, a kontroler ne smije upravljati samim sobom. Na hostu trebaju samo Docker
(s compose pluginom) i sshd.

## Instalacija jednom naredbom

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

`deploy/install/install.sh` (POSIX sh, prilog releasea; izdanje u njega upisuje svoju verziju) na Ubuntu 22.04/24.04,
Debian 12 ili Rocky/Alma 9: provjeri root, OS, curl ili wget, slobodne portove GUI-ja 8080 (`--gui-port`, samo
`127.0.0.1`) i agenta 7080 (`--agent-port`), `sshd -T` (ključ za root) i otiske host ključeva iz `/etc/ssh` (kontroler
prihvaća samo njih za edge, bez TOFU-a), instalira Docker iz
Dockerova repoa samo ako ga nema, povuče imageove, stvori mrežu `edge`, `/opt/spaas` (compose iz imagea kontrolera,
`.env` 0600 s tokenom postavljanja i `SPAAS_IMAGES_PREFIX`), ključ kontrolera doda u `/root/.ssh/authorized_keys` i
podigne kontroler u načinu postavljanja. Čarobnjak je samo kroz SSH tunel (`ssh -L 8080:127.0.0.1:8080 root@<server>`,
pa ispisana poveznica `http://localhost:8080/setup#<token>`). spaas Caddy se priprema samo kad `<bazna putanja>/caddy`
ne postoji i portovi 80/443 su slobodni; inače postojeći web poslužitelj ostaje netaknut („Postojeći server“ dolje).
Ponovno pokretanje na instaliranom serveru ništa ne mijenja. Sa zastavicama `--base-domain … --acme-email …
(--dns-provider … | --tls internal) --repo … --repo-host-key "ssh-ed25519 AAAA…"` init se izvodi odmah (DNS vrijednosti
iz okoline, npr. `DNS_API_TOKEN`; host ključ git poslužitelja iz `ssh-keyscan -t ed25519 <host>`, otisak usporediti s
onim koji objavljuje poslužitelj). Bez terminala (cloud-init) treba `--yes` (`curl … | sh -s -- --yes`); arhiva
imageova (`--images-archive`) traži `--images-archive-sha256` ili `SHA256SUMS` uz arhivu. Port agenta je javan dok spaas
ne primijeni vatrozid na edge. Ručni postupak je ispod.

## 1. Imageovi

Izdanja su u registryju: `ghcr.io/slavus/spaas-controller:<verzija>`, `ghcr.io/slavus/spaas-node:<tag>` i
`ghcr.io/slavus/spaas-caddy:<tag>` (amd64 i arm64; gradi ih `.github/workflows/release.yml` na tag `v*`). Nodeovi i
edge povlače `spaas-node` i `spaas-caddy` sami (`docker pull`); kad povlačenje ne uspije, image se gradi na nodeu iz
build konteksta ugrađenog u kontroler, kao ranije. Drugi registry (fork, vlastiti mirror): `spaas.images.prefix`
(npr. `SPAAS_IMAGES_PREFIX=registry.local:5000/spaas` u `/opt/spaas/.env`).

Lokalno, bez registryja, iz korijena repoa (samo trenutna arhitektura, ista imena kao izdanje):

```sh
dev/release-images.sh 0.9.0
```

Skripta gradi native kontroler (`Dockerfile.native`; treba oko 7 GB slobodne memorije i 15 GB mjesta za Docker),
`images/node` i `images/caddy` i tagira ih registry imenima; `--push` ih i objavljuje (treba `docker login ghcr.io`).
Tagovi `spaas-node` i `spaas-caddy` su `SpaasImages.NODE_TAG` i `SpaasImages.CADDY_TAG`, isti kao u
`deploy/node/compose.yml` i `deploy/edge/caddy/compose.yml`.

Caddy image ima DNS pluginove (Hetzner, Cloudflare, Route 53) i L4 modul (`github.com/mholt/caddy-l4`, TCP/UDP rute).
Edge s ranijim imageom (`spaas/caddy[:tag]`) nadograđuje se na stranici **Rute** („Nadogradi Caddy“): posao povuče ili
izgradi image na edgeu, prebacuje compose na novo ime i rekreira Caddy (kratak prekid HTTP-a; ako Caddy ne postane
zdrav, vraća se stari compose).

### L4 rute (TCP/UDP)

- L4 rute (vanjske na stranici Rute, i `l4:` u `app.yml` servisa) Caddy sluša u globalnom bloku `layer4` generiranog
  dijela Caddyfilea. Portovi se objavljuju u `compose.yml` Caddyja, u bloku između `# spaas-l4: početak` i
  `# spaas-l4: kraj`; taj blok piše kontroler, ostatak datoteke ostaje kakav jest.
- Promjena **skupa** L4 portova rekreira Caddy kontejner (`docker compose up -d --pull never --wait`), pa je HTTP
  nakratko nedostupan. Ako Caddy ne postane zdrav u 60 s, vraćaju se prethodni compose i Caddyfile. Ista neuspjela
  promjena se automatski (watcher) ne ponavlja; ponovno spremanje iz GUI-ja je ponovni pokušaj.
- Uz `firewallPolicy: deny` edgea L4 portovi idu u `firewallAllow` edgea i skriptu edgea u istom commitu, a korak
  vatrozida se izvodi nakon primjene Caddyja. Uz `deferred` (preuzeti server prije revizije vatrozida) vatrozid se ne
  dira i GUI to napominje.
- Rezervirani portovi: 22, SSH port edgea, 80, 443, 2019, 51820.

## 2. Direktoriji i mreža

```sh
docker network create edge
mkdir -p /services /opt/spaas
cp -r deploy/edge/caddy /services/
cp deploy/edge/spaas/compose.yml /opt/spaas/
mkdir -p /opt/spaas/_data/state /opt/spaas/_data/keys /services/caddy/conf
# kontroler radi kao korisnik 1001; ključevi su samo njegovi
chown -R 1001 /opt/spaas/_data
chmod 700 /opt/spaas/_data/keys
```

`/opt/spaas/.env` (prava `0600`):

```
SPAAS_CONTROLLER_IMAGE=ghcr.io/slavus/spaas-controller:0.9.0
SPAAS_REPO_URL=git@git.example.hr:infra/klaster.git
SPAAS_ADMIN_PASSWORD=<lozinka lokalnog admina>
```

`/services/caddy/.env` (prava `0600`):

```
DNS_API_TOKEN=<Hetzner Cloud API token, Read & Write>
```

Provider (Hetzner, Cloudflare ili Route 53) i njegove varijable mijenjaju se u **Postavke → Klaster → DNS**: kontroler
ih upisuje u ovaj `.env` (0600) i rekreira Caddy. Vrijednosti nisu u gitu ni u odgovorima API-ja.

Caddy koristi `github.com/caddy-dns/hetzner/v2`, koji ide preko Hetzner Cloud API-ja (DNS zone u Hetzner
Cloud konzoli). Token se stvara u Cloud konzoli, u projektu koji drži DNS zonu.

## 3. Init klastera

Git repo mora postojati i biti prazan. Host ključevi se ne prihvaćaju na prvo viđenje (bez TOFU-a), pa ih init traži
unaprijed:

```sh
# ključ git poslužitelja; otisak usporedi s onim koji objavljuje poslužitelj (npr. GitHub/Gitea dokumentacija)
ssh-keyscan -t ed25519 git.example.hr | tee /tmp/git.key | ssh-keygen -lf -
# otisci ključeva ovog (edge) hosta
for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf "$f"; done
```

U `/opt/spaas`:

```sh
docker compose run --rm controller init \
  --base-domain apps.example.hr \
  --acme-email admin@example.hr \
  --dns-provider hetzner \
  --repo git@git.example.hr:infra/klaster.git \
  --repo-host-key "$(awk '{print $2" "$3}' /tmp/git.key)" \
  --edge-host-keys "$(for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf "$f" | awk '{print $2}'; done | paste -sd,)"
```

Bez `--repo-host-key` (za SSH repo) ili `--edge-host-keys` init ispiše ponuđeni otisak i redak ključa, ne mijenja ništa i
završi s izlazom 7. Lokalni `file://` repo (razvoj, testovi) nema host ključa.

Opcije:

- `--edge-address <host>`: adresa na kojoj kontroler SSH-om ulazi na edge node. Zadano je
  `host.docker.internal`, tj. host vlastitog kontejnera (`extra_hosts: host-gateway` u composeu).
- `--edge-port <port>`: SSH port edge noda. Zadano je `22`.
- `--tls internal`: Caddy izdaje certifikate iz vlastitog CA (za test bez DNS-a); tada `--dns-provider` nije
  obavezan.
- `--base-path <putanja>`: direktorij servisa na edge nodeu (apsolutna putanja bez `..`). Zadano je
  `/services`; za postojeći server vidi „Postojeći server“ dolje.

Init radi ovo:

1. U `_data/keys` stvara `id_ed25519` (SSH ključ kontrolera) i `age.key` (ključ za tajne), oba `0600`.
   Postojeći SSH ključ se ponovno koristi.
2. Za SSH repo potvrđeni host ključ (`--repo-host-key`) sprema u `_data/keys/known_hosts`; poslije se svaki drugi
   ključ odbija.
3. Dohvaća host ključ edge noda (mora biti jedan od `--edge-host-keys`) i zapisuje u repo `cluster.yml`,
   `nodes/edge.yml`, `cluster/recipients.txt` i početni `caddy/Caddyfile`, pa ih commita (`spaas: init klastera`) i
   pusha.
4. Ispisuje javni SSH ključ kontrolera.

Ako repo već ima `cluster.yml`, init prekida i ništa ne mijenja (izlaz 5; izlaz 6 kad je to klaster koji je pushao
upravo ovaj kontroler, npr. nakon prekinute instalacije).

Javni ključ treba dodati:

- u `/root/.ssh/authorized_keys` edge noda (i svakog sljedećeg noda);
- u git repo kao **deploy key s pravom pisanja**.

Pri prvom pokretanju ključ još nije dodan kao deploy key, pa init ne može klonirati repo: ispiše javni ključ
i završi. Dodaj ključ i pokreni istu naredbu ponovno.

sshd na hostu mora primati veze s Docker mreže (vatrozid) i dopuštati prijavu ključem za root
(`PermitRootLogin prohibit-password`).

## 4. Pokretanje

Početni Caddyfile iz repoa (`caddy/Caddyfile`) kopiraj u `/services/caddy/conf/Caddyfile`. Poslije ga
kontroler održava sam.

```sh
cd /services/caddy && docker compose up -d
cd /opt/spaas && docker compose up -d
```

GUI je na `https://spaas.<bazna domena>`.

## Postojeći server

Server koji već ima servise, npr. `/apps/<ime>/compose.yml` s podacima u `/apps/<ime>/_data`, i vlastiti Caddy
(npr. `/apps/caddy`), preuzima se bez prekida rada: spaas najprije samo čita, a stari Caddy radi dok ga ne
preuzme iz GUI-ja.

1. Imageovi kao u koraku 1.
2. Samo kontroler, u `/opt/spaas` (ne u `/apps`: to je osnovna putanja servisa, a spaas ne smije vidjeti
   kontroler kao servis koji se može preuzeti):

   ```sh
   docker network inspect edge >/dev/null 2>&1 || docker network create edge
   mkdir -p /opt/spaas
   cp deploy/edge/spaas/compose.yml /opt/spaas/
   mkdir -p /opt/spaas/_data/state /opt/spaas/_data/keys
   chown -R 1001 /opt/spaas/_data
   chmod 700 /opt/spaas/_data/keys
   ```

   **Ne kopiraj `deploy/edge/caddy`.** Postojeći Caddy ostaje netaknut: kontroler ne dira
   `<osnovna putanja>/<dir>` dok tamo nije compose s imageom `spaas/caddy[:tag]`, a do tada primjena Caddyja čeka
   (greška „Caddy nije preuzet“; spremanja servisa se i dalje commitaju). `/opt/spaas/.env` kao u koraku 2.
3. Init s osnovnom putanjom servisa (ostale opcije kao u koraku 3):

   ```sh
   cd /opt/spaas && docker compose run --rm controller init \
     --base-domain apps.example.hr --acme-email admin@example.hr --dns-provider hetzner \
     --repo git@git.example.hr:infra/klaster.git --base-path /apps \
     --repo-host-key "ssh-ed25519 AAAA…" --edge-host-keys "SHA256:…,SHA256:…"
   ```

   Osnovna putanja noda može se poslije promijeniti (`PATCH /api/nodes/<node>` s `{"basePath": "/apps"}`) samo
   dok na nodeu nema upravljanih servisa ni servisa u usklađivanju i dok Caddy nije preuzet.
4. `cd /opt/spaas && docker compose up -d`.
5. Privremeni pristup GUI-ju: stari Caddy ne zna za `spaas.<bazna domena>`. Kontroler je uvijek objavljen na
   `127.0.0.1:8080` hosta (samo localhost), pa s vlastitog računala otvori tunel
   `ssh -L 8080:127.0.0.1:8080 root@<server>` i `http://localhost:8080`.
6. U GUI-ju: Nodeovi → edge → otkrivanje → **Preuzmi Caddy**. Stari Caddyfile postaje ručni dio spaas
   Caddyfilea; spaas Caddy ide u `/apps/spaas-caddy` (jer `/apps/caddy` drži postojeći), dobiva sve objavljene
   portove i ostale mountove starog Caddyja, a varijable `{env.X}` iz starog Caddyfilea kopiraju se iz okoline
   starog kontejnera u `/apps/spaas-caddy/.env`. Caddyfile s doslovnom tajnom (npr. `dns cloudflare <token>`)
   se odbija: zamijeni je s `{env.IME}` i vrijednost stavi u okolinu starog Caddyja ili u
   `/apps/spaas-caddy/.env`. Stari Caddy se zaustavlja s isključenim restartom; kod neuspjeha se vraća.
7. Nakon preuzimanja GUI je na `https://spaas.<bazna domena>`; privremeni port iz koraka 5 ukloni.
8. Servisi: otkrivanje → **Preuzmi** (zadano ime servisa je ime projekta), pa **Uskladi**. Projekt u
   `/apps/<ime>` preuzet kao `<ime>` usklađuje se na mjestu: podaci u `/apps/<ime>/_data` ostaju, imena
   kontejnera ostaju, pa i stara ručna ruta radi; povratak vraća direktorij iz sigurnosne kopije.

## Napomene

- Caddy admin API sluša samo na `localhost:2019` unutar kontejnera; port 2019 se nigdje ne objavljuje.
- Kontroler je ograničen na 256 MB (`deploy.resources.limits.memory`); u mirovanju troši manje od 150 MB.

### Metrike (`metrics.db`)

- Baza metrika je zasebna datoteka `metrics.db` u direktoriju stanja kontrolera (uz `spaas.db`). Može se obrisati bez
  gubitka stanja klastera (gubi se samo povijest grafova); kontroler je pri pokretanju stvara iznova.
- Veličina ovisi o broju serija (node, kontejner, domena): otprilike 0,3 MB po seriji za 24 h u punoj rezoluciji (15 s)
  i 1,5 MB po seriji za 90 dana petominutnih prosjeka. Primjer: 20 nodeova, 200 kontejnera i 50 domena (270 serija)
  zauzimaju oko 0,5 GB. Granice su 5000 serija kontejnera i 2000 domena (`spaas.metrics.max-series`,
  `spaas.metrics.max-host-series`).
- Kad na disku baze ostane manje od `spaas.metrics.min-free-bytes` (zadano 2 GB), nove točke se ne spremaju, a
  „treba pažnju“ ima stavku `metrics-disk-low`. Prikaz trenutnog stanja (Pregled, Nodeovi) i dalje radi.
- Pokvarena `metrics.db` (npr. nakon punog diska) ne sprječava pokretanje: kontroler je premješta u
  `metrics.db.pokvarena-<vrijeme>` i stvara novu (u logu je greška s putanjom). Staru datoteku nakon pregleda obrišite.
