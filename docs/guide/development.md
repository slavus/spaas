# Development

How to set up a development environment for spaas, run the tests, and find your way around the code. How to send a
change (issues, branches, commits, pull requests) is in
[CONTRIBUTING.md](../../CONTRIBUTING.md); the short version for coding agents is [AGENTS.md](../../AGENTS.md).

## Prerequisites

| Tool | Version | Used for |
|---|---|---|
| Java (JDK) | 25 | the controller (`maven.compiler.release` 25). The Maven wrapper `controller/mvnw` downloads Maven itself |
| Node.js and npm | 24 (CI uses 24.22.1) | the GUI and the website. Quinoa installs its own Node 24.22.1 for the GUI build inside Maven |
| Docker with compose | a current release | the dev and demo clusters, integration and E2E tests, image builds |
| git, ssh-keygen | any | `dev/stack/up.sh` checks for them |
| curl, jq | any | `dev/demo/up.sh` checks for them |
| restic | 0.16 or newer, at `/usr/local/bin/restic` (or set `spaas.restic-binary`) | backup maintenance (check, prune) when the controller runs on the host, as in the dev stack |
| WireGuard kernel module | loaded on the host | the demo cluster (`modprobe wireguard`) |
| strace, jq, wget | any | a few controller unit tests (`CollectorScriptTest`); CI installs them |
| ffmpeg (`ffprobe`), zip, unzip | any | some website tests (demo video, press kit) |

