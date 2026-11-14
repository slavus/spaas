# Users and access

spaas has local accounts, optional LDAP accounts, and roles that you assign per cluster, per service or per team.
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

Besides the `admin` account from the setup wizard, every cluster has a local account called `breakglass`. It is always
a cluster admin, whatever `cluster/rbac.yml` or LDAP say, and it cannot be given assignments. When LDAP is down or
`rbac.yml` is broken, it still works.

Its first password is in `/opt/spaas/_data/keys/breakglass-initial.txt` on the edge (mode 0600), unless you set
`SPAAS_BREAKGLASS_PASSWORD`. The file is deleted as soon as the password is changed. Log in once, set a long password,
enrol TOTP, and keep both somewhere safe. A run of failed logins as `breakglass` shows up under **needs attention**.

## Roles

Settings → **Roles and permissions** shows a table of roles and permissions. The built-in roles are **Cluster admin**,
**Operator**, **Service owner**, **Developer** and **Viewer**. **new role** adds your own; **Save roles** commits the
change.

A role does not say where it applies. The scope is set when you assign it: the same **Developer** role can cover the
whole cluster, one service, or every service with the label `team=web`.

## Assigning access

There are three ways to give someone access:

- On the user: **add assignment**, then pick a **Role** and a **Scope**.
- On a service: the **Access** tab lists who has access and where it comes from. **Grant** adds a direct assignment
  for that service.
- Through a team: set the **Team** in the service's **Settings** tab. An assignment with the scope `team=<name>` then
  covers the service.

Each change is a commit to `cluster/rbac.yml`.

## View as

To check what someone else can see, open the user menu and pick a user under **view as (permission check)**. The GUI
then works with that user's permissions, read only, with a banner at the top. **back to** your own name ends it. You
need the permission to manage users, and every use is recorded in the audit log.

## LDAP

spaas does not ship a directory server. It logs users in against your existing LDAP directory. Settings → **LDAP**:

1. The **URL** (`ldaps://` or `ldap://` with **StartTLS (with ldap://)**), the **CA certificate** if it is not a
   public one, and the **Bind DN** and **Bind password**. The password is stored encrypted in `secrets/ldap.age`.
2. **Users, base DN**, a **Filter** and the attributes for the user name, email and name.
3. The group base DN and the membership attribute.
4. **Mapping groups to roles**: **add mapping** for each LDAP group, with a role and a scope.
5. **Test the connection** and **Test a user** before you **Save**.

LDAP users are not copied into spaas. Their password is checked by LDAP on every login, and their groups are read at
login and during synchronisation. **Synchronisation** can run **every 15 min**, **every 60 min** or **only at login**.
A user that LDAP no longer returns is disabled at the next synchronisation. If that would disable more users than a
safety threshold, nothing changes until an admin clicks **force synchronisation** on the **Users** page.

LDAP users do not use TOTP in spaas; use the second factor of your directory, if it has one.

## Audit log

Settings → **Audit log** records logins, changes, secret reveals and "view as" sessions with the user and the address
they came from.
