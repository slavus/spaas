# Images and releases

## Images

| Image | Tag | Content |
|---|---|---|
| `ghcr.io/slavus/spaas-controller` | release version (`0.9.0`), `latest` | Controller (native image), with `deploy/` inside for install and self-upgrade |
| `ghcr.io/slavus/spaas-node` | `SpaasImages.NODE_TAG` (`0.6.0`) | Backup scheduler, restic, metrics collector, self-upgrade helper |
| `ghcr.io/slavus/spaas-caddy` | `SpaasImages.CADDY_TAG` (`0.6.1`) | Caddy with DNS plugins (Hetzner, Cloudflare, Route 53) and the L4 module |

All are built for amd64 and arm64. The registry prefix is `spaas.images.prefix` (environment `SPAAS_IMAGES_PREFIX` in
`/apps/spaas/.env`; default `ghcr.io/slavus`), so a fork or a mirror can use its own registry.

Nodes and the gateway get `spaas-node` and `spaas-caddy` like this:

1. the image is already there: used as is;
2. otherwise `docker pull` (up to 5 minutes). The pulled image must carry the label
   `net.slavus.spaas.context-sha256` equal to `SpaasImages.*_CONTEXT_SHA256`; otherwise it is removed and not used;
3. otherwise the controller sends the build context embedded in it to the node and builds the image there under the
   same name.

The job step says which happened ("pulled from the registry" or "built from the embedded context", with the reason).
Pinning `spaas-node` and `spaas-caddy` by digest is planned after the first public release; until then the context
label protects consistency.

Every change in `images/node` or `images/caddy` needs a new tag (`SpaasImages.NODE_TAG`/`CADDY_TAG`, the compose files
in `deploy/`) and a new `*_CONTEXT_SHA256`; `SpaasImagesTest` checks this.

### Image sizes

Measured on amd64 (2026-11-15). "Size" is the uncompressed image, "pull" roughly what a registry pull transfers
(gzip).

| Image | Size | Pull | What makes it up |
|---|---|---|---|
| `spaas-controller` (native) | 164 MB (was 196 MB) | 65 MB (was 76 MB) | binary built with `-Os` 108 MB, restic 31 MB, UBI 9 micro base 25 MB |
| controller JVM image (`Dockerfile.jvm`, E2E and development only) | 151 MB (was 541 MB) | about 130 MB (was 247 MB) | jlink runtime on alpine, `lib/` 56 MB |
| `spaas-caddy` 0.6.1 | 68 MB (was 124 MB) | 27 MB (was 49 MB) | Caddy with plugins 59 MB on alpine |
| `spaas-node` 0.6.0 | 168 MB | 67 MB | docker compose 59 MB, docker CLI 28 MB, restic 27 MB, supercronic 15 MB |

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
`v0.9.0`). It runs the tests, builds each architecture on its own runner, pushes by digest, merges the digests into
multi-arch indexes and creates the GitHub release with `install.sh` (stamped with the release's controller image) and
`SHA256SUMS`.

- `spaas-node` and `spaas-caddy` tags are immutable. If the tag is already published with the same context, it is
  skipped; if `images/` changed without a new tag, the release fails.
- `latest` of the controller moves only forward and never for pre-releases (versions with `-`).
- *Push release tags one at a time* and wait for the previous release to finish. All releases share one concurrency
  group, and GitHub cancels an older waiting run; re-run a cancelled one with "Re-run all jobs".
- *First release:* the GHCR packages do not exist yet and GHCR answers 403 for them. Set the repository variable
  `SPAAS_FIRST_RELEASE=true` for the first release, then *remove it*; the workflow fails while it is set and the
  controller image already has a tag.
- *Make the GHCR packages public* (or link them to the public repository) after the first push. Otherwise nodes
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
