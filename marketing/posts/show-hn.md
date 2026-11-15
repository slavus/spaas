# Show HN

Not posted. Prepared for later; the owner posts it by hand.

## Title

Show HN: spaas, Docker Compose in git deployed to a few cheap servers

## Body

Hi HN. spaas is a small self-hosted platform for running Docker Compose services on servers you rent yourself.
We built it because we had a handful of VPSes, a pile of compose files and no wish to run Kubernetes for them.

How it works: one controller runs on a gateway server. The whole desired state lives in a git repository (compose
files plus a little YAML). The controller prepares the nodes over SSH, links them with WireGuard, routes HTTPS
through Caddy, backs services up with restic and shows drift when someone edits a node by hand.

What it does not do: autoscaling, multi-region, or anything that needs a control plane of its own. If spaas
disappears, you still have plain compose projects on plain servers, and the docs explain how to run them by hand.

It is Java (Quarkus) on the controller and SvelteKit for the GUI, Apache-2.0, no telemetry. The site has screenshots
from a demo cluster and a row-by-row comparison with Coolify, Dokploy, Dokku, CapRover, Portainer and Kubernetes,
including the rows where they do better.

Site: https://slavus.github.io/spaas/
Code: https://github.com/slavus/spaas

We would like to hear where it breaks for you.

## Community rules

- Show HN is for things people can try. Link the repo or the install docs, not a landing page with a sign-up.
- Title starts with "Show HN:", no superlatives, no marketing language. Keep the product name lowercase as it is.
- Post it as the author and stay in the thread to answer. Do not ask anyone to upvote.
- https://news.ycombinator.com/showhn.html
