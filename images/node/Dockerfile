# spaas-node (ghcr.io/slavus/spaas-node): scheduler i skripte backupa na nodeu (tag mora odgovarati
# SpaasImages.NODE_TAG u kontroleru).
#
# SVAKA izmjena u images/node (i ovog filea) traži novi tag: kontroler povlači ili gradi image na nodeu samo kad taga
# nema, pa bi stari image ostao. Povećaj SpaasImages.NODE_TAG i tag u deploy/node/compose.yml te upiši novi
# SpaasImages.NODE_CONTEXT_SHA256 (SpaasImagesTest pukne i ispiše ga).
#
# Pinano 2026-11-09:
#   alpine 3.20.10 (digest višearhitekturnog indexa provjeren s docker pull alpine:3.20)
#   supercronic v0.2.51, sha256 po arhitekturi iz GitHub releasea aptible/supercronic (poklapa se sa
#   sha256 izračunatim nad preuzetim binarkama)
# Alati koje trebaju skripte iz backup/BackupScript: bash, flock (util-linux), jq, rsync, restic, zstd,
# GNU coreutils/findutils (sha256sum -z, du, date), docker compose, sqlite3 (i kao pomoćni image), ssh (restic
# sftp.command za SFTP cilj; ključ noda i known_hosts su na hostu u /etc/spaas/ssh). Agent način kolektora
# (0.6.0): sha256sum (HMAC u bashu, bez ključa u argumentima) i busybox wget (POST na edge preko wg0).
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

# Razriješene verzije paketa (alpine repo je pinan samo na granu 3.20), za reproducibilnost i dijagnostiku.
RUN { apk list -I docker-cli docker-cli-compose restic rsync sqlite zstd jq bash coreutils findutils util-linux \
          openssh-client \
          | cut -d' ' -f1; \
      echo "supercronic-${SUPERCRONIC_VERSION}"; } | sort > /etc/spaas-node-versions

# spaas-metrics: kolektor metrika (servis metrics u deploy/node/compose.yml); treba bash, GNU coreutils/findutils
# (df -B1, du -sb, find -printf, base64 -w0), gzip, awk (busybox) i docker compose, a u agent načinu još sha256sum,
# jq i wget (busybox), sve već gore.
# spaas-self-upgrade: pomoćni kontejner nadogradnje samog spaasa na edgeu (docker compose, flock, jq, wget, coreutils).
COPY entrypoint.sh spaas-metrics spaas-self-upgrade /usr/local/bin/
RUN chmod 0755 /usr/local/bin/entrypoint.sh /usr/local/bin/spaas-metrics /usr/local/bin/spaas-self-upgrade

# Radi kao root: treba docker.sock i pisanje u /backups (vidi deploy/node/README.md). Kontejner spaas-metrics
# ima vlastiti healthcheck (spaas-metrics health) u compose datoteci.
HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
    CMD pgrep -x supercronic >/dev/null || exit 1

ENTRYPOINT ["/usr/local/bin/entrypoint.sh"]
