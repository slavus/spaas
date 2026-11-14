# Product Hunt

Not posted. Prepared for later; the owner launches it by hand.

## Title

spaas: a cluster for people who'd rather not run a cluster

Tagline (60 characters max): Docker Compose in git, deployed to servers you can afford

## Body

spaas is a small, self-hosted platform for running Docker Compose services on a few Linux servers.

Keep your compose files in git. spaas deploys them over SSH, routes HTTPS through Caddy, links your servers with
WireGuard and backs services up with restic. The web GUI shows the cluster, metrics, logs, backups and any drift
from git, in 12 languages.

It is free and open source (Apache-2.0), sends no telemetry and needs no account. Everything stays plain files, so
you can always run your services without it.

First comment from the maker:

We had a few VPSes and did not want Kubernetes for them. spaas is the tool we wanted: simple enough to understand
in an afternoon, and easy to walk away from. We would love feedback on the setup wizard and the docs.

Links: https://slavus.github.io/spaas/ and https://github.com/slavus/spaas

Gallery: the social card from site/public/og/default.png, then screenshots from the press kit (topology, services,
deploy-diff, backups, logs-live).

## Community rules

- Launch at 00:01 Pacific time; the day runs on Pacific time.
- Do not ask for upvotes, in the post or elsewhere. Ask people to try it and comment.
- The maker must be a real account; use the @slavus GitHub identity, no personal name in the listing.
