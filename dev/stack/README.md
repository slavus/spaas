# Development cluster (dev/stack)

A real cluster on one machine, with no fake nodes. Prerequisites, the other ways to run the controller and the test
commands are in the [Development guide](../../docs/guide/development.md). It consists of:

- **gateway** (compose service `edge`): a container with Docker (docker-in-docker) and sshd. The controller
  connects to it over SSH like to a real server. It runs Caddy (`/apps/caddy`; an older dev cluster uses
  `/services/caddy`, TLS internal), services and `spaas-node`.
- **restic**: `restic/rest-server` as the backup target, at `rest:http://10.250.77.10:8000/` (no authentication).
- **controller** on the host, in `quarkus:dev` with the `stack` profile, with live reload of Java and the GUI.
- **git remote**: a local bare repository in `dev/stack/.data/remote.git`.

## Starting

```sh
dev/stack/up.sh
```

The first start:

1. creates the controller's SSH key
2. starts the gateway and restic
3. loads the `spaas-caddy` and `spaas-node` images (registry names, without pulling) into the gateway
4. initialises the cluster (base domain `localhost`)
5. starts Caddy
6. starts the controller

Later starts skip the steps that are already done.

- **GUI:** <http://localhost:5173>, sign in as `admin` / `admin-lozinka-dev`. Pages opened on :8080 redirect to
  :5173, because in dev mode Quarkus rejects paths with `[ ]`, which SvelteKit uses.
- **Services:** `https://<name>.localhost`. Browsers resolve `*.localhost` to 127.0.0.1 on their own. The
  certificate comes from Caddy's internal CA, so the browser warns.
- **Access from another machine:** `SPAAS_DEV_GUI_HOST=0.0.0.0 SPAAS_DEV_DOMAIN=<ip>.nip.io dev/stack/up.sh`. The
  GUI is then at `http://<ip>:5173` and services at `https://<name>.<ip>.nip.io`.
- **Environment only, without the controller:** `SPAAS_DEV_NO_CONTROLLER=1 dev/stack/up.sh`. Start the controller
  by hand with `cd controller && ./mvnw quarkus:dev -Dquarkus.profile=stack`.
- **Ports:** 80 and 443 for Caddy, 2222 for SSH to the gateway (127.0.0.1 only) and 5173 for the GUI (fixed). Change
  the first three with `SPAAS_DEV_HTTP_PORT`, `SPAAS_DEV_HTTPS_PORT` and `SPAAS_DEV_SSH_PORT`.

## Useful commands

```sh
# Docker on the gateway
docker compose -f dev/stack/compose.yml exec edge docker ps
# SSH to the gateway as the controller
ssh -p 2222 -i dev/stack/.data/keys/id_ed25519 root@127.0.0.1
# stop (data is kept) / delete everything and start over
dev/stack/down.sh
dev/stack/down.sh --reset
```

Backup: Settings, Backup, type rest-server, address `rest:http://10.250.77.10:8000/`. No node credentials are needed.

## LDAP

spaas connects only to an external LDAP or AD directory. For development `dev/stack` starts `vegardit/openldap`
(service `ldap`) on `127.0.0.1:3890`. The base is `dc=spaas,dc=dev`, the administrator `uid=admin,dc=spaas,dc=dev`
with password `ldap-admin-dev`.

A user and a group to try it with:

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

Settings, LDAP:

| Field | Value |
|---|---|
| URL | `ldap://127.0.0.1:3890` (StartTLS off) |
| Bind DN | `uid=admin,dc=spaas,dc=dev` |
| Bind password | `ldap-admin-dev` |
| Users, base DN | `ou=people,dc=spaas,dc=dev` |
| Groups | base `ou=groups,dc=spaas,dc=dev`, attribute `member` |
| Mapping | `cn=admins,ou=groups,dc=spaas,dc=dev` to Cluster admin on `cluster` |

Plain `ldap://` without StartTLS is accepted only by a profile with `spaas.ldap.allow-plain=true` (`%dev`, `%stack`
and `%test`). It is off in production, which requires `ldaps://` or StartTLS.

## Limits

- **One server (the gateway).** There are no workers; the container needs privileges and the WireGuard module on
  the host. For a multi-node cluster use `dev/demo`.
- **No real certificates.** TLS uses Caddy's internal CA, without DNS-01.
- **Unprotected restic.** rest-server runs without authentication and without `--append-only`, for development only.
