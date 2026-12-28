# Upgrading spaas

spaas upgrades itself from the GUI: Settings → Cluster → **spaas version** (permission `cluster.settings`). The
controller lists newer release tags of `<prefix>/spaas-controller` from the registry (stable `x.y.z` releases only;
checked every 6 hours and on **Refresh**). Self-upgrade needs `SPAAS_CONTROLLER_IMAGE` in `/apps/spaas/.env`, which
`install.sh` writes; a controller installed another way shows that it cannot upgrade itself.

![The spaas version panel in cluster settings with the current version, the controller image and a newer release.](screen:self-upgrade)

Service upgrades are a different flow, described in [Service upgrades](service-upgrades.md).

## What happens

**Upgrade to X** shows a plan and blockers first. The upgrade is refused while:

- another job or node operation runs (`JOBS_RUNNING`), a service is busy (`SERVICE_BUSY`), or a network switch is in
  progress (`NETWORK_MIGRATION_ACTIVE`);
- another self-upgrade runs, or the helper container of the previous one has not exited yet (`SELF_UPGRADE_RUNNING`;
  try again a minute later);
- the disk of the state directory has less than twice the size of `spaas.db` plus 200 MB free (`DISK_LOW`);
- the tag is not newer (`NOT_NEWER`) or the controller image is unknown (`SELF_IMAGE_UNKNOWN`).

The job then runs on the gateway:

1. `docker pull` of the new controller image and a check of its label `net.slavus.spaas.repo-format`. An image whose
   repository format is older than the repository's fails with `REPO_FORMAT_OLDER`.
2. `spaas-node` is pulled or built on the gateway (the helper runs from it).
3. Port check: the ports from `SPAAS_GUI_PORT` and `SPAAS_AGENT_PORT` (default 8080 and 7080) must be free or used by
   the current controller; otherwise `PORT_IN_USE` and nothing changes. Needs `ss` on the gateway.
4. *Freeze*: from here until the controller restarts, every change request and every new job gets
   409 `RESTART_PENDING`, and the repository watcher fetches but applies nothing.
5. Backup to `/apps/spaas/_data/state/upgrade/<id>/` (directory 0700): `spaas.db` (`VACUUM INTO`), a copy of the keys
   directory (`keys/`) and small state files (`state/`: `setup.done`, `repo-url`, `init-pushed`,
   `remote-push-failed`, when present).
6. The record `/apps/spaas/_data/state/self-upgrade.json` with status `pending`.
7. The helper container is started next to the controller:

   ```sh
   docker run -d --rm --name spaas-self-upgrade --network spaas-network \
     -v /var/run/docker.sock:/var/run/docker.sock -v /apps/spaas:/apps/spaas \
     <prefix>/spaas-node:<NODE_TAG> spaas-self-upgrade /apps/spaas <id> <new image> <image id>
   ```

   `<prefix>/spaas-node:<NODE_TAG>` is the node image of the running controller (`SpaasImages.node()`); the job step
   "Image … na edgeu" names it. The network is the cluster's gateway network (`gatewayNetwork` in `cluster.yml`;
   `edge` on clusters set up before it was renamed), and the directory is `/opt/spaas` on such older installations.

Nothing changes before step 6; a failure before the helper starts lifts the freeze.

The helper:

- checks that the record is this `<id>` and `pending`, that `.env` and the running controller use the old image
  (`fromImage`), and that the new tag has the checked image ID. Otherwise it marks the record `failed` and changes
  nothing;
- saves `env.old` and `compose.yml.old` in `upgrade/<id>/`;
- takes `compose.yml` from the new image and changes *only* the line `SPAAS_CONTROLLER_IMAGE` in `.env` (ports,
  passwords and your other settings stay byte for byte; `compose.override.yml` still applies);
- runs `docker compose -p spaas up -d controller` and waits for `/q/health/ready` to report `UP` three times in a row
  within 300 seconds, with the container running the checked image ID. Then the status is `done`.

The GUI is unavailable for about a minute. It waits and then shows the result. Attention `self-upgrade-done` stays
for 24 hours.

The helper only touches the `controller` service of the compose project `spaas` and its own temporary container.

### Node scripts after the upgrade

