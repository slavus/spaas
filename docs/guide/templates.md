# Service templates

The New service wizard offers templates. Sources, in increasing priority:

1. **built-in**: only `garage` (S3 storage for internal use);
2. *catalogues*: external git repositories listed in `cluster.yml` (`catalogs`); a template is vendored into the
   cluster repository before use;
3. *own templates* in the cluster repository, `templates/<id>/`. A template in the repository overrides a built-in
   one with the same id. A broken template in the repository is shown with its error and never silently replaced by
   the built-in one.

A service made from a template is an ordinary service: it shows up in the services list like any other and can be
edited, backed up and upgraded the same way.

![The first step of the New service wizard. The built-in Garage template with its minimum RAM, and a card for your own compose.yml.](screen:new-service)

A template is a directory `<id>/` (the id is the directory name, a valid service name) with two files:
`template.yml` and `compose.yml`.

## `compose.yml`

The compose file must follow the rules every spaas service follows (checked when the template is read and again when
the service is saved):

- every volume is a bind mount under `./_data/<dir>`;
- no published ports (spaas adds the wg publish itself on workers);
- every container is on the network `internal`; only the exposed container is also on `spaas-network` (`external: true`);
- `env_file: .env` and `restart: unless-stopped` on every container;
- `deploy.resources.limits` (cpus, memory) on every container;
- the label `spaas.backup` on every container: `postgres`, `mariadb`, `redis`, `sqlite`, `files` or `none`; for
  `sqlite` also `spaas.backup.sqlite: <path>`;
- no `container_name`, `extends`, `include` or YAML merge keys.
- optional certificate delivery with the labels `spaas.tls.name`, `spaas.tls.dir`, `spaas.tls.format` and
  `spaas.tls.reload` plus a read-only mount of `./_data/certs/<first name>` ([TLS certificate delivery](tls-delivery.md));
  names must be `${domain}`, its subdomains or the `sni` of the template's L4 routes.

`${name}` (service name) and `${domain}` (service domain) are replaced when the service is created. Secrets are never
in `compose.yml`: it goes to git in plain text.

## `template.yml`

Unknown keys and duplicate keys are errors.

```yaml
name: Garage                          # shown in the wizard
description: S3 for internal use, small footprint
expose: {container: garage, port: 3900}   # optional; without it the service has no domain
backup:
  mode: app-stop                      # online | app-stop | full-stop
  pre: []                             # backup hooks (see below)
  post: []
secrets: [GARAGE_RPC_SECRET:hex, GARAGE_ADMIN_TOKEN]
env:                                  # goes to the service's .env (encrypted in git)
  GARAGE_RPC_SECRET: ${secret:GARAGE_RPC_SECRET}
  GARAGE_ADMIN_TOKEN: ${secret:GARAGE_ADMIN_TOKEN}
credentials: [GARAGE_ADMIN_TOKEN]     # shown once in the wizard
minMemoryMb: 256
firstRunWarning: false
notes: text shown after creation
postInstall:                          # commands run once the service is healthy
  - {container: app, user: www-data, command: [php, occ, maintenance:repair]}
```

