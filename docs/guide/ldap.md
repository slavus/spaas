# LDAP

spaas can log users in against a directory you already run: OpenLDAP, Active Directory, lldap or any other LDAP v3
server. spaas does not ship a directory server of its own. Without LDAP, every account is a local account in the
controller's database (see [Users and access](users-access.md#without-ldap)).

## When to use LDAP

Use LDAP when the people who run services already have accounts in a directory, or when you want access to follow
group membership: someone added to a group gets the mapped role at their next login, and someone removed from the
directory is disabled at the next synchronisation.

Stay with local accounts when only a few people use spaas. They need no extra service, and they always use TOTP.

Both can be used at the same time. Local accounts and `breakglass` keep working when LDAP is on, and when it is down.

## Where the settings live

Settings → **LDAP**. The settings are written to the `ldap:` section of `cluster/rbac.yml` in git, so every change is a
commit. The bind password is not in that file: it is stored encrypted in `secrets/ldap.age` (`BIND_PASSWORD=`) and
never shown again in the GUI or the API.

```yaml
ldap:
  enabled: true
  url: ldaps://ldap.example.com:636
  startTls: false
  bindDn: uid=spaas,ou=people,dc=example,dc=com
  userBase: ou=people,dc=example,dc=com
  userFilter: (objectClass=inetOrgPerson)
  uidAttr: uid
  mailAttr: mail
  nameAttr: displayName
  groupBase: ou=groups,dc=example,dc=com
  memberAttr: member
  syncMinutes: 15
  caCertPem: |
    -----BEGIN CERTIFICATE-----
    ...
  groups:
    - {group: "cn=ops,ou=groups,dc=example,dc=com", role: admin, scope: cluster}
    - {group: "cn=web,ou=groups,dc=example,dc=com", role: dev, scope: label:team=web}
```

Changing the settings needs `users.manage`.

## The settings, field by field

