# spaas-node (ghcr.io/slavus/spaas-node): scheduler and backup scripts on the node (the tag must match
# SpaasImages.NODE_TAG in the controller).
#
# EVERY change in images/node (this file included) needs a new tag: the controller pulls or builds the image on the
# node only when the tag is missing, so the old image would stay. Raise SpaasImages.NODE_TAG and the tag in
# deploy/node/compose.yml, and write the new SpaasImages.NODE_CONTEXT_SHA256 (SpaasImagesTest fails and prints it).
#
# Pinned 2026-11-09:
#   alpine 3.20.10 (digest of the multi-arch index checked with docker pull alpine:3.20)
#   supercronic v0.2.51, sha256 per architecture from the aptible/supercronic GitHub release (matches the
#   sha256 computed over the downloaded binaries)
# Tools needed by the scripts from backup/BackupScript: bash, flock (util-linux), jq, rsync, restic, zstd,
# GNU coreutils/findutils (sha256sum -z, du, date), docker compose, sqlite3 (also as a helper image), ssh (restic
# sftp.command for an SFTP target; the node key and known_hosts are on the host in /etc/spaas/ssh). Collector agent
# mode (0.6.0): sha256sum (HMAC in bash, no key in arguments) and busybox wget (POST to the gateway over wg0).
FROM alpine:3.20.10@sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc

ARG TARGETARCH
ARG SUPERCRONIC_VERSION=v0.2.51
ARG SUPERCRONIC_SHA256_AMD64=cc232108374e8e2b537045f2d5eaa1229f619db314c3ba6a14d38b35dc0aa123
ARG SUPERCRONIC_SHA256_ARM64=4ae22576a78223d8ccdf5f3b3660a5cbb5288416bf0ca96afc4a36d195932b94

RUN apk add --no-cache docker-cli docker-cli-compose restic rsync sqlite zstd jq bash \
        coreutils findutils util-linux openssh-client tzdata ca-certificates curl

RUN set -eu; \
    case "${TARGETARCH:-$(uname -m)}" in \
        amd64|x86_64)  arch=amd64; sha="$SUPERCRONIC_SHA256_AMD64" ;; \
        arm64|aarch64) arch=arm64; sha="$SUPERCRONIC_SHA256_ARM64" ;; \
        *) echo "nepodržana arhitektura: ${TARGETARCH:-$(uname -m)}" >&2; exit 1 ;; \
    esac; \
    curl -fsSL -o /usr/local/bin/supercronic \
        "https://github.com/aptible/supercronic/releases/download/${SUPERCRONIC_VERSION}/supercronic-linux-${arch}"; \
    echo "${sha}  /usr/local/bin/supercronic" | sha256sum -c -; \
    chmod 0755 /usr/local/bin/supercronic; \
    apk del --no-cache curl

# Resolved package versions (the alpine repository is pinned only to the 3.20 branch), for reproducibility and diagnostics.
RUN { apk list -I docker-cli docker-cli-compose restic rsync sqlite zstd jq bash coreutils findutils util-linux \
          openssh-client \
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