| Key | Meaning |
|---|---|
| `secrets` | Secrets generated when the service is created: `KEY` gives 32 characters `[A-Za-z0-9]`, `KEY:hex` gives 64 hex characters. Names are `[A-Z][A-Z0-9_]*`. Every declared secret must be used, and every used one declared |
| `env` | Environment of the service. A secret appears only as `${secret:KEY}`; a literal secret is refused. `${name}`, `${domain}` and `${baseDn}` (the cluster's base domain as an LDAP DN: `apps.example.com` becomes `dc=apps,dc=example,dc=com`) are allowed |
| `credentials` | Env keys whose generated value the wizard shows once (e.g. an admin password); other secrets are never shown |
| `postInstall` | `docker compose exec [-u user] <container> <argv…>` after the service is healthy. `command` is an argv list, never shell text, and its first element must not be a shell. `${secret:KEY}`, `${domain}` and `${name}` are replaced |
| `minMemoryMb` | Minimum RAM shown in the wizard ("at least N MB of RAM") |
| `firstRunWarning` | The application's web installer is public until finished: the wizard tells the user to open the domain right away |
| `expose` | Exposed container and port; a template that uses `${domain}` requires a domain |

A secret in a `postInstall` argument is visible in the node's process list while the command runs; catalogue templates
that do this stay `draft`.

## Backup hooks

`backup.pre` and `backup.post` are shell commands run *as root on the node* in the service directory before and
after a backup (for example a maintenance mode). They end up in `app.yml` of the new service.
A restore runs the `post` hooks again once the service is up, because the snapshot was taken after `pre` (a
maintenance flag saved in the snapshot is switched off); `pre` hooks are not run on restore. A move to another node
runs the `post` hooks on the target node too, after the service starts there and before the HTTPS check.

So `post` hooks must be *idempotent* and must work whatever was restored: they run after a restore of `all`, of
only `files` or only `db`, after a restore into a copy, and after a move, also when the app is already out of
maintenance mode. "Switch maintenance off" is fine; "rotate a key" or "send a mail" is not. A failed `post` hook
after a restore marks the job as failed (the data is back and the service runs; run the hook by hand), after a move
it is only a warning. The weekly restore check does not run hooks.

When a restore uses the `app.yml` of the snapshot (`all` in place, or a copy), every hook in it that the service
does not have in its current `app.yml` must follow the catalogue hook form below, otherwise the restore is refused
before anything changes.

For templates from a **catalogue** (not written by you) spaas only accepts hooks of exactly this form, words separated
by single spaces and without any shell character (quotes, `; | & $ \` > < ( ) * ? ~ #` …):

```
docker compose exec -T [-u <user>] <container of the template> <command…>
```

The same form applies to `spaas.tls.reload` in a catalogue template: a JSON list of words that, as
`docker compose exec -T <container> <words…>`, is a valid catalogue hook.

Catalogue templates also must not get host access: no `privileged`, `cap_add`, `devices`, `security_opt` other than
`no-new-privileges`, `network_mode`/`pid`/`ipc`/`uts`/`userns_mode: host` or `volumes_from`. Built-in templates and
your own templates in the repository are not restricted this way.

## Catalogues

Add a catalogue in Settings → Catalogue. In `cluster.yml`:

```yaml
catalogs:
  - name: spaas-catalog
    url: https://github.com/<owner>/<catalog>.git   # public HTTPS, no credentials
    ref: v1.0.0                                     # tag or full commit, never a branch
```

For a tag, the first fetch records `commit`; if the tag later moves, the catalogue shows an error until an admin
accepts the new commit.

The catalogue repository has an `index.yml`:

```yaml
name: spaas-catalog
version: 1                 # index format; the controller supports 1 (CatalogIndex.FORMAT_VERSION)
entries:
  - id: nextcloud
    version: 35.0.2        # version of the template
    status: draft          # stable (tested on a real node) | draft
    path: templates/nextcloud
    sha256:
      template.yml: <hex>
      compose.yml: <hex>
    license: AGPL-3.0-or-later                    # optional: SPDX licence of the application
    source: https://github.com/nextcloud/server   # optional: source repository (https)
    homepage: https://nextcloud.com               # optional: project home page (https)
```

An error in the index as a whole (unknown key, other format version, too many entries) rejects the catalogue; an error
in one entry is shown next to that entry. The controller refuses an entry whose files do not match `sha256`
(`sha256sum templates/<id>/*.yml` after editing).

Using a catalogue template vendors `template.yml` and `compose.yml` into `templates/<id>/` of the cluster repository
together with `.source.yml` (catalogue, URL, ref, commit, version, status and checksums), so a local edit is visible.

The directory `catalog/` of this repository is the start of the public catalogue; `index.yml` lists each template
with its status (`stable` once `CatalogTemplateE2EIT` passes for it). Those templates are not built into the
controller.

### Templates in the catalogue

The [catalogue page](https://slavus.github.io/spaas/catalog/) shows each template with its description, license,
source, minimum memory and status; it is built from `catalog/index.yml` and the `template.yml` files. Only open
source apps are included; open-core projects are left out, with Gitea as the one exception.

- Stable: `atuin` (Atuin), `authelia` (Authelia), `beszel` (Beszel), `blocky` (Blocky), `bookstack` (BookStack), `crow-ci` (Crow CI), `dex` (Dex), `filebrowser-quantum` (FileBrowser Quantum), `forgejo` (Forgejo), `gatus` (Gatus), `immich` (Immich), `lemmy` (Lemmy), `lldap` (LLDAP), `memos` (Memos), `microbin` (MicroBin), `miniflux` (Miniflux), `nextcloud` (Nextcloud), `paperless-ngx` (Paperless-ngx), `pocket-id` (Pocket ID), `readeck` (Readeck), `syncthing-relay` (Syncthing relay), `uptime-kuma` (Uptime Kuma), `vaultwarden` (Vaultwarden), `vikunja` (Vikunja), `wakapi` (Wakapi), `woodpecker` (Woodpecker CI).
- Draft: `gitea` (Gitea), `opencloud` (OpenCloud).

To add a template to the catalogue: put `template.yml` and `compose.yml` in `catalog/templates/<id>/`, add an entry
with its `sha256` to `index.yml` as `draft`, write `<id>.probe.yml` (below) and switch it to `stable` once
`CatalogTemplateE2EIT` passes. Add the id to the list above as well.

### Testing a catalogue template

`CatalogTemplateE2EIT` runs catalogue templates on the demo cluster (`dev/demo/up.sh` must be running). For each id it
checks the files against `sha256` in `index.yml`, pushes them to `templates/<id>/` of the cluster repository, creates
the service on `node-1` with the domain `<id>.northwind.example`, then: HTTPS through Caddy, write a value, backup,
remove the value, restore, read the value again, delete the service. It also records the peak memory of the
service's containers (basis for `minMemoryMb`: peak + 25 %).

```sh
dev/demo/up.sh
MAVEN_OPTS=-Xmx768m controller/mvnw -f controller/pom.xml test-compile failsafe:integration-test failsafe:verify \
  -DskipITs=false -Dquarkus.quinoa=false -Dit.test=CatalogTemplateE2EIT -Dspaas.it.templates=nextcloud,gitea   # default: every draft entry
```

What to check per template is in `controller/src/test/java/net/slavus/spaas/e2e/templates/<id>.probe.yml`: `check`
(the app answers), `write`, `read` and `remove` (the value that must survive backup and restore; after `remove` the
test retries `read` for up to a minute until it fails, since some apps delete asynchronously). Each step is either
`http` (through Caddy: `method`, `path`, `user`, `password`, `body`, `headers`, `status`, `contains`) or `exec`
(`docker compose exec` on the node: `container`, `user`, `command`, `contains`; with `node: true` the `command` runs
on the node itself in the service directory, without `container` and `user`, for images without a shell, e.g. deleting
the database and running `docker compose restart`). Optional `setup` (a list of steps run once after the first
`check`, e.g. creating the first user) and `login` (run before every `write`, `read` and `remove`) cover apps that
need an account or a token. A step can `capture` values (`{KEY: regex}`, first group, from the response headers and
body or the command output) for later steps as `${var:KEY}`. `${marker}`, `${name}`, `${domain}`, `${now}` (Unix time
in seconds when the test started), `${random}` (32 hex characters per run) and `${credential:KEY}` (initial
credentials from the create response) are replaced. An optional `env` map (`{KEY: value}`) adds variables the template
deliberately leaves out, such as an admin API key, to the service's `.env` as secrets right after it is created (the
same save as the `.env` tab, applied); each value is then `${credential:KEY}`. An optional `ldap` block (`container`,
`port`, `bindDn`, `bindPassword`, `userBase`, optional `groupBase`, `group`, `user`, `password`) makes the test
connect spaas to the service as its external LDAP after `setup`: an L4 route 636 → `container:port` (TLS terminate,
SNI = the service domain), Caddy's internal CA as `caCertPem`, the settings through `/api/ldap` with `group` mapped to
`viewer`; `user` must then log in to spaas, before the backup and again after the restore. An optional `upgrade` block
(`container`, `from`) is used by the upgrade test: with `-Dspaas.it.upgrades=<id>,…` and
`-Dit.test='CatalogTemplateE2EIT#templatesUpgrade'` the service is created with that container's image on the older
tag `from`, a value is written, and the normal upgrade flow (with a backup first) moves it to the tag in the
catalogue; the value must still be there. Results go to `controller/target/catalog-e2e.txt`.
