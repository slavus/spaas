<!-- @formatter:off -->
<!-- noinspection -->
<!-- Prevents auto format, for JetBrains IDE File > Settings > Editor > Code Style (Formatter Tab) > Turn formatter on/off with markers in code comments  -->

<!-- This file is automatically generate by logchange tool 🌳 🪓 => 🪵 -->
<!-- Visit https://github.com/logchange/logchange and leave a star 🌟 -->
<!-- !!! ⚠️ DO NOT MODIFY THIS FILE, YOUR CHANGES WILL BE LOST ⚠️ !!! -->


[0.1.0] - 2026-12-28
--------------------

### Added (14 changes)

- Controller (Java 25, Quarkus) that keeps the desired state of the cluster in a git repository and applies every commit, from the GUI or pushed from outside, to the servers over SSH with pinned host keys. 
- One-command installer `install.sh` with a setup wizard over an SSH tunnel, installation on existing servers and a manual install path; self-upgrade of the controller with rollback. 
- Gateway with Caddy: HTTPS for every service, custom domains with DNS warnings, wildcard and DNS-01 certificates, external routes, L4 ports, and adoption of an existing Caddy configuration. 
- Worker servers prepared from YAML node profiles (Docker, firewall, hardened sshd, fail2ban), WireGuard between the servers, an optional Docker Swarm overlay, drift detection and OS updates. 
- Services from templates or your own compose file: settings (domain, exposed container, limits), encrypted `.env` files (age), upgrades with a return to the previous state from History, moves between servers, placement (cordon) and adoption of existing compose projects. 
- Template catalogue in `catalog/` with open source apps, pinned image tags, checksums and end-to-end tested `stable` entries. 
- Backups with restic to S3, SFTP or rest-server targets, run on each server by the `spaas-node` container, with restore, verification by restore and notifications. 
- Backup of the controller itself: the database (local users, TOTP, audit log) and `keys/` go every day, and five minutes after a change to local users or keys, with restic to `<target>/spaas-controller`; restore with a recovery key is described in `docs/guide/manual-operation.md`. Needs attention when it fails, after 48 hours without success, and a banner on the overview while the cluster has no recovery key. 
- Metrics from the `spaas-metrics` collector (CPU, memory, disk, network, containers, Caddy traffic per domain), read over SSH or pushed in agent mode; service logs in the GUI. 
- Users, roles and permissions in git, local accounts with TOTP, an optional external LDAP or AD directory, an audit log and a read-only view-as mode. 
- Web GUI (SvelteKit, Svelte 5) in 12 languages, with an overview of the cluster topology. No telemetry. 
- Documentation site and guides at <https://slavus.github.io/spaas/>, with a press kit and `llms.txt`. 
- New installations use `/apps` and the Docker network `spaas-network`; older installations keep `/opt/spaas`, `/services` and the network `edge`. 
- Release notes come from the changelog in `changelog/` (also on the website under Changelog), and every release image is scanned with Trivy before it is published. 

### Fixed (1 change)

- Agent mode: when pushes resume after an outage, the controller reads the samples left on the node over SSH right away instead of up to 10 minutes later, and the first of those samples no longer loses its chart point. 

### Security (1 change)

- Images on the latest upstream releases, pinned by version tag: alpine 3.25.1 with current OS packages for `spaas-caddy` 0.6.2, `spaas-node` 0.6.1 (restic 0.20.0 from alpine) and the JVM image, UBI 9 micro 2.0-2026-12-27 and Mandrel 25.0.5.1 for the controller image, caddy-l4 0.1.3. Third-party tools stay as their projects release them (restic 0.20.0, supercronic 0.2.52, Caddy 2.11.9 with its plugins): the release scan fails only on OS package findings, findings in these binaries are reported in code scanning and taken with the next upstream release. 

### Dependency updates (2 changes)

- Dependency upgrades: Quarkus 3.40.2, JGit 8.0, UnboundID LDAP SDK 7.0.7, Maven 3.10.3; the controller image ships restic 0.20.0 (was 0.18.1). GUI on SvelteKit 3.5, Svelte 5.60, Vite 8.4 and Vitest 5; website on Astro 7.5 and Starlight 0.43. 
- Quarkus 4.0.2 (Jackson 3, Vert.x 5) and Quinoa 4.0.1. YAML written to the repository keeps its format (key order, quoting, unknown keys rejected). JGit no longer reads the git configuration of the host and no longer logs errors about `/.config/jgit/config` in the controller container. 


