# Users and access

spaas has local accounts, optional [LDAP](ldap.md) accounts, and roles that you assign per cluster, per service or per team.
Assignments and roles live in `cluster/rbac.yml` in git, so every change of permissions is a commit you can read
later.

## Local accounts

Settings → **Users** lists everyone who can log in, with their source, roles, MFA, SSH key and last login.

![The users settings page listing accounts with their roles and scopes, MFA, SSH key and last login.](screen:users-rights)

**Add local user** asks for a name and a password of at least 12 characters. Passwords are stored as argon2id hashes
in the controller's database, not in git.

Local accounts must use TOTP. On the first login spaas shows a QR code for an authenticator app and asks for the first
code. If someone loses their phone, open the user and click **reset TOTP**: their sessions end and the next login asks
for a new enrolment.

Repeated wrong passwords from one address block further attempts from that address for a while.

Local users can change their own password from the user menu (**change password**). The other sessions are logged out.

## The breakglass account

"Break glass" is the emergency access you use when the normal way in is broken, like the hammer behind the glass of a
fire alarm. You should not need it in day-to-day work; it is there so a mistake or an outage never locks you out of
your own cluster.

Besides the `admin` account from the setup wizard, every cluster has a local account called `breakglass`. It is always
a cluster admin, whatever `cluster/rbac.yml` or LDAP say, and it cannot be given assignments. When LDAP is down or
`rbac.yml` is broken, it still works.

Use it when:

- LDAP is unreachable and there is no other local admin account;
- a bad push left `cluster/rbac.yml` invalid, so nobody else has permissions (log in, fix or revert the file);
- every admin has lost their TOTP device or password.

Every login with `breakglass` is recorded in the audit log and raises a warning under **needs attention** until an
admin marks it as reviewed, so its use is never silent. A password set through `SPAAS_BREAKGLASS_PASSWORD` that was never
changed also shows a warning.

Its first password is in `/apps/spaas/_data/keys/breakglass-initial.txt` on the gateway (mode 0600), unless you set
`SPAAS_BREAKGLASS_PASSWORD`. The file is deleted as soon as the password is changed. Log in once, set a long password,
enrol TOTP, and keep both somewhere safe. A run of failed logins as `breakglass` shows up under **needs attention**.

## Roles and permissions

Settings → **Roles and permissions** shows a table of roles and permissions. A role is a named set of permissions; it
does not say where it applies. The scope is set when you assign it: the same **Developer** role can cover the whole
cluster, one service, or every service with the label `team=web`.

### Permissions

There are 17 permissions in three groups. The **Services** permissions work on any scope. The **Infrastructure** and
**Cluster** permissions only count when the assignment's scope is the whole cluster: a Viewer assigned on one service
does not see the servers.

| Permission | In the GUI | What it allows |
|---|---|---|
| `svc.view` | view services | See the service in lists and on the overview, its page, status, containers, charts, backup plan and snapshots, the history of its `.env` keys (never the values) and who has access |
| `svc.logs` | logs | The **Logs** tab, live and past container logs |
| `svc.control` | start, stop, restart | **Start**, **Stop** and **Restart** |
| `svc.deploy` | compose.yml and settings, apply | Edit `compose.yml` and the **Settings** tab, apply, accept or overwrite drift, run the template's setup commands again |
| `svc.upgrade` | version upgrade | Plan and run image upgrades, including Postgres major versions, and dismiss upgrade hints |
| `svc.env` | edit .env | Change values in `.env` |
| `svc.secrets` | read secrets | Reveal secret values in `.env`; every reveal is in the audit log |
| `svc.backup` | backup and backup plan | **Back up now** and verification runs |
| `svc.restore` | restore backups | Restore a snapshot, and **Restore the state before** on the **History** page |
| `svc.create` | create services | The New service wizard, templates and the import of an own `compose.yml` |
| `svc.delete` | delete services | **Delete service**, and releasing an adopted service |
| `svc.access` | grant access to a service | The **Access** tab: grant and revoke; changing the service's team |
| `node.view` | nodes and traffic | Servers, their charts, security and OS update status, **Traffic**, routes and WireGuard peers (read only), profiles |
| `node.manage` | add, label, remove and move to nodes | Add, adopt, remove and reboot servers, OS updates, labels, agent mode, **Take no new services**, moving services between servers |
| `cluster.settings` | cluster settings | Cluster, network, git, DNS, backup targets, monitoring and notifications, the Caddyfile, external routes and peers, secrets and recovery keys, templates and catalogues, profiles, the spaas upgrade |
| `users.manage` | users, roles, LDAP | Users, roles, assignments, LDAP, view as, and the account warnings under **needs attention** |
| `audit.view` | audit log | Settings → **Audit log** |

Every user who can log in, whatever their roles, can change their own password and language and manage their own SSH
key. Lists show only the services the user may view, and a service without `svc.view` looks as if it did not exist.

### Built-in roles

