# Adopting an existing server

You probably already have a VPS running a few compose projects. spaas can take it over without reinstalling it and
without a maintenance window: first it only looks, then it copies the projects into git, and only when you ask does it
move them into its own layout. Each step can be stopped or rolled back.

To install spaas on a server that already runs things (as the gateway), see
[Installing spaas](install.md#existing-server). This guide is about adding such a server as a node.

## 1. Add the server

Nodes → **Add node**, then choose **already prepared server: no changes**.

![The add node wizard set to an already prepared server, with its name, address and SSH user.](screen:adopt-server)

The server needs Docker and root login with a key. Add the **Controller key** the wizard shows to
`/root/.ssh/authorized_keys` on the server, enter the name and address, and click **Check the key**. Compare the
**Host key fingerprint** with the one on the server:

```sh
ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub
```

Then **Add node**. Only `spaas-node` is installed. Nothing else on the server changes: no packages, no firewall, no
SSH settings.

## 2. Look at what is there

The node page gets an **Adoption** tab. Discovery reads the server over SSH and changes nothing:

- **compose projects** with their directory and containers;
- **standalone containers** started with `docker run` (these cannot be adopted);
- a **reverse proxy**, if one is running;
- the system: OS, firewall, free disk, `authorized_keys`, volumes;
- **risks**, each marked **dangerous**, **warning** or **information**.

## 3. Adopt a project into git

**Adopt** on a project copies its compose files and `.env` into git as an adopted service. The project keeps running
from its original directory exactly as before; nothing on the server changes. Any `.env` lines that could not be
carried over are listed.

An adopted service shows up in the GUI with a dashed frame and the state **adopted, not converted**. You get its logs
and the **Original files** tab (read only copies), and drift detection: if someone edits the files on the server, the
change comes back into git.

## 4. Convert

**Convert** on the service page moves the project into spaas: its own directory under the base path, data under
`_data`, a Caddy route instead of published ports, and a backup plan.

If you [keep your own Caddy](caddy.md#keep-your-own-caddy), first remove the site that points to this project from your
Caddyfile and reload your Caddy; the domain does not answer from then until the conversion finishes.

1. Choose the **Domain** (or none) and the **Exposed container**.
2. **Show the plan**: the new `compose.yml`, which data moves where, and which published ports are kept until the
   conversion finishes.
3. **Start the conversion** and confirm.

The service stops briefly while its data is copied. A safety copy is made first; if anything fails, the original
project is started again as it was. If the conversion was interrupted (for example by a controller restart), **Roll
back the conversion** starts the original project.

## 5. Harden, step by step

A new server from the wizard gets the full node profile at once. An adopted one does not, because its existing
services must keep working. The **Hardening** tab offers the same changes as separate steps: cluster SSH keys,
fail2ban, a firewall audit that only logs, a firewall that denies what the audit did not see, turning off password
login, and the profile script.

Every step says what it changes and what could go wrong, asks for confirmation, and saves a copy of the files it
touches on the server. **roll back** restores that copy. **skip** marks a step as deliberately left out.
