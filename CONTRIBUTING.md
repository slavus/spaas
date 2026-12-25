# Contributing to spaas

Thanks for helping. This file covers how to get in touch, report problems and send changes. How to set up a
development environment, run the tests and find your way around the code is in the
[Development guide](docs/guide/development.md). The conventions in short, for people and coding agents, are in
[AGENTS.md](AGENTS.md); user documentation is in [docs/guide/](docs/guide/) and on <https://slavus.github.io/spaas/>.

By contributing you agree that your work is licensed under the [Apache License 2.0](LICENSE), and you follow the
[Code of Conduct](CODE_OF_CONDUCT.md).

## Getting in touch

All discussion happens in [GitHub issues](https://github.com/slavus/spaas/issues):

- Bug: use the *Bug report* form. Include the spaas version (GUI footer or `GET /api/status`), the server OS and
  Docker version, the steps to reproduce and logs without secrets.
- Feature or improvement: use the *Feature request* form and describe the problem before the solution. For larger
  changes, wait until the design is agreed in the issue before you write code.
- Question: use the *Question* form, after checking the [guides](https://slavus.github.io/spaas/docs/).
- Security problem: never in a public issue. Report it privately as described in [SECURITY.md](SECURITY.md).

Issues labelled `good first issue` or `help wanted` are good places to start. Corrections of the machine-translated
GUI languages are welcome too; see [Translations](docs/guide/translations.md).

## Making a change

1. Fork the repository and create a branch from `main`, named `<type>/<short-description>` with the same types as
   commits, for example `fix/wildcard-renewal` or `docs/backup-restore`.
2. Set up the environment and run the tests as described in the [Development guide](docs/guide/development.md).
3. Write the failing test first, see it fail, then implement. Every change comes with tests.
4. Add a line under `## [Unreleased]` in [CHANGELOG.md](CHANGELOG.md) for every user-visible change, and update the
   guides in `docs/guide/` when behaviour changes.
5. Run the checks for the parts you touched (below) and open a pull request against `main`. The template asks what
   changed and why, and how you tested it; link the issue (`Fixes #123`).

### Commits

- Messages in English, in the form `type(scope): summary`, for example `fix(tls): renew wildcard certificates`.
  Types: `feat`, `fix`, `docs`, `test`, `refactor`, `perf`, `build`, `ci`, `chore`. The scope is the area, often the
  controller package or the directory (`backup`, `caddy`, `gui`, `site`, `catalog`).
- One logical change per commit; keep pull requests focused.

### Checks to run before you push

| You changed | Run |
|---|---|
| Java code | the unit tests of the affected classes, then all unit tests (Maven commands with the memory limits in the [Development guide](docs/guide/development.md#running-the-tests)); an E2E test (`*E2EIT`) when you change what happens on a node |
| GUI | `npm --prefix controller/src/main/webui test` and `npm --prefix controller/src/main/webui run check` |
| Guides, README, site | `npm --prefix site run build`, `npm --prefix site test` and `npm --prefix site run lint:copy` |
| Catalogue templates | `CatalogTemplateE2EIT` on the demo cluster, see [Service templates](docs/guide/templates.md#testing-a-catalogue-template) |

Do not run Maven and the npm tests at the same time; the memory limits are explained in the Development guide.

CI runs on every pull request: the `ci` workflow runs the controller unit tests, vitest and svelte-check, and the
`site` workflow builds the website and runs its tests, the copy lint and Lighthouse. Integration and E2E tests do
not run in CI, so say in the pull request which ones you ran.

## Rules for changes

- GUI text: every key exists in all 12 catalogues in `controller/src/main/webui/src/lib/i18n/` (`hr.json` holds the
  reference key tree; `hr` and `en` are written by hand, the others are machine translations). Tests fail on
  missing, unused or hard-coded text. New error codes go into `error-codes.txt` and every catalogue. See
  [Translations](docs/guide/translations.md).
- REST endpoints are annotated with `@Requires` (or `@AnyUser` / `@Public`). `rbac/EndpointPolicies.java` is
  generated: when it is out of date, `EndpointCoverageTest` fails and writes the new content to
  `controller/target/EndpointPolicies.java`; copy that file over, do not edit it by hand. View-as mode is read-only.
- Database changes are new Flyway migrations in `controller/src/main/resources/db/migration/` (or `db/metrics/` for
  the metrics database); released migrations are never changed.
- Dependencies use pinned versions only (no ranges), at least two weeks old. GitHub Actions are pinned by commit SHA.
- Language: commit messages, guides, the site, the README, GUI source text and comments in files that ship to
  servers (`catalog/`, `images/`, `deploy/`) are in English. Existing Java comments and server-side messages are in
  Croatian.
- Guides, the site and the README follow the copy rules in `site/scripts/copy-lint.mjs` (no marketing phrases,
  emoji or em dashes). In guides, bold text is reserved for GUI labels.
- Naming: the node with Caddy is the gateway, the others are worker nodes. Stable keys keep the old word `edge`
  (`edgeNode`, profile `edge`, error codes `EDGE_*`); do not rename them. Never hard-code the gateway's Docker
  network name or the `/apps` paths; see [AGENTS.md](AGENTS.md#conventions).
- Catalogue templates: open source apps only, pinned image tags, `sha256` in `catalog/index.yml`, new entries start
  as `draft`; see [Service templates](docs/guide/templates.md).
- Docker: everything the dev scripts and tests create carries a label and is removed only by that label or by name.
  Never add `docker system prune`, `docker image prune` or `docker builder prune` to the project's scripts.

### Security rules

- Secrets never go into git in plain text (service `.env` files are stored encrypted as `.env.age`), and never into
  logs, audit entries, API responses or command-line arguments.
- SSH uses strict host key checking with pinned host keys; never accept unknown keys automatically.
- Locks: take `NodeOps` (the node) before `RepoLock` (the repository working copy), and add no network calls while
  holding `RepoLock`. See [Locks](docs/guide/development.md#locks).

## Releases

Releases are cut by the maintainer from a tag `v<version>`; the process is in
[Images and releases](docs/guide/release.md#releasing).
