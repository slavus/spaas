# Razvojno okruženje (dev/stack)

Pravi klaster na jednoj mašini, bez lažnih nodeova. Sastoji se od:

- **edge**: kontejner s Dockerom (docker-in-docker) i sshd-om. Kontroler na njega ulazi SSH-om kao na pravi server.
  Na njemu rade Caddy (`/apps/caddy`; stari dev klaster `/services/caddy`, TLS internal), servisi i `spaas-node`.
- **restic**: `restic/rest-server` kao cilj backupa, na `rest:http://10.250.77.10:8000/` (bez autentikacije).
- **kontroler** na hostu, u `quarkus:dev` s profilom `stack`. Ima live reload Jave i GUI-ja.
- **git remote**: lokalni bare repo u `dev/stack/.data/remote.git`.

## Pokretanje

```sh
dev/stack/up.sh
```

Prvo pokretanje radi ovo:

1. stvara SSH ključ kontrolera
2. podiže edge i restic
3. ubacuje imageove `spaas-caddy` i `spaas-node` (registry imena, bez povlačenja) u edge
4. radi init klastera (bazna domena `localhost`)
5. pokreće Caddy
6. pokreće kontroler

Kasnija pokretanja preskaču korake koji su već napravljeni.

- **GUI:** <http://localhost:5173>, prijava `admin` / `admin-lozinka-dev`. Stranice otvorene na :8080 preusmjeravaju se na :5173. Razlog: u dev načinu Quarkus odbija putanje s `[ ]` koje SvelteKit koristi.
- **Servisi:** `https://<ime>.localhost`. Preglednici `*.localhost` sami šalju na 127.0.0.1. Certifikat je iz Caddyjevog internog CA, pa preglednik upozori.
- **Pristup s druge mašine:** `SPAAS_DEV_GUI_HOST=0.0.0.0 SPAAS_DEV_DOMAIN=<ip>.nip.io dev/stack/up.sh`. GUI je tada na `http://<ip>:5173`, a servisi na `https://<ime>.<ip>.nip.io`.
- **Samo okruženje, bez kontrolera:** `SPAAS_DEV_NO_CONTROLLER=1 dev/stack/up.sh`. Kontroler se onda pokreće ručno s `cd controller && ./mvnw quarkus:dev -Dquarkus.profile=stack`.
- **Portovi:** 80 i 443 za Caddy, 2222 za SSH edgea (samo na 127.0.0.1) i 5173 za GUI. Mijenjaju se varijablama `SPAAS_DEV_HTTP_PORT`, `SPAAS_DEV_HTTPS_PORT` i `SPAAS_DEV_SSH_PORT`.

## Korisno

```sh
# Docker na edgeu
docker compose -f dev/stack/compose.yml exec edge docker ps
# SSH na edge kao kontroler
ssh -p 2222 -i dev/stack/.data/keys/id_ed25519 root@127.0.0.1
# zaustavi (podaci ostaju) / obriši sve i kreni ispočetka
dev/stack/down.sh
dev/stack/down.sh --reset
```

Backup: Postavke → Backup → tip rest-server, adresa `rest:http://10.250.77.10:8000/`. Vjerodajnice nodea nisu potrebne.

## LDAP

spaas se spaja samo na vanjski LDAP ili AD. Za razvoj `dev/stack` diže `vegardit/openldap` (servis `ldap`) na
`127.0.0.1:3890`. Baza je `dc=spaas,dc=dev`, a administrator `uid=admin,dc=spaas,dc=dev` s lozinkom `ldap-admin-dev`.

Korisnik i grupa za probu:

```sh
docker compose -f dev/stack/compose.yml exec -T ldap ldapadd -x -H ldap://localhost:389 \
  -D uid=admin,dc=spaas,dc=dev -w ldap-admin-dev <<'LDIF'
dn: ou=people,dc=spaas,dc=dev
objectClass: organizationalUnit
ou: people

dn: ou=groups,dc=spaas,dc=dev
objectClass: organizationalUnit
ou: groups

dn: uid=ana,ou=people,dc=spaas,dc=dev
objectClass: inetOrgPerson
uid: ana
cn: Ana
sn: Anić
userPassword: ana-lozinka-dev

dn: cn=admins,ou=groups,dc=spaas,dc=dev
objectClass: groupOfNames
cn: admins
member: uid=ana,ou=people,dc=spaas,dc=dev
LDIF
```

Postavke → LDAP:

| Polje | Vrijednost |
|---|---|
| URL | `ldap://127.0.0.1:3890` (StartTLS isključen) |
| Bind DN | `uid=admin,dc=spaas,dc=dev` |
| Bind lozinka | `ldap-admin-dev` |
| Korisnici, base DN | `ou=people,dc=spaas,dc=dev` |
| Grupe | base `ou=groups,dc=spaas,dc=dev`, atribut `member` |
| Mapiranje | `cn=admins,ou=groups,dc=spaas,dc=dev` → Admin klastera na `cluster` |

Nešifrirani `ldap://` bez StartTLS-a prihvaća samo profil s `spaas.ldap.allow-plain=true` (`%dev`, `%stack` i
`%test`). U produkciji je isključen, pa se traži `ldaps://` ili StartTLS.

## Ograničenja

- **Jedan node (edge).** Drugi node za WireGuard dolazi s planom 4. Kontejner treba privilegije i WireGuard modul na hostu.
- **Bez pravih certifikata.** TLS ide preko Caddyjevog internog CA, bez DNS-01.
- **Restic bez zaštite.** rest-server radi bez autentikacije i bez `--append-only`, pa je samo za razvoj.
