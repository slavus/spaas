# Kontejner `spaas/node` na nodeu

Svaki node (osim `docker` i `sshd`) pokreće jedan kontejner `spaas-node`: u njemu radi supercronic nad
`/etc/spaas/backup/crontab` i izvode se skripte backupa `/etc/spaas/backup/<servis>.sh` koje generira kontroler.
Sadrži `docker compose`, `restic`, `rsync`, `sqlite3`, `zstd`, `jq`, `bash`, GNU coreutils/findutils i `flock`.

## 1. Image

Iz korijena repoa (tag mora biti jednak `SpaasImages.NODE` u kontroleru):

```sh
docker build -t spaas/node:0.3 images/node
```

Verzije su pinane u `images/node/Dockerfile` (alpine po digestu, supercronic sa sha256 po arhitekturi,
`amd64` i `arm64`). Skripte backupa pokreću i pomoćni kontejner iz istog imagea (`sqlite3 .backup`) s
`--pull never`, pa image mora postojati lokalno na svakom nodeu.

## 2. Instalacija

```sh
mkdir -p /services/spaas-node /backups /etc/spaas/backup
cp deploy/node/compose.yml /services/spaas-node/
echo 'SPAAS_BASE=/apps' > /services/spaas-node/.env
cd /services/spaas-node && docker compose up -d
```

`SPAAS_BASE` je bazna putanja servisa na nodeu i montira se na istu putanju unutra i vani, pa putanje u
`docker compose` naredbama skripti (`--project-directory`, relativni bind mountovi) vrijede i na hostu.
Zadana vremenska zona je UTC; za drugu postavi `TZ` u `.env` (raspored crontaba tumači se u toj zoni).

Crontab se prati (`supercronic -inotify`): kad kontroler zapiše novi raspored, vrijedi bez restarta.
Prazan ili nepostojeći crontab je u redu.

## 3. Zašto root

Kontejner radi kao `root` namjerno. Pristup `/var/run/docker.sock` ionako daje ekvivalent roota na hostu, pa
neprivilegirani korisnik ne bi dodao sigurnost, a skripte moraju:

- upravljati kontejnerima servisa (`docker compose stop/start/exec`),
- čitati podatke servisa i pisati snimke u `/backups` s proizvoljnim vlasnicima datoteka (`rsync -a`
  čuva vlasnika i prava, što traži root),
- čitati tajne u `/etc/spaas/restic` (prava `0600`, vlasnik root).

Zato kontejner ne izlažite ni na jednu mrežu i ne montirajte u njega ništa osim gore navedenog.

## 4. Provjera

```sh
docker exec spaas-node sh -c 'restic version && docker compose version && sqlite3 --version'
docker inspect -f '{{.State.Health.Status}}' spaas-node   # healthy
```