Linux is the tested platform. The native controller image needs about 7 GB of free memory and 15 GB of Docker disk
(see [Images and releases](release.md#building-locally)); nothing else needs that much.

### Memory limits

The project is developed on a machine with little memory. Always pass these limits to Maven, and never run Maven and
the npm tests (vitest, site tests) at the same time:

```sh
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -DargLine=-Xmx1g -Dquarkus.http.test-port=0
```

`MAVEN_OPTS` limits Maven itself, `-DargLine=-Xmx1g` the forked test JVM, and `-Dquarkus.http.test-port=0` picks a
free port, so tests do not clash with a running dev controller. `dev/stack/up.sh` and `dev/demo/up.sh` call Maven
too; prefix them with `MAVEN_OPTS=-Xmx768m` (the demo script sets that default itself).

## Three ways to run the controller

| Mode | Command | What you get |
|---|---|---|
| `quarkus:dev` alone | `cd controller && ./mvnw quarkus:dev` | No Docker and no real servers. The `dev` profile fakes the nodes (`net.slavus.spaas.dev`): commands are logged and answered, a local bare repository is created in `controller/target/dev-remote/`. Good for GUI and API work |
| Dev stack | `dev/stack/up.sh` | One real node (a Docker-in-Docker gateway with sshd), Caddy, a restic rest-server and an optional OpenLDAP, with the controller on the host in `quarkus:dev` (profile `stack`) and live reload. See [dev/stack/README.md](../../dev/stack/README.md) |
| Demo cluster | `dev/demo/up.sh` | Three real nodes (gateway and two workers) with invented data and 30 days of history, the controller installed with `install.sh` from the JVM image. Used for screenshots and catalogue E2E tests. See [dev/demo/README.md](../../dev/demo/README.md) |

In the first two modes the GUI is served by Vite on <http://localhost:5173> (sign in as `admin` /
`admin-lozinka-dev`) and the API by Quarkus on port 8080; Vite forwards `/api` to it. Pages opened on :8080 are
redirected to :5173. The demo prints its URL (default <http://127.0.0.1:18080>) and a generated password.

The development accounts of the dev stack and the demo are listed in the [README](../../README.md#development-accounts).
They are for these local clusters only.

## Running the tests

Write the failing test first, see it fail, then implement. Commands, from the repository root:

```sh
# controller: one test class, or all unit tests
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -Dtest=<Class> -DargLine=-Xmx1g -Dquarkus.http.test-port=0
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test -DargLine=-Xmx1g -Dquarkus.http.test-port=0

# controller: one integration or E2E test (*IT, needs Docker; ITs are skipped by default)
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml verify -DskipITs=false -Dit.test=<Class> -DargLine=-Xmx1g -Dquarkus.http.test-port=0

# GUI
npm --prefix controller/src/main/webui ci
npm --prefix controller/src/main/webui test       # vitest
npm --prefix controller/src/main/webui run check  # svelte-check

# website (most tests read site/dist, so build first)
npm --prefix site ci
npm --prefix site run build      # sync the guides, generate the reference, astro build, check-dist
npm --prefix site test
npm --prefix site run lint:copy  # banned phrases, emoji and em dashes in the site, guides and README
```

- Unit tests live next to the code they test, in `controller/src/test/java/net/slavus/spaas/<package>/`.
- E2E tests are `controller/src/test/java/net/slavus/spaas/e2e/*E2EIT.java`. They start their own Docker-in-Docker
  nodes, label everything they create and remove it by name. Each IT class runs in its own JVM.
- Catalogue templates are tested by `CatalogTemplateE2EIT` against a running demo cluster; the command and the
  probe file format are in [Service templates](templates.md#testing-a-catalogue-template).
- Some unit tests guard the documentation: `DocsConsistencyTest` checks relative links and anchors in the README and
  the guides, that every `install.sh` flag is described in `install.md` and that every guide is in the website's
  sidebar. The site tests (`site/test/guides.test.mjs`) require that bold text in a guide is a real GUI label from
  `en.json`, so use `*italics*` for emphasis.

### What CI runs

| Workflow | When | Runs |
|---|---|---|
| `ci` (`.github/workflows/ci.yml`) | every pull request | controller unit tests (Java 25, with `CI=true`), GUI `npm test` and `npm run check`, Trivy scan of the repository (dependencies, Dockerfiles, compose files, secrets; fails on CRITICAL and HIGH with a fix, exceptions in `.trivyignore`) |
| `changelog` (`.github/workflows/changelog.yml`) | every pull request, also when a label changes | `logchange:lint`; a change to `controller/`, `images/`, `deploy/` or `catalog/` must add an entry in `changelog/unreleased/` (skipped for Dependabot and the label `no-changelog`) |
| `site` (`.github/workflows/site.yml`) | every pull request; pushes to `main` that touch the site, guides, brand or README; tags `v*` | site build, `npm test`, `lint:copy`, Lighthouse (mobile and desktop: performance at least 0.95, the other categories at least 0.98); deploys GitHub Pages from `main` and tags |
| `release` (`.github/workflows/release.yml`) | tags `v*` | tests, images for amd64 and arm64, Trivy scan of every image before it is published, GitHub release with JReleaser |

Integration and E2E tests do not run in CI; run the ones that cover your change locally. Lighthouse runs locally
with `site/scripts/lhci-local.sh` after a site build.

## Codebase tour

### Repository layout

| Path | Content |
|---|---|
| `controller/` | The controller: Java 25, Quarkus, Maven wrapper `controller/mvnw`. Also the CLI (`spaas init`) |
| `controller/src/main/java/net/slavus/spaas/` | Java packages, listed [below](#controller-packages) |
| `controller/src/main/resources/` | `application.properties` (profiles `dev`, `stack`, `test`), Flyway migrations, built-in node profiles, provisioning scripts, built-in templates |
| `controller/src/main/webui/` | The GUI: SvelteKit with Svelte 5, built into the controller by Quinoa |
| `controller/src/main/docker/` | `Dockerfile.native` (release image) and `Dockerfile.jvm` (E2E tests and the demo) |
| `catalog/` | Template catalogue: `index.yml` and `templates/<id>/{template.yml,compose.yml}` |
| `images/` | `caddy` (Caddy with DNS plugins and the L4 module) and `node` (backup scheduler, restic, metrics collector) |
| `deploy/` | Compose files for the gateway (`deploy/gateway/`) and the nodes (`deploy/node/`), and `install/install.sh`; see [deploy/README.md](../../deploy/README.md) |
| `dev/stack/`, `dev/demo/` | Local development cluster and demo cluster |
| `dev/release/` | Release helpers: `prepare.sh`, `release-images.sh`, `native-build.sh`, `image-state.sh` |
| `docs/guide/` | User guides in Markdown (this file included); the website copies them |
| `site/` | The website (Astro and Starlight): home, catalogue, comparison, press kit, the guides and a generated reference |
| `brand/` | Logo, banners and social preview |

### Controller packages

One line per package under `controller/src/main/java/net/slavus/spaas/`. Java comments and server-side messages are
in Croatian.

| Package | What it does |
|---|---|
| `adopt` | Discovers existing compose projects and Caddy on a node and imports them into git without changing the node, then converts them to managed services |
| `agent` | Separate HTTP listener (port 7080) for node agents: pushed metric samples and Docker events |
| `api` | JAX-RS resources under `/api` for the GUI, DTOs in `api/dto`, error mapping |
| `attention` | One "needs attention" list from all sources (drift, failed applies, service problems), for the GUI and notifications |
| `auth` | Sign-in (local argon2id accounts or external), TOTP, sessions, login throttling, breakglass account, audit log |
| `backup` | restic backups per service: plans from `app.yml` and compose labels, generated scripts, targets, restore and verification, controller backup |
| `caddy` | Renders the Caddyfile from the services and routes, applies and validates it on the gateway, L4 ports and the gateway firewall |
| `change` | The change flow: validate, commit, push and apply a service; `RepoLock`, moves between nodes, removal, settings |
| `compose` | Parses and validates compose files against the platform rules, imports user compose files |
| `db` | SQLite transaction helper (`BEGIN IMMEDIATE`) |
| `deploy` | Applies a service on its node: directories, files, image pull, start order, health waits; service actions |
| `dev` | Fakes for `quarkus:dev` (profile `dev`): node executor, remote repository, host keys; GUI redirect for `dev` and `stack` |
| `dns` | Checks that a custom domain points at the gateway before it is saved (warning only) |
| `drift` | Compares files on the nodes, Caddy and node settings with git |
| `i18n` | Supported GUI languages (must match `languages.ts` in the GUI) |
| `init` | `spaas init` and the shared cluster initialisation used by the setup wizard |
| `jobs` | Long-running jobs on virtual threads, with steps shown in the GUI |
| `ldap` | External LDAP or AD directory: authentication, group mapping, periodic sync |
| `logs` | Live service logs over SSE (`docker compose logs -f`) with rate limits and permission rechecks |
| `metrics` | Reads collector samples from the nodes, stores and rolls them up in `metrics.db`, certificate expiry |
| `net` | Network mode switch between WireGuard and the Swarm overlay, public address, preflight checks |
| `node` | SSH execution on nodes (`SshNodeExecutor`, pinned host keys) and `NodeOps`, the per-node lock |
| `notify` | E-mail and webhook notifications for attention items |
| `osupdate` | OS updates and reboots of nodes, rolling over the cluster in batches |
| `provision` | Node preparation: profiles, the generated `bootstrap/<node>.sh` script, distro detection, cluster SSH keys, profile drift |
| `rbac` | Roles, permissions and grants; `@Requires`, `@AnyUser`, `@Public`, the authorization filter and the generated `EndpointPolicies` |
| `repo` | The cluster git repository: JGit working copy, `cluster.yml`, `nodes/*.yml` and `app.yml` models, repository format migrations (`repo/migrations`) |
| `routes` | External routes (`routes/<name>.yml`) and WireGuard peers outside the cluster |
| `secrets` | age encryption of `.env.age` and other secrets, recipients, key rotation and re-encryption |
| `setup` | The first-run setup wizard (`/api/setup`) |
| `sync` | Follows the remote: fast-forward and apply what changed (`RepoWatcher`), push webhooks |
| `system` | Version, startup readiness and self-upgrade of the controller |
| `templates` | Built-in and external template catalogues, template rendering |
| `tls` | Delivers certificates from Caddy to apps that need them as files |
| `upgrade` | Service image upgrades: registry tags, pulls, rollback, Postgres major upgrades |
| `wg` | WireGuard star topology towards the gateway: keys, addresses, peers |

Top-level classes: `SpaasImages` (tags and build-context hashes of `spaas-node` and `spaas-caddy`, read by the release
scripts), `ImagePrefixCheck` and `NativeReflection` (types registered for the native image).

### GUI

`controller/src/main/webui/` is a static SvelteKit app (adapter-static, SPA fallback) with Svelte 5 runes:

- `src/routes/`: pages (`services`, `nodes`, `routes`, `backups`, `traffic`, `history`, `jobs`, `settings`, `setup`,
  `login`, `new`).
- `src/lib/`: components and logic, with `api.ts` as the client of the controller's REST API; feature folders such
  as `services/`, `nodes/`, `settings/`, `backup/`, `charts/` and `ui/`. Tests are `*.test.ts` next to the code
  (vitest with jsdom).
- `src/lib/i18n/`: the 12 catalogues (`<lang>.json`), `languages.ts`, `error-codes.txt` and the tests that fail on
  missing, unused or hard-coded text. See [Translations](translations.md).

### Database migrations

The controller keeps runtime state in two SQLite databases under its state directory, both migrated by Flyway at
startup:

- `spaas.db`: migrations in `controller/src/main/resources/db/migration/` (`V<n>__<name>.sql`);
- `metrics.db`: migrations in `controller/src/main/resources/db/metrics/`.

Add a new file with the next number; never change a migration that has been released. The format of the cluster
git repository has its own versioned migrations in `repo/migrations` (see
[Repository format](repo-format.md#format-versions)).

### How a change flows

Saving a service in the GUI, as an example:

1. The GUI (`src/lib/api.ts`) sends the request to a resource in `api/`, for example `ServiceResource`.
2. The session filter and `rbac/AuthorizationFilter` check the permission declared with `@Requires` on the method
   (through the generated `EndpointPolicies`). A method without a policy gets 403.
3. `change/ChangeService.save` takes `NodeOps` for the target node, then `RepoLock`, and in that order: fetch and
   fast-forward, check that the head is still the one the GUI saw (otherwise 409), validate the compose file and the
   domain, encrypt the `.env`, render the Caddyfile, then commit and push.
4. With "apply", the same sequence applies the service on its node over SSH (`deploy/ServiceDeployer`) and the
   Caddyfile on the gateway (`caddy/CaddyApplier`).
5. After both locks are released, the gateway firewall and the backup schedule follow the saved state.

A commit pushed to the repository from outside takes the other path: `sync/RepoWatcher` (or a push webhook) fetches
it and applies the services whose files changed. Long operations (node preparation, upgrades, restores, moves) run as
jobs in `jobs/JobService` and report their steps to the GUI.

### Locks

- `NodeOps` (package `node`): one operation at a time on a node that stops containers or restarts it.
- `RepoLock` (package `change`): one sequence at a time on the controller's git working copy.

Always take `NodeOps` before `RepoLock`, never the other way round; under `RepoLock` the code only tries `NodeOps`
without waiting. Apart from the commit, push and apply sequence of `ChangeService` shown above, do not add SSH, HTTP
or other network calls under `RepoLock`: work that talks to nodes or other servers runs before the lock is taken or
after it is released.

### Releases

The version is in `controller/pom.xml` (and in the root `pom.xml`, which only holds the logchange plugin).
`dev/release/prepare.sh <version>` sets it, moves the changelog entries to `changelog/v<version>/` and creates the
release commit and the tag `v<version>`; pushing the tag starts `.github/workflows/release.yml`, which runs the
tests, builds the images for amd64 and arm64 on GHCR, scans them with Trivy and creates the GitHub release with
`install.sh`. Every change in `images/node` or
`images/caddy` needs a new tag and context hash in `SpaasImages` (`SpaasImagesTest` checks this). Every change adds
an entry in `changelog/unreleased/`; [CHANGELOG.md](../../CHANGELOG.md) is generated from `changelog/` (see
[CONTRIBUTING.md](../../CONTRIBUTING.md#changelog-entries)). Details: [Images and releases](release.md).

## Troubleshooting

| Problem | What to do |
|---|---|
| Maven or a test JVM runs out of memory, or the machine swaps | Use the limits from [Memory limits](#memory-limits) and run one build at a time |
| `EndpointCoverageTest` fails after you add or change an endpoint | It writes the expected file to `controller/target/EndpointPolicies.java`; copy it over `rbac/EndpointPolicies.java`. Do not edit that file by hand |
| GUI tests fail on missing, unused or hard-coded text | Add the key to all 12 catalogues (`npm --prefix controller/src/main/webui run i18n:missing` lists what is missing), and use `t()` instead of literal text |
| `CollectorScriptTest` is skipped or fails | Install `strace`, `jq` and `wget` |
| Site tests fail on the demo video or the press kit | Install `ffmpeg` (for `ffprobe`), `zip` and `unzip`, and build the site before testing |
| `dev/stack/up.sh` cannot bind port 80, 443 or 2222 | Set `SPAAS_DEV_HTTP_PORT`, `SPAAS_DEV_HTTPS_PORT` or `SPAAS_DEV_SSH_PORT` |
| Vite does not start: port 5173 in use | Stop the other process; the port is fixed (`strictPort`) because Quarkus forwards to it |
| A GUI page breaks on :8080 in dev mode | Open the GUI on :5173; Quarkus rejects the `[ ]` in SvelteKit's dev paths |
| The dev stack is in a strange state | `dev/stack/down.sh --reset` deletes `dev/stack/.data` and starts over |
| `dev/demo/up.sh` stops with a WireGuard error | `modprobe wireguard` on the host |
| The demo's `compose up` fails on the network | Its subnet `10.251.80.0/24` overlaps an existing Docker network; see [dev/demo/README.md](../../dev/demo/README.md#hygiene) |

Clean up only what the scripts created: `dev/stack/down.sh` and `dev/demo/down.sh` remove by label and name. Do not run
`docker system prune`, `docker image prune` or `docker builder prune`; they also remove other projects' images and
build cache.
