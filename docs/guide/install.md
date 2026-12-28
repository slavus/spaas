# Installing spaas

spaas runs on the gateway: the server that receives HTTP(S) traffic. The gateway runs two Docker Compose
projects:

- the controller in `/apps/spaas`;
- Caddy in `<base path>/caddy` (default `/apps/caddy`).

Both sit next to the services under `/apps`. The service names `spaas` and `caddy` are therefore reserved, and
discovery never offers the controller's own project for adoption.

Installations made before this layout keep the controller in `/opt/spaas`, the services in `/services` and the Docker
network `edge`. Nothing is moved: running `install.sh` again on such a server only prints the state, and a
`cluster.yml` without `gatewayNetwork` keeps using `edge`. Such an install has no `SPAAS_NETWORK` and
`SPAAS_SELF_COMPOSE_DIR` in `/opt/spaas/.env`, so the controller stays on `edge` and self-upgrade keeps using
`/opt/spaas`; new installs write `SPAAS_NETWORK=spaas-network` and `SPAAS_SELF_COMPOSE_DIR=/apps/spaas`.

`GET /api/status` reports the gateway as `gatewayNode` (the older field `edgeNode` holds the same name), together
with the cluster's `basePath` and `gatewayNetwork`.

Workers need only a supported operating system (the same list as the gateway) and sshd that lets root in, with a key
or a one-time password. The controller installs Docker and everything else over SSH (Nodes → Add node, see
[Nodes](nodes.md)).

Supported gateway operating systems: Ubuntu 22.04 and 24.04, Debian 12, Rocky Linux 9 and AlmaLinux 9.

## One-command install

As root on the gateway:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

`install.sh` is a POSIX shell script attached to every GitHub release (next to `SHA256SUMS`). The released copy
installs exactly the controller version of that release.

The script first checks the server and changes nothing if a check fails:

- root, the operating system, and `curl` or `wget`;
- the GUI port (8080, or `--gui-port`) and the agent port (7080, or `--agent-port`) are free;
- `sshd -T` allows key login for root (`PermitRootLogin` `yes`, `prohibit-password` or `without-password`, and
  `PubkeyAuthentication` not `no`). The controller manages its own host over SSH;
- the SSH host keys of this server exist (from `sshd -T`, otherwise `/etc/ssh/ssh_host_*_key.pub`). Their fingerprints
  go to the controller, which accepts no other key for the gateway (no trust on first use).

The script prints a summary and asks for confirmation. Then it:

