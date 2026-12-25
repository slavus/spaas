# Network

Every node is connected to the gateway over **WireGuard** (`wg0`, default subnet `10.10.0.0/24`, port 51820/udp). The
topology is a star: each node has one peer, the gateway. A cluster can additionally use a **Docker Swarm overlay** for
traffic between Caddy and services. Swarm is only a network: services stay plain `docker compose` projects.

The mode is `network` in `cluster.yml` (`wireguard` or `swarm`) and is switched in Settings → Cluster → Network.

## WireGuard (default)

- On the gateway, Caddy reaches local services by container name over the Docker network `spaas-network`.
- On workers the exposed container publishes `<wg IP>:<hostPort>:<port>`. spaas assigns host ports from
  `hostPortStart` (default 18000) and writes them to `app.yml`. Caddy's upstream is `<wg IP>:<hostPort>`.
- L4 (TCP/UDP) routes always go over wg0.
- The private WireGuard key is generated on the node (`/etc/wireguard/wg0.key`) and never leaves it. Git holds the
  public key (`wireguard/peers/<node>.pub`) and the wg IP (`nodes/<node>.yml`).
- Workers connect to the gateway at its *public address* (`publicAddress` in the gateway's node file, port
  51820/udp), not at `address` (which on a gateway installed with `install.sh` is `host.docker.internal`, valid only
  inside the controller container). `install.sh` detects it (`--public-address` overrides it) and the setup wizard
  lets you change it; to change it later, edit `publicAddress` in that file (`nodes/gateway.yml` on new installs,
  `nodes/edge.yml` on older ones) and set up WireGuard on the nodes again.

## Swarm overlay

