#!/usr/bin/env bash
# Podiže demo klaster "Northwind" za screenshotove (dev/demo/README.md): edge + node-1 + node-2 (dind, WireGuard),
# kontroler na edgeu (install.sh, JVM image iz Dockerfile.jvm), servisi/korisnici kroz pravi API (DemoCluster),
# 30 dana povijesti (DemoHistorySeeder) dok je kontroler zaustavljen. Na kraju ispisuje DEMO_URL i prijavu.
#
#   dev/demo/up.sh            WireGuard mreža
#   dev/demo/up.sh --swarm    isto, pa prebacivanje mreže na Swarm (screenshotovi mreže)
#
# Sve što nastane na računalu nosi labelu net.slavus.spaas.demo=1 i briše se samo s dev/demo/down.sh.
# Portovi samo na 127.0.0.1: GUI 18080 (SPAAS_DEMO_GUI_PORT), Caddy 18443 (SPAAS_DEMO_HTTPS_PORT).
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
CTRL="$ROOT/controller"
DATA="$HERE/.data"
KEYS="$DATA/keys"
LABEL="net.slavus.spaas.demo=1"
PREFIX="spaas-demo.local/slavus"
VERSION="0.9.0"
GUI_PORT="${SPAAS_DEMO_GUI_PORT:-18080}"
HTTPS_PORT="${SPAAS_DEMO_HTTPS_PORT:-18443}"
SEED="${SPAAS_DEMO_SEED:-2026}"
SWARM=""
[ "${1:-}" = --swarm ] && SWARM=--swarm
export SPAAS_DEMO_GUI_PORT="$GUI_PORT" SPAAS_DEMO_HTTPS_PORT="$HTTPS_PORT"

IMAGES_SRC="$CTRL/src/main/java/net/slavus/spaas/SpaasImages.java"
const() { grep -A1 "$1 =" "$IMAGES_SRC" | tr -d '\n' | sed 's/.*"\(.*\)".*/\1/'; }
NODE_IMAGE="$PREFIX/spaas-node:$(const NODE_TAG)"
CADDY_IMAGE="$PREFIX/spaas-caddy:$(const CADDY_TAG)"
CONTROLLER_IMAGE="$PREFIX/spaas-controller:$VERSION"

START=$(date +%s)
say() { printf '\n\033[1;33m== %s (%ss)\033[0m\n' "$*" "$(($(date +%s) - START))"; }
die() { echo "up.sh: $*" >&2; exit 1; }
need() { command -v "$1" >/dev/null || die "nedostaje $1"; }
need docker; need java; need ssh-keygen; need curl; need jq

compose() { SPAAS_DEMO_AUTHORIZED_KEY="$(cat "$KEYS/id_ed25519.pub")" docker compose -f "$HERE/compose.yml" "$@"; }
on() { local n="$1"; shift; docker exec -i "spaas-demo-$n-1" "$@"; }

# ---------------------------------------------------------------- provjere
[ -d /sys/module/wireguard ] || die "host nema učitan WireGuard modul (modprobe wireguard)"
free_gb=$(df -P --block-size=1G "$ROOT" | awk 'NR==2 {print $4}')
[ "$free_gb" -ge 3 ] || die "manje od 3 GB slobodno ($free_gb GB)"
if [ -n "$(docker ps -q --filter "label=$LABEL")" ]; then
  die "demo klaster već radi (dev/demo/down.sh pa ponovno)"
fi
for p in "$GUI_PORT" "$HTTPS_PORT"; do
  ! (exec 3<>"/dev/tcp/127.0.0.1/$p") 2>/dev/null || die "port 127.0.0.1:$p je zauzet"
done

mkdir -p "$KEYS" "$HERE/seed"
chmod 700 "$KEYS"

# ---------------------------------------------------------------- build
say "kontroler (jar) i testne klase (DemoCluster, DemoHistorySeeder)"
export MAVEN_OPTS="${MAVEN_OPTS:--Xmx768m}"
if [ ! -f "$CTRL/target/quarkus-app/quarkus-run.jar" ]; then
  "$CTRL/mvnw" -q -f "$CTRL/pom.xml" package -DskipTests
fi
"$CTRL/mvnw" -q -f "$CTRL/pom.xml" test-compile -Dquarkus.quinoa=false
if [ ! -s "$DATA/classpath.txt" ] || [ "$CTRL/pom.xml" -nt "$DATA/classpath.txt" ]; then
  "$CTRL/mvnw" -q -f "$CTRL/pom.xml" dependency:build-classpath -Dmdep.includeScope=test \
    -Dmdep.outputFile="$DATA/classpath.txt"