1. installs Docker from Docker's own repository, but only if Docker is missing. An existing Docker is never upgraded;
2. pulls the images (or loads `--images-archive`) and creates the Docker network `spaas-network`;
3. writes `/apps/spaas/compose.yml` and `/apps/spaas/.env` (mode 0600);
4. adds the controller's public SSH key to `/root/.ssh/authorized_keys` (comment `spaas-controller`);
5. prepares spaas Caddy in `<base path>/caddy`, but only when that directory does not exist and ports 80/tcp,
   443/tcp and 443/udp are free. Otherwise nothing under the base path is touched (see
   [Existing server](#existing-server));
6. starts the controller in *setup mode* and waits until it is ready.

Running the script again on an installed server (`/apps/spaas/compose.yml` exists) changes nothing. It only prints the
state and, while setup is not finished, the tunnel command and the setup link again.

The agent port is published on all interfaces (Docker), but nodes in agent mode only send over WireGuard. The script
therefore accepts new connections to that port only from `wg0` (and locally and from containers), before the controller
starts:

- with `nft`: the table `inet spaas_agent` in the forward hook (`/etc/spaas/agent-firewall.nft`), loaded at boot by
  `spaas-agent-firewall.service`. It sits next to ufw, firewalld and Docker's own rules and changes nothing else.
  ufw and firewalld input rules alone would not help: Docker's DNAT for published ports bypasses the input chain;
- without `nft`, with `iptables`: one rule in Docker's `DOCKER-USER` chain. It does not survive a reboot; persist it
  with your distribution's tool (`iptables-save`, `netfilter-persistent`);
- with neither: the script prints a warning. Restrict the port with your own firewall or set `SPAAS_AGENT_BIND` in
  `/apps/spaas/.env` (see [Agent mode](agent.md)).

To remove the rule: `systemctl disable --now spaas-agent-firewall.service && nft delete table inet spaas_agent`. The rule
stays when spaas later applies its own firewall to the gateway (see [Network](network.md#firewall)); both allow the port
from `wg0`.

### Options

| Option | Meaning |
|---|---|
| `--yes` (`-y`) | Do not ask for confirmation. Required without a terminal (cloud-init): `curl -fsSL …/install.sh \| sh -s -- --yes` |
| `--base-path <dir>` | Base path for services on the gateway (default `/apps`). Absolute, without `..` |
| `--controller-image <ref>` | Controller image (default: the release's `ghcr.io/slavus/spaas-controller:<version>`). A fork or mirror uses its own; the registry prefix for `spaas-node` and `spaas-caddy` follows it |
| `--images-archive <tar>` | Load images from a `docker save` archive instead of pulling (server without registry access) |
| `--images-archive-sha256 <hex>` | Checksum of the archive. Without it the script looks for `SHA256SUMS` next to the archive; with neither it refuses |
| `--agent-port <port>` | Host port of the agent listener when 7080 is taken (written as `SPAAS_AGENT_PORT`) |
| `--gui-port <port>` | Host port of the GUI and setup wizard on `127.0.0.1` when 8080 is taken (written as `SPAAS_GUI_PORT`) |
| `--base-domain <domain>` | Run `spaas init` right away instead of setup mode (needs the options below) |
| `--acme-email <e-mail>` | ACME (Let's Encrypt) account e-mail |
| `--dns-provider <id>` | `hetzner`, `cloudflare` or `route53`; credentials come from the environment (below) |
| `--tls internal` | Certificates from Caddy's internal CA (testing without DNS); replaces `--dns-provider` |
| `--repo <url>` | SSH URL of an empty git repository for the cluster (`git@host:path` or `ssh://…`) |
| `--repo-host-key "<type> <base64>"` | The git server's SSH host key, confirmed by you (required with `--repo`) |
| `--public-address <IPv4 or host>` | Address where workers reach this server (WireGuard endpoint, DNS records); written as `publicAddress` of the gateway. Default: the source address of the default route (`ip route get`). Pass it behind NAT. Without a detectable address, `--yes` and the `init` flags refuse to install; the setup wizard asks for it |

With `--base-domain … --repo …` the DNS credentials are read from the environment: `DNS_API_TOKEN` for `hetzner`
and `cloudflare`, `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and `AWS_REGION` for `route53`. They are written only
to `<base path>/caddy/.env` (0600). A random admin password is printed once and stored in `/apps/spaas/.env` as
`SPAAS_ADMIN_PASSWORD`. Change it after the first login and remove the line.

### Exit codes

| Code | Meaning |
|---|---|
| `0` | Installed, or already installed (nothing changed) |
| `1` | Cancelled, no terminal without `--yes`, or a step failed (the message says which) |
| `2` | Invalid option, unsupported OS, missing tool, bad archive checksum, missing `--repo-host-key` |
| `3` | `spaas init` could not access the repository: add the printed key as a deploy key and run the same command again |
| `4` | sshd does not allow key login for root, or no SSH host keys were found |
| `5` | A port is in use, or the repository already contains a cluster this installation did not create |
| `7` | `spaas init` refused an unconfirmed host key |

### Verifying host keys

spaas never accepts an SSH host key on first use. Before you pass a key or confirm a fingerprint, compare it with a
source you trust:

```sh
# the git server's key; compare the fingerprint with the one your git hosting publishes
ssh-keyscan -t ed25519 git.example.com | tee /tmp/git.key | ssh-keygen -lf -
# fingerprints of this server's own host keys
for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf "$f"; done
```

Pass the git key line (`ssh-ed25519 AAAA…`) to `--repo-host-key`, for example
`--repo-host-key "$(awk '{print $2" "$3}' /tmp/git.key)"`.

## Setup mode and the SSH tunnel

Without the init options the controller starts in setup mode. The wizard is published *only* on
`127.0.0.1:<GUI port>` of the gateway and needs the one-time token printed by `install.sh`:

```sh
# on your computer
ssh -L 8080:127.0.0.1:8080 root@<server>
# then open the printed link
http://localhost:8080/setup#<token>
```

With `--gui-port 9090` the tunnel is `ssh -L 8080:127.0.0.1:9090 root@<server>`. The token is in the URL fragment,
so it never reaches a proxy or a server log. It stays valid until the setup is finished. Requests that arrive through
a proxy, or from an address other than localhost or the container's Docker gateway (that is, not through the port
published on `127.0.0.1`), get 404. Five wrong tokens per minute from one address block further attempts from it for a
while.

![The first step of the setup wizard, asking for the base domain and the email for Let's Encrypt.](screen:setup-wizard)

The wizard asks for:

1. base domain and TLS (DNS provider or internal CA);
2. DNS provider credentials;
3. the git repository: copy the controller's deploy key to the repository (write access), fetch the server's host
   key fingerprint, confirm it, then check access;
4. the password of the local `admin` account (twice) and the default language;
5. a summary.

**Set up** runs the same initialisation as `spaas init`. Nothing is written to the repository before every check
passes. Then the controller starts spaas Caddy (only when `<base path>/caddy` holds a spaas Caddy that is not
running), removes the setup token from `/apps/spaas/.env` and restarts in normal mode. The wizard waits for the restart
and opens the login page. Local accounts set up TOTP at the first login.

The GUI is then at `https://spaas.<base domain>`. The tunnel keeps working as a fallback.

## Files on the gateway

| Path | Content |
|---|---|
| `/apps/spaas/compose.yml` | Controller compose. *Maintained by spaas*: install and self-upgrade overwrite it |
| `/apps/spaas/compose.override.yml` | Your own changes to the controller compose (used by install and self-upgrade) |
| `/apps/spaas/.env` | Settings (0600): `SPAAS_CONTROLLER_IMAGE`, `SPAAS_IMAGES_PREFIX`, `SPAAS_NETWORK`, `SPAAS_SELF_COMPOSE_DIR`, `SPAAS_GUI_PORT`, `SPAAS_AGENT_PORT`, `SPAAS_AGENT_BIND`; during setup `SPAAS_SETUP_*`; without the wizard `SPAAS_REPO_URL`, `SPAAS_ADMIN_PASSWORD` |
| `/apps/spaas/_data/state/` | `spaas.db`, `metrics.db`, `repo-url`, the git working copy, self-upgrade backups (`upgrade/<id>/`) |
| `/apps/spaas/_data/keys/` | `id_ed25519` (controller SSH key), `age.key` (cluster key), `known_hosts`; owner 1001, 0700 |
| `<base path>/caddy/` (`<base path>/spaas-caddy/` when a takeover found `caddy` in use) | spaas Caddy: `compose.yml`, `.env` (DNS credentials, 0600), `conf/Caddyfile` |

The controller runs as user 1001. Its container is `spaas-controller-1` on the `spaas-network` network; Caddy proxies
`spaas.<base domain>` to it.

## Existing server

A server that already runs services (for example `/apps/<name>/compose.yml` with data in `/apps/<name>/_data`) and its
own Caddy (for example `/apps/caddy`) can be taken over step by step. spaas first only reads; the old Caddy keeps
serving until you take it over in the GUI. The takeover itself stops the old Caddy before it starts spaas Caddy, so all
sites are unavailable for a short time.

1. Install with the base path of the existing services. `/apps` is the default; for services elsewhere pass it, for
   example `--base-path /srv`:

   ```sh
   curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
   ```

   Because `/apps/caddy` exists or ports 80/443 are taken, the script prepares no Caddy and touches nothing else under
   `/apps`. The controller goes to `/apps/spaas` (with another base path it is still `/apps/spaas`), so a project of
   your own must not be called `spaas`.
2. Finish the wizard through the SSH tunnel. It reports Caddy as `skipped`.
3. Until Caddy is taken over, the old Caddy does not know `spaas.<base domain>`: keep using the tunnel
   (`http://localhost:8080`).
4. To keep your Caddy with its own image and Caddyfile, choose Nodes → gateway → discovery → **Keep my Caddy** and
   follow [Keep your own Caddy](caddy.md#keep-your-own-caddy) instead of this step. Otherwise choose **Take over
   Caddy** in the same place. The old Caddyfile becomes the manual part of the spaas
   Caddyfile. spaas Caddy goes to `/apps/spaas-caddy` (because `/apps/caddy` is taken) and gets all published ports
   and other mounts of the old Caddy. `{env.X}` variables of the old Caddyfile are copied from the old container's
   environment to `/apps/spaas-caddy/.env`. A Caddyfile with a literal secret (for example `dns cloudflare <token>`)
   is refused: replace it with `{env.NAME}` and put the value into the old Caddy's environment or
   `/apps/spaas-caddy/.env`. The old Caddy is stopped with restart disabled; on failure it is started again.
   spaas Caddy runs the `spaas-caddy` image, not yours: see
   [Existing Caddy and custom images](caddy.md#existing-caddy-and-custom-images).
5. After either choice the GUI is at `https://spaas.<base domain>`.
6. Services: discovery → **Adopt** (the default service name is the project name), then **Convert**. A project in
   `/apps/<name>` converted as `<name>` stays in place: data in `/apps/<name>/_data` and container names stay, so an
   old manual route keeps working. Reverting restores the directory from a safety copy.

Until spaas has reviewed the firewall of an adopted server, its firewall policy is `deferred`: spaas does not touch
the firewall. See [Network](network.md#firewall).

The node's base path can be changed later (`PATCH /api/nodes/<node>` with `{"basePath": "/apps"}`) only while the node
has no managed services or services being converted and Caddy is not taken over.

## Manual install without the script

Use this when you cannot run `install.sh`. It needs Docker with the compose plugin and sshd that allows key login
for root (`PermitRootLogin prohibit-password`) from the Docker network.

### 1. Images

Pull `ghcr.io/slavus/spaas-controller:<version>`, `ghcr.io/slavus/spaas-node:<NODE_TAG>` and
`ghcr.io/slavus/spaas-caddy:<CADDY_TAG>`, or build them yourself (see [Images and releases](release.md)). The node and
Caddy tags belong to the controller version; read them from the compose files inside the controller image:

```sh
docker run --rm --entrypoint cat ghcr.io/slavus/spaas-controller:<version> /work/deploy/node/compose.yml | grep -m1 image:
docker run --rm --entrypoint cat ghcr.io/slavus/spaas-controller:<version> /work/deploy/gateway/caddy/compose.yml | grep -m1 image:
```

### 2. Directories and network

From a checkout of this repository:

```sh
docker network create spaas-network
mkdir -p /apps/spaas
cp -r deploy/gateway/caddy /apps/
cp deploy/gateway/spaas/compose.yml /apps/spaas/
mkdir -p /apps/spaas/_data/state /apps/spaas/_data/keys /apps/caddy/conf
chown -R 1001 /apps/spaas/_data
chmod 700 /apps/spaas/_data/keys
```

On an [existing server](#existing-server) skip everything about `/apps/caddy`.

`/apps/spaas/.env` (mode 0600):

```
SPAAS_CONTROLLER_IMAGE=ghcr.io/slavus/spaas-controller:<version>
SPAAS_IMAGES_PREFIX=ghcr.io/slavus
SPAAS_NETWORK=spaas-network
SPAAS_SELF_COMPOSE_DIR=/apps/spaas
SPAAS_REPO_URL=git@git.example.com:infra/cluster.git
SPAAS_ADMIN_PASSWORD=<password of the local admin>
```

`SPAAS_IMAGES_PREFIX` is the registry of `spaas-node` and `spaas-caddy`; a fork sets its own `ghcr.io/<owner>`.
`SPAAS_NETWORK` is the Docker network created above and `SPAAS_SELF_COMPOSE_DIR` the directory that self-upgrade works
in; without them the controller falls back to the older network `edge` and `/opt/spaas`.

`/apps/caddy/.env` (mode 0600), for example for Hetzner DNS:

```
DNS_API_TOKEN=<token>
```

### 3. Initialise the cluster

The git repository must exist and be empty. Get and verify the host keys as in
[Verifying host keys](#verifying-host-keys), then in `/apps/spaas`:

```sh
docker compose run --rm controller init \
  --base-domain apps.example.com \
  --acme-email admin@example.com \
  --dns-provider hetzner \
  --repo git@git.example.com:infra/cluster.git \
  --repo-host-key "$(awk '{print $2" "$3}' /tmp/git.key)" \
  --public-address <public IPv4 or host name of the gateway> \
  --edge-host-keys "$(for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf "$f" | awk '{print $2}'; done | paste -sd,)"
```

`spaas init` options:

| Option | Meaning |
|---|---|
| `--base-domain`, `--acme-email`, `--repo` | Required |
| `--dns-provider <id>` | Required unless `--tls internal` |
| `--tls internal` | Caddy's internal CA |
| `--repo-host-key "<type> <base64>"` | Confirmed git server key (SSH repositories) |
| `--edge-host-keys "SHA256:…,SHA256:…"` | Fingerprints the gateway's host key must match |
| `--edge-address <host>` | Where the controller reaches the gateway over SSH (default `host.docker.internal`, the container's host) |
| `--public-address <host>` | Public address of the gateway (`publicAddress` in `nodes/gateway.yml`): the WireGuard endpoint of workers. Without it `--edge-address` is used. Required when the gateway address is `host.docker.internal` (the default): `init` exits with 2 otherwise |
| `--edge-port <port>` | SSH port of the gateway (default `22`) |
| `--base-path <dir>` | Base path for services on the gateway (default `/apps`) |
| `--write-caddyfile <file>` | Also write the initial Caddyfile to this path inside the container |

`init` creates `_data/keys/id_ed25519` and `_data/keys/age.key` (both 0600; an existing SSH key is reused), stores the
confirmed git key in `_data/keys/known_hosts`, writes `cluster.yml`, `nodes/gateway.yml`, `cluster/recipients.txt` and
the initial `caddy/Caddyfile`, commits (`spaas: init klastera`) and pushes, then prints the controller's public key.
Add that key to `/root/.ssh/authorized_keys` on the gateway (and every other node) and to the repository as a deploy key
with write access. On the first run the deploy key is not there yet, so `init` exits with 3: add it and run the same
command again.

| Exit | Meaning |
|---|---|
| `0` | Done |
| `2` | Wrong or missing option (for example `--public-address` with the default gateway address); nothing changed |
| `3` | The repository could not be cloned or pushed (usually the deploy key) |
| `5` | The repository already has a `cluster.yml`; nothing changed |
| `6` | The repository has the cluster that this controller pushed earlier (interrupted install); `install.sh` continues |
| `7` | `--repo-host-key` (SSH repository) or `--edge-host-keys` is missing; the offered fingerprint is printed, nothing changed |

### 4. Start

Copy the initial Caddyfile from the repository (`caddy/Caddyfile`) to `/apps/caddy/conf/Caddyfile`; afterwards the
controller maintains it. Then:

```sh
cd /apps/caddy && docker compose up -d
cd /apps/spaas && docker compose up -d
```

The GUI is at `https://spaas.<base domain>`.

## Cluster settings

![Cluster settings with the base domain, ACME email and default language, and the git remote, container runtime and network.](screen:cluster-settings)

Settings → Cluster (permission `cluster.settings`) changes what `init` or the wizard set:

- **General**: base domain, ACME e-mail and default language, in one commit to `cluster.yml` (and the Caddyfile),
  then Caddy is applied. Changing the base domain warns about services still on the old domain and moves the GUI to
  `spaas.<new domain>`.
- **DNS**: provider `hetzner` or `cloudflare` (`DNS_API_TOKEN`) or `route53` (`AWS_ACCESS_KEY_ID`,
  `AWS_SECRET_ACCESS_KEY`, `AWS_REGION`). Values are written only to Caddy's `.env` on the gateway (0600) and are never
  shown again (the GUI shows only whether they are set). Caddy validates the configuration with the new environment
  and is recreated; if it does not become healthy, the old `.env` is restored and the provider change is reverted in
  git.
- **Git**: shows the remote, HEAD and the last sync. **Change remote** takes an SSH URL (HTTPS is refused): fetch the
  host key fingerprint, confirm it, add the deploy key, check. The new remote must be empty or contain the current
  commit (a remote that is behind is fast-forwarded). Then the controller pushes, stores the URL in
  `/apps/spaas/_data/state/repo-url` and restarts; until the restart every change gets 409 `RESTART_PENDING`. It is
  refused while jobs run (`JOBS_RUNNING`). The probe only reaches the current remote's host, hosts listed in
  `git.probeAllow` in `cluster.yml`, or public hosts on ports 22, 443 or 2222.
- **Runtime**: Docker (versions per node). Podman and k3s are not supported.
- **Network**: see [Network](network.md).
- **spaas version**: see [Upgrade](upgrade.md).

## Notes

- The Caddy admin API listens only on `localhost:2019` inside the container; port 2019 is never published.
- LDAP is always an external directory: configure the connection in Settings → LDAP. spaas does not ship a directory
  server.
- spaas sends no telemetry.
