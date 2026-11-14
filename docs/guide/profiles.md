# Node profiles

A profile is a YAML file `profiles/<name>.yml` in the cluster repository that describes how a node's host is
prepared. Profiles are merged in order and turned into one idempotent bash script per node, `bootstrap/<node>.sh`,
which is committed and can also be run by hand. Edit profiles in Settings → Node profiles (permission
`cluster.settings`) or directly in git.

Built-in profiles: `base`, `tools`, `edge`, `db` and `small`. `spaas init` writes them to the repository; a profile
missing from the repository falls back to the built-in one.

Profiles for a new node are chosen in the second step of the add node wizard (Nodes → **Add node**).

![The Profiles step of the add node wizard. The profiles to merge in order, extra packages and an own script on the left, the generated bootstrap script of node-3 on the right.](screen:node-profiles)

## Order

For each node:

1. `base` (always first);
2. `edge` on the edge node (`edgeNode` in `cluster.yml`);
3. the profiles listed in `profiles:` of `nodes/<node>.yml`, in order, without repeats;
4. the node's own `extraPackages` and `hook`.

Later profiles override earlier ones: scalars (`autoUpdates`, `timezone`, …), `zram` and the fields of
`fail2ban.sshd` are replaced; maps (`sshd`, `sysctl`, `journald`, `dockerDaemon`) are merged by key (`dockerDaemon`
deeply, `sshd` case-insensitively); lists are merged without duplicates (`files` by path).

## Schema

Every key is optional; an unknown key is an error.

```yaml
name: base                  # if present, must equal the file name
description: text for the GUI (one line)
packages:                   # host packages
  common: [curl]            # both families
  rhel: [firewalld]         # Rocky, Alma, RHEL
  debian: [nftables]        # Debian, Ubuntu
dockerDaemon: {...}         # /etc/docker/daemon.json
sshd: {MaxAuthTries: "3"}   # /etc/ssh/sshd_config.d/00-spaas.conf; Match, Include, AuthorizedKeysCommand(User),
                            # ForceCommand, Port and ListenAddress are not allowed
fail2ban:
  backend: systemd
  sshd: {maxretry: 5, findtime: 10m, bantime: 1h, bantimeIncrement: true, maxtime: 1w}
  recidive: true
  ignoreip: [127.0.0.1/8, "{{wgSubnet}}", "{{adminIps}}"]
firewall:
  policy: deny              # deny | allow
  allow: [22/tcp]           # port/tcp|udp or from-to/tcp|udp
sysctl: {vm.swappiness: "10"}   # /etc/sysctl.d/90-spaas.conf
journald: {SystemMaxUse: 500M}  # drop-in in /etc/systemd/journald.conf.d/
autoUpdates: security       # security (security updates, no reboot) | off
zram: {percent: 50}
timezone: UTC
timeSync: chrony
selinux: enforcing          # enforcing | permissive (RHEL family)
rootShell: fish             # interactive shell for root (the package must be in packages); login shell stays bash
transparentHugepages: never # always | madvise | never
basePathMountOptions: [noatime]
files:                      # absolute paths under /etc, /usr/local or /root
  - {path: /etc/x.conf, mode: "0644", content: "..."}
hooks: [profiles/hooks/x.sh]
```

`files[].content` and `fail2ban.ignoreip` may contain `{{node}}` (node name), `{{basePath}}` (node's base path) and
`{{wgSubnet}}`; `fail2ban.ignoreip` also `{{adminIps}}` (the whole `adminIps` list). No other `{{…}}` placeholders are
allowed.

The firewall always allows the node's SSH port and 51820/udp in addition to the profile's ports (see
[Network](network.md#firewall)).

## Hooks

`hooks` lists scripts from the repository, under `profiles/hooks/` only (a node's own script is `hook:` in
`nodes/<node>.yml`, same rule). They run as root at the end of the `system` step of the script. Anyone who can push
to the repository can therefore run code as root on nodes: protect the repository accordingly.

## The script

`bootstrap/<node>.sh` is generated whenever a profile or the node changes. Its steps are `keys`, `repos`, `upgrade`,
`packages`, `docker`, `sshd`, `fail2ban`, `firewall`, `wireguard`, `system`, `selinux`, `spaas_dirs`. On the node it
is `/etc/spaas/bootstrap.sh`; after a run it writes `/etc/spaas/bootstrap.sha256`.

```sh
bash bootstrap.sh                    # apply everything
bash bootstrap.sh --step firewall    # one step
bash bootstrap.sh --check            # dry run: compare only
bash bootstrap.sh --skip-upgrade     # skip the first system upgrade
```

The script contains no secrets: the WireGuard key is generated on the node, and passwords and `.env` values never
enter it. Free-form content (files, hooks, JSON) is embedded as base64.

## Dry run and drift

`--check` changes nothing and prints one JSON line per difference (`{"step","item","want","have"}`); exit code 3
means the node deviates. spaas runs it on every node every 6 hours and shows deviations on the node page, with
actions to re-apply the profile or accept a deviation (`driftAccepted` in `nodes/<node>.yml`; items of security
steps such as sshd, firewall, fail2ban and keys cannot be accepted). You can also start a dry run on one node
(`POST /api/nodes/<node>/profile/check`) or on all nodes (`POST /api/profiles/check-all`).

On an adopted server without a script in git, the dry run renders a temporary `/etc/spaas/bootstrap-check.sh` (firewall
deferred) and deletes it afterwards.
