# Images and releases

## Images

| Image | Tag | Content |
|---|---|---|
| `ghcr.io/slavus/spaas-controller` | release version (`0.9.0`), `latest` | Controller (native image), with `deploy/` inside for install and self-upgrade |
| `ghcr.io/slavus/spaas-node` | `SpaasImages.NODE_TAG` (`0.6.1`) | Backup scheduler, restic, metrics collector, self-upgrade helper |
| `ghcr.io/slavus/spaas-caddy` | `SpaasImages.CADDY_TAG` (`0.6.2`) | Caddy with DNS plugins (Hetzner, Cloudflare, Route 53) and the L4 module |

All are built for amd64 and arm64. The registry prefix is `spaas.images.prefix` (environment `SPAAS_IMAGES_PREFIX` in
`/apps/spaas/.env`; default `ghcr.io/slavus`), so a fork or a mirror can use its own registry.

Nodes and the gateway get `spaas-node` and `spaas-caddy` like this:

1. the image is already there: used as is;
2. otherwise `docker pull` (up to 5 minutes). The pulled image must carry the label
   `net.slavus.spaas.context-sha256` equal to `SpaasImages.*_CONTEXT_SHA256`; otherwise it is removed and not used;
3. otherwise the controller sends the build context embedded in it to the node and builds the image there under the
   same name.

The job step says which happened ("pulled from the registry" or "built from the embedded context", with the reason).
`spaas-node` and `spaas-caddy` are pinned by tag; the context label checks that a pulled image matches the controller.

Every change in `images/node` or `images/caddy` needs a new tag (`SpaasImages.NODE_TAG`/`CADDY_TAG`, the compose files
in `deploy/`) and a new `*_CONTEXT_SHA256`; `SpaasImagesTest` checks this.

### Image sizes

Measured on amd64 (2026-12-28). "Size" is the uncompressed image, "pull" roughly what a registry pull transfers
(gzip).

| Image | Size | Pull | What makes it up |
|---|---|---|---|
| `spaas-controller` (native) | 178 MB (was 196 MB) | 69 MB (was 76 MB) | binary built with `-Os` 113 MB, restic (release binary) 31 MB, UBI 9 micro base 25 MB |
| controller JVM image (`Dockerfile.jvm`, E2E and development only) | 154 MB (was 541 MB) | about 118 MB (was 247 MB) | jlink runtime on alpine, `lib/` 56 MB |
| `spaas-caddy` 0.6.2 | 69 MB (was 124 MB) | 27 MB (was 49 MB) | Caddy with plugins 59 MB on alpine |
| `spaas-node` 0.6.1 | 176 MB | 70 MB | restic 54 MB, docker compose 33 MB, docker CLI 33 MB, supercronic (release binary) 15 MB |

UPX compression of the native binary is deliberately not used: it saves only about 5 MB of pull, but adds about half
a second to startup and 45 to 65 MB of resident memory (the unpacked binary is not shared page cache).

## Building locally

From the repository root (current architecture only, same names as a release):

```sh
dev/release/release-images.sh 0.9.0              # build and tag
dev/release/release-images.sh 0.9.0 --push       # also push (needs docker login ghcr.io)
```

The native controller build needs about 7 GB of free memory and 15 GB of Docker disk space. Pushing to
`ghcr.io/slavus` from a local build is refused unless `SPAAS_RELEASE_LOCAL_PUSH=1` (one architecture would replace the
multi-arch index). An already published `spaas-node`/`spaas-caddy` tag is never overwritten.

## Releasing

