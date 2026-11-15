# Getting started

This guide takes you from an empty server to the first running service. It takes about fifteen minutes, most of it
waiting for Docker and Let's Encrypt.

You start with one server. It becomes the gateway: it runs Caddy, the spaas controller and, for now, your services
too. Workers can be added later without reinstalling anything. [Architecture and concepts](architecture.md) shows
what runs where and how a cluster grows.

You need:

- one Linux server for the gateway (Ubuntu 22.04 or 24.04, Debian 12, Rocky Linux 9 or AlmaLinux 9) with root SSH
  access by key;
- a domain whose wildcard record (`*.example.com`) points to that server, or no domain at all if you only want to try
  spaas with the internal CA;
- an empty git repository reachable over SSH (GitHub, GitLab, Gitea or your own server).

## 1. Install

As root on the server:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

The script checks the server first and changes nothing if a check fails. It then installs Docker (only if it is
missing), starts the controller in setup mode and prints an SSH tunnel command and a setup link. All options and what
the script touches are in [Installing spaas](install.md).

## 2. Run the setup wizard

The wizard is reachable only through the tunnel. On your own computer:

```sh
ssh -L 8080:127.0.0.1:8080 root@<server>
```

Then open the printed `http://localhost:8080/setup#<token>` link.

![The first step of the setup wizard, asking for the base domain and the email for Let's Encrypt.](screen:setup-wizard)

The wizard has five steps:

1. **Domain and TLS**: the base domain and the email for Let's Encrypt. Pick **Let's Encrypt (wildcard via the DNS
   provider)** for a real domain or **Internal CA (testing, no DNS)** to try things out.
2. **DNS**: the API token of your DNS provider (Hetzner, Cloudflare or Route 53). It is stored only in Caddy's `.env`
   on the gateway, never in git.
3. **Git repository**: the SSH URL of the empty repository. Add the key the wizard shows as a deploy key with write
   access, click **Get fingerprint**, compare it with the one your git host publishes, then **Check access**.
4. **Administrator and language**: the password of the local `admin` account and the default language.
5. **Review**, then **Set up**.

Nothing is written to the repository before every check passes. The controller then restarts and the wizard opens the
login page.

## 3. Log in

The GUI is now at `https://spaas.<base domain>`. Log in as `admin`.

![The spaas sign-in page with a username and password form.](screen:login)

Local accounts need a second factor. On the first login spaas shows a QR code for an authenticator app (Aegis, Google
Authenticator or any TOTP app). Scan it, enter the first code and click **Enrol and log in**. From then on every login
asks for the 6 digits.

## 4. Create the first service

Click **New service** in the header. The wizard has four steps:

1. **1. Source**: a template from the catalogue or **Own compose.yml**. With your own compose spaas shows what it
   changed (volumes under `_data`, networks, limits, backup labels) before anything is saved.
2. **2. Basics**: the **Service name**, whether to **Expose** it through Caddy, and the **Subdomain**. A name without
   a dot becomes a subdomain of the base domain; a name with a dot is your own domain.
3. **3. Placement**: the server. With only the gateway there is one choice.
4. **4. Review**: the compose, the Caddy route, the backup plan and the commit message.

**Create, commit and start** commits the service to git, pushes it and starts it on the server. If the template
generates administrator passwords, they are shown once, right then. Copy them into your password manager: afterwards
they only exist encrypted in `.env.age`.

HTTPS, the template's own setup commands and the first backup run as a job. The wizard links to it, so you can follow
its steps and log.

## 5. Look around

The **Overview** page now shows the gateway, Caddy and your service.

![The overview page with the cluster topology: Caddy on the gateway routing to services on two servers.](screen:topology)

Next steps:

- [Services](services.md): editing compose and `.env`, drift, start and stop.
- [Nodes](nodes.md): adding worker servers.
- [Maintenance](maintenance.md): what to look after once it runs.
- [Backup and restore](backup-restore.md): setting an offsite target, so backups survive the loss of a server.
- [Users and access](users-access.md): accounts for the rest of the team.
- [LDAP](ldap.md): log in with an existing directory instead of, or next to, local accounts.
