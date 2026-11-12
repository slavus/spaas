# Kontejner `spaas/node` na nodeu

Svaki node (osim `docker` i `sshd`) pokreće jedan kontejner `spaas-node`: u njemu radi supercronic nad
`/etc/spaas/backup/crontab` i izvode se skripte backupa `/etc/spaas/backup/<servis>.sh` koje generira kontroler.
Sadrži `docker compose`, `restic`, `rsync`, `sqlite3`, `zstd`, `jq`, `bash`, GNU coreutils/findutils, `flock` i
`ssh` (SFTP cilj backupa: ključ noda `/etc/spaas/ssh/backup_ed25519` i `known_hosts` cilja generira kontroler
pri instalaciji backupa; privatni ključ ne napušta node).

## 1. Image

Iz korijena repoa (tag mora biti jednak `SpaasImages.NODE` u kontroleru):

```sh
docker build -t spaas/node:0.5.0 images/node
```

Kontroler gradi image na nodeu samo kad taga ondje nema, pa svaka izmjena u `images/node` traži novi tag
(`SpaasImages.NODE`, `deploy/node/compose.yml`) i novi `SpaasImages.NODE_CONTEXT_SHA256` (provjerava ga
`SpaasImagesTest`).

Verzije su pinane u `images/node/Dockerfile` (alpine po digestu, supercronic sa sha256 po arhitekturi,
`amd64` i `arm64`). Skripte backupa pokreću i pomoćni kontejner iz istog imagea (`sqlite3 .backup`) s
`--pull never`, pa image mora postojati lokalno na svakom nodeu.

## 2. Instalacija

```sh
BASE=/services   # bazna putanja servisa na nodeu (npr. /apps na postojećem serveru)
mkdir -p "$BASE/spaas-node" /backups /etc/spaas/backup
cp deploy/node/compose.yml "$BASE/spaas-node/"
echo "SPAAS_BASE=$BASE" > "$BASE/spaas-node/.env"
cd "$BASE/spaas-node" && docker compose up -d
```

Kontroler ga inače sam postavlja u `<bazna putanja>/spaas-node` pri dodavanju noda; ovaj postupak je za ručnu
instalaciju. (Kontroler spaas nije u baznoj putanji nego u `/opt/spaas`, vidi `deploy/README.md`.)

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
- Nema portova ni slušatelja; host mreža je samo zato da `/proc/net/dev` pokazuje sučelja hosta. Caddy admin API
  (`localhost:2019`) čita se iznutra, s `docker compose exec` u kontejner `caddy`; port 2019 se nikad ne objavljuje.
  Hostovi koji nisu domene iz Caddyfilea edgea zbrajaju se pod `_other`.
- Granice: `mem_limit: 96m`, `cpus: 0.25`, `pids_limit: 64`, naredbe pod `nice -n 19` i `timeout 10` (`du` 600 s).
  Na disku najviše 6 h uzoraka i najviše 64 MB (najstariji se brišu), i kad kontroler dulje ne čita.
- SELinux: `label=disable` samo za ovaj kontejner.
- Ako se ne može pokrenuti (npr. `/` nije shared mount, pa `rslave` ne prolazi), kontroler uklanja samo njegov
  kontejner; `spaas-node` i backup rade dalje, a nadzor noda koristi stare izvore.

## 5. Provjera

```sh
docker exec spaas-node sh -c 'restic version && docker compose version && sqlite3 --version'
docker inspect -f '{{.State.Health.Status}}' spaas-node   # healthy
docker inspect -f '{{.State.Health.Status}}' spaas-metrics   # healthy
docker exec spaas-metrics spaas-metrics read 0 | head -c 200
```
