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

On the server that will be the gateway (Ubuntu 22.04/24.04, Debian 12, Rocky/Alma 9), as root:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

Then finish the setup in your browser through the SSH tunnel the script prints. See [Install](docs/guide/install.md).

## Documentation

- [Architecture and concepts](docs/guide/architecture.md): what runs where, and how a cluster grows

- [Install](docs/guide/install.md): one-command install, setup wizard, existing servers, manual install
- [Upgrade](docs/guide/upgrade.md): upgrading spaas itself, rollback, manual recovery
- [Operating without spaas](docs/guide/manual-operation.md): where everything is, recovery with the recovery key
- [Repository format](docs/guide/repo-format.md): every file and field of the cluster repository
- [Customizing Caddy](docs/guide/caddy.md), [Maintenance](docs/guide/maintenance.md) and
  [Users and access](docs/guide/users-access.md) (roles and permissions)
- [Where to run it](docs/guide/where-to-run.md): server requirements, sizes and providers
- [Service templates](docs/guide/templates.md) and catalogues
- [Node profiles](docs/guide/profiles.md)
- [Network](docs/guide/network.md): WireGuard, Swarm overlay, firewall
- [Agent mode](docs/guide/agent.md)
- [Translations](docs/guide/translations.md)
- [Images and releases](docs/guide/release.md)

## Development

The controller is Java 25 with Quarkus (`controller/`), the GUI SvelteKit with Svelte 5
(`controller/src/main/webui/`). Images are in `images/`, deployment files in `deploy/`, a local multi-node stack in
`dev/stack/`.

```sh
controller/mvnw -f controller/pom.xml test
npm --prefix controller/src/main/webui test
```

## For AI agents

- Using spaas: [llms.txt](https://slavus.github.io/spaas/llms.txt) lists every guide as Markdown, and
  [llms-full.txt](https://slavus.github.io/spaas/llms-full.txt) has all guides in one file.
- Working on this repository: [AGENTS.md](AGENTS.md) has the layout, build and test commands, and conventions.

## License

[Apache-2.0](LICENSE). Made by [@slavus](https://github.com/slavus).