fi
CP="$CTRL/target/test-classes:$CTRL/target/classes:$(cat "$DATA/classpath.txt")"
jrun() { java -Dorg.apache.sshd.security.provider.BC.enabled=false -cp "$CP" "$@"; }

say "imageovi ($PREFIX, labela $LABEL)"
docker build -q -f "$CTRL/src/main/docker/Dockerfile.jvm" --build-context deploy="$ROOT/deploy" \
  --build-arg SPAAS_VERSION="$VERSION" --build-arg IMAGES_PREFIX="$PREFIX" --label "$LABEL" \
  -t "$CONTROLLER_IMAGE" "$CTRL" >/dev/null
docker build -q --network host --label "net.slavus.spaas.context-sha256=$(const NODE_CONTEXT_SHA256)" \
  --label "$LABEL" -t "$NODE_IMAGE" "$ROOT/images/node" >/dev/null
CADDY_BASE=spaas/caddy:0.5.0
docker image inspect "$CADDY_BASE" >/dev/null 2>&1 || CADDY_BASE=caddy:2.11.9
printf 'FROM %s\n' "$CADDY_BASE" | docker build -q --label "$LABEL" \
  --label "net.slavus.spaas.context-sha256=$(const CADDY_CONTEXT_SHA256)" -t "$CADDY_IMAGE" - >/dev/null

# ---------------------------------------------------------------- nodeovi
say "nodeovi (edge, node-1, node-2)"
[ -f "$KEYS/id_ed25519" ] || ssh-keygen -q -t ed25519 -N '' -C spaas-demo -f "$KEYS/id_ed25519"
compose up -d --build --wait

say "imageovi spaas-node i spaas-caddy u nodeove"
docker save "$NODE_IMAGE" "$CADDY_IMAGE" | on edge docker load -q
for n in node-1 node-2; do docker save "$NODE_IMAGE" | on "$n" docker load -q; done

# ---------------------------------------------------------------- install.sh na edgeu
say "install.sh na edgeu (northwind.example, tls internal)"
on edge sh -c '[ -d /srv/spaas.git ] || git init -q --bare -b main /srv/spaas.git'
on edge sh -c "rm -f /etc/os-release && printf 'ID=ubuntu\nVERSION_ID=\"24.04\"\nUBUNTU_CODENAME=noble\n' > /etc/os-release"
docker save "$CONTROLLER_IMAGE" | on edge sh -c 'cat > /root/spaas-images.tar'
SHA=$(on edge sha256sum /root/spaas-images.tar | cut -d' ' -f1)
docker cp "$ROOT/deploy/install/install.sh" spaas-demo-edge-1:/root/install.sh
# Prije install.sh (koji odmah pokreće kontroler; restart odmah nakon njega može prekinuti prvi push): GUI na svim
# adresama edge kontejnera (na hostu je to samo 127.0.0.1:18080) i demo prijava bez TOTP-a (screenshotovi).
# install.sh postojeći .env dopunjuje, a compose.override.yml uzima u obzir.
on edge mkdir -p /apps/spaas
on edge sh -c 'cat > /apps/spaas/compose.override.yml' <<'EOF'
services:
  controller:
    ports: !override
      - "0.0.0.0:8080:8080"
      - "0.0.0.0:7080:7080"
EOF
on edge sh -c 'umask 077 && echo SPAAS_AUTH_TOTP_REQUIRED=false > /apps/spaas/.env'
HOST_KEY=$(on edge cut -d' ' -f1,2 /etc/ssh/ssh_host_ed25519_key.pub)
on edge sh -c "sh /root/install.sh --yes --images-archive /root/spaas-images.tar --images-archive-sha256 $SHA \
  --controller-image $CONTROLLER_IMAGE --base-domain northwind.example --acme-email ops@northwind.example \
  --tls internal --public-address 10.251.80.10 --repo ssh://root@10.251.80.10/srv/spaas.git \
  --repo-host-key '$HOST_KEY'" >"$DATA/install.log" 2>&1 || { tail -40 "$DATA/install.log"; die "install.sh"; }
sed -n 's/^First login: admin \/ //p' "$DATA/install.log" >"$DATA/admin-password"
[ -s "$DATA/admin-password" ] || die "nema lozinke admina u install.log"
chmod 600 "$DATA/admin-password"
printf '10.251.80.10 %s\n' "$HOST_KEY" >"$KEYS/known_hosts"