A release is the GitHub Actions workflow `.github/workflows/release.yml`, triggered by a tag `v*` (for example
`v0.9.0`). It runs the tests, builds each architecture on its own runner, pushes by digest, scans every image with
Trivy, merges the digests into multi-arch indexes and creates the GitHub release with JReleaser, with `install.sh`
(stamped with the release's controller image) and `SHA256SUMS` as assets and the changelog of the version as notes.

### Preparing a release

From a clean `main` with the changes you want to release:

```sh
dev/release/prepare.sh 0.9.0          # or 0.9.0-rc.1 for a pre-release
git show --stat HEAD                  # check the release commit
git push origin HEAD && git push origin v0.9.0
```

`prepare.sh` sets the version in `controller/pom.xml`, the root `pom.xml` and the GUI `package.json` and
`package-lock.json`, runs `logchange:release` (the entries in `changelog/unreleased/` move to `changelog/v0.9.0/`,
with `release-date.txt` and `version-summary.md`, and `CHANGELOG.md` is regenerated), commits
`chore(release): 0.9.0` and creates the annotated tag `v0.9.0`. It never pushes, and it refuses a dirty working tree,
an existing tag and a release without changelog entries. A pre-release (a version with `-`) keeps the base version
(`0.9.0`) in the files and leaves the changelog entries in `changelog/unreleased/` for the final release.

The workflow's first job refuses a tag that does not match the version in `controller/pom.xml` and `pom.xml`, and a
release (not a pre-release) without `changelog/v<version>/version-summary.md`.

### Vulnerability scans (Trivy)

- *Pull requests* (`ci` workflow): Trivy scans the repository: dependencies in `pom.xml` and `package-lock.json`,
  Dockerfiles and compose files, and secrets. CRITICAL and HIGH findings that have a fixed version (`ignore-unfixed`)
  fail the check, vulnerable dependencies included: they are ours to upgrade (Dependabot proposes the versions).
- *Releases* (`scan` job): Trivy scans each built image (`spaas-controller`, and `spaas-node` and `spaas-caddy` when
  their tags are new) for both architectures, by digest, before any tag is published, in two steps:
  - the *report* covers OS packages and language packages and binaries (restic, supercronic, Caddy with its plugins,
    the docker CLI and compose) and goes to the repository's *Security → Code scanning* page as SARIF. It never fails
    the release;
  - the *gate* covers only the OS packages of the base image (and secrets) and fails the release on CRITICAL and HIGH
    findings that have a fixed version.

Base images (alpine, the caddy builder, eclipse-temurin, UBI 9 micro, Mandrel) and the third-party tools in the
images (restic, supercronic, Caddy and its plugins) take the latest upstream release, without the two-week wait that
applies to other dependencies, and are pinned by their most specific version tag (`alpine:3.25.1`,
`ubi9-quarkus-micro-image:2.0-2026-12-27`), not by digest; `BaseImagePinTest` checks this. A rebuild of the same tag
upstream (OS package fixes) is picked up by the next image build. Check for newer releases before every release.

The images carry third-party tools as their projects publish them: supercronic, and restic in the
controller image, are the release binaries (checked against the published checksums), restic in `spaas-node` is the
alpine package, Caddy is built by the official `caddy:<version>-builder` image with the
plugin versions as released. spaas does not rebuild them with a newer Go or replace their modules. A CVE in one of
them shows up in code scanning and is taken with the next upstream release (raise the version and its checksums, and
for `spaas-node` and `spaas-caddy` the tag, see [Images](#images)).

An OS package finding fails the release. Fix it by upgrading the base image to a newer tag or, when no newer base
image exists, the package in the Dockerfile (`apk upgrade`); for `spaas-node` and `spaas-caddy` that means a new
tag. When that is not possible yet, add the ID to `.trivyignore` with a comment that
says why it is acceptable and what would remove it, and an expiry date (`CVE-2026-12345 exp:2027-03-31`, at most a
year ahead); after that date the finding fails the build again. `WorkflowsTest` checks the format. To see what CI
will report, run the same Trivy version locally (the repository scan, then the gate and the full report of an image):

```sh
docker run --rm -v "$PWD":/src:ro -v "$HOME/.m2":/root/.m2:ro aquasec/trivy:0.77.0 fs \
  --scanners vuln,secret,misconfig --severity CRITICAL,HIGH --ignore-unfixed --ignorefile /src/.trivyignore \
  --skip-dirs /src/controller/target --skip-dirs /src/site/node_modules \
  --skip-dirs /src/controller/src/main/webui/node_modules /src
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD":/src:ro aquasec/trivy:0.77.0 image \
  --pkg-types os --exit-code 1 \
  --severity CRITICAL,HIGH --ignore-unfixed --ignorefile /src/.trivyignore ghcr.io/slavus/spaas-node:0.6.1
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -v "$PWD":/src:ro aquasec/trivy:0.77.0 image \
  --pkg-types os,library \
  --severity CRITICAL,HIGH --ignore-unfixed --ignorefile /src/.trivyignore ghcr.io/slavus/spaas-node:0.6.1
```

The Trivy version (`version:` of `aquasecurity/trivy-action`) and the JReleaser version (`version:` of
`jreleaser/release-action`) are pinned in the workflows; Dependabot updates the actions, not these inputs.

### The GitHub release (JReleaser)

`jreleaser.yml` configures the release: tag `v<version>` (JReleaser does not create it; the workflow first checks
that the pushed tag exists on the remote and points to the released commit), name `spaas <version>`, notes from
`changelog/v<version>/version-summary.md` (a pre-release gets a short note that points to `CHANGELOG.md`),
`install.sh` and `SHA256SUMS` as assets, pre-release for versions with `-`, no announcements. An existing release is
never overwritten. The JReleaser log is attached to the workflow run as the artifact `jreleaser-log`.

### Rules

- `spaas-node` and `spaas-caddy` tags are immutable. If the tag is already published with the same context, it is
  skipped; if `images/` changed without a new tag, the release fails.
- `latest` of the controller moves only forward and never for pre-releases (versions with `-`).
- *Push release tags one at a time* and wait for the previous release to finish. All releases share one concurrency
  group, and GitHub cancels an older waiting run; re-run a cancelled one with "Re-run all jobs".
- *A failed release:* delete the tag (`git push origin :refs/tags/v0.9.0` and `git tag -d v0.9.0`), fix the cause
  on `main` (with an entry in `changelog/v0.9.0/` if users notice the fix) and tag the fixed commit again with
  `git tag -a v0.9.0 -m "spaas 0.9.0"`. Images pushed by digest without a tag are not visible to users.
- *First release in a new registry namespace* (for example a fork): the GHCR packages do not exist yet and GHCR answers 403 for them. Set the repository variable
  `SPAAS_FIRST_RELEASE=true` for the first release, then *remove it*; the workflow fails while it is set and the
  controller image already has a tag.
- *Make the GHCR packages public* (or link them to the public repository) after that first push. Otherwise nodes
  cannot pull anonymously and fall back to building images, which takes minutes.

## Publishing the website

The website in `site/` is built by `.github/workflows/site.yml` on every pull request, on pushes to `main` that
touch the site, the guide, the brand assets, the README or the workflow itself, on tags `v*` and on a manual run. Each
build runs the tests (the runner installs `ffmpeg`, `zip` and `unzip` for them), the copy lint and Lighthouse (mobile
and desktop: performance at least 0.95, the other categories at least 0.98). It deploys to GitHub Pages for every such push to `main`, for a tag `v*`
and for a manual run on `main`, never for a pull request, and only when the repository variable
`SPAAS_PAGES_ENABLED` is `true`. The first time:

1. Make the repository public.
2. Set the repository variable `SPAAS_PAGES_ENABLED=true` and, under *Settings → Pages*, choose the source
   *GitHub Actions*.
3. Run the `site` workflow by hand (*Actions → site → Run workflow*) on `main`.

After that, a merged change to the site or the guides publishes the website, and so does every release tag (which
also stamps the version in the footer). Run Lighthouse locally with `site/scripts/lhci-local.sh`
after `npm --prefix site run build`.
