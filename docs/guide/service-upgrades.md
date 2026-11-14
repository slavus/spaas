# Service upgrades

spaas checks the registries for newer image tags of your services and upgrades one container at a time, with a backup
first and an automatic rollback if the new version does not come up. This guide is about your services. Upgrading
spaas itself is in [Upgrading spaas](upgrade.md).

## Finding out

Every 6 hours the controller asks the registry of each image for newer tags. When one exists:

- the **Overview** page says how many services have a newer version;
- the **Services** list can be filtered by **has an upgrade**;
- the service page shows the new tag and an **Upgrade** button.

Private registries need credentials in Settings → **Registries**.

## Upgrading

Open the **Upgrade** tab of the service.

![The upgrade tab of the postgres service offering newer image tags than postgres:16.4-alpine, with a backup taken before the upgrade.](screen:upgrades)

1. Pick the **Container** and the **New version**. **Check now** asks the registry again instead of waiting for the
   next check.
2. Leave **back up before upgrading** ticked. The backup covers the whole service in its usual backup mode.
3. Read the **Steps**: what is pulled, what restarts, and what happens if it fails.
4. **Start the upgrade** and confirm.

The upgrade runs as a job on the service's node. While it runs, the service is busy: start, stop, restart and saving on
the other tabs are refused until it finishes. **Open the job** shows the steps and the log as they happen.

Only when the new version runs and answers over HTTPS does spaas commit the new tag to `compose.yml`, so a finished
upgrade is in git like any other change. If the new container does not start or the HTTPS check fails, spaas goes
back to the old image on its own and tells you so.

## Postgres major versions

Postgres cannot read the data directory of an older major version, so going from 16 to 17 is not a tag change. spaas
dumps the database, starts the new version on a new, empty data directory and restores into it. The service is down
for the whole dump and restore; the GUI shows an estimate from the size of the database. A backup beforehand is
required for this case. The old data directory is kept for 7 days for rollback.

## Rolling back later

If the upgrade worked but the new version turns out to be bad a day later, open **History**, find the upgrade commit
and click **Restore the state before**. The old tag and the data from the backup taken before the upgrade come back
as a new commit. Changes made to the service after the upgrade are listed before you confirm, because the rollback
undoes them too.

See also [Backup and restore](backup-restore.md#going-back-to-before-a-change).