# ---------------------------------------------------------------- entiteti kroz API
say "nodeovi, WireGuard, servisi, korisnici (DemoCluster)"
jrun net.slavus.spaas.demo.DemoCluster "$DATA" $SWARM

# ---------------------------------------------------------------- povijest
say "povijest (DemoHistorySeeder, kontroler zaustavljen)"
# prva sinkronizacija: čekaj dok kolektor ne vidi sva tri noda i postgres nema prvi pravi backup (najviše 3 min)
JAR="$DATA/poll-cookies"
DEMO_PW=$(sed -n 's/^demo //p' "$HERE/seed/credentials.txt")
synced=""
for i in $(seq 1 90); do
  curl -sf -o /dev/null -c "$JAR" -H 'Content-Type: application/json' \
    --data-binary "$(jq -nc --arg p "$DEMO_PW" '{username: "demo", password: $p}')" \
    "http://127.0.0.1:$GUI_PORT/api/auth/login" || true
  st=$(curl -sf -b "$JAR" "http://127.0.0.1:$GUI_PORT/api/metrics/nodes" | jq -r '[.nodes[].state] | join(",")' || true)
  nb=$(curl -sf -b "$JAR" "http://127.0.0.1:$GUI_PORT/api/services/postgres/backups" | jq 'length' || echo 0)
  if [ "$st" = "ok,ok,ok" ] && [ "${nb:-0}" -ge 1 ]; then synced=1; break; fi
  sleep 2
done
rm -f "$JAR"
[ -n "$synced" ] || die "prva sinkronizacija nije gotova (nodeovi: ${st:-?}, backupi: ${nb:-?})"
on edge sh -c 'cd /apps/spaas && docker compose stop controller' >/dev/null 2>&1
WORK="$DATA/seed-work"
rm -rf "$WORK" && mkdir -p "$WORK"
on edge tar -C /apps/spaas/_data -cf - state | tar -C "$WORK" -xf -
# ključ TOTP tajni (ako ga kontroler već ima): ana dobiva uključen TOTP zapečaćen tim ključem (zaslon korisnika: MFA)
mkdir -p -m 700 "$WORK/keys"
on edge sh -c '[ ! -f /apps/spaas/_data/keys/totp.key ] || cat /apps/spaas/_data/keys/totp.key' >"$WORK/keys/totp.key"
[ -s "$WORK/keys/totp.key" ] || rm -f "$WORK/keys/totp.key"
jrun net.slavus.spaas.demo.DemoHistorySeeder "$WORK/state" "$WORK/backups" "$SEED" "$WORK/keys"
tar -C "$WORK/state" -cf - $(cd "$WORK/state" && ls metrics.db* spaas.db*) \
  | on edge sh -c 'cd /apps/spaas/_data/state && rm -f metrics.db* spaas.db* && tar -xf - && chown 1001:0 metrics.db* spaas.db*'
on edge sh -c 'umask 077 && cat > /apps/spaas/_data/keys/totp.key && chown 1001:0 /apps/spaas/_data/keys/totp.key' \
  <"$WORK/keys/totp.key"
tar -C "$WORK/backups" -cf - . | on node-1 sh -c 'mkdir -p /backups && tar -C /backups -xf -'
rm -rf "$WORK"
# demo: bez upozorenja o početnoj lozinci breakglassa na svakom zaslonu (račun se u demu ne koristi)
on edge rm -f /apps/spaas/_data/keys/breakglass-initial.txt
on edge sh -c 'cd /apps/spaas && docker compose start controller' >/dev/null 2>&1
for i in $(seq 1 90); do
  curl -sf -o /dev/null "http://127.0.0.1:$GUI_PORT/api/public" && break
  [ "$i" = 90 ] && die "kontroler se nije ponovno pokrenuo"
  sleep 2
done

DEMO_PASSWORD=$(sed -n 's/^demo //p' "$HERE/seed/credentials.txt")
cat <<EOF

Demo klaster Northwind radi ($(($(date +%s) - START)) s).
DEMO_URL=http://127.0.0.1:$GUI_PORT
DEMO_USER=demo
DEMO_PASSWORD=$DEMO_PASSWORD
  ostali računi:  dev/demo/seed/credentials.txt (ana, marko, ops-bot)
  servisi:        curl -k --resolve www.northwind.example:$HTTPS_PORT:127.0.0.1 https://www.northwind.example:$HTTPS_PORT/
  provjera:       dev/demo/smoke.sh
  gašenje:        dev/demo/down.sh
EOF
