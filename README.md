<p align="center">
  <a href="https://slavus.github.io/spaas/"><img src="brand/readme-banner.png" width="640" alt="spaas, simple PaaS. A cluster for people who'd rather not run a cluster."></a>
</p>

<h1 align="center">A cluster for people who'd rather not run a cluster.</h1>

<p align="center"><strong>Compose in git. Running on servers you can afford.</strong></p>

<p align="center">
  <a href="https://github.com/slavus/spaas/releases/latest"><img src="https://img.shields.io/github/v/release/slavus/spaas?color=ff5b1f&label=release" alt="Latest release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-1b232d" alt="License: Apache-2.0"></a>
  <a href="https://github.com/slavus/spaas/actions/workflows/site.yml"><img src="https://github.com/slavus/spaas/actions/workflows/site.yml/badge.svg" alt="Site build"></a>
</p>

<p align="center">
  <a href="https://slavus.github.io/spaas/">Website</a> ·
  <a href="https://slavus.github.io/spaas/docs/">Docs</a> ·
  <a href="https://slavus.github.io/spaas/compare/">Compared</a> ·
  <a href="https://slavus.github.io/spaas/press/">Press kit</a>
</p>

## What it is

spaas is a small self-hosted platform for running `docker compose` services on your own servers. Start on one server;
add worker servers when it gets full. One controller on the gateway server manages the servers over SSH, keeps the
whole desired state in a git repository, routes HTTPS through Caddy, connects the workers with WireGuard, and backs
services up with restic. Everything it manages stays plain files and
plain compose projects, so you can always operate by hand.

- Services from templates or your own compose file, with backups, upgrades, moves between servers and adoption of
  existing compose projects.
- Node preparation from YAML profiles (firewall, sshd, fail2ban, Docker), drift detection, OS updates.
- WireGuard between the servers, optionally a Docker Swarm overlay; metrics over SSH or a push agent.
- Users, roles and permissions, with an external LDAP directory if you have one.
- A web GUI in 12 languages. No telemetry.

<img src="site/src/assets/screens/topology.png" alt="The spaas overview: Caddy on the gateway routes traffic over WireGuard to services on two nodes." width="100%">

## Template catalogue

