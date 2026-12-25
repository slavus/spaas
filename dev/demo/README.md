# Northwind demo cluster (dev/demo)

A real spaas cluster with invented data, for the site's screenshots (`site/`) and catalogue E2E tests. It never
uses `dev/stack` (spaas-dev) or real data. Prerequisites (Docker, Java 25, curl, jq and the WireGuard kernel module
on the host) are in the [Development guide](../../docs/guide/development.md#prerequisites).

- **gateway** (compose service `edge`; dind + sshd + WireGuard): Caddy (`tls internal`) and the controller. The
  controller is installed with `deploy/install/install.sh` from the JVM image
  (`controller/src/main/docker/Dockerfile.jvm`).
- **node-1** (worker): `web`, `api`, `postgres` and `docs` (stopped).
- **node-2** (worker): `garage` and `mail`.
- Domains are `*.northwind.example`. `api` has drifted (compose changed by hand on the server), and `postgres` has
  an upgrade available (registry tags from the seeder).
- Users: `demo` and `ana` (admins; ana has TOTP turned on, so the demo does not sign in as ana), `marko` (developer
  on `web` and `api`), `ops-bot` (reader). LDAP is off, and TOTP is off only in this demo.
- History (`DemoHistorySeeder`): 30 days of metrics (daily rhythm, weekends, an `api` peak 9 days ago), 30 daily
  `postgres` backups (one failed, one verified by a restore) and two sent notifications.

## Commands

```sh
dev/demo/up.sh            # WireGuard; prints DEMO_URL=http://127.0.0.1:18080 and the demo / password login
dev/demo/up.sh --swarm    # the same, then switches the network to Swarm
dev/demo/smoke.sh         # check (GUI, sign-in, 3 nodes, >= 6 services, metrics, backups)
dev/demo/down.sh          # removes everything labelled net.slavus.spaas.demo=1 (--keep-images: keeps images)
```

Passwords are in `dev/demo/seed/credentials.txt`. The file is generated and never committed.

## Hygiene

- Containers, the network, volumes and images carry the label `net.slavus.spaas.demo=1`. `down.sh` removes only by
  that label and by the compose project `spaas-demo`. It never runs `prune`.
- Only `127.0.0.1:18080` (GUI) and `127.0.0.1:18443` (Caddy) are opened on the host. Change the ports with
  `SPAAS_DEMO_GUI_PORT` and `SPAAS_DEMO_HTTPS_PORT`.
- Base images pulled by the build (for example `caddy:2.11.9`, the bases of `Dockerfile.jvm`) and the Docker build
  cache stay on the host without the label, and `down.sh` does not remove them. This is on purpose: do not clean
  them with `docker image prune` or `docker builder prune`, which would also remove other projects' images and
  cache (spaas-dev and others).
- The demo network is fixed at `10.251.80.0/24`. If it overlaps an existing Docker network, `compose up` fails;
  check with `docker network inspect $(docker network ls -q) -f '{{.Name}} {{range .IPAM.Config}}{{.Subnet}}{{end}}'`.
- Service images (nginx, postgres, garage and so on) are pulled by Docker inside the nodes and go away with the
  nodes' volumes.

## How it works

1. Builds the controller, `spaas-node` and `spaas-caddy` under the prefix `spaas-demo.local/slavus` and starts
   `compose.yml`.
2. Runs `install.sh` on the gateway: a bare repository on the gateway and `--public-address 10.251.80.10`.
3. `DemoCluster` (test code) adds nodes, services and users through the real API. It sets up WireGuard like
   `NetworkAgentE2EIT`, because the controller cannot prepare an existing node inside dind.
4. The controller is stopped. `DemoHistorySeeder` writes the history into copies of `metrics.db` and `spaas.db`, and
   the databases are put back. Backup manifests go to `/backups/postgres` on node-1. The seeder refuses any state
   whose `cluster.yml` does not have `baseDomain: northwind.example`.
