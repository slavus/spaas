# Services

A service in spaas is one directory in git: `services/<name>/` with a `compose.yml`, an encrypted `.env.age` and an
`app.yml` with the domain and the backup plan. The controller applies it with `docker compose` on one node. The
format is in [Repository format](repo-format.md); this guide is about working with services in the GUI.

## The services list

**Services** lists every service with its containers, node, domain, last backup and state.

![The services list with six services, their containers, node, domain, last backup and state.](screen:services)

Filter by node, by team or by state: **needs attention**, **internal**, **stopped**, **backup failed** and **has an
upgrade**. The search box matches the service name, image and domain.

## The service page

Click a service to open it. The tabs are **Overview**, **Compose**, **.env**, **Upgrade**, **Backup**, **Logs**,
**Settings** and **Access**. You see only the tabs your role allows.

![The web service page with CPU, RAM and request charts, the container with its limits, the Caddy route and the data on disk.](screen:service-detail)

**Overview** shows the charts, the containers with their image and limits, the generated **Caddy route** and how much
the service takes **On disk**. Sizes are measured with `du` on the node every 30 minutes.

## Changing compose.yml

The **Compose** tab is an editor for `compose.yml`. **Save, commit and apply** does three things in a row: a commit
with your message, a push to the remote, and `docker compose up` on the node. If the apply fails, the commit stays in
git and the service shows that the last apply failed.

Tick **Commit only (do not apply)** to push the change without touching the node. The service page then shows a
banner that the change is committed but not applied, with the difference between git and the node, and two buttons: **Apply**, or **Accept the
node state (reverts the commit)**.

You can also skip the GUI and push to the repository yourself. The controller fetches the remote every minute and
applies the services whose files changed.

## Environment and secrets

The **.env** tab edits the one `.env` file all containers of the service share. It is stored in git encrypted with the
cluster's age key, and on the node as a file readable only by root.

- **add variable** and **add secret**. Secret values are hidden in the table; leave a secret's field empty to keep
  the old value. **generate** fills in 32 random characters.
- **show** reveals a secret for 30 seconds, if your role may read secrets. Every reveal is recorded in the audit log.
- **Import .env** takes a pasted `.env` file and shows what is new, changed, duplicated and unreadable before it
  touches the table.
- **Text** switches to plain text editing; secrets appear as `••••` and stay unchanged unless you type a new value.

The history next to each key shows when and by whom it changed, never the value.

## Drift

Every five minutes the controller compares each service on its node with git. If someone edited `compose.yml` or
`.env` on the node by hand, the service goes into drift: a yellow frame on the overview and a banner on the service
page.

![The api service page warning that the state on the node differs from git, with a diff of compose.yml.](screen:deploy-diff)

The banner shows the difference and offers two ways out:

- **Accept into git**: the files you choose become a new commit. Secret keys are listed without their values.
- **Overwrite with the git version**: the service is applied again from git and the manual change on the node is lost.

The same choice is on the **History** page, where drift appears next to the commits.

## Start, stop, restart

**Start**, **Stop** and **Restart** are at the top of the service page. Stop and restart ask for confirmation, since
the service is unavailable until it comes back. While a job runs on the service (a backup, an upgrade, a move), these
buttons are disabled and the page says why.

## Move and delete

Both are at the bottom of the **Settings** tab.

**Move** takes the service to another node: a backup on the old node with the service stopped, a copy of the snapshot
to the new node through the offsite backup target, a restore there, a new Caddy route, then shutdown on the old node.
It needs an offsite target. You type the service name to confirm. If a step fails, the service goes back to the old
node.

**Delete service** makes a final backup first and deletes nothing if that backup fails. Then it runs
`docker compose down` without `-v`, removes the directory and the Caddy route from git, and moves `_data` to
`/backups/<name>/final-<snapshot>-data/` on the node. The final backup is kept for 30 days.
