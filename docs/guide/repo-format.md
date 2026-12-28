# Repository format

One git repository per cluster holds the whole desired state. The controller commits to it, and you can edit it
directly: pushes from outside the controller are picked up by the repository watcher. Secrets are age-encrypted
(`*.age`) for the cluster key and the recovery keys in `cluster/recipients.txt`.

## Files

| Path | Content |
|---|---|
| `cluster.yml` | Cluster settings ([below](#clusteryml)) |
| `cluster/recipients.txt` | age recipients: the cluster key (`# cluster`) and recovery keys (`# recovery: <label>`) |
| `cluster/recipients.reencrypted` | Fingerprint of the recipients at the last re-encryption of all secrets |
| `cluster/rbac.yml` | Roles, assignments, LDAP connection and group mappings (no passwords) |
| `cluster/monitoring.yml` | Monitoring and notification settings |
| `cluster/ssh-keys/` | Cluster SSH keys written to every node's `authorized_keys` |
| `cluster/ssh-keys-revoked` | Fingerprints of revoked cluster keys |
| `cluster/user-keys/<user>.pub` | Users' public SSH keys |
| `nodes/<node>.yml` | One file per node ([below](#nodesnodeyml)) |
| `wireguard/peers/<node>.pub` | Public WireGuard keys |
| `wireguard/external/<name>.yml` | External WireGuard peers |
| `profiles/<name>.yml`, `profiles/hooks/*` | Node profiles and hook scripts ([Profiles](profiles.md)) |
| `bootstrap/<node>.sh` | Generated preparation script of each node (can be run by hand) |
| `caddy/Caddyfile` | Generated part plus a manual part below the line `# --- ručno ---` |
| `caddy/external/sites.caddy`, `caddy/external/global.caddy` | Routes for your own Caddy (only with `caddy.mode: external`, instead of `caddy/Caddyfile`); on the gateway in `spaas/` in the directory mounted at `/etc/caddy` |
| `caddy/conf/` | Extra Caddy files (e.g. imported from an old Caddyfile), on the gateway in `<basePath>/<caddy dir>/conf/` |
| `routes/<name>.yml` | External routes (Routes page) |
| `services/<svc>/compose.yml` | Compose file of the service |
| `services/<svc>/app.yml` | Service settings ([below](#appyml)) |
| `services/<svc>/.env.age` | Encrypted environment of the service |
| `services/<svc>/source/` | Copies of the original files of an adopted service (secrets as `.age`) |
| `templates/<id>/` | Templates of the cluster, incl. ones vendored from a catalogue ([Templates](templates.md)) |
| `secrets/restic/<svc>.age` | restic password of the service's backup repository |
| `secrets/backup/<node>.age` | Backup target credentials of a node |
| `secrets/backup-reader.age` | Read-only backup credentials (only temporarily on a node during a restore copy) |
| `secrets/backup-admin.age` | Admin backup credentials (never on a node) |
| `secrets/agent/<node>.age` | HMAC key of a node in agent mode ([Agent mode](agent.md)) |
| `secrets/registry/<host>.age` | Registry credentials |
| `secrets/ldap.age` | LDAP bind password (`BIND_PASSWORD=`) |
| `secrets/notify.age`, `secrets/webhook.age` | Notification and webhook secrets |

Nothing in the repository is a plain-text secret. DNS provider credentials are only in Caddy's `.env` on the gateway.

## `cluster.yml`

Reading is strict: an unknown key is an error, so typos in hand-edited YAML do not pass silently (only a repository in
a newer format than the controller supports is read leniently). Fields marked *spaas* are written by the controller; do not edit them by hand.

| Field | Meaning |
|---|---|
| `name` | Cluster name (typed to confirm dangerous actions) |
| `baseDomain` | Base domain; the GUI is `spaas.<baseDomain>`, services get `*.<baseDomain>` |
| `acmeEmail` | ACME account e-mail |
| `dnsProvider` | `hetzner`, `cloudflare` or `route53` (credentials are in Caddy's `.env`, not here) |
| `tlsMode` | `dns` (default, wildcard certificate via DNS-01) or `internal` (Caddy's CA) |
| `network` | `wireguard` (default) or `swarm` ([Network](network.md)) |
| `edgeNode` | Name of the gateway |
| `basePath` | Default base path for services on nodes (default `/apps`) |
| `allowServicesOnEdge` | Whether services may run on the gateway |
| `defaultLanguage` | Default GUI language (`hr`, `en`, `zh`, `hi`, `es`, `fr`, `ar`, `pt`, `ru`, `de`, `ja`, `it`; default `hr`). An unknown value falls back to `hr` |
| `wgSubnet` | WireGuard subnet (default `10.10.0.0/24`) |
| `hostPortStart` | First host port assigned to exposed containers on workers (default 18000) |
| `caddy` | State of spaas Caddy on the gateway |
| `caddy.takenOver` | *spaas*: an existing Caddy was taken over |
| `caddy.oldProject` | *spaas*: compose project of the old Caddy |
| `caddy.oldContainer` | *spaas*: container of the old Caddy (when it was not a compose project) |
| `caddy.extraNetworks` | *spaas*: networks of the old Caddy that spaas Caddy also joins |
| `caddy.dir` | Directory of spaas Caddy under `basePath` (default `caddy`, `spaas-caddy` when `caddy` was taken) |
| `caddy.mode` | *spaas*: `managed` (default, not written) or `external`: your own Caddy container serves the routes and spaas only writes `spaas/` in its `/etc/caddy` |
| `caddy.container` | *spaas*: name of your Caddy container (only with `mode: external`) |
| `backup` | Cluster backup target |
| `backup.type` | `s3`, `sftp` or `rest` (derived from the URL prefix) |
| `backup.url` | restic URL prefix; each service uses `<url>/spaas/<svc>` |
| `backup.defaults` | Default retention for services |
| `backup.defaults.local` | Local snapshots kept in `/backups/<svc>` |
| `backup.defaults.daily` | Daily restic snapshots kept |
| `backup.defaults.weekly` | Weekly restic snapshots kept |
| `backup.defaults.monthly` | Monthly restic snapshots kept |
| `backup.offsiteInCluster` | The target is inside this cluster (the GUI warns that it is not off-site) |
| `backup.sftpHostKey` | Confirmed host key of the SFTP target |
| `backup.probeAllow` | Hosts the target probe may reach although private or on a non-standard port (edit here only) |
| `adminIps` | Admin IPs or CIDRs (e.g. never banned by fail2ban) |
| `catalogs` | Template catalogue sources ([Templates](templates.md#catalogues)) |
| `catalogs[].name` | Catalogue name |
| `catalogs[].url` | Public HTTPS git URL without credentials |
| `catalogs[].ref` | Tag or full 40-character commit, never a branch |
| `catalogs[].commit` | *spaas*: commit the tag resolved to on first fetch (trust anchor); a moved tag is an error until accepted |
| `catalogs[].problem` | Not a YAML key: set in memory for an entry that could not be read, and shown next to the catalogue |
| `registries` | Registries with special settings |
| `registries[].host` | Registry host (and port) |
| `registries[].insecure` | Allow plain HTTP |
| `git` | Cluster git settings |
| `git.probeAllow` | Hosts the probe of a new git remote may reach although private or not on port 22, 443 or 2222 (edit here only) |
| `swarm` | Swarm overlay settings (defaults apply when missing) |
| `swarm.addrPool` | `--default-addr-pool` of `swarm init` (default `10.248.0.0/16`) |
| `swarm.overlaySubnet` | Overlay subnet (default `10.249.0.0/24`) |
| `swarm.mtu` | Overlay MTU, 576–9000 (default 1370) |
| `swarm.overlay` | Overlay network name (default `spaas-overlay`; not `edge` or `internal`) |
| `swarm.clusterId` | *spaas*: ID of the swarm spaas created |
| `swarm.members` | *spaas*: workers that joined |
| `networkMigration` | *spaas*: network switch in progress; removed by the final commit |
| `networkMigration.from` | `wireguard` or `swarm` |
| `networkMigration.to` | `wireguard` or `swarm` |
| `networkMigration.pending` | Nodes not switched yet, in order |
| `networkMigration.done` | Nodes switched |
| `networkMigration.failedNode` | Node where the switch stopped |
| `networkMigration.error` | Why it stopped |
| `networkMigration.startedBy` | User who started it |
| `networkMigration.startedAt` | When it started |
| `formatVersion` | Repository format version ([below](#format-versions)); missing means 1 |
| `gatewayNetwork` | Docker network on the gateway that Caddy, the controller and exposed containers share. New clusters write `spaas-network`; without the field the network is `edge` (clusters set up before the rename). It is not changed on a running cluster |

## `nodes/<node>.yml`

| Field | Meaning |
|---|---|
| `name` | Node name (same as the file name) |
| `address` | Address the controller uses for SSH |
| `publicAddress` | Public IPv4 address or host name where workers reach the node. On the gateway it is the WireGuard endpoint of all workers and the address DNS records should point to; a gateway installed with `install.sh` has `address: host.docker.internal` (SSH from the controller container) and the detected public address here. Without the field `address` is used |
| `sshPort` | SSH port |
| `sshUser` | SSH user (root) |
| `hostKey` | Host key fingerprint (`SHA256:…`), checked on every connection |
| `wgIp` | WireGuard IP |
| `labels` | Labels (placement, permission scopes) |
| `profiles` | Profiles applied after `base` (and `edge` on the gateway), in order |
| `mode` | `ssh` or `agent` ([Agent mode](agent.md)); format 2 always writes it |
| `basePath` | Base path for services on this node |
| `extraPackages` | Extra host packages for this node only |
| `hook` | Node's own script under `profiles/hooks/` |
| `os` | Distribution detected when the node was added |
| `os.id` | `ID` from `/etc/os-release` |
| `os.version` | `VERSION_ID` |
| `os.family` | `rhel` or `debian` |
| `origin` | `spaas` (prepared by the wizard) or `adopted` (existing server) |
| `firewallAllow` | Extra allowed ports (`port/tcp`, `from-to/udp`) |
| `hw` | Hardware from probes |
| `hw.cores` | CPU cores |
| `hw.memMb` | RAM in MB |
| `hw.diskGb` | Size of the base path's file system in GB |
| `dockerVersion` | Docker version |
| `provisioning` | *spaas*: `running` or `failed` while the wizard prepares the node |
| `provisioningStep` | *spaas*: step the preparation resumes from |
| `firewallPolicy` | `deny`, `allow` or `deferred`; missing means `deny` for `origin: spaas`, `deferred` otherwise |
| `updates` | OS update settings |
| `updates.window` | Reboot window, e.g. `"Sun 03:00-05:00"` (UTC) |
| `backupSshKey` | Public key of the node's backup SSH key (add it to the SFTP target) |
| `schedulable` | `false` excludes the node from placement suggestions for new services |
| `scriptStale` | *spaas*: why `bootstrap/<node>.sh` was not re-rendered after a cluster key change |
| `l4Allow` | *spaas*: firewall ports of L4 routes on the gateway |
| `driftAccepted` | Accepted deviations from the profile |
| `driftAccepted[].step` | Script step |
| `driftAccepted[].item` | Item within the step |
| `driftAccepted[].have` | Accepted value on the node; if it changes, it is a deviation again |
| `driftAccepted[].acceptedBy` | User |
| `driftAccepted[].at` | Time |

## `app.yml`

`services/<svc>/app.yml`, next to the service's `compose.yml`.

| Field | Meaning |
|---|---|
| `name` | Service name (same as the directory) |
| `node` | Node the service runs on |
| `labels` | Labels (permission scopes, e.g. a team) |
| `domain` | Domain routed by Caddy; none means not exposed |
| `expose` | Exposed container |
| `expose.container` | Container name in compose |
| `expose.port` | Container port |
| `hostPort` | *spaas*: host port on the wg IP (workers) |
| `backup` | Backup plan |
| `backup.mode` | `online`, `app-stop` or `full-stop` |
| `backup.schedule` | Cron expression (default: every 6 h for data under 100 GB, otherwise daily at 03:00) |
| `backup.keep` | Retention, as `backup.defaults` in `cluster.yml` |
| `backup.keep.local` | Local snapshots |
| `backup.keep.daily` | Daily snapshots |
| `backup.keep.weekly` | Weekly snapshots |
| `backup.keep.monthly` | Monthly snapshots |
| `backup.verify` | `weekly` or `off` (restore check) |
| `backup.pre` | Shell commands before the backup, run as root in the service directory on the node |
| `backup.post` | Shell commands after the backup, and again after a restore or a move once the service is up (must be idempotent) |
| `admins` | Users who own the service |
| `adoption` | Adopted service |
| `adoption.state` | `unmanaged`, `converting` or `managed` |
| `adoption.sourceDir` | Original directory on the node |
| `adoption.project` | Original compose project |
| `adoption.composeFiles` | Original compose files |
| `adoption.originalPorts` | `ports` entries before conversion |
| `l4` | L4 routes |
| `l4[].port` | Port Caddy listens on at the gateway |
| `l4[].protocol` | `tcp` or `udp` |
| `l4[].container` | Target container |
| `l4[].containerPort` | Target port |
| `l4[].tls` | `none`, `terminate` (Caddy holds the certificate for `sni`) or `passthrough` (routes by `sni`) |
| `l4[].sni` | Server name for `terminate` and `passthrough` |
| `l4[].hostPort` | *spaas*: host port on the wg IP (workers) |

### Container labels in `compose.yml`

| Label | Meaning |
|---|---|
| `spaas.backup` | Backup kind of the container: `postgres`, `mariadb`, `redis`, `sqlite`, `files` or `none` |
| `spaas.owner` | `uid[:gid]` owning files spaas writes for the container (delivered certificates) |
| `spaas.tls.name` | Names of the certificate delivered to the container, comma-separated ([TLS certificate delivery](tls-delivery.md)) |
| `spaas.tls.dir` | Path in the container where `./_data/certs/<first name>` is mounted read-only |
| `spaas.tls.format` | `pem` (default), `combined` or `pkcs12` (password in the `.env` secret `TLS_P12_PASSWORD`) |
| `spaas.tls.reload` | Reload command after a renewal as a JSON list; without it the container is restarted |

`_data/certs/` on the node is written by spaas, excluded from backups and never in the repository.

## Format versions

`formatVersion` in `cluster.yml` is the format of the whole repository. A repository without the field is format 1.

| Version | Change |
|---|---|
| 1 | Original format |
| 2 | Every `nodes/<node>.yml` has `mode` (missing or empty becomes `ssh`); `cluster.yml` gets `formatVersion: 2`. New clusters start at 2 |

A controller supports exactly one current format (`RepoFormat.CURRENT`) and migrates older repositories at startup
(after fetching the remote) and when the watcher sees an older format. A migration chain runs on top of HEAD and goes
into *one* commit `spaas: format repoa N → M` with the trailer `Spaas-Repo-Format: N->M`. If any step fails, nothing
is committed and attention `repo-format-migration-failed` appears.

A controller that sees a *newer* format is read-only (`REPO_FORMAT_NEWER`, see
[Upgrade](upgrade.md#repo_format_newer-read-only-controller)).

### Writing a migration

1. Implement `net.slavus.spaas.repo.RepoMigration` (`from()`, `title()`, `apply(MigrationContext)`) in
   `repo/migrations/`. Change files only through the context (`read`, `write`, `delete`, `list`); never commit or push.
   Keep fields you do not know; raise `formatVersion` in `cluster.yml` to `from() + 1` (the migrator checks it).
2. Add it to the list in `RepoMigrator`, raise `RepoFormat.CURRENT` and `ARG REPO_FORMAT` in
   `controller/src/main/docker/Dockerfile.native` (the image label `net.slavus.spaas.repo-format` is what self-upgrade
   checks).
3. Add the row to the table above.

Migrations must not lose data: a rollback of a spaas upgrade restores only the paths the migration touched (see
[Upgrade](upgrade.md#repository-format-after-a-rollback)).
