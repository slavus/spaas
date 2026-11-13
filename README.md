# spaas

spaas is a small self-hosted platform for running `docker compose` services on your own servers. One controller on
the edge server manages the nodes over SSH, keeps the whole desired state in a git repository, routes HTTPS through
Caddy, connects nodes with WireGuard, and backs services up with restic. Everything it manages stays plain files and
plain compose projects, so you can always operate by hand.

- Services from templates or your own compose file, with backups, upgrades, moves between nodes and adoption of
  existing compose projects.
- Node preparation from YAML profiles (firewall, sshd, fail2ban, Docker), drift detection, OS updates.
- WireGuard between nodes, optionally a Docker Swarm overlay; metrics over SSH or a push agent.
- Users, roles and permissions, with an external LDAP directory if you have one.
- A web GUI in 12 languages. No telemetry.

## Install

On the edge server (Ubuntu 22.04/24.04, Debian 12, Rocky/Alma 9), as root:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

Then finish the setup in your browser through the SSH tunnel the script prints. See [Install](docs/guide/install.md).

## Documentation

- [Install](docs/guide/install.md): one-command install, setup wizard, existing servers, manual install
- [Upgrade](docs/guide/upgrade.md): upgrading spaas itself, rollback, manual recovery
- [Operating without spaas](docs/guide/manual-operation.md): where everything is, recovery with the recovery key
- [Repository format](docs/guide/repo-format.md): every file and field of the cluster repository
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