The comments in the generated node script are in English since this version. Nodes are not touched by the upgrade:
the drift check compares each node with the script stored in git. The first time a node's `bootstrap/<node>.sh` is
rendered again (a profile, key or node setting changes), its diff shows many changed lines that are only comments,
and the node shows **script pending** until the script runs on it again. That diff is expected; review the lines
that are not comments as usual.

## Automatic rollback

If the new version does not become ready, the helper:

1. stops the controller (`stop`, then `kill`) and verifies it is no longer running. If it still runs, the database and
   state files are *not* touched, `.env` and `compose.yml` are restored, nothing is started and the record is
   `rolled-back` with `rollbackReady: false` and a reason: follow [Manual recovery](#manual-recovery);
2. copies the last 50 log lines of the new controller to `upgrade/<id>/failed.log`;
3. restores `spaas.db` from the backup (removing `-wal` and `-shm`) and the backed-up state files;
4. restores `.env` (with `SPAAS_CONTROLLER_IMAGE=<fromImage>`) and `compose.yml`. The whole file `env.old` is put back,
   so any edit to `.env` made after the backup (by hand or by the new controller) is lost; repeat it after the rollback;
5. writes status `rolled-back` with the reason, starts the old controller and waits for it (`rollbackReady`).

What a rollback does *not* restore:

- `metrics.db`. Metrics migrations only add tables and columns, and the old controller ignores newer ones.
- The keys directory. A copy stays in `upgrade/<id>/keys/`; a new version must not change keys.
- Database changes made after the backup and before the rollback (audit entries, sessions, job state). The freeze
  keeps this window small. Git commits are safe in the remote.

The old controller sees `rolled-back` at startup and raises attention `self-upgrade-rolled-back` (7 days, with the
reason). If `rollbackReady` is false, see `upgrade/<id>/helper.log`.

### Repository format after a rollback

If the new version migrated the repository format (see [Repository format](repo-format.md#format-versions)), the old
controller reverts that migration when it starts after a rollback. The revert covers only the paths the migration
commits touched, restoring each to its content before the first migration commit, in one commit.

If a later commit (without the `Spaas-Repo-Format` trailer) also touched one of those paths, the revert is refused:
the repository stays in the newer format, the controller is read-only (`REPO_FORMAT_NEWER`, below) and the attention
says so. Then revert the migration by hand (`git revert` of the commit with trailer `Spaas-Repo-Format: N->M`,
resolving conflicts yourself) or upgrade again.

The check looks only at the files the migration commits touched. Commits the newer controller made to **other**
files after the migration (for example a service it saved) stay as they are and are not reverted; review them with
`git log <headBefore>..HEAD` (`headBefore` is in `self-upgrade.json`) if the newer version wrote something the old one should not keep.

A revert that fails for another reason (push rejected, network) is retried at every start and every 10 minutes while
the repository is in the newer format.

### Your own Caddy and older versions

A controller older than the one that added [Keep my Caddy](caddy.md#keep-your-own-caddy) cannot read `cluster.yml` with
`caddy.mode: external`: it reports invalid YAML and does not manage the cluster. Services and the routes already in your
Caddy keep running. Before you install such a version, turn the mode off in **Settings** → **Caddy**.

If the older version already runs, or you cannot remove the domains that **Turn off** requires, delete the keys `mode`
and `container` under `caddy:` in `cluster.yml`, commit and push. The older version then does not update the routes in
your Caddy.

## Backups

The last 3 directories `upgrade/<id>/` are kept (the current one is never deleted). Each holds:

| File | Content |
|---|---|
| `spaas.db` | Database before the upgrade |
| `keys/` | Copy of `/apps/spaas/_data/keys` (incl. `known_hosts`) |
| `state/` | `setup.done`, `repo-url`, `init-pushed`, `remote-push-failed` (when present) |
| `env.old`, `compose.yml.old` | Previous `.env` and `compose.yml` (root, 0600) |
| `compose.yml.new` | Compose from the new image |
| `helper.log` | Helper log |
| `failed.log` | Last 50 log lines of the new controller (after a rollback) |

`env.old` may contain `SPAAS_ADMIN_PASSWORD` if it was still in `.env`.

## Stale records

A `pending` record older than 15 minutes, on a controller that is not the target version, means the helper died
(reboot, Docker restart, OOM). The controller marks it `failed`, writes an audit entry and raises attention
`self-upgrade-failed` with a pointer to this page. A `pending` record older than 15 minutes no longer blocks a new
upgrade.

## Manual recovery

Use this when the helper disappeared during an upgrade, the controller could not be stopped, or `rollbackReady` is
false. On the gateway as root:

1. Read `/apps/spaas/_data/state/self-upgrade.json` (`id`, `fromImage`, `toImage`, `status`, `reason`) and
   `/apps/spaas/_data/state/upgrade/<id>/helper.log`.
2. Simplest: start the helper again with the same arguments. It continues from `up -d` when `.env` already points to
   the new image and `env.old` has `fromImage`; otherwise it refuses without changing anything. The record must be
   `pending` (set it with `jq '.status="pending"'` if the controller marked it `failed`). Use the node image the
   upgrade job used (step "Image … na edgeu"); `docker image ls '*/spaas-node'` on the gateway lists it:

   ```sh
   docker run -d --rm --name spaas-self-upgrade --network spaas-network \
     -v /var/run/docker.sock:/var/run/docker.sock -v /apps/spaas:/apps/spaas \
     <prefix>/spaas-node:<NODE_TAG> spaas-self-upgrade /apps/spaas <id> <toImage> \
     "$(docker image inspect --format '{{.Id}}' <toImage>)"
   ```

3. Or roll back by hand:

   ```sh
   cd /apps/spaas
   docker compose -p spaas stop controller
   docker ps --filter label=com.docker.compose.project=spaas   # must list nothing running
   cp _data/state/upgrade/<id>/env.old .env                   # then make sure SPAAS_CONTROLLER_IMAGE=<fromImage>
   cp _data/state/upgrade/<id>/compose.yml.old compose.yml
   cp _data/state/upgrade/<id>/spaas.db _data/state/spaas.db
   rm -f _data/state/spaas.db-wal _data/state/spaas.db-shm
   chown 1001 _data/state/spaas.db
   # if needed, copy files from _data/state/upgrade/<id>/state/ back to _data/state/
   docker compose -p spaas up -d controller
   curl -fsS http://127.0.0.1:${SPAAS_GUI_PORT:-8080}/q/health/ready
   ```

4. Do not restore `metrics.db` or the keys.
5. Repository format: write `"status": "rolled-back"` into the record before starting the old controller so that it
   reverts the migration commits itself, or `git revert` the commit with the `Spaas-Repo-Format` trailer.

## Readiness

`/q/health/ready` includes the check `spaas-startup`: it is DOWN until the database migrations finished and the
repository is in the controller's format. A repository in an older format is migrated at startup, which needs the git
remote; if git is unreachable then, readiness stays DOWN and an upgrade rolls back. A repository in a *newer* format
is UP (read-only), so a rollback can complete.

## `REPO_FORMAT_NEWER`: read-only controller

When `cluster.yml` has a `formatVersion` higher than the controller supports (for example after a rollback whose
format revert was refused, or when a newer controller wrote to the same repository), the controller is fully
read-only:

- every non-GET request gets 409 `REPO_FORMAT_NEWER`, except login, TOTP (login and enrolment), logout, own
  password, language, "view as" (start and end), the git webhook, and starting or refreshing a self-upgrade (the way
  out of this state). Changing your own SSH key is refused too: it goes to git and to the nodes;
- the repository watcher fetches but applies nothing (services, Caddy, WireGuard, keys, firewall);
- scheduled actions on nodes pause: the `spaas-node` image rollout, OS update reboots planned for a window, and the
  hourly redeploy of users' SSH keys;
- the newer format is read leniently: unknown fields are skipped and unknown enum values fall back to defaults;
- attention `repo-format-newer` points here.

Fix it by upgrading spaas to a version that supports the format, or by reverting the migration in git as above.

## Compose of a new image

The new `compose.yml` comes from the new controller image (`/work/deploy/gateway/spaas/compose.yml`) and has the same
trust as the image itself. Keep your own changes in `compose.override.yml`: a `compose.override.yml` that pins
`image:` makes the new image never run, and the upgrade rolls back. `container_name:` is fine: the helper finds the controller by
the compose labels (project `spaas`, service `controller`) and checks readiness at that container's name.
