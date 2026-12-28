# Architecture and concepts

spaas runs Docker Compose services on a few Linux servers and keeps their desired state in a git repository. This
page explains which parts run where, and how a cluster grows from one server to several.

## The parts

- The git repository is the desired state: one folder per service with its `compose.yml` and `app.yml`, plus
  `cluster.yml`, the servers in `nodes/` and the roles in `cluster/rbac.yml`. Secrets are in it too, encrypted with
  age. You own it and can host it anywhere that speaks SSH (GitHub, GitLab, Gitea or your own server).
- The gateway is the server where traffic enters. It runs Caddy, which terminates HTTPS and routes each domain to
  its service, and the spaas controller.
- The controller reads the repository, applies changes to the servers, serves the web GUI at
  `https://spaas.<base domain>`, runs jobs (deploys, backups, upgrades, moves) and keeps metrics and the audit log.
  Every change you make in the GUI is a commit; every commit pushed from outside is applied the same way.
  User accounts are local accounts in the controller's database, or come from your own LDAP directory; roles and
  assignments are in git either way (see [Users and access](users-access.md) and [LDAP](ldap.md)).
- Workers are the other servers. They run services and nothing else that spaas needs to know about: Docker,
  WireGuard and `spaas-node`, a small compose project with the backup scheduler and the metric collector (see
  [The node container](#the-node-container-spaas-node)).

The gateway is also a server like the others: it can run services too, and it runs `spaas-node` as well.

<figure class="diagram"><svg viewBox="0 0 720 346" role="img" aria-labelledby="arch-where-t"><title id="arch-where-t">The gateway runs Caddy, the spaas controller and spaas-node, and optionally services. Two workers run spaas-node and services. Caddy reaches the workers over WireGuard, the controller manages them over SSH, and the controller reads and writes the git repository.</title><g class="box"><rect x="10" y="40" width="120" height="60" rx="3"/><text class="tx" x="22" y="65">browsers, apps</text><text class="mu" x="22" y="83">HTTPS, L4 ports</text></g><g class="box"><rect x="10" y="210" width="120" height="74" rx="3"/><text class="nm" x="22" y="236">git repo</text><text class="mu" x="22" y="256">desired state</text><text class="mu" x="22" y="272">of the cluster</text></g><path class="ln" d="M130 70 L185 82"/><path class="ln" d="M130 246 C158 246 158 138 185 138"/><text class="mu" x="12" y="302">git over SSH</text><g class="box gw"><rect x="170" y="20" width="250" height="290" rx="3"/><circle class="led or" cx="186" cy="41" r="4.5"/><text class="nm" x="198" y="47">gateway</text></g><g class="app"><rect x="185" y="58" width="220" height="46" rx="2"/><text class="tx" x="195" y="77">Caddy</text><text class="mu" x="195" y="93">HTTPS, routes, L4</text></g><g class="app"><rect x="185" y="114" width="220" height="46" rx="2"/><text class="tx" x="195" y="133">spaas controller</text><text class="mu" x="195" y="149">GUI, git, jobs, metrics</text></g><g class="app"><rect x="185" y="170" width="220" height="46" rx="2"/><text class="tx" x="195" y="189">spaas-node</text><text class="mu" x="195" y="205">backups, metric collector</text></g><g class="app"><rect x="185" y="226" width="220" height="46" rx="2"/><text class="tx" x="195" y="245">services (optional)</text><text class="mu" x="195" y="261">/apps/&lt;service&gt;</text></g><g class="box"><rect x="500" y="20" width="210" height="135" rx="3"/><circle class="led" cx="516" cy="41" r="4.5"/><text class="nm" x="528" y="47">worker-1</text></g><g class="app"><rect x="514" y="58" width="182" height="36" rx="2"/><text class="tx" x="524" y="80">spaas-node</text></g><g class="app"><rect x="514" y="102" width="182" height="36" rx="2"/><text class="tx" x="524" y="124">services</text></g><g class="box"><rect x="500" y="175" width="210" height="135" rx="3"/><circle class="led" cx="516" cy="196" r="4.5"/><text class="nm" x="528" y="202">worker-2</text></g><g class="app"><rect x="514" y="213" width="182" height="36" rx="2"/><text class="tx" x="524" y="235">spaas-node</text></g><g class="app"><rect x="514" y="257" width="182" height="36" rx="2"/><text class="tx" x="524" y="279">services</text></g><path class="ln wg" d="M405 82 C455 82 455 120 514 120"/><path class="ln wg" d="M405 90 C462 90 462 275 514 275"/><path class="ln ssh" d="M405 137 C440 137 440 76 514 76"/><path class="ln ssh" d="M405 145 C448 145 448 231 514 231"/><path class="ln wg" d="M170 334 L200 334"/><text class="mu" x="208" y="338">requests over WireGuard</text><path class="ln ssh" d="M420 334 L450 334"/><text class="mu" x="458" y="338">control over SSH</text></svg><figcaption>What runs where. Traffic enters at Caddy on the gateway; the controller reads the git repository and manages every server.</figcaption></figure>

## How traffic and control flow

- A request for `shop.example.com` reaches Caddy on the gateway. For a service on the gateway itself, Caddy talks to
  the container over the Docker network `spaas-network`. For a service on a worker, the container publishes its port
  on the worker's WireGuard address only, and Caddy connects to it through the `wg0` tunnel. See
  [Network](network.md).
- Workers connect only to the gateway, in a WireGuard star. They do not talk to each other and have no SSH access to
  each other.
- The controller manages every server, the gateway included, over SSH with its own key. The host key of each server
  is pinned in git. Metrics are read over SSH once a minute, or pushed by the server over WireGuard in
  [agent mode](agent.md).
- Backups run on the server that holds the data and go straight from there to your offsite target with restic. See
  [Backup and restore](backup-restore.md).

## Where things live on a server

| Path | What |
|---|---|
| `/apps/spaas/` | The controller (gateway only): `compose.yml`, `.env` and its data |
| `/apps/caddy/` | spaas Caddy (gateway only): `compose.yml`, `.env`, `conf/Caddyfile` |
| `/apps/<service>/` | One service: the same `compose.yml` and `app.yml` as in git, the decrypted `.env` and the data in `_data/` |
| `/etc/spaas/` | `spaas-node`, backup scripts and keys of this server |

Every service is an ordinary `docker compose` project. If the controller is stopped, the services keep running and
can be operated by hand; see [Operating without spaas](manual-operation.md).

## Start small, grow later

You do not have to plan the cluster up front. The usual path:

1. One server. Install spaas on a single VPS. It is the gateway, runs the controller and runs your services.
   This is enough for a handful of small apps.
2. Add workers. When the server gets full, add a worker. spaas prepares it over SSH (Docker, firewall, WireGuard,
   hardened sshd). New services can go to either server, and existing ones can be moved.
3. Dedicated gateway. When you want routing and the GUI isolated from your apps, move the remaining services off
   the gateway and stop new ones from landing there. The gateway then runs only Caddy and the controller.

<figure class="diagram"><svg viewBox="0 0 720 230" role="img" aria-labelledby="arch-growth-t"><title id="arch-growth-t">Three stages. One: a single gateway server runs Caddy, the controller and all services. Two: the gateway still runs some services and a worker runs more. Three: the gateway runs only Caddy and the controller, and two workers run the services.</title><text class="step" x="10" y="18">1. One server</text><text class="step" x="250" y="18">2. Add workers</text><text class="step" x="490" y="18">3. Dedicated gateway</text><g class="box gw"><rect x="10" y="30" width="220" height="190" rx="3"/><circle class="led or" cx="26" cy="51" r="4.5"/><text class="nm" x="38" y="57">gateway</text></g><g class="app"><rect x="24" y="68" width="192" height="36" rx="2"/><text class="tx" x="34" y="90">Caddy</text></g><g class="app"><rect x="24" y="112" width="192" height="36" rx="2"/><text class="tx" x="34" y="134">controller</text></g><g class="app"><rect x="24" y="156" width="192" height="50" rx="2"/><text class="tx" x="34" y="175">services</text><text class="mu" x="34" y="191">all of them</text></g><g class="box gw"><rect x="250" y="30" width="125" height="190" rx="3"/><circle class="led or" cx="266" cy="51" r="4.5"/><text class="nm" x="278" y="57">gateway</text></g><g class="app"><rect x="262" y="68" width="101" height="36" rx="2"/><text class="tx" x="272" y="90">Caddy</text></g><g class="app"><rect x="262" y="112" width="101" height="36" rx="2"/><text class="tx" x="272" y="134">controller</text></g><g class="app"><rect x="262" y="156" width="101" height="50" rx="2"/><text class="tx" x="272" y="175">services</text><text class="mu" x="272" y="191">some</text></g><g class="box"><rect x="385" y="30" width="95" height="190" rx="3"/><circle class="led" cx="401" cy="51" r="4.5"/><text class="nm" x="413" y="57">worker</text></g><g class="app"><rect x="395" y="156" width="75" height="50" rx="2"/><text class="tx" x="405" y="175">services</text><text class="mu" x="405" y="191">more</text></g><g class="box gw"><rect x="490" y="30" width="105" height="190" rx="3"/><circle class="led or" cx="506" cy="51" r="4.5"/><text class="nm" x="518" y="57">gateway</text></g><g class="app"><rect x="500" y="68" width="85" height="36" rx="2"/><text class="tx" x="510" y="90">Caddy</text></g><g class="app"><rect x="500" y="112" width="85" height="36" rx="2"/><text class="tx" x="510" y="134">controller</text></g><g class="box"><rect x="605" y="30" width="105" height="90" rx="3"/><circle class="led" cx="621" cy="51" r="4.5"/><text class="nm" x="633" y="57">worker</text></g><g class="app"><rect x="615" y="68" width="85" height="40" rx="2"/><text class="tx" x="625" y="92">services</text></g><g class="box"><rect x="605" y="130" width="105" height="90" rx="3"/><circle class="led" cx="621" cy="151" r="4.5"/><text class="nm" x="633" y="157">worker</text></g><g class="app"><rect x="615" y="168" width="85" height="40" rx="2"/><text class="tx" x="625" y="192">services</text></g></svg><figcaption>How a cluster grows. Each step keeps the same git repository, domains and data; services move with a backup and restore.</figcaption></figure>

Each step keeps the same repository, the same domains and the same data. The examples walk through it:
[one server](https://slavus.github.io/spaas/examples/one-server/),
[adding a worker](https://slavus.github.io/spaas/examples/add-a-worker/) and
[a dedicated gateway](https://slavus.github.io/spaas/examples/dedicated-gateway/).

![The overview page with the cluster topology: Caddy on the gateway routing to services on two servers.](screen:topology)

## The node container (spaas-node)

Every server runs one compose project, `spaas-node`, with two containers from the same image
(`ghcr.io/slavus/spaas-node`, built from `images/node`):

- `spaas-node` runs supercronic over `/etc/spaas/backup/crontab` and executes the backup scripts
  `/etc/spaas/backup/<service>.sh` that the controller generates. The image contains `docker compose`, `restic`,
  `rsync`, `sqlite3`, `zstd`, `jq`, `bash`, GNU coreutils and findutils, `flock` and `ssh`. For an SFTP backup
  target the controller creates the node key `/etc/spaas/ssh/backup_ed25519` and the target's `known_hosts` when it
  installs backups; the private key never leaves the server.
- `spaas-metrics` is the metric collector (described below).

### Image and installation

When it adds a server (and when it installs backups) the controller pulls
`ghcr.io/slavus/spaas-node:<NODE_TAG>` (`SpaasImages.NODE_TAG`) (prefix `spaas.images.prefix`). If the pull fails, it sends the
build context `images/node` to the server and builds the image there under the same name. The image is pulled or
built only when the tag is missing on the server, so every change in `images/node` needs a new tag
(`SpaasImages.NODE_TAG`, `deploy/node/compose.yml`) and a new `SpaasImages.NODE_CONTEXT_SHA256` (checked by
`SpaasImagesTest`). Versions are pinned in `images/node/Dockerfile` (Alpine by its exact version tag, supercronic by
sha256 for `amd64` and `arm64`). Backup scripts also start a helper container from the same image (`sqlite3 .backup`) with
`--pull never`, so the image must exist locally on every server.

The controller writes `/etc/spaas/node/compose.yml` and `/etc/spaas/node/.env` (`SPAAS_BASE`, `SPAAS_NODE_IMAGE`,
collector intervals, `SPAAS_NODE` and `SPAAS_AGENT_URL` in agent mode, `SPAAS_CADDY_COMPOSE` on the gateway) and
starts the project. To install it by hand, from the root of the repository:

```sh
IMAGE=ghcr.io/slavus/spaas-node:<NODE_TAG>   # SpaasImages.NODE_TAG
docker build -t "$IMAGE" images/node   # only if the image cannot be pulled
BASE=/apps   # base path of services on the server (/services on older installations)
mkdir -p /etc/spaas/node /etc/spaas/backup /etc/spaas/restic /etc/spaas/agent /backups
cp deploy/node/compose.yml /etc/spaas/node/
printf 'SPAAS_BASE=%s\nSPAAS_NODE_IMAGE=%s\n' "$BASE" "$IMAGE" > /etc/spaas/node/.env
docker compose -f /etc/spaas/node/compose.yml --project-name spaas-node up -d
```

`SPAAS_BASE` is mounted at the same path inside and outside the container, so paths in the scripts' `docker
compose` commands (`--project-directory`, relative bind mounts) are valid on the host too. The default time zone is
UTC; set `TZ` in `.env` for another one (the crontab schedule is read in that zone). The crontab is watched
(`supercronic -inotify`), so a new schedule applies without a restart. An empty or missing crontab is fine.

A backup that stops containers writes them to `/backups/<service>/.stopped` before stopping them and deletes the
list after starting them again. If something the script cannot see interrupts it (SIGKILL, a server restart, a
recreated `spaas-node`), `spaas-node` starts the listed containers when it starts (logged in the service's
`backup.log`), or the next backup of the service does. The controller does not recreate `spaas-node` while a
backup is running.

### Why it runs as root

The container runs as `root` on purpose. Access to `/var/run/docker.sock` is equivalent to root on the host
anyway, so an unprivileged user would add no security, and the scripts must:

- manage service containers (`docker compose stop/start/exec`),
- read service data and write snapshots to `/backups` with any file owner (`rsync -a` keeps owner and mode, which
  needs root),
- read the secrets in `/etc/spaas/restic` (mode `0600`, owner root).

So do not attach the container to any network and do not mount anything else into it.

### Metric collector (spaas-metrics)

The second service of the project, `metrics` (container `spaas-metrics`, script `images/node/spaas-metrics`),
writes one text sample every 15 s (`SPAAS_METRICS_INTERVAL`, aligned to the hour) to
`/var/lib/spaas/metrics/<ts>.smp`: `/proc` (CPU, load, memory, network), `df`, `docker ps` and `docker stats`,
every 30 min `du` per service (`SPAAS_METRICS_DU_INTERVAL`, in the background), and on the gateway the summed Caddy
`/metrics` (`SPAAS_CADDY_COMPOSE`). Every 60 s the controller collects new samples with
`docker exec spaas-metrics spaas-metrics read <last ts>`, which also deletes the acknowledged ones.

- Read only: the host's `/` is mounted `ro,rslave` at `/host`, the container's root file system is read-only, and
  every capability except `DAC_READ_SEARCH` (for `du`) is dropped. It never starts, stops or changes a container.
- A recursively read-only `/host` (including submounts such as `/boot` or a separate `/var`) needs Docker 25+ on
  kernel 5.12+; on older versions submounts stay writable (the collector has docker.sock anyway and writes only to
  its own directory).
- No ports and no listeners; host networking is there only so that `/proc/net/dev` shows the host's interfaces.
  The Caddy admin API (`localhost:2019`) is read from inside, with `docker compose exec` into the `caddy`
  container, and only when `SPAAS_CADDY_COMPOSE` points to a compose file with the `spaas/caddy` image: the
  controller sets it only when spaas manages the gateway's Caddy, and the script checks it again before every read
  (a Caddy that spaas has not adopted is left alone). Changing the gateway, its directory or the Caddy adoption
  reinstalls `.env` on the old and the new gateway.
- Domains: the sites in Caddy's `conf/` (the Caddyfile and imported files); a wildcard `*.example.com` covers
  exactly one label, as in Caddy. Other domains are counted under `_other`, and more than 2000 domains in total give
  a sample without traffic. A flood of fake `Host` headers still grows Caddy's own `/metrics`; when it cannot be
  read within 10 s, the sample carries `@err caddy`.
- Limits: `mem_limit: 96m`, `cpus: 0.25`, `pids_limit: 64` (with `GOMAXPROCS=2`), commands under `nice -n 19` and
  `timeout 10`; `du` runs in the background with `ionice -c3`, within one file system, with a 600 s limit, and the
  time of the last run (`.du-at`) survives a restart. At most 6 h of samples and at most 64 MB are kept on disk
  (the oldest are deleted, as are samples more than 5 min in the future after a clock jump), also when the
  controller stops reading.
- SELinux: `label=disable` for this container only.
- If it cannot start (for example `/` is not a shared mount, so `rslave` fails), the controller removes only this
  container and does not retry until the compose file or `.env` changes; `spaas-node` and backups keep working, and
  server monitoring falls back to the older sources.

### Checking it

```sh
docker exec spaas-node sh -c 'restic version && docker compose version && sqlite3 --version'
docker inspect -f '{{.State.Health.Status}}' spaas-node      # healthy
docker inspect -f '{{.State.Health.Status}}' spaas-metrics   # healthy
docker exec spaas-metrics spaas-metrics read 0 | head -c 200
```

## Words used in these guides

| Word | Meaning |
|---|---|
| gateway | The server with Caddy and the controller, where traffic enters |
| worker | Any other server that runs services |
| node | Any server in the cluster, gateway or worker; the GUI lists them under Nodes |
| service | One compose project, one folder in git |
| route | A domain or port on the gateway that Caddy forwards to a service or to a server outside the cluster |
| job | A long operation (deploy, backup, move, upgrade) with steps and a log, listed under History |
