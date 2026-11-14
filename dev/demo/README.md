# Demo klaster Northwind (dev/demo)

Pravi spaas klaster s izmišljenim podacima za screenshotove stranice (`site/`). Nikad ne koristi `dev/stack`
(spaas-dev) ni stvarne podatke.

- **edge** (dind + sshd + WireGuard): Caddy (`tls internal`) i kontroler. Kontroler je instaliran s
  `deploy/install/install.sh`, iz JVM imagea (`controller/src/main/docker/Dockerfile.jvm`).
- **node-1**: `web`, `api`, `postgres` i `docs` (zaustavljen).
- **node-2**: `garage` i `mail`.
- Domene su `*.northwind.example`. `api` je u driftu (ručna izmjena composea na nodeu), a `postgres` ima dostupnu
  nadogradnju (tagovi registryja iz seedera).
- Korisnici: `demo` i `ana` (admin; ana ima uključen TOTP, pa se kao ana u demu ne prijavljuje), `marko` (dev na `web` i `api`), `ops-bot` (čitač). LDAP je isključen, a TOTP
  isključen samo u ovom demu.
- Povijest (`DemoHistorySeeder`): 30 dana metrika (dnevni ritam, vikend, vršak `api` prije 9 dana), 30 dnevnih
  backupa `postgres` (jedan neuspio, jedan provjeren vraćanjem) i dvije poslane obavijesti.

## Naredbe

```sh
dev/demo/up.sh            # WireGuard; ispisuje DEMO_URL=http://127.0.0.1:18080 i prijavu demo / lozinka
dev/demo/up.sh --swarm    # isto, pa prebacivanje mreže na Swarm
dev/demo/smoke.sh         # provjera (GUI, prijava, 3 noda, >= 6 servisa, metrike, backupi)
dev/demo/down.sh          # briše sve s labelom net.slavus.spaas.demo=1 (--keep-images: imageovi ostaju)
```

Lozinke su u `dev/demo/seed/credentials.txt`. Datoteka se generira i ne commita se.

## Higijena

- Kontejneri, mreža, volumeni i imageovi nose labelu `net.slavus.spaas.demo=1`. `down.sh` briše samo po toj
  labeli i po compose projektu `spaas-demo`. Nikad ne radi `prune`.
- Na hostu se otvaraju samo `127.0.0.1:18080` (GUI) i `127.0.0.1:18443` (Caddy). Portovi se mijenjaju varijablama
  `SPAAS_DEMO_GUI_PORT` i `SPAAS_DEMO_HTTPS_PORT`.
- Bazni imageovi koje build povuče (npr. `caddy:2.11.9`, baze iz `Dockerfile.jvm`) i Docker build cache ostaju na
  hostu bez labele i `down.sh` ih ne briše. To je namjerno: ne čistiti ih s `docker image prune` ni
  `docker builder prune`, jer bi to obrisalo i tuđe imageove i cache (spaas-dev i drugi projekti).
- Mreža demo klastera je fiksno `10.251.80.0/24`. Ako se preklapa s postojećom Docker mrežom, `compose up` pada;
  provjera: `docker network inspect $(docker network ls -q) -f '{{.Name}} {{range .IPAM.Config}}{{.Subnet}}{{end}}'`.
- Imageove servisa (nginx, postgres, garage…) povlači Docker unutar nodeova. Nestaju s volumenima nodeova.

## Kako radi

1. Gradi kontroler, `spaas-node` i `spaas-caddy` pod prefiksom `spaas-demo.local/slavus` i diže `compose.yml`.
2. Pokreće `install.sh` na edgeu: bare repo na edgeu i `--public-address 10.251.80.10`.
3. `DemoCluster` (test kod) kroz pravi API dodaje nodeove, servise i korisnike. WireGuard postavlja kao
   `NetworkAgentE2EIT`, jer pripremu postojećeg noda u dindu ne može napraviti kontroler.
4. Kontroler se zaustavi. `DemoHistorySeeder` upiše povijest u kopiju `metrics.db` i `spaas.db`, pa se baze vrate.
   Manifesti backupa idu u `/backups/postgres` na node-1. Seeder odbija svako stanje čiji `cluster.yml` nema
   `baseDomain: northwind.example`.