The [template catalogue](https://slavus.github.io/spaas/catalog/) has ready-made templates for open source apps such
as Nextcloud, Vaultwarden, Forgejo, Immich, Paperless-ngx and Uptime Kuma, each with its license, minimum memory and
test status. A stable template has been installed, backed up and restored on a real node by an end-to-end test. The
catalogue lives in [`catalog/`](catalog/index.yml); see [Service templates](docs/guide/templates.md#catalogues).

## Install

On the server that will be the gateway (Ubuntu 22.04/24.04, Debian 12, Rocky/Alma 9; amd64 or arm64), as root:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

Then finish the setup in your browser through the SSH tunnel the script prints. See [Install](docs/guide/install.md).

## Documentation

- [Getting started](docs/guide/getting-started.md): from an empty server to the first service
- [Architecture and concepts](docs/guide/architecture.md): what runs where, and how a cluster grows
- [Install](docs/guide/install.md): one-command install, setup wizard, existing servers, manual install
- [Upgrade](docs/guide/upgrade.md): upgrading spaas itself, rollback, manual recovery
- [Operating without spaas](docs/guide/manual-operation.md): where everything is, recovery with the recovery key
- [Repository format](docs/guide/repo-format.md): every file and field of the cluster repository
- [Customizing Caddy](docs/guide/caddy.md), [Maintenance](docs/guide/maintenance.md) and
  [Users and access](docs/guide/users-access.md) (roles and permissions), [LDAP](docs/guide/ldap.md)
- [Services](docs/guide/services.md), [Domains and routes](docs/guide/domains-routes.md) and
  [Service upgrades](docs/guide/service-upgrades.md)
- [Nodes](docs/guide/nodes.md) and [Adopting an existing server](docs/guide/adopt-server.md)
- [Backup and restore](docs/guide/backup-restore.md) and [Monitoring](docs/guide/monitoring.md)
- [Where to run it](docs/guide/where-to-run.md): server requirements, sizes and providers
- [Service templates](docs/guide/templates.md) and catalogues
- [Node profiles](docs/guide/profiles.md)
- [Network](docs/guide/network.md): WireGuard, Swarm overlay, firewall
- [Agent mode](docs/guide/agent.md)
- [Translations](docs/guide/translations.md)
- [Images and releases](docs/guide/release.md)
- [Development](docs/guide/development.md): setting up, tests and a tour of the code, for contributors

## Development

The controller is Java 25 with Quarkus (`controller/`), the GUI SvelteKit with Svelte 5
(`controller/src/main/webui/`). Images are in `images/`, deployment files in `deploy/`, a local one-node cluster in
`dev/stack/` and a three-node demo cluster in `dev/demo/`.

- [Development guide](docs/guide/development.md): prerequisites, the dev and demo clusters, running the tests,
  a tour of the code, how a change flows, troubleshooting
- [CONTRIBUTING.md](CONTRIBUTING.md): issues, branches, commits and pull requests
- [Images and releases](docs/guide/release.md) and [CHANGELOG.md](CHANGELOG.md)

```sh
# keep memory use low, and do not run Maven and the npm tests at the same time
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -DargLine=-Xmx1g -Dquarkus.http.test-port=0
npm --prefix controller/src/main/webui test
```

### Quick test: local dev stack

A real single-machine cluster (a Docker-in-Docker gateway with sshd, a restic rest-server and an optional OpenLDAP),
with the controller running on the host in `quarkus:dev` with live reload. Needs Docker, Java 25 and Node 24.

```sh
dev/stack/up.sh            # first run: keys, gateway, init, Caddy, controller
dev/stack/down.sh          # stop, data stays
dev/stack/down.sh --reset  # delete everything and start over
```

| What | Where |
|---|---|
| GUI | <http://localhost:5173>, user `admin`, password `admin-lozinka-dev` |
| Services | `https://<name>.localhost` (Caddy internal CA, the browser warns) |
| Gateway SSH | `ssh -p 2222 -i dev/stack/.data/keys/id_ed25519 root@localhost` |
| Backup target | Settings → Backup → rest-server, `rest:http://10.250.77.10:8000/` |
| LDAP (optional) | `ldap://127.0.0.1:3890`, base `dc=spaas,dc=dev`, admin `uid=admin,dc=spaas,dc=dev` / `ldap-admin-dev` |

Ports 80, 443 and 2222 (127.0.0.1) can be changed with `SPAAS_DEV_HTTP_PORT`, `SPAAS_DEV_HTTPS_PORT` and
`SPAAS_DEV_SSH_PORT`. Without the controller: `SPAAS_DEV_NO_CONTROLLER=1 dev/stack/up.sh`, then
`cd controller && ./mvnw quarkus:dev -Dquarkus.profile=stack`. A test LDAP user and group, and the LDAP settings to
enter, are in [dev/stack/README.md](dev/stack/README.md#ldap). These are development credentials only.

### Development accounts

Fixed or generated accounts used only on these local stacks; never use them anywhere else.

| Stack | Account | Password | Role / notes |
|---|---|---|---|
| dev stack GUI | `admin` | `admin-lozinka-dev` | cluster admin (local account) |
| dev stack LDAP | `uid=admin,dc=spaas,dc=dev` | `ldap-admin-dev` | LDAP directory admin, use as bind DN |
| dev stack LDAP | `ana` | `ana-lozinka-dev` | LDAP user in group `admins` (created with the LDIF in [dev/stack/README.md](dev/stack/README.md#ldap)) |
| demo GUI | `demo` | generated, printed by `up.sh` | cluster admin |
| demo GUI | `marko` | generated | developer on `web` and `api` |
| demo GUI | `ops-bot` | generated | viewer |
| demo GUI | `ana` | generated | admin with TOTP on (cannot sign in without the TOTP secret) |

Generated demo passwords are in `dev/demo/seed/credentials.txt` (not committed). Every cluster also has the local
`breakglass` account (see [users and access](docs/guide/users-access.md)).

### Demo cluster with sample data

A three-server cluster (gateway and two workers) with fictional data, 30 days of history and several users; it is
what the website screenshots are taken from.

```sh
dev/demo/up.sh     # prints DEMO_URL=http://127.0.0.1:18080 and the login (user demo, password generated)
dev/demo/smoke.sh  # quick check
dev/demo/down.sh   # removes only what the demo created
```

Other demo users (`marko`: developer on `web` and `api`, `ops-bot`: viewer) and their passwords are in
`dev/demo/seed/credentials.txt`, generated by `up.sh`. Details: [dev/demo/README.md](dev/demo/README.md).

## For AI agents

- Using spaas: [llms.txt](https://slavus.github.io/spaas/llms.txt) lists every guide as Markdown, and
  [llms-full.txt](https://slavus.github.io/spaas/llms-full.txt) has all guides in one file.
- Working on this repository: [AGENTS.md](AGENTS.md) has the layout, build and test commands, and conventions; the
  [Development guide](docs/guide/development.md) has the details.

## License

[Apache-2.0](LICENSE). Made by [@slavus](https://github.com/slavus).