On the gateway spaas runs `docker swarm init` with the wg IP as advertise, listen and data-path address and
`--default-addr-pool` from `swarm.addrPool`. Workers join the swarm as swarm workers, again on their wg IPs. spaas creates the
attachable overlay network `swarm.overlay` (default `spaas-overlay`, subnet `10.249.0.0/24`, MTU 1370 = wg0 1420 −
VXLAN 50). Settings live in `cluster.yml: swarm` (see [Repository format](repo-format.md#clusteryml)).

In Swarm mode:

- the exposed container of a service with a domain on a worker joins `spaas-overlay`, and Caddy (also on the
  overlay) reaches it as `<service>-<container>-1:<port>`;
- the publish on `<wg IP>:<hostPort>` *stays*, so switching back to WireGuard works at any time;
- only that container may be on the overlay (`OVERLAY_NOT_ALLOWED`); a service with a domain on a node that is not a
  swarm member is refused (`NODE_NOT_IN_SWARM`);
- services being converted (adoption) keep the WireGuard form;
- adding a node in Swarm mode ends with a "Swarm" phase that joins it; removing a node runs `swarm leave` on it and
  `docker node rm --force` on the gateway.

### Ports

| Port | Purpose | Where it listens |
|---|---|---|
| 51820/udp | WireGuard | all interfaces (allowed by the firewall) |
| 2377/tcp | Swarm management | wg IP only (`--listen-addr`) |
| 7946/tcp+udp | Swarm gossip | wg IP only |
| 4789/udp | VXLAN data | *all interfaces* (Docker's choice) |

Traffic between nodes goes through wg0, so it is encrypted by WireGuard (`--opt encrypted` is not used). No swarm port
is opened in the firewall; with policy `deny` everything arriving on wg0 is accepted and 4789/udp from public
interfaces is dropped.

The swarm's addresses are wg IPs, so wg0 must be up before Docker restores the swarm after a reboot
(`wg-quick@wg0` is enabled at boot).

### Things to know

- *spaas uses the swarm only as a network.* Reverting to WireGuard runs `swarm leave` on workers and
  `swarm leave --force` on the gateway, which also *removes any swarm services or stacks an admin created* in spaas's
  swarm.
- *The overlay is one DNS namespace for the whole cluster.* The compose key of an exposed container is a DNS alias on
  the overlay, so an exposed container `api` of service B can answer `api` lookups of service A, across all nodes and
  teams. Only reserved names are protected.
- During the join the token is briefly visible in the argument list of the `docker` process on the node
  (`/proc/<pid>/cmdline`). It is never in git, logs, job messages or the audit log, and the worker token is rotated
  after the switch.
- If that rotation fails, attention `network-switch-token` appears. It is kept only in memory and disappears when the
  controller restarts: rotate the token by hand on the gateway with `docker swarm join-token --rotate worker`.
  If the controller restarted after a switch to Swarm (upgrade, new git remote), the attention is gone even though
  the token may still be unrotated: look for "worker join token nije rotiran" in the switch job, or simply run the
  rotation once more. Rotating is harmless; joined workers keep working.
- A node that is already in a foreign swarm is refused (`SWARM_FOREIGN`); spaas never leaves a swarm it did not create.

## Switching

![The network settings with Swarm overlay selected as the network between nodes.](screen:network-swarm)

Settings → Cluster → Network → choose the other mode. spaas first runs a *preflight* (read only). Blockers:

| Code | Meaning |
|---|---|
| `MIGRATION_ACTIVE` | Another switch is in progress (does not block resume or revert) |
| `SERVICE_BUSY`, `MOVE_IN_PROGRESS`, `CONVERSION_IN_PROGRESS` | A service or node operation is running |
| `SUBNET_OVERLAP` | `swarm.addrPool` or `swarm.overlaySubnet` overlaps the wg subnet, a Docker network or a route on a node |
| `NO_WG_IP`, `NODE_UNREACHABLE` | A node has no wg IP or cannot be reached (towards Swarm) |
| `DOCKER_TOO_OLD` | Docker older than 24 |
| `SWARM_FOREIGN` | A node is in another swarm |
| `CADDY_NOT_TAKEN_OVER` | The gateway still runs a Caddy that spaas has not taken over |

Risks that you must accept one by one:

| Code | Meaning |
|---|---|
| `FIREWALL_DEFERRED` | The node's firewall is not applied yet (adopted server); 4789/udp may be open to the internet |
| `FIREWALL_OPEN` | The node's firewall policy is not `deny`; same risk |
| `NODE_UNREACHABLE` | Towards WireGuard only (revert from a half-done switch, or back from a finished Swarm switch): the unreachable node is skipped |

You confirm by typing the cluster name. Then:

1. One commit rewrites `cluster.yml` (`network`, `networkMigration`), the compose files of affected services and the
   Caddyfile. During the switch Caddy has two upstreams per service (`lb_policy first`): overlay first, wg as fallback,
   so services stay reachable.
2. Towards Swarm: the gateway initialises the swarm (or reuses its own), the overlay is created and Caddy is attached
   with `docker network connect` (no restart). Then node by node: join, restart the services whose containers are not
   yet on the overlay, wait for health, check that Caddy reaches them over the overlay and that HTTPS works, commit
   `mreža: <node> prebačen`. Stopped services only get the new compose.
3. Towards WireGuard: Caddyfile with wg upstreams first; then per node `up -d` and `swarm leave`; finally on the gateway
   Caddy leaves the overlay, the overlay is removed and the gateway leaves the swarm.
4. A final commit removes `networkMigration`.

If a step fails, the job stops, the commit `mreža: prijelaz stao na <node>` records `failedNode` and `error`, and a
banner offers **Resume** and **Revert to …**. Both go through the same preflight and confirmation. Revert is possible
from any intermediate state, because the wg publish never disappears. A switch never continues by itself after a
controller restart: attention `network-switch-interrupted` asks you to resume or revert.

Going back to WireGuard works at any time, also after a finished switch to Swarm while a worker is down. A node
skipped as unreachable during a revert keeps its swarm membership, the overlay compose and its containers.
Clean it up by hand when it is back: `docker swarm leave --force` on the node, then apply its services again.

## L4 routes (TCP/UDP)

L4 routes (external ones on the Routes page and `l4:` in a service's `app.yml`) are served by Caddy's `layer4` block in
the generated part of the Caddyfile. Their ports are published in Caddy's `compose.yml` between the lines
`# spaas-l4: početak` and `# spaas-l4: kraj`; the controller writes only that block. Changing the **set** of L4 ports
recreates the Caddy container, so HTTP is briefly unavailable; if Caddy is not healthy within 60 seconds, the previous
compose and Caddyfile are restored. Reserved ports: 22, the gateway's SSH port, 80, 443, 2019 and 51820.

## Firewall

The firewall comes from the node profiles (see [Profiles](profiles.md)) and the node's `firewallPolicy`:

- `deny` (nodes prepared by spaas): incoming traffic is dropped except allowed ports (SSH port of the node, 51820/udp,
  profile ports, `firewallAllow`). Everything from `wg0`, loopback and Docker bridges is accepted. Published container
  ports are reachable only from those interfaces or when allowed. On Debian/Ubuntu this is the nftables table
  `inet spaas`, on the RHEL family a firewalld zone.
- `allow`: nothing is dropped.
- `deferred` (adopted servers until the firewall review): spaas does not touch the firewall.

On the gateway, ports of L4 routes are added to the firewall in the same commit as the Caddyfile. With `deferred` the
firewall is not changed and the GUI says so.

Until the gateway firewall is `deny`, the agent port (7080) and, in Swarm mode, 4789/udp may be reachable from the
internet. spaas warns about this (`AGENT_PORT_PUBLIC`, `FIREWALL_DEFERRED`, `FIREWALL_OPEN`).
