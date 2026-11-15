# Where to run it

spaas needs ordinary Linux servers with root SSH access. It does not depend on a cloud provider's API, so the servers
can come from any provider, from different providers at once, or be your own hardware.

## What a server needs

- A supported operating system: Ubuntu 22.04 or 24.04, Debian 12, Rocky Linux 9 or AlmaLinux 9.
- Root SSH access by key (the gateway) or by key or one-time password (workers, see [Nodes](nodes.md)).
- Gateway: a public IPv4 address with ports 80/tcp and 443/tcp (and 443/udp for HTTP/3) reachable from the
  internet, plus 51820/udp for the WireGuard tunnels of the workers.
- Workers: a way to reach the gateway on 51820/udp. A worker does not need a public address for its services,
  because Caddy reaches them through WireGuard. The controller does need SSH access to it.

## Sizes

Sizes depend on what you run. As a starting point:

| Setup | Server | Size |
|---|---|---|
| One server | gateway with services | 2 vCPU, 4 GB RAM, 40 GB disk or more, depending on the services |
| Dedicated gateway | gateway | 2 vCPU, 4 GB RAM, 40 GB disk |
| Worker | worker | sized for its services; 2 vCPU and 4 GB RAM is a comfortable minimum |

Every service has CPU and memory limits in its `compose.yml`, and the New service wizard shows how much RAM is free on
each server, so you can see when a server is full. Leave room on the disk for local backup snapshots: they are kept in
`/backups` on the same server before they go offsite.

## Providers we use

If you have no preference, these two providers work well with spaas. Both offer small VPS with the operating systems
above, public IPv4 addresses and open UDP:

- [Hetzner](https://www.hetzner.com/cloud): cloud servers in Germany, Finland, the USA and Singapore. Hetzner is also
  one of the DNS providers spaas supports for wildcard certificates, and its Storage Box works as an SFTP backup target.
- [netcup](https://www.netcup.com/en/server/vps): VPS in Germany, Austria and other locations.

Mixing them is fine, for example the gateway at one provider and workers at another: WireGuard connects them over the
internet.

## Your own hardware

A server at home or in the office works as a worker as long as it can reach the gateway over WireGuard. The tunnel is
started from the worker's side and kept open with keepalives, so WireGuard needs no inbound port on the worker. The
controller still connects to the worker's SSH port at the address you enter when you add it. As a gateway, a server
at home needs a public address and the ports above, which usually means port forwarding on the router.

Any other VPS provider works the same way. Check that it offers one of the supported operating systems and does not
block UDP.
