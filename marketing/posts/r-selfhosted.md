# r/selfhosted

Not posted. Prepared for later; the owner posts it by hand.

## Title

spaas: a small PaaS for Docker Compose on your own servers, state in git, web GUI (Apache-2.0)

## Body

We run a few services on a few cheap VPSes, and we got tired of SSHing into each one. spaas is what came out of it.

- You keep compose files in a git repository. spaas deploys them to your nodes over SSH.
- One gateway server runs Caddy for HTTPS and the controller. Nodes talk over WireGuard.
- Backups with restic to any S3 bucket (Garage works), restores from the GUI.
- Metrics, live logs, alerts, and a warning when a node no longer matches git.
- Templates for common apps, and you can adopt compose projects that already run on a server.
- Users and roles, optional external LDAP. No telemetry, no account, no cloud.

Install on the gateway server:

```sh
curl -fsSL https://github.com/slavus/spaas/releases/latest/download/install.sh | sh
```

Everything stays plain files, so you can stop using spaas and keep running your services by hand. The docs have a
page on exactly that.

Screenshots and docs: https://slavus.github.io/spaas/
Code: https://github.com/slavus/spaas

Happy to answer questions, and to hear what is missing.

## Community rules

- Self-promotion is allowed for self-hosted, open source projects, but read the current sidebar rules first and
  check whether there is a weekly thread for new projects.
- Use the right flair (usually "Release" or "Product Announcement").
- Say clearly that you are the author. Answer comments; do not cross-post the same text to many subreddits at once.
