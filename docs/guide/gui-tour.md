# A tour of the GUI

The GUI is at `https://spaas.<base domain>`. Everything in it is also in git, so the GUI is a convenient way to make
commits and read the cluster's state, not the only one.

## The header

From left to right:

- the cluster name, which links to the **Overview**;
- the main pages: **Overview**, **Services**, **Nodes**, **Traffic**, **Backups**, **Routes**, **History** and
  **Settings**. You see only the pages your role allows;
- the **search** button for the command palette;
- the git state: the branch and commit the controller is on, and when it last synced with the remote. If the sync
  fails, a red banner says so;
- **New service**;
- the user menu.

## The overview

![The overview page with the cluster topology: Caddy on the gateway routing to two nodes over WireGuard.](screen:topology)

The top of the overview is **needs attention**: drift, failed applies, nodes over a threshold, late backups, expiring
certificates. When it is empty it says so. Below are the topology, the busiest nodes, the top routes by traffic and
the latest commits.

The topology draws the gateway with Caddy, every node and every service. A yellow frame is drift, orange needs attention,
a dashed frame is an adopted service that is not converted yet, and a red node frame means the node is unreachable or
over a threshold. Filter it to **exposed** services or to those that need attention.

## The command palette

Press Ctrl+K (⌘K on a Mac) anywhere, or click **search**.

![The command palette opened over the overview page, filtered to services, nodes and pages that match "pos".](screen:command-palette)

Type part of a name. The palette finds pages, settings tabs, services, nodes, and actions like "backup postgres" or
"logs web". Arrow keys select, Enter opens, Esc closes. It lists only what you are allowed to open.

## History

**History** is the git log of the cluster repository with drift mixed in. Each commit shows its files and where it came
from: the GUI, a job, drift, or a `git push` from outside. That source is a line in the commit message, so it is
informative, not proof; the audit log in Settings is the record of who did what.

Drift entries offer **Accept into git** and **Overwrite**. Commits that took a backup first offer **Restore the state
before**.

## Settings

![Cluster settings with the base domain, ACME email and default language, and the git remote, container runtime and network.](screen:cluster-settings)

Settings has a tab for each area: **Cluster**, **Backup**, **Monitoring**, **Node profiles**, **SSH keys**,
**Catalogue**, **Git**, **Caddy**, **Registries**, **Secrets**, **Users**, **Roles and permissions**, **LDAP** and
**Audit log**. Most of them are described in the other guides.

## The user menu

- **view as (permission check)**: see the GUI with another user's permissions, read only. See
  [Users and access](users-access.md#view-as).
- **language**: the GUI is in 12 languages. Croatian and English are written by hand; the others are machine
  translations, marked **beta**. Your choice is stored with your account. See [Translations](translations.md).
- **My SSH key**: a public key for root on the nodes, stored in git. It is written to the nodes only if your role may
  manage nodes on the whole cluster.
- **change password** (local accounts only) and **log out**.
