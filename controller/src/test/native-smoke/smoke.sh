#!/usr/bin/env bash
# Ručni smoke test native imagea: SSH prijava na node (MINA) i git preko ssh:// (JGit), bez JVM-a.
# Vidi README.md u istom direktoriju. Izlaz 0 znači da je servis pokrenut na nodeu i odgovara kroz Caddy.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/../../../.." && pwd)
BIN=${BIN:-$(ls "$ROOT"/controller/target/*-runner 2>/dev/null | head -1)}
WORK=${WORK:-$(mktemp -d /tmp/spaas-native-smoke.XXXXXX)}
NODE=${NODE:-spaas-native-smoke-node}
NODE_IMAGE=spaas-e2e-node
SSH_PORT=${SSH_PORT:-2222}
HTTP_PORT=${HTTP_PORT:-18080}
ADMIN_PASSWORD=smoke-lozinka-123
REPO="ssh://root@127.0.0.1:${SSH_PORT}/srv/repo.git"
API="http://127.0.0.1:${HTTP_PORT}"
SERVER_PID=

step() { printf '\n=== %s\n' "$*"; }
fail() { printf 'SMOKE PAO: %s\n' "$*" >&2; exit 1; }

cleanup() {
    if [ -n "$SERVER_PID" ]; then kill "$SERVER_PID" 2>/dev/null || true; fi
    if [ -z "${KEEP:-}" ]; then docker rm -f "$NODE" >/dev/null 2>&1 || true; fi
}
trap cleanup EXIT

[ -x "$BIN" ] || fail "nema native binarnog ($BIN); prvo: controller/mvnw -f controller/pom.xml package -Dnative -Dquarkus.native.container-build=true"
export SPAAS_KEYS_DIR="$WORK/keys" SPAAS_STATE_DIR="$WORK/state"
echo "binarni: $BIN"
echo "radni direktorij: $WORK"

step "1. node kontejner (docker:dind + sshd) s bare git repoom"
docker build -q --network host -t "$NODE_IMAGE" "$ROOT/controller/src/test/docker/node"
docker rm -f "$NODE" >/dev/null 2>&1 || true
# ključ kontrolera još ne postoji; dodaje se nakon prvog inita
docker run -d --privileged --name "$NODE" -p "127.0.0.1:${SSH_PORT}:22" -e AUTHORIZED_KEY="# privremeno" \
    "$NODE_IMAGE" >/dev/null
for _ in $(seq 1 180); do
    docker logs "$NODE" 2>&1 | grep -q 'Server listening on' && break
    sleep 1
done
docker logs "$NODE" 2>&1 | grep -q 'Server listening on' || fail "sshd na nodeu se nije pokrenuo"
docker exec "$NODE" apk add --no-cache -q git
docker exec "$NODE" git init -q --bare --initial-branch=main /srv/repo.git
echo "repo: $REPO"

step "2. native init bez ovlaštenog ključa (očekivano: izlaz 3 i javni ključ)"
set +e
"$BIN" init --base-domain test.local --acme-email admin@test.local --repo "$REPO" --tls internal \
    --edge-address 127.0.0.1 --edge-port "$SSH_PORT" | tee "$WORK/init1.log"
code=${PIPESTATUS[0]}
set -e
[ "$code" = 3 ] || fail "prvi init: očekivan izlaz 3, dobiven $code"
PUBKEY=$(grep -E '^  ssh-ed25519 ' "$WORK/init1.log" | head -1 | sed 's/^  //')
[ -n "$PUBKEY" ] || fail "init nije ispisao javni ključ"
docker exec "$NODE" sh -c "printf '%s\n' '$PUBKEY' >> /root/.ssh/authorized_keys"

step "3. native init s ključem (git clone/push preko ssh://, probe host ključa edge noda)"
"$BIN" init --base-domain test.local --acme-email admin@test.local --repo "$REPO" --tls internal \
    --edge-address 127.0.0.1 --edge-port "$SSH_PORT" | tee "$WORK/init2.log"
docker exec "$NODE" git --git-dir=/srv/repo.git log --format='%h %an: %s' main

step "4. Caddy na edge nodeu (kao u SingleNodeE2EIT; slika caddy:2.10 umjesto spaas-caddy)"
sed -E 's#image: ([^ ]*/)?spaas[/-]caddy[^ ]*#image: caddy:2.10#' "$ROOT/deploy/gateway/caddy/compose.yml" > "$WORK/caddy-compose.yml"
docker exec "$NODE" mkdir -p /services/caddy/conf /services/caddy/_data/data /services/caddy/_data/config
docker cp "$WORK/caddy-compose.yml" "$NODE:/services/caddy/compose.yml"
docker exec "$NODE" sh -c ': > /services/caddy/.env && chmod 600 /services/caddy/.env'
docker exec "$NODE" sh -c 'git --git-dir=/srv/repo.git show main:caddy/Caddyfile > /services/caddy/conf/Caddyfile'
docker exec "$NODE" docker network create edge >/dev/null
docker exec "$NODE" docker compose -f /services/caddy/compose.yml up -d --wait

step "5. native poslužitelj"
SPAAS_REPO_URL="$REPO" SPAAS_ADMIN_PASSWORD="$ADMIN_PASSWORD" QUARKUS_HTTP_HOST=127.0.0.1 \
    QUARKUS_HTTP_PORT="$HTTP_PORT" "$BIN" > "$WORK/server.log" 2>&1 &
SERVER_PID=$!
for _ in $(seq 1 60); do
    curl -sf "$API/q/health/ready" >/dev/null 2>&1 && break
    sleep 0.5
done
curl -sf "$API/q/health/ready" || { cat "$WORK/server.log"; fail "poslužitelj nije spreman"; }
echo
grep -E 'started in|Listening on' "$WORK/server.log" || true

step "6. prijava i spremanje servisa whoami (apply=true)"
COOKIES="$WORK/cookies.txt"
login=$(curl -s -o /dev/null -w '%{http_code}' -c "$COOKIES" -H 'Content-Type: application/json' \
    -d "{\"username\":\"admin\",\"password\":\"$ADMIN_PASSWORD\"}" "$API/api/auth/login")
[ "$login" = 204 ] || fail "prijava: HTTP $login"
HEAD=$(curl -sf -b "$COOKIES" "$API/api/head" | jq -r .head)
echo "head: $HEAD"
COMPOSE=$(cat <<'YAML'
services:
  whoami:
    image: traefik/whoami
    restart: unless-stopped
    env_file: [.env]
    networks: [internal, edge]
    labels:
      spaas.backup: none
    deploy:
      resources:
        limits: {cpus: "0.5", memory: 128M}
networks:
  internal: {}
  edge:
    external: true
YAML
)
jq -n --arg compose "$COMPOSE" --arg head "$HEAD" '{
    spec: {name: "whoami", node: "edge", domain: "who.test.local", expose: {container: "whoami", port: 80}},
    compose: $compose,
    env: [{key: "WHOAMI_NAME", value: "native-smoke", secret: false}],
    message: "whoami: native smoke",
    apply: true,
    expectedHead: $head}' > "$WORK/save.json"
