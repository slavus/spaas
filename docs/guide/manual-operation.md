# Operating without spaas

spaas manages plain files and plain `docker compose` projects, so everything keeps running, and can be operated by
hand, when the controller is stopped or gone. This page says where things are and how to do the usual tasks
manually.

## Where things are

### Gateway

| Path | Content |
|---|---|
| `/apps/spaas/` | Controller (see [Install](install.md#files-on-the-gateway)) |
| `<base>/caddy/` (or `<base>/spaas-caddy/`) | spaas Caddy: `compose.yml`, `.env`, `conf/Caddyfile` |
| `/etc/wireguard/wg0.conf`, `wg0.key` | WireGuard hub (one peer per node) |

### Every node (including the gateway)

| Path | Content |
|---|---|
| `<base>/<svc>/compose.yml`, `app.yml` | Same as in git |
| `<base>/<svc>/.env` | Decrypted environment (0600, root) |
| `<base>/<svc>/_data/<dir>/` | All data of the service |
| `/backups/<svc>/<UTC time>/` | Local backup snapshots |
| `/etc/spaas/node/compose.yml`, `.env` | Compose project `spaas-node` (backup scheduler `spaas-node`, collector `spaas-metrics`) |
| `/etc/spaas/backup/<svc>.sh`, `crontab` | Generated backup scripts and schedule |
| `/etc/spaas/restic/<svc>.pass`, `node.env` | restic password per service, backup target credentials of the node (0600) |
| `/etc/spaas/agent/key` | Agent key (agent mode only) |
| `/etc/spaas/bootstrap.sh` | Last applied preparation script |
| `/etc/wireguard/wg0.conf`, `wg0.key` | WireGuard (the private key never leaves the node) |

`<base>` is the node's base path (`basePath`, default `/apps`).

## Services with `docker compose`

spaas runs each service as compose project `<svc>`:

```sh
docker compose -f <base>/<svc>/compose.yml --project-name <svc> ps
docker compose -f <base>/<svc>/compose.yml --project-name <svc> up -d
docker compose -f <base>/<svc>/compose.yml --project-name <svc> logs -f
```

A change made only on the node is drift: when the controller runs again it shows the difference, and the next apply
from git overwrites it. To keep a change, commit it to `services/<svc>/compose.yml` in git (the watcher
applies pushes from outside the controller).

An adopted service that is not converted yet runs from its original directory with its original project name
(`adoption.sourceDir`, `adoption.project` in `app.yml`).

## Caddy

The Caddyfile in git (`caddy/Caddyfile`) has a generated part and a manual part below the line `# --- ručno ---`.
Edit only below that line; the controller keeps it. On the gateway it is `<base>/<caddy dir>/conf/Caddyfile`. By hand:

```sh
cd <base>/caddy
docker compose exec -T caddy caddy validate --config /etc/caddy/Caddyfile --adapter caddyfile
docker compose exec -T caddy caddy reload --config /etc/caddy/Caddyfile --adapter caddyfile
```

A Caddyfile edited only on the gateway is overwritten by the next apply; put lasting changes into git.

## WireGuard

The interface is `wg0`, managed by `wg-quick@wg0` (enabled at boot). spaas changes peers on the gateway only with
`wg syncconf` and never restarts the interface. By hand:

```sh
wg show wg0
wg show wg0 latest-handshakes
bash -c 'wg syncconf wg0 <(wg-quick strip /etc/wireguard/wg0.conf | awk -v f=/etc/wireguard/wg0.key "{print} /^\[Interface\]\$/{getline k < f; print \"PrivateKey = \" k}")'
```

(`wg0.conf` holds no private key; the command adds it from `wg0.key`, exactly as the controller does.)

## Swarm

In Swarm mode (see [Network](network.md)) the gateway is the swarm manager and the workers join as swarm workers. To leave by hand, for
example a node that was skipped as unreachable during a revert:

```sh
docker swarm leave --force                    # on the node
docker node rm --force <node id>              # on the gateway, if the node is still listed in docker node ls
```

Then apply the node's services again (their compose in git no longer has the overlay after a revert). Only leave the
swarm spaas created (`swarm.clusterId` in `cluster.yml`); `leave --force` on the gateway also removes swarm services
created there.

## Recovery without the controller

Everything needed to rebuild is in the git repository plus a *recovery key*. All `*.age` files are encrypted for the
cluster key (`/apps/spaas/_data/keys/age.key`) and for every recovery key listed in `cluster/recipients.txt`
(`# recovery: <label>`). Add recovery keys in Settings → Secrets; they are plain age X25519 recipients (`age1…`) whose
private key you keep offline. Plugin recipients (e.g. `age1yubikey1…`) are not supported.

With the [age](https://age-encryption.org) tool and the recovery identity:

```sh
git clone <cluster repo> cluster && cd cluster
age -d -i recovery.key services/<svc>/.env.age > .env          # service environment
age -d -i recovery.key secrets/restic/<svc>.age > restic.pass  # restic password of the service
age -d -i recovery.key secrets/backup-admin.age > target.env   # backup target credentials (KEY=VALUE lines)
```

The cluster key on the gateway works the same way (`age -d -i /apps/spaas/_data/keys/age.key …`).

To rebuild a controller, install a new gateway ([Install](install.md#manual-install-without-the-script)) pointing at the
same repository with a copy of the old `age.key`, or add the new controller's key as a recipient and re-encrypt.

## Restoring the controller after losing the gateway

Besides git, the controller has state only on the gateway, in `/apps/spaas/_data/`: `state/spaas.db` (local users with
password hashes and TOTP secrets, sessions, audit log, jobs) and `keys/` (the cluster key `age.key`, the controller's
SSH key `id_ed25519`, `known_hosts`, `totp.key`). When a backup target with `s3:` or `rest:` is set (Settings →
Backup), the controller copies both every day at 03:30, and five minutes after a change to local users or `keys/`,
with restic to `<backup.url>/spaas-controller` (tag `controller`; 7 daily, 4 weekly and 6 monthly snapshots). The
card **Controller backup** in Settings → Backup shows the last snapshot and has **Back up now**. The JVM image of the
controller has no restic, so there it is off; with an SFTP target it is off and shows a warning.

This only helps if the backup target survives the gateway: it must be outside the cluster (not a rest-server or
bucket on the gateway itself) and reachable from the machine you restore from.

The repository password is in git as `secrets/restic/_controller.age`, encrypted for the cluster key and every recovery
key. The cluster key itself is in the backup, so after losing the gateway you need a **recovery key**: without one the
backup cannot be decrypted (the overview shows a red banner while the cluster has none).

1. On the new gateway follow [Manual install](install.md#manual-install-without-the-script) steps 1 and 2 (images,
   directories, network, `.env` files), but do not run `init` and do not start the controller.
2. On a machine with git, [age](https://age-encryption.org), restic and the recovery identity:

   ```sh
   umask 077
   git clone <cluster repo> cluster && cd cluster
   age -d -i recovery.key secrets/restic/_controller.age > restic.pass
   age -d -i recovery.key secrets/backup-admin.age > target.env
   set -a; . ./target.env; set +a
   export RESTIC_REPOSITORY=<backup.url>/spaas-controller
   export RESTIC_PASSWORD_FILE=./restic.pass
   restic snapshots --tag controller
   restic restore latest --tag controller --target ./controller
   ```

   `./controller` now has `spaas.db` and `keys/`.
3. Copy them to the new gateway before the first start of the controller:

   ```sh
   cp controller/spaas.db /apps/spaas/_data/state/spaas.db
   cp -a controller/keys/. /apps/spaas/_data/keys/
   chown -R 1001 /apps/spaas/_data
   chmod 700 /apps/spaas/_data/keys
   chmod 600 /apps/spaas/_data/keys/* /apps/spaas/_data/state/spaas.db
   ```

4. Let the controller in over SSH: add its public key (`ssh-keygen -y -f /apps/spaas/_data/keys/id_ed25519`) to
   `/root/.ssh/authorized_keys` on the gateway.
5. Update the gateway's node file in git and push. Its name is `edgeNode` in `cluster.yml`: `nodes/gateway.yml` on
   installs since the rename, `nodes/edge.yml` on older ones.
   - A new machine has a new SSH host key: put its fingerprint (`ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub`)
     in `hostKey`, because the controller never accepts an unknown host key.
   - A new IP address: change `publicAddress` (the WireGuard endpoint of the workers). `address` stays
     `host.docker.internal` on a gateway installed with `install.sh`. Point the DNS records of the base domain and
     of custom domains at the new address.
6. Start Caddy and the controller ([Manual install](install.md#manual-install-without-the-script) step 4). Local users
   log in with their old passwords and TOTP; the audit log continues.
7. The gateway's own node state (packages, firewall, WireGuard key in `/etc/wireguard/`, `spaas-node`) was on the old
   machine. On the gateway's node page run **Provision node** again; it creates a new WireGuard key. Then set up
   WireGuard on every worker again ([Network](network.md)) so they use the new key and endpoint, and apply the
   services that ran on the gateway; their data comes back with a service restore.
8. Delete `restic.pass`, `target.env` and `./controller` from the machine you used.

## Restoring a backup by hand

Each backup run makes a local snapshot `/backups/<svc>/<YYYYMMDD>T<HHMMSS>Z/` and, when a target is set, uploads it
with restic to `<backup.url>/spaas/<svc>` (tag `<svc>`). A snapshot holds `manifest.json`,
`config/{compose.yml,app.yml,env.age}`, database dumps in `db/` (`<container>-*.dump` and `<container>-globals.sql` for
PostgreSQL, `<container>.sql.zst` for MariaDB, `<container>.rdb` for Redis) and files in `data/<dir>/`.

From restic, on any machine with restic:

```sh
set -a; . ./target.env; set +a                     # e.g. AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY for s3
export RESTIC_REPOSITORY=<backup.url>/spaas/<svc>
export RESTIC_PASSWORD_FILE=./restic.pass
restic snapshots --tag <svc>
restic restore latest --tag <svc> --target ./restore
```

On the node a local snapshot needs no restic. Then, with the service stopped
(`docker compose … down`), copy the files back into `<base>/<svc>/_data/<dir>/`, start the database container and
load its dump with the database's own tool (`pg_restore`, `mariadb`, or copy the `.rdb` for Redis), and start the
service. Prefer the restore in the GUI whenever the controller runs: it makes a safety snapshot first.

## Metrics database

Metrics are in `metrics.db` next to `spaas.db` in `/apps/spaas/_data/state/`. It can be deleted without losing cluster
state (only graph history is lost); the controller creates it again at startup. Roughly 0.3 MB per series (node,
container or domain) for 24 hours at full resolution and 1.5 MB per series for 90 days of 5-minute averages; limits
are 5000 container series and 2000 domain series (`spaas.metrics.max-series`, `spaas.metrics.max-host-series`). Below
`spaas.metrics.min-free-bytes` (default 2 GB) free disk, new points are not stored and attention `metrics-disk-low`
appears. A corrupt `metrics.db` is moved aside to `metrics.db.pokvarena-<time>` and a new one is created; delete the
old file after checking it.

## Limitations

- Traffic series per domain (Traffic page) assume a single gateway.
- Commands to nodes always go over SSH; a node unreachable over SSH cannot be managed, even in agent mode.
- While the controller is down, nothing is applied from git, and backups keep running on the nodes (`spaas-node`) on
  their last installed schedule.