| Field in the GUI | Key in `rbac.yml` | Meaning |
|---|---|---|
| **on** | `enabled` | LDAP logins are allowed. Turning it off logs out all LDAP users; group mappings then grant nothing. |
| **URL** | `url` | `ldaps://host:636`, or `ldap://host:389` together with **StartTLS (with ldap://)**. Plain `ldap://` without StartTLS is refused. |
| **StartTLS (with ldap://)** | `startTls` | Upgrade an `ldap://` connection to TLS before anything else is sent. |
| **CA certificate** | `caCertPem` | PEM of the CA that signed the server certificate. Empty: the system CAs. The certificate chain and the host name are always checked; there is no option to trust any certificate. |
| **Bind DN** | `bindDn` | The service account spaas uses to search the directory. |
| **Bind password** | `secrets/ldap.age` | Encrypted with the cluster key. Empty on save means no change. When you change the URL, the CA or StartTLS, enter the password again: the saved one is not sent to a new address. |
| **Users, base DN** | `userBase` | Where users are searched (whole subtree). |
| **Filter** | `userFilter` | LDAP filter for user entries, default `(objectClass=inetOrgPerson)`. The typed user name is added as an escaped equality filter on the user name attribute. |
| **Attributes**: user name | `uidAttr` | The login name, default `uid` (`sAMAccountName` in Active Directory). |
| **Attributes**: email | `mailAttr` | Default `mail`. |
| **Attributes**: name | `nameAttr` | Display name, default `displayName`. |
| **Groups**: group base DN | `groupBase` | Optional; see below. |
| **Groups**: membership attribute | `memberAttr` | Default `memberOf`; see below. |
| **Synchronisation** | `syncMinutes` | **every 15 min** (`15`), **every 60 min** (`60`) or **only at login** (`0`). |

There is no separate group filter. Group membership is read in one of two ways, depending on **group base DN**:

- group base DN empty: the user's own entry is read, and the values of the membership attribute (usually
  `memberOf`) are the group DNs. Use this with Active Directory, lldap and OpenLDAP with the `memberof` overlay.
- group base DN set: spaas searches the subtree under it for entries whose membership attribute equals the user's
  DN, for example `member` (`groupOfNames`) or `uniqueMember` (`groupOfUniqueNames`). Use this when the directory has
  no `memberOf`.

Connecting, TLS and the service bind each have 5 seconds; a search or a user bind has 10 seconds.

## Mapping groups to roles

Under **Mapping groups to roles**, **add mapping** for each LDAP group: the **LDAP group** (full DN, for example
`cn=ops,ou=groups,dc=example,dc=com`), the **Role** and the **Scope**. The scope is the same as for a direct
assignment:

| Scope | In `rbac.yml` | Covers |
|---|---|---|
| Whole cluster | `cluster` | Every service, and the infrastructure and cluster permissions |
| One service | `service:<name>` | That service only |
| A team | `label:team=<name>` | Every service whose **Team** is `<name>` |

Group DNs are compared after normalisation, so case and spaces after commas do not matter. Mappings are saved with
the **Save** button, together with the other settings. A user's permissions are the sum of their direct assignments and
the mappings of all their groups. An LDAP user without any role cannot log in.

Direct assignments to an LDAP user (on the user, or on a service's **Access** tab) also work, by user name.

## Testing

- **Test the connection** uses the settings as entered in the form (not yet saved): it connects, checks TLS and binds
  as the bind DN. For a new address enter the bind password.
- **Test a user** uses the saved settings: enter a **user name** and spaas shows the DN, name, groups and the roles
  those groups map to, or "no roles, will not be able to log in". It does not check the user's password.

Both tests are recorded in the audit log. Save, then log in as an LDAP user in a private window before you log out.

## Example: lldap from the spaas catalogue

lldap is in the catalogue and can run on the same cluster.

1. **New service** → LLDAP. The base DN is derived from the cluster's base domain (`example.com` becomes
   `dc=example,dc=com`). Sign in to `https://<domain>` as `admin` with `LLDAP_LDAP_USER_PASS` from the credentials.
2. In lldap, create a user for spaas, for example `spaas`, and add it to the group `lldap_strict_readonly`. Do not
   bind as `admin`. Create the groups you want to map, for example `spaas_admins`.
3. Make LDAPS reachable for the controller with an L4 route in the service settings
   ([Domains and routes](domains-routes.md), [TLS delivery](tls-delivery.md)), either:
   - port 636, TLS `passthrough`, SNI `<domain>`, container `lldap`, port 6360: lldap does TLS with the certificate
     spaas delivers to it; or
   - port 636, TLS `terminate`, SNI `<domain>`, container `lldap`, port 3890: Caddy does TLS.

   The route publishes LDAP on the gateway. Restrict port 636 in the firewall to the machines that need it if you can.
4. Settings → **LDAP**:

   | Field | Value |
   |---|---|
   | **URL** | `ldaps://<domain>:636` |
   | **CA certificate** | empty for a public certificate (ACME); the PEM of Caddy's internal CA if the domain uses it |
   | **Bind DN** | `uid=spaas,ou=people,dc=example,dc=com` |
   | **Users, base DN** | `ou=people,dc=example,dc=com` |
   | **Filter** | `(objectClass=inetOrgPerson)` (default) |
   | **Attributes** | `uid`, `mail`, `displayName` (defaults) |
   | group base DN | empty |
   | membership attribute | `memberOf` (default) |

5. Map `cn=spaas_admins,ou=groups,dc=example,dc=com` to a role, test, save.

If lldap runs on the cluster it is one more service that LDAP logins depend on. Keep a local admin account or
`breakglass` ready for the time it is stopped, restored or upgraded.

## Example: Active Directory

| Field | Value |
|---|---|
| **URL** | `ldaps://dc1.corp.example.com:636` |
| **CA certificate** | PEM of the enterprise CA that issued the domain controller certificate |
| **Bind DN** | `CN=svc-spaas,OU=Service Accounts,DC=corp,DC=example,DC=com` (a normal user with read access) |
| **Users, base DN** | `OU=Staff,DC=corp,DC=example,DC=com` |
| **Filter** | `(&(objectClass=user)(objectCategory=person)(!(userAccountControl:1.2.840.113556.1.4.803:=2)))` (enabled users only) |
| **Attributes** | user name `sAMAccountName`, email `mail`, name `displayName` |
| group base DN | empty |
| membership attribute | `memberOf` |

`memberOf` in Active Directory lists direct memberships only; nested groups are not expanded. Map the groups users
are direct members of.

## Example: OpenLDAP

With the `memberof` overlay, use the same settings as for lldap (group base DN empty, `memberOf`). Without it:

| Field | Value |
|---|---|
| **URL** | `ldap://ldap.example.com:389` with **StartTLS (with ldap://)**, or `ldaps://ldap.example.com:636` |
| **Bind DN** | `cn=spaas,ou=system,dc=example,dc=com` |
| **Users, base DN** | `ou=people,dc=example,dc=com` |
| **Filter** | `(objectClass=inetOrgPerson)` |
| **Attributes** | `uid`, `mail`, `displayName` (or `cn`) |
| group base DN | `ou=groups,dc=example,dc=com` |
| membership attribute | `member` for `groupOfNames`, `uniqueMember` for `groupOfUniqueNames` |

Give the bind DN read access to the user and group subtrees in the ACLs. An OpenLDAP service on the cluster with a
delivered certificate is described in [TLS delivery](tls-delivery.md#example-openldap-starttls-and-ldaps).

## How LDAP users log in

![The users settings page, where LDAP users are listed with their source, groups and roles next to local accounts.](screen:users-rights)

LDAP users are not copied into spaas. The password is checked by LDAP (a bind as the user's DN) on every login, and
the groups are read at login and during synchronisation. The controller keeps a small cache of LDAP users that have
logged in at least once (DN, name, email, groups, last login), without passwords, for the user list, **view as** and
synchronisation.

- User names are lower case. A name that belongs to a local account (in any case), `breakglass`, and the names the
  controller uses internally never go to LDAP. If an LDAP user has the same name as a local account, the LDAP user is
  disabled at synchronisation and the audit log says why.
- **Synchronisation** re-reads every known LDAP user: changed groups take effect, and a user LDAP no longer returns is
  disabled and logged out. **synchronise LDAP now** on the **Users** page runs it at once.
- If one synchronisation would disable more than 10 % of the active LDAP users (at least 2), nothing changes and the
  **Users** page offers **force synchronisation**. The same happens when LDAP returns none of the known users, which
  usually means a wrong base DN or filter. Use it only when the settings are certainly correct.
- An LDAP user's SSH key goes to the nodes only when periodic synchronisation is on (not **only at login**).

### TOTP and MFA

LDAP users do not use TOTP in spaas; their password is checked by the directory. If you need a second factor for them,
it has to come from the directory or from something in front of it. Local accounts, including `breakglass`, always use
TOTP.

## When LDAP is down

- LDAP users cannot log in; the login page says LDAP is not available. After a connection error spaas does not try
  LDAP again for 15 seconds, and at most 8 LDAP logins run at once, so a slow directory does not block other logins.
- Local accounts and `breakglass` log in as usual. Keep at least one local admin account, or `breakglass` with its
  password and TOTP in a safe place.
- LDAP users who are already logged in stay logged in until their session ends (12 hours at most, 2 hours idle).
- A failed synchronisation changes nothing, and shows under **needs attention** until a synchronisation succeeds.

Changing the URL, the CA or StartTLS, or turning LDAP off, logs out all LDAP users; the GUI asks for confirmation.

## Troubleshooting

| Symptom | Check |
|---|---|
| Plain `ldap://` refused | Use `ldaps://`, or turn on **StartTLS (with ldap://)**. |
| TLS or certificate error | Put the issuing CA in **CA certificate**. The host in the URL must be in the server certificate. |
| Bind fails | Bind DN (full DN) and password. After changing the URL, the password must be entered again. |
| **Test a user** finds nobody | **Users, base DN**, **Filter** and the user name attribute (`sAMAccountName` in AD). |
| User found, "no roles" | Compare the groups shown by the test with the mapped DNs; check the membership attribute or group base DN. |
| Error that the group base does not exist | The group base DN is wrong; leave it empty to use `memberOf`. |
| Synchronisation stops with a threshold | Look at the settings first; then **force synchronisation** if the removals are real. |
| A user removed in LDAP can still log in | They cannot log in once LDAP stops returning them; a running session ends at the next synchronisation. Use **every 15 min**. |

Every LDAP settings change, test and synchronisation is in Settings → **Audit log**.