code=$(curl -s -o "$WORK/save-response.json" -w '%{http_code}' -b "$COOKIES" -X PUT \
    -H 'Content-Type: application/json' --data @"$WORK/save.json" "$API/api/services/whoami")
cat "$WORK/save-response.json"; echo
[ "$code" = 200 ] || fail "PUT /api/services/whoami: HTTP $code"
[ "$(jq -r .applied "$WORK/save-response.json")" = true ] || fail "servis nije primijenjen"

step "7. provjera na nodeu"
docker exec "$NODE" docker ps --filter name=whoami-whoami-1 --format '{{.Names}} {{.Image}} {{.Status}}'
docker exec "$NODE" docker ps --filter name=whoami-whoami-1 --format '{{.Status}}' | grep -q '^Up' \
    || fail "kontejner whoami-whoami-1 ne radi"
body=""
for _ in $(seq 1 30); do
    body=$(docker exec "$NODE" curl -sk --max-time 5 --resolve who.test.local:443:127.0.0.1 https://who.test.local/ || true)
    echo "$body" | grep -q 'Name: native-smoke' && break
    sleep 2
done
echo "$body" | head -3
echo "$body" | grep -q 'Name: native-smoke' || fail "who.test.local kroz Caddy ne odgovara"
docker exec "$NODE" git --git-dir=/srv/repo.git log --format='%h %an: %s' -2 main
echo "RSS poslužitelja (KiB): $(ps -o rss= -p "$SERVER_PID")"

step "SMOKE PROŠAO"
