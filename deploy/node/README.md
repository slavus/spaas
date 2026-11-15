# Kontejner `spaas-node` na nodeu

Svaki node (osim `docker` i `sshd`) pokreće jedan kontejner `spaas-node`: u njemu radi supercronic nad
`/etc/spaas/backup/crontab` i izvode se skripte backupa `/etc/spaas/backup/<servis>.sh` koje generira kontroler.
Sadrži `docker compose`, `restic`, `rsync`, `sqlite3`, `zstd`, `jq`, `bash`, GNU coreutils/findutils, `flock` i
`ssh` (SFTP cilj backupa: ključ noda `/etc/spaas/ssh/backup_ed25519` i `known_hosts` cilja generira kontroler
pri instalaciji backupa; privatni ključ ne napušta node).

## 1. Image

Kontroler pri instalaciji povuče `ghcr.io/slavus/spaas-node:<SpaasImages.NODE_TAG>` (prefiks `spaas.images.prefix`);
kad to ne uspije, build kontekst `images/node` šalje na node i gradi ga ondje s istim imenom. Ručno, iz korijena repoa:

```sh
docker build -t ghcr.io/slavus/spaas-node:0.6.0 images/node
```

Image se povlači ili gradi samo kad taga na nodeu nema, pa svaka izmjena u `images/node` traži novi tag
(`SpaasImages.NODE_TAG`, `deploy/node/compose.yml`) i novi `SpaasImages.NODE_CONTEXT_SHA256` (provjerava ga
`SpaasImagesTest`).

Verzije su pinane u `images/node/Dockerfile` (alpine po digestu, supercronic sa sha256 po arhitekturi,
`amd64` i `arm64`). Skripte backupa pokreću i pomoćni kontejner iz istog imagea (`sqlite3 .backup`) s
`--pull never`, pa image mora postojati lokalno na svakom nodeu.

## 2. Instalacija

```sh
BASE=/apps   # bazna putanja servisa na nodeu (instalacije prije plana 13: /services)
mkdir -p /etc/spaas/node /etc/spaas/backup /etc/spaas/restic /etc/spaas/agent /backups
cp deploy/node/compose.yml /etc/spaas/node/
printf 'SPAAS_BASE=%s\nSPAAS_NODE_IMAGE=ghcr.io/slavus/spaas-node:0.6.0\n' "$BASE" > /etc/spaas/node/.env
docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d
```

Kontroler ga inače sam postavlja pri dodavanju noda (i pri instalaciji backupa) u `/etc/spaas/node/compose.yml` i
`/etc/spaas/node/.env` (`SPAAS_BASE`, `SPAAS_NODE_IMAGE`, intervali kolektora, u agent načinu `SPAAS_NODE` i
`SPAAS_AGENT_URL`, na edgeu `SPAAS_CADDY_COMPOSE`), projekt `spaas-node` (`BackupInstaller`); ovaj postupak je za
ručnu instalaciju. (Kontroler spaas nije na nodeu nego u `/apps/spaas` na gatewayu, vidi `docs/guide/install.md`.)

`SPAAS_BASE` je bazna putanja servisa na nodeu i montira se na istu putanju unutra i vani, pa putanje u
`docker compose` naredbama skripti (`--project-directory`, relativni bind mountovi) vrijede i na hostu.
Zadana vremenska zona je UTC; za drugu postavi `TZ` u `.env` (raspored crontaba tumači se u toj zoni).

Crontab se prati (`supercronic -inotify`): kad kontroler zapiše novi raspored, vrijedi bez restarta.
Prazan ili nepostojeći crontab je u redu.

Backup koji zaustavlja kontejnere zapisuje ih u `/backups/<servis>/.stopped` prije zaustavljanja i briše popis
nakon pokretanja. Ako ga prekine nešto što skripta ne vidi (SIGKILL, restart noda, obnova `spaas-node`), kontejnere
iz popisa pokreće `spaas-node` pri svom pokretanju (zapis u `backup.log` servisa) ili najkasnije sljedeći backup
servisa. Kontroler ne obnavlja `spaas-node` dok neki backup radi.

## 3. Zašto root

Kontejner radi kao `root` namjerno. Pristup `/var/run/docker.sock` ionako daje ekvivalent roota na hostu, pa
neprivilegirani korisnik ne bi dodao sigurnost, a skripte moraju:

