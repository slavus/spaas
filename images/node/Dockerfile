# spaas-node (ghcr.io/slavus/spaas-node): scheduler and backup scripts on the node (the tag must match
# SpaasImages.NODE_TAG in the controller).
#
# EVERY change in images/node (this file included) needs a new tag: the controller pulls or builds the image on the
# node only when the tag is missing, so the old image would stay. Raise SpaasImages.NODE_TAG and the tag in
# deploy/node/compose.yml, and write the new SpaasImages.NODE_CONTEXT_SHA256 (SpaasImagesTest fails and prints it).
#
# Pinned 2026-11-09:
#   alpine 3.20.10 (digest of the multi-arch index checked with docker pull alpine:3.20)
# Security bumps (spaas-node 0.6.1, Trivy 2026-12-27):
#   musl and musl-utils upgraded from the 3.20 branch (1.2.5-r4 of 2026-10-21, CVE-2026-107891); no newer 3.20.x
#   base image exists.
#   supercronic v0.2.52 (2026-11-30) built from source: the release binaries are built with Go 1.27.4, which has
#   stdlib CVEs fixed in Go 1.27.5. The build stage uses golang:1.27.5-alpine3.24 (multi-arch index digest, image of
#   2026-12-11), the same toolchain as restic in controller/src/main/docker/Dockerfile.native (BaseImagePinTest);
#   modules come through the Go module proxy, checked against go.sum and the checksum database. Go to the release
#   binary again once one is built with a Go that has no known CVEs.
# Tools needed by the scripts from backup/BackupScript: bash, flock (util-linux), jq, rsync, restic, zstd,
# GNU coreutils/findutils (sha256sum -z, du, date), docker compose, sqlite3 (also as a helper image), ssh (restic
# sftp.command for an SFTP target; the node key and known_hosts are on the host in /etc/spaas/ssh). Collector agent
# mode (0.6.0): sha256sum (HMAC in bash, no key in arguments) and busybox wget (POST to the gateway over wg0).
FROM golang:1.27.5-alpine3.24@sha256:73ccbb50bd7aee45389a12248d61e76f144a841429551fd6208201b535b09868 AS supercronic
ARG SUPERCRONIC_VERSION=v0.2.52
# static binary (no cgo), without paths of the build machine and debug symbols, like the release binaries
RUN CGO_ENABLED=0 GOTOOLCHAIN=local GOFLAGS=-trimpath \
    go install -ldflags "-s -w -X main.Version=${SUPERCRONIC_VERSION}" "github.com/aptible/supercronic@${SUPERCRONIC_VERSION}"

FROM alpine:3.20.10@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc

ARG SUPERCRONIC_VERSION=v0.2.52

RUN apk add --no-cache docker-cli docker-cli-compose restic rsync sqlite zstd jq bash \
        coreutils findutils util-linux openssh-client tzdata ca-certificates \
    && apk upgrade --no-cache musl musl-utils

COPY --from=supercronic /go/bin/supercronic /usr/local/bin/supercronic

# Resolved package versions (the alpine repository is pinned only to the 3.20 branch), for reproducibility and diagnostics.
RUN { apk list -I docker-cli docker-cli-compose restic rsync sqlite zstd jq bash coreutils findutils util-linux \
          openssh-client musl \
          | cut -d' ' -f1; \
      echo "supercronic-${SUPERCRONIC_VERSION}"; } | sort > /etc/spaas-node-versions

# spaas-metrics: the metric collector (service metrics in deploy/node/compose.yml); needs bash, GNU coreutils/findutils
# (df -B1, du -sb, find -printf, base64 -w0), gzip, awk (busybox) and docker compose, and in agent mode also sha256sum,
# jq and wget (busybox), all installed above.
# spaas-self-upgrade: helper container for upgrading spaas itself on the gateway (docker compose, flock, jq, wget, coreutils).
COPY entrypoint.sh spaas-metrics spaas-self-upgrade /usr/local/bin/
RUN chmod 0755 /usr/local/bin/entrypoint.sh /usr/local/bin/spaas-metrics /usr/local/bin/spaas-self-upgrade

# Runs as root: needs docker.sock and writes to /backups (see docs/guide/architecture.md, The node container). The
# spaas-metrics container has its own healthcheck (spaas-metrics health) in the compose file.
HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
    CMD pgrep -x supercronic >/dev/null || exit 1

ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
