# Backup and restore

Every service with data gets a backup plan when it is created. Snapshots are made on the service's node with restic
and, when an offsite target is set, sent right after to S3, a rest-server or an SFTP Storage Box. You do not have to
set anything up for local backups; you do have to set a target if you want them to survive the loss of a node.

## The backups page

**Backups** lists every service with its mode, last successful backup, number of snapshots, verification and
retention.

![The backups page listing every service with its backup mode, last successful backup, snapshots, verification and retention.](screen:backups)

At the top: how many backups succeeded and failed in the last 24 hours and which services need attention. A failed
backup puts the service under **needs attention**, and a backup two intervals late is a warning. **now** on a row
starts a backup of that service right away.

The page also explains how each kind of data is saved: `pg_dump` for Postgres, `mariadb-dump` for MariaDB and MySQL,
`BGSAVE` for Redis, `sqlite3 .backup` for SQLite, `rsync` for plain files, and a cold copy of the whole `_data` for
anything spaas does not recognise.

## Setting an offsite target

Without a target, snapshots stay only on the node, in `/backups`. Set one in Settings → **Backup**:

1. Pick the type: **S3**, **rest-server** or **SFTP (Storage Box)**, and enter the address without a password.
2. Enter the node credentials. Each node gets a write-only key limited to its own services; the admin key that may
   delete stays on the controller.
3. **Save target**. Changing the target reinstalls the backup scripts of all services.

Each service gets its own restic repository under `<target>/spaas/<service>` with its own password. The controller
runs `restic check` every week and `forget --prune` every month by itself.

A target inside the same cluster (for example Garage running as a spaas service) works, but it is not offsite: if the
cluster is gone, so are the backups.

## A service's backup plan

The **Backup** tab on the service page holds its plan:

- **Mode**: **online** (nothing stops; databases are dumped while running), **app-stop** (application containers stop,
  databases keep running) or **full-stop** (a cold copy of everything).
- **Strategy per container**, from the `spaas.backup` label in `compose.yml`.
- **Before** and **After** hooks, one command per line, for example to put an application into maintenance mode.
- **Schedule**: by default every 6 hours, or daily at 03:00 when `_data` is larger than 100 GB. Each service gets a
  fixed offset of up to 10 minutes, so nodes do not all start at once.
- Retention: how many snapshots to keep **Local**, **Daily**, **Weekly** and **Monthly**.
- **Verification**: once a week the last backup is restored into a temporary copy, checked and deleted. It is on by
  default for services with a database.

**Save plan** commits the plan to git. **Back up now** runs a backup at once.

## Restoring

Further down the **Backup** tab are the **Snapshots**, with time, size, duration, image and where they are stored.
Snapshots that passed a restore test are marked **restore passed**.

![The snapshot list of the postgres service with daily backups, two verified by a test restore, and a restore link on each row.](screen:restore)

Click **restore** on a row and choose:

- **What**: **everything**, **databases only** or **files only**;
- **Where to**: **over the existing one**, or **as a copy** into a new service `<name>-restore` without a domain,
  optionally on another node.

The dialog lists the steps. Type the service name to confirm and click **Restore**. Before restoring over the existing
service, spaas takes a safety snapshot of the current state, so a wrong restore can be undone. Every snapshot carries a
manifest with the git commit, image digests and a checksum of every file; a snapshot with a wrong checksum is refused.

## Going back to before a change

A service upgrade takes a backup first and ties it to the upgrade's commit. On the **History** page such a commit offers
**Restore the state before**: the old configuration and the data from that backup come back as a new commit. It also
lists any later commits of the service that the rollback undoes.

To restore without spaas at all, see [Operating without spaas](manual-operation.md#restoring-a-backup-by-hand).
