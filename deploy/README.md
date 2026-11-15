# Deployment files

- `install/install.sh`: one-command installer (attached to every release)
- `gateway/spaas/compose.yml`: controller on the gateway (`/apps/spaas`; older installs: `/opt/spaas`); maintained by spaas, own changes go to
  `compose.override.yml`
- `gateway/caddy/compose.yml`: spaas Caddy on the gateway (`<base path>/caddy`, default `/apps/caddy`)
- `node/compose.yml`: `spaas-node` and the metrics collector on every node (see [The node container](../docs/guide/architecture.md#the-node-container-spaas-node))

Guides:

- [Install](../docs/guide/install.md) (including [Existing server](../docs/guide/install.md#existing-server) and
  [manual install](../docs/guide/install.md#manual-install-without-the-script))
- [Upgrade](../docs/guide/upgrade.md)
- [Operating without spaas](../docs/guide/manual-operation.md)
- [Network](../docs/guide/network.md) and [Agent mode](../docs/guide/agent.md)
- [Images and releases](../docs/guide/release.md)