- upravljati kontejnerima servisa (`docker compose stop/start/exec`),
- čitati podatke servisa i pisati snimke u `/backups` s proizvoljnim vlasnicima datoteka (`rsync -a`
  čuva vlasnika i prava, što traži root),
- čitati tajne u `/etc/spaas/restic` (prava `0600`, vlasnik root).

Zato kontejner ne izlažite ni na jednu mrežu i ne montirajte u njega ništa osim gore navedenog.

## 4. Kolektor metrika `spaas-metrics`

Isti image pokreće i drugi servis projekta, `metrics` (kontejner `spaas-metrics`, skripta
`images/node/spaas-metrics`). Svakih 15 s (`SPAAS_METRICS_INTERVAL`, poravnato na višekratnik po satu) zapisuje
jedan tekstni uzorak u `/var/lib/spaas/metrics/<ts>.smp`: `/proc` (CPU, load, memorija, mreža), `df`,
`docker ps`/`docker stats`, svakih 30 min `du` po servisu (`SPAAS_METRICS_DU_INTERVAL`, u pozadini), a na edgeu i
zbrojeni Caddy `/metrics` (`SPAAS_CADDY_COMPOSE`). Kontroler svakih 60 s pokupi nove uzorke s
`docker exec spaas-metrics spaas-metrics read <zadnji ts>`, što ujedno briše potvrđene.

- Samo čita: `/` hosta je montiran `ro,rslave` na `/host`, korijen kontejnera je read-only, sve sposobnosti osim
  `DAC_READ_SEARCH` (za `du`) su uklonjene. Ne pokreće, ne zaustavlja i ne mijenja nijedan kontejner.
- Rekurzivno read-only `/host` (i podmountovi poput `/boot` ili zasebnog `/var`) traži Docker 25+ na kernelu
  5.12+; na starijima su podmountovi upisivi (kolektor ionako ima docker.sock i piše samo u svoj direktorij).
- Nema portova ni slušatelja; host mreža je samo zato da `/proc/net/dev` pokazuje sučelja hosta. Caddy admin API
  (`localhost:2019`) čita se iznutra, s `docker compose exec` u kontejner `caddy`, i to samo kad
  `SPAAS_CADDY_COMPOSE` pokazuje na compose s imageom `spaas/caddy`: kontroler ga postavlja tek kad spaas upravlja
  Caddyjem edgea, a skripta to ponovno provjerava prije svakog čitanja (Caddy koji spaas nije preuzeo se ne dira).
  Promjena edgea, direktorija ili preuzimanja Caddyja ponovno instalira `.env` na starom i novom edgeu.
- Domene: stranice iz `conf/` Caddyja (Caddyfile i uvezene datoteke); wildcard `*.example.com` pokriva točno jednu
  oznaku, kao Caddy. Ostale domene idu pod `_other`, a više od 2000 domena u zbroju daje uzorak bez prometa. Poplava
  lažnih `Host` zaglavlja ipak povećava sam Caddyjev `/metrics`; kad se ne stigne pročitati u 10 s, uzorak ima
  `@err caddy`.
- Granice: `mem_limit: 96m`, `cpus: 0.25`, `pids_limit: 64` (uz `GOMAXPROCS=2`), naredbe pod `nice -n 19` i
  `timeout 10`; `du` u pozadini uz `ionice -c3`, unutar jednog datotečnog sustava, rok 600 s, a vrijeme zadnjeg
  mjerenja (`.du-at`) preživi restart. Na disku najviše 6 h uzoraka i najviše 64 MB (najstariji se brišu, kao i
  uzorci više od 5 min u budućnosti nakon pomaka sata), i kad kontroler dulje ne čita.
- SELinux: `label=disable` samo za ovaj kontejner.
- Ako se ne može pokrenuti (npr. `/` nije shared mount, pa `rslave` ne prolazi), kontroler uklanja samo njegov
  kontejner i ne pokušava ponovno dok se compose ili `.env` ne promijene; `spaas-node` i backup rade dalje, a nadzor
  noda koristi stare izvore.

## 5. Provjera

```sh
docker exec spaas-node sh -c 'restic version && docker compose version && sqlite3 --version'
docker inspect -f '{{.State.Health.Status}}' spaas-node   # healthy
docker inspect -f '{{.State.Health.Status}}' spaas-metrics   # healthy
docker exec spaas-metrics spaas-metrics read 0 | head -c 200
```