| Role | Permissions | Scope |
|---|---|---|
| **Cluster admin** (`admin`) | all 17 | whole cluster only; cannot be changed |
| **Operator** (`operator`) | everything except `users.manage`, `cluster.settings` and `svc.access` | whole cluster only |
| **Service owner** (`owner`) | every `svc.*` permission except `svc.create` | any |
| **Developer** (`dev`) | `svc.view`, `svc.logs`, `svc.control`, `svc.deploy`, `svc.upgrade`, `svc.env`, `svc.backup` | any |
| **Viewer** (`viewer`) | `svc.view`, `svc.logs`, `node.view` | any |

In practice:

- a **Cluster admin** runs the cluster and decides who may do what;
- an **Operator** keeps servers and services running (upgrades, OS updates, moves, restores, adding servers) but does
  not change cluster settings or permissions;
- a **Service owner** is responsible for a few services: they can deploy, read secrets, restore and delete them, and
  give others access to them, but cannot create new services unless someone also grants `svc.create`;
- a **Developer** deploys and debugs a service but cannot read its secrets, restore, delete it or share access;
- a **Viewer** reads: services, logs and, with a cluster assignment, the servers and traffic.

Users listed under `admins` in a service's `app.yml` are **Service owner** of that service. The **Access** tab shows
this as coming from **app.yml (admins)**.

### Custom roles

**new role** adds a role with an id, a name and any set of permissions; **Save roles** commits the change to
`cluster/rbac.yml`. The built-in roles other than **Cluster admin** can be renamed and given other permissions the
same way. Only a built-in role that differs from its default is written to the file.

A common example is a team lead who may create services in their team:

```yaml
roles:
  - id: team-lead
    name: Team lead
    perms: [svc.view, svc.logs, svc.control, svc.deploy, svc.upgrade, svc.env, svc.backup, svc.create, svc.access]
assignments:
  - user: ana
    role: team-lead
    scope: label:team=web
```

The whole file can also be edited as text on the same page (**Save rbac.yml**), with the same checks as when it is
read from git. If `cluster/rbac.yml` is broken (for example after a bad push), nobody except `breakglass` has any
permission until it is fixed.

## Assigning access

There are three ways to give someone access:

- On the user: **add assignment**, then pick a **Role** and a **Scope**.
- On a service: the **Access** tab lists who has access and where it comes from. **Grant** adds a direct assignment
  for that service.
- Through a team: set the **Team** in the service's **Settings** tab. An assignment with the scope `team=<name>` then
  covers the service.

LDAP group mappings (below) are a fourth source. A user's permissions are the sum of all of them.

Each change is a commit to `cluster/rbac.yml`.

## View as

To check what someone else can see, open the user menu and pick a user under **view as (permission check)**. The GUI
then works with that user's permissions, with a banner at the top. **back to** your own name ends it.

- It needs `users.manage`.
- It is read only: every change is refused while it is on, so you cannot act in someone else's name.
- It works for local users and for LDAP users the controller already knows, with their LDAP groups from the last
  login or synchronisation. It does not work for `breakglass` or for yourself.
- Starting and ending it are recorded in the audit log.

## Without LDAP

LDAP is optional, and off by default. Without it every account is a local account:

- Accounts (user name, argon2id password hash, TOTP secret, sessions) are in the controller's database, `spaas.db` in
  `/apps/spaas/_data/state/`. They are not in git.
- Roles and assignments are in `cluster/rbac.yml` in git, the same as with LDAP.

To give a new person access:

1. Settings → **Users** → **Add local user**: a name and a password of at least 12 characters. Give the password to
   the person; at the first login they enrol TOTP.
2. On the user, **add assignment** with a **Role** and a **Scope**, or grant them a service on its **Access** tab. A
   user without any role cannot log in.
3. For a team, set the **Team** in each service's **Settings** tab and assign the role with the scope
   `label:team=<name>`. New services of that team are covered without changing the assignment.
4. For a role that does not exist yet, add it under Settings → **Roles and permissions** (see above).

To remove someone, delete the user on the **Users** page; their sessions end.

Because the accounts are only in `spaas.db`, the controller backs up `spaas.db` and `/apps/spaas/_data/keys/` to the
cluster's backup target every day and five minutes after a local user, password or TOTP changes (Settings → Backup →
**Controller backup**; needs an `s3:` or `rest:` target and the native controller image). Keep a recovery key
(Settings → Secrets): restoring after losing the gateway needs it, see
[Restoring the controller](manual-operation.md#restoring-the-controller-after-losing-the-gateway). Without a backup
target, a lost gateway means re-creating the accounts; roles and assignments come back from git.

## LDAP

spaas can also log users in against an existing LDAP directory (OpenLDAP, Active Directory, lldap). The settings and
group-to-role mappings are in `cluster/rbac.yml`, the bind password in `secrets/ldap.age`. Setup, examples and what
happens when LDAP is down are in [LDAP](ldap.md).

## Audit log

Settings → **Audit log** records logins, changes, secret reveals and "view as" sessions with the user and the address
they came from.
