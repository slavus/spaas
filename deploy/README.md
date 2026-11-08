# Instalacija na edge node

Edge node nosi Caddy (`/services/caddy`) i spaas kontroler (`/services/spaas`), svaki kao vlastiti compose
projekt. Na hostu trebaju samo Docker (s compose pluginom) i sshd.

## 1. Imageovi

Iz korijena repoa:

```sh
controller/mvnw -f controller/pom.xml package -Dnative -Dquarkus.native.container-build=true
docker build -f controller/src/main/docker/Dockerfile.native -t spaas/controller controller
docker build -t spaas/caddy images/caddy
```

## 2. Direktoriji i mreža

```sh
docker network create edge
mkdir -p /services
cp -r deploy/edge/spaas deploy/edge/caddy /services/
mkdir -p /services/spaas/_data/state /services/spaas/_data/keys /services/caddy/conf
# kontroler radi kao korisnik 1001; ključevi su samo njegovi
chown -R 1001 /services/spaas/_data
chmod 700 /services/spaas/_data/keys
```

`/services/spaas/.env` (prava `0600`):

```
SPAAS_REPO_URL=git@git.example.hr:infra/klaster.git
SPAAS_ADMIN_PASSWORD=<lozinka lokalnog admina>
```

`/services/caddy/.env` (prava `0600`):

```
DNS_API_TOKEN=<Hetzner Cloud API token, Read & Write>
```

Caddy koristi `github.com/caddy-dns/hetzner/v2`, koji ide preko Hetzner Cloud API-ja (DNS zone u Hetzner
Cloud konzoli). Token se stvara u Cloud konzoli, u projektu koji drži DNS zonu.

## 3. Init klastera

Git repo mora postojati i biti prazan. U `/services/spaas`:

```sh
docker compose run --rm controller init \
  --base-domain apps.example.hr \
  --acme-email admin@example.hr \
  --dns-provider hetzner \
  --repo git@git.example.hr:infra/klaster.git
```

Opcije:

- `--edge-address <host>`: adresa na kojoj kontroler SSH-om ulazi na edge node. Zadano je
  `host.docker.internal`, tj. host vlastitog kontejnera (`extra_hosts: host-gateway` u composeu).
- `--edge-port <port>`: SSH port edge noda. Zadano je `22`.
- `--tls internal`: Caddy izdaje certifikate iz vlastitog CA (za test bez DNS-a); tada `--dns-provider` nije
  obavezan.

Init radi ovo:

1. U `_data/keys` stvara `id_ed25519` (SSH ključ kontrolera) i `age.key` (ključ za tajne), oba `0600`.
   Postojeći SSH ključ se ponovno koristi.
2. Za SSH repo jednom dohvaća host ključ git poslužitelja, sprema ga u `_data/keys/known_hosts` i ispisuje
   otisak. **Usporedi ga s otiskom koji objavljuje git poslužitelj.** Poslije toga se svaki drugi ključ odbija.
3. Dohvaća host ključ edge noda i zapisuje u repo `cluster.yml`, `nodes/edge.yml`,
   `cluster/recipients.txt` i početni `caddy/Caddyfile`, pa ih commita (`spaas: init klastera`) i pusha.
4. Ispisuje javni SSH ključ kontrolera.

Ako repo već ima `cluster.yml`, init prekida i ništa ne mijenja.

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
cd /services/spaas && docker compose up -d
```

GUI je na `https://spaas.<bazna domena>`.

## Napomene

- Caddy admin API sluša samo na `localhost:2019` unutar kontejnera; port 2019 se nigdje ne objavljuje.
- Kontroler je ograničen na 256 MB (`deploy.resources.limits.memory`); u mirovanju troši manje od 150 MB.
