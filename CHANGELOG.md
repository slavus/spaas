# Changelog

All notable changes to this project are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Changed

- Dependency upgrades: Quarkus 3.40.2, JGit 8.0, UnboundID LDAP SDK 7.0.7, Maven 3.10.3; the controller image
  ships restic 0.20.0 (was 0.18.1). GUI on SvelteKit 3.5, Svelte 5.60, Vite 8.4 and Vitest 5; website on Astro 7.5
  and Starlight 0.43.
- Quarkus 4.0.2 (Jackson 3, Vert.x 5) and Quinoa 4.0.1. YAML written to the repository keeps its format (key order,
  quoting, unknown keys rejected). JGit no longer reads the git configuration of the host and no longer logs errors
  about `/.config/jgit/config` in the controller container.

## [0.1.0] - 2026-11-16

### Added

- Controller (Java 25, Quarkus) that keeps the desired state of the cluster in a git repository and applies every
  commit, from the GUI or pushed from outside, to the servers over SSH with pinned host keys.
- One-command installer `install.sh` with a setup wizard over an SSH tunnel, installation on existing servers and a
  manual install path; self-upgrade of the controller with rollback.
- Gateway with Caddy: HTTPS for every service, custom domains with DNS warnings, wildcard and DNS-01 certificates,
  external routes, L4 ports, and adoption of an existing Caddy configuration.
- Worker servers prepared from YAML node profiles (Docker, firewall, hardened sshd, fail2ban), WireGuard between the
  servers, an optional Docker Swarm overlay, drift detection and OS updates.
- Services from templates or your own compose file: settings (domain, exposed container, limits), encrypted `.env`
  files (age), upgrades with a return to the previous state from History, moves between servers, placement
  (cordon) and adoption of existing compose projects.
- Template catalogue in `catalog/` with open source apps, pinned image tags, checksums and end-to-end tested
  `stable` entries.
- Backups with restic to S3, SFTP or rest-server targets, run on each server by the `spaas-node` container, with
  restore, verification by restore and notifications.
- Backup of the controller itself: the database (local users, TOTP, audit log) and `keys/` go every day, and five
  minutes after a change to local users or keys, with restic to `<target>/spaas-controller`; restore with a recovery
  key is described in `docs/guide/manual-operation.md`. Needs attention when it fails, after 48 hours without
  success, and a banner on the overview while the cluster has no recovery key.
- Metrics from the `spaas-metrics` collector (CPU, memory, disk, network, containers, Caddy traffic per domain),
  read over SSH or pushed in agent mode; service logs in the GUI.
- Users, roles and permissions in git, local accounts with TOTP, an optional external LDAP or AD directory, an
  audit log and a read-only view-as mode.
- Web GUI (SvelteKit, Svelte 5) in 12 languages, with an overview of the cluster topology. No telemetry.
- Documentation site and guides at <https://slavus.github.io/spaas/>, with a press kit and `llms.txt`.
- New installations use `/apps` and the Docker network `spaas-network`; older installations keep `/opt/spaas`,
  `/services` and the network `edge`.

[Unreleased]: https://github.com/slavus/spaas/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/slavus/spaas/releases/tag/v0.1.0
