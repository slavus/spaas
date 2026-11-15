#!/usr/bin/env bash
# Podiže razvojno okruženje: edge node (dind + sshd), restic rest-server, init klastera (jednom), Caddy na edgeu,
# pa kontroler na hostu u quarkus:dev (profil "stack"). Ponovno pokretanje je sigurno: init i Caddy se rade samo
# kad ih još nema.
#
# Varijable (neobavezne):
#   SPAAS_DEV_DOMAIN      bazna domena (zadano localhost: servisi su <ime>.localhost, GUI na :5173)
#   SPAAS_DEV_HTTP_PORT   port za HTTP Caddyja na hostu (zadano 80)
#   SPAAS_DEV_HTTPS_PORT  port za HTTPS Caddyja na hostu (zadano 443)
#   SPAAS_DEV_SSH_PORT    SSH port edge noda na 127.0.0.1 (zadano 2222)
#   SPAAS_DEV_GUI_HOST    adresa na kojoj sluša GUI (Vite); 0.0.0.0 za pristup s druge mašine (zadano 127.0.0.1)
#   SPAAS_DEV_NO_CONTROLLER=1  samo okruženje, bez pokretanja kontrolera
set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
DATA="$HERE/.data"
KEYS="$DATA/keys"
STATE="$DATA/state"
REMOTE="$DATA/remote.git"
DOMAIN="${SPAAS_DEV_DOMAIN:-localhost}"
SSH_PORT="${SPAAS_DEV_SSH_PORT:-2222}"
# registry imena kao SpaasImages.node()/caddy() (prefiks SPAAS_IMAGES_PREFIX); edge ih ne povlači jer ih ovdje dobiva
# gotove
IMAGES_PREFIX="${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}"
IMAGES_SRC="$ROOT/controller/src/main/java/net/slavus/spaas/SpaasImages.java"
NODE_IMAGE="$IMAGES_PREFIX/spaas-node:$(sed -n 's/.*NODE_TAG = "\(.*\)";/\1/p' "$IMAGES_SRC")"
CADDY_IMAGE="$IMAGES_PREFIX/spaas-caddy:$(sed -n 's/.*CADDY_TAG = "\(.*\)";/\1/p' "$IMAGES_SRC")"

say() { printf '\n\033[1;33m== %s\033[0m\n' "$*"; }

need() { command -v "$1" >/dev/null || { echo "Nedostaje $1" >&2; exit 1; }; }
need docker; need git; need ssh-keygen; need java

mkdir -p "$KEYS" "$STATE"
chmod 700 "$KEYS"

say "SSH ključ kontrolera"
if [ ! -f "$KEYS/id_ed25519" ]; then
  ssh-keygen -q -t ed25519 -N '' -C spaas-dev -f "$KEYS/id_ed25519"
fi
export SPAAS_DEV_AUTHORIZED_KEY="$(cat "$KEYS/id_ed25519.pub")"

say "Edge node, restic rest-server i LDAP (openldap za razvoj)"
cd "$HERE"
docker compose up -d --build --wait edge restic ldap 2>/dev/null || docker compose up -d --build edge restic ldap
for i in $(seq 1 120); do
  docker compose exec -T edge docker info >/dev/null 2>&1 && break
  [ "$i" = 120 ] && { echo "Docker na edgeu se nije pokrenuo" >&2; docker compose logs edge | tail -40; exit 1; }
  sleep 1
done

edge() { docker compose -f "$HERE/compose.yml" exec -T edge "$@"; }

say "Imageovi spaas-caddy i $NODE_IMAGE na edgeu"
load_image() {
  local img="$1" ctx="$2"
  if ! edge docker image inspect "$img" >/dev/null 2>&1; then
    docker image inspect "$img" >/dev/null 2>&1 || docker build -t "$img" "$ctx"
    docker save "$img" | edge docker load
  fi
}
load_image "$CADDY_IMAGE" "$ROOT/images/caddy"
load_image "$NODE_IMAGE" "$ROOT/images/node"

say "Git remote (lokalni bare repo)"
if [ ! -d "$REMOTE" ]; then
  git init -q --bare --initial-branch=main "$REMOTE"
fi

if [ ! -f "$STATE/repo/cluster.yml" ]; then
  say "Init klastera ($DOMAIN, TLS internal)"
  cd "$ROOT/controller"
  if [ ! -f target/quarkus-app/quarkus-run.jar ]; then
    ./mvnw -q package -DskipTests -Dquarkus.quinoa=false
  fi
  java -Dspaas.keys-dir="$KEYS" -Dspaas.state-dir="$STATE" -jar target/quarkus-app/quarkus-run.jar init \
    --base-domain "$DOMAIN" --acme-email "dev@$DOMAIN" --repo "$REMOTE" --tls internal \
    --edge-address 127.0.0.1 --edge-port "$SSH_PORT"
  cd "$HERE"
fi

say "Caddy na gatewayu"
# bazna putanja i mreža gatewaya iz cluster.yml (novi init: /apps i spaas-network; stari dev klaster: /services i edge)
CLUSTER_YML=$(git --git-dir="$REMOTE" show main:cluster.yml)
BASE=$(printf '%s\n' "$CLUSTER_YML" | sed -n 's/^basePath: *//p')
BASE=${BASE:-/services}
NET=$(printf '%s\n' "$CLUSTER_YML" | sed -n 's/^gatewayNetwork: *//p')
NET=${NET:-edge}
edge sh -c "docker network inspect $NET >/dev/null 2>&1 || docker network create $NET"
if ! edge test -f "$BASE/caddy/compose.yml"; then
  edge mkdir -p "$BASE/caddy/conf"
  sed -e "s|\${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}|$IMAGES_PREFIX|" -e "s|spaas-network|$NET|g" \
    "$ROOT/deploy/gateway/caddy/compose.yml" | edge sh -c "cat > $BASE/caddy/compose.yml"
  edge sh -c ": > $BASE/caddy/.env && chmod 600 $BASE/caddy/.env"
  git --git-dir="$REMOTE" show main:caddy/Caddyfile | edge sh -c "cat > $BASE/caddy/conf/Caddyfile"
fi
edge sh -c "cd $BASE/caddy && docker compose up -d"

cat <<EOF

Okruženje radi.
  edge (SSH):       ssh -p $SSH_PORT -i $KEYS/id_ed25519 root@127.0.0.1
  Docker na edgeu:  docker compose -f $HERE/compose.yml exec edge docker ps
  restic cilj:      rest:http://10.250.77.10:8000/   (Postavke → Backup, tip rest-server)
  LDAP (razvoj):    ldap://127.0.0.1:3890, uid=admin,dc=spaas,dc=dev / ldap-admin-dev (dev/stack/README.md)
  servisi:          https://<ime>.$DOMAIN  (Caddy, TLS internal: preglednik će upozoriti na CA)
EOF

if [ "${SPAAS_DEV_NO_CONTROLLER:-}" = 1 ]; then
  echo "  kontroler:        cd controller && ./mvnw quarkus:dev -Dquarkus.profile=stack"
  exit 0
fi

say "Kontroler (quarkus:dev, profil stack)"
cat <<EOF
  GUI:              http://${SPAAS_DEV_GUI_HOST:-127.0.0.1}:5173   (Vite; :8080 ne služi stranice s [ ] u putanji)
  prijava:          admin / admin-lozinka-dev
EOF
cd "$ROOT/controller"
export SPAAS_DEV_GUI_HOST="${SPAAS_DEV_GUI_HOST:-127.0.0.1}"
exec ./mvnw quarkus:dev -Dquarkus.profile=stack
