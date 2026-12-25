# AGENTS.md

Instructions for coding agents working on this repository. User documentation is in `docs/guide/` and on
<https://slavus.github.io/spaas/> (agents that use spaas rather than change it: start at
<https://slavus.github.io/spaas/llms.txt>).

## Layout

- `controller/`: the controller, Java 25 + Quarkus (Maven wrapper `controller/mvnw`). Packages under
  `controller/src/main/java/net/slavus/spaas/`, Flyway migrations in `controller/src/main/resources/db/migration/`.
- `controller/src/main/webui/`: the GUI, SvelteKit + Svelte 5, built into the controller by Quinoa.
  Translations: 12 catalogues in `src/lib/i18n/*.json`.
- `catalog/`: template catalogue (`index.yml`, `templates/<id>/{template.yml,compose.yml}`).
- `images/`: `caddy` and `node` images. `deploy/`: gateway (`deploy/gateway/`), node and
  `install/install.sh`.
- `dev/stack/`: local development cluster. `dev/demo/`: demo cluster with invented data (screenshots,
  catalogue E2E). `dev/release/`: release helper scripts (`release-images.sh`, `native-build.sh`, `image-state.sh`).
- `docs/guide/`: user guides (English, Markdown). Published by `site/` (Astro + Starlight), which copies them with
  `site/scripts/sync-guide.mjs`; do not edit the generated copies in `site/src/content/docs/docs/guide/`.
- Designs and implementation plans (one per feature, with Global Constraints and Review Focus that apply to every
  task of the plan) are kept locally in `.superpowers/` (ignored by git). Put one in `docs/internal/` only when it
  has to be shared in the repository.
- Contributor docs: `CONTRIBUTING.md`, `docs/guide/development.md` (setup, tests, codebase tour, request flow, locks,
  troubleshooting), `SECURITY.md`, `CHANGELOG.md` (add user-visible changes under `Unreleased`).

## Build and test

The machine has little memory. Always use these limits, and never run Maven and vitest (or any `npm test`) at the same
time.

```sh
# one test class
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Class> -DargLine=-Xmx1g -Dquarkus.http.test-port=0
# all unit tests
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -DargLine=-Xmx1g -Dquarkus.http.test-port=0
# one integration / E2E test (*IT, needs Docker; ITs are skipped by default)
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Class> -DargLine=-Xmx1g -Dquarkus.http.test-port=0

# GUI
npm --prefix controller/src/main/webui test      # vitest
npm --prefix controller/src/main/webui run check # svelte-check

# site
npm --prefix site test          # node:test; most tests read site/dist, so build first
npm --prefix site run build     # sync guides, astro build, check-dist
npm --prefix site run lint:copy # banned phrases, emoji, em dashes in site, guides, README
```

E2E tests are `controller/src/test/java/net/slavus/spaas/e2e/*E2EIT.java`. Catalogue templates are tested with
`CatalogTemplateE2EIT` against the demo cluster; the command is in `docs/guide/templates.md` (Testing a catalogue
template).

## Conventions

- Language: commit messages in English; guides, site, README, GUI English source text and comments in files that
  ship to servers (`catalog/`, `images/`, `deploy/`) in English. Existing Java comments and server-side messages
  are in Croatian. Commit format `type(scope): summary`, for example `fix(tls): ...`.
- GUI text: every key exists in all 12 catalogues (`hr.json` holds the reference key tree, `hr` and `en` are written
  by hand; tests in `src/lib/i18n/` fail on missing, unused or hard-coded text). New error codes go into
  `error-codes.txt` and every catalogue.
- REST endpoints: annotate with `@Requires` (or `@AnyUser` / `@Public`). `rbac/EndpointPolicies.java` is generated:
  `EndpointCoverageTest` fails when it differs and writes the new content to `target/EndpointPolicies.java`; copy it
  over, do not edit by hand. View-as is read-only.
- Locks: take `NodeOps` (the node) before `RepoLock` (the repository working copy), never the other way round. Apart from the
  existing commit, push and apply sequence of `ChangeService.save`, add no SSH, HTTP or other network calls while
  holding `RepoLock` (see `docs/guide/development.md`, Locks).
- Secrets: never in git in plain text (service `.env` is stored encrypted as `.env.age`), never in logs, audit entries,
  API responses or command-line arguments.
- SSH: strict host key checking; host keys are pinned, never accept unknown keys automatically.
- Catalogue templates: open source apps only (no open-core, except Gitea); image tags pinned; `sha256` of the files in
  `catalog/index.yml`; new entries start as `draft` and become `stable` only after `CatalogTemplateE2EIT` passes with
  a `<id>.probe.yml`. Full rules in `docs/guide/templates.md`.
- Naming: the node with Caddy is the gateway, the others are worker nodes. Stable keys keep the old word `edge`
  (`cluster.yml` `edgeNode` and `allowServicesOnEdge`, profile `edge`, error codes `EDGE_*`, API field `edgeNode`
  next to `gatewayNode`); do not rename them. The Docker network of the gateway comes from `cluster.yml`
  `gatewayNetwork` (`ClusterConfig.gatewayNetworkName()`: `spaas-network` on new clusters, `edge` when the key is
  absent); never hard-code a network name. New installs use `/apps` (controller `/apps/spaas`, Caddy `/apps/caddy`,
  services `/apps/<name>`, so the service names `spaas` and `caddy` are reserved); older installs keep `/opt/spaas`,
  `/services` and network `edge` (`.env` without `SPAAS_NETWORK` and `SPAAS_SELF_COMPOSE_DIR`). `GET /api/status`
  has `gatewayNode` (and the older `edgeNode`), `basePath` and `gatewayNetwork`.
- Pinned dependency versions only (no ranges), at least two weeks old.
- Site copy: no marketing phrases; `site/scripts/copy-lint.mjs` lists the banned words.
- Tests first: write the failing test, see it fail, then implement.

## Docker hygiene

Everything you create carries a label (the demo uses `net.slavus.spaas.demo=1`) and is removed only by that label or
by name (`dev/demo/down.sh`, `dev/stack/down.sh`). Never run `docker system prune`, `docker image prune` or
`docker builder prune`: the host runs other projects. Do not touch the `spaas-dev` stack or containers that are not
yours.

## Demo and dev clusters

```sh
dev/stack/up.sh    # dev cluster, GUI on http://localhost:5173 (see dev/stack/README.md)
dev/demo/up.sh     # demo cluster, GUI on http://127.0.0.1:18080; dev/demo/smoke.sh checks it
dev/demo/down.sh   # removes only what carries the demo label
```
