# Maintenance

A spaas cluster needs little day-to-day care, but a few things still need a person: full disks, certificates that do
not renew, operating system updates, backups nobody has ever restored. This page lists what to look after, how often,
and where spaas helps.

The starting point is the **needs attention** list on the overview. Everything below that spaas can detect shows up
there, and with notifications set up (Settings → **Monitoring**, see [Monitoring](monitoring.md#notifications)) it also
reaches you by email or webhook. Set up notifications first: the rest of this page assumes you hear about problems
without opening the GUI.

![Monitoring settings with the notification rules, the lowest severity, the kinds that are always sent and the reminder interval.](screen:alerts)

## Disk space

A full disk is the most common way a small cluster breaks: databases stop writing, Docker cannot pull images, backups
fail. spaas measures the disk of every server once a minute, and the size of each service's directories every 30
minutes.

| Threshold | Default | What happens |
|---|---|---|
| disk | 75 % | a warning under **needs attention**; sent as a notification by default |
| disk critical | 90 % | an error |

Change them in Settings → **Monitoring**, per server with **Add override** if one server is meant to run fuller.

When a server gets close:

- find what grew: `du -sh <base path>/* /backups/*` on the server (base path `/apps`, `/services` on clusters set up before `/apps`), and the snapshot sizes on the **Backups** page;
- local backup snapshots live in `/backups` on the same disk; lower the **Local** retention in the service's backup
  plan if they are the problem, as long as an offsite target keeps the rest;
- old images: `docker image prune` on the server removes images no container uses;
- move a service to a worker with more room (**Move** in its **Settings** tab), or add a worker.

Container logs do not fill the disk on servers spaas prepared: the base profile limits Docker logs to three files of
20 MB per container and the system journal to 500 MB (200 MB with the `small` profile).

## Certificates

Caddy renews certificates by itself, well before they expire. spaas checks the certificate of every route once an
hour and shows the days left on the **Traffic** page. A certificate with less than 14 days left is a warning under
**needs attention**, and less than 3 days is an error. Either means renewal is failing, because Caddy normally renews
long before that.

Common causes:

- the DNS API token of the wildcard certificate expired or lost its permissions: update it in Settings → **Cluster**;
- an own domain's DNS record no longer points to the gateway, so HTTP-01 and TLS-ALPN cannot work;
- ports 80 or 443 on the gateway are blocked by a firewall in front of it.

The Caddy log on the gateway says which: `docker compose logs caddy` in `/apps/caddy`.

## Restarts and reboots

Every service has `restart: unless-stopped`, so containers come back after a crash, a Docker restart or a reboot.
Docker is configured with `live-restore` on servers spaas prepared, so restarting the Docker daemon itself does not
stop the containers.

Restart a single service with **Restart** on its page. Reboot a server through **Update OS** with the reboot policy
of your choice, or by hand; the services on it are down for one to three minutes because they have no replicas.
Rebooting the gateway also stops HTTPS for every service and the GUI until it is back.

## Operating system updates

Servers spaas prepared install security updates automatically (`unattended-upgrades` on Debian and Ubuntu,
`dnf-automatic` on Rocky and AlmaLinux). Kernel updates and other packages still need you.

The **System and updates** tab of each server lists pending packages, marks security updates and says whether a reboot
is needed. The controller checks every 6 hours; **Check now** checks at once. **Update OS** on one server or several
updates them one after another, with an optional backup first and a health check of every service after the reboot.
See [Nodes](nodes.md#os-updates).

Once a month is a reasonable rhythm, and right away when a security update needs a reboot.

## Backups and restore tests

Backups that were never restored are a guess. Check:

- an offsite target is set (Settings → **Backup**). Without it, snapshots stay on the same disk as the data;
- the **Backups** page shows no failed or late backups. A failed backup is under **needs attention**, and a backup two
  intervals late is a warning;
- **Verification** is on for services with a database. It restores the last backup into a temporary copy once a week
  and marks snapshots that passed with **restore passed**;
- once in a while, restore a service **as a copy** and look at it yourself, for example after a major upgrade.

The controller runs `restic check` every week and `forget --prune` every month on its own. See
[Backup and restore](backup-restore.md).

Two things are not in those backups and need a copy of their own:

- a recovery key for the secrets. Every secret in git is encrypted for the cluster key on the gateway and for each
  recovery key. Without a recovery key, losing the gateway's disk means losing the secrets. Add one in Settings →
  Secrets and keep it offline; see [Operating without spaas](manual-operation.md#recovery-without-the-controller);
- the git repository itself. It is the desired state of the whole cluster; mirror it, or make sure your git host
  keeps backups.

## Upgrades

- spaas itself: Settings → **Cluster** shows when a new release is out. The upgrade takes a backup of the controller's
  database and rolls back by itself if the new version does not start. See [Upgrading spaas](upgrade.md).
- Services: spaas checks image registries for newer tags and marks services with an upgrade. Each upgrade takes a
  backup first and can be rolled back from **History**. See [Service upgrades](service-upgrades.md).
- Caddy: when the spaas Caddy image changes, the **Routes** page offers **Upgrade Caddy**.

## Logs and history

- service logs: the **Logs** tab of each service, or `docker compose logs` on the server;
- what spaas did: **History** lists every commit and job with its steps and log;
- who did what: Settings → **Audit log** records logins, changes and secret reveals;
- the controller's own log: `docker compose logs controller` in `/apps/spaas` on the gateway.

## A checklist

| How often | What |
|---|---|
| when notified | anything under **needs attention** |
| weekly | the **Backups** page: no failed or late backups |
| monthly | OS updates, pending service upgrades, disk trend on each server |
| every few months | restore one service **as a copy**, check that the recovery key still decrypts a secret |
| after changes | a new spaas release: read the release notes, then upgrade |
