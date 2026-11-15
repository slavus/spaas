#!/usr/bin/env bash
# Provjera demo klastera Northwind (nakon dev/demo/up.sh): GUI odgovara, prijava demo računom radi, /api/nodes daje
# 3 noda koja kolektor vidi kao "ok", /api/services >= 6, metrike nisu prazne (30 dana), postgres ima >= 30 backupa (30 iz povijesti + prvi pravi).
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
URL="http://127.0.0.1:${SPAAS_DEMO_GUI_PORT:-18080}"
CREDS="$HERE/seed/credentials.txt"
JAR="$(mktemp)"
trap 'rm -f "$JAR"' EXIT
fails=0
check() {
  if [ "$2" = ok ]; then printf '  ok    %s\n' "$1"; else printf '  FAIL  %s: %s\n' "$1" "$2"; fails=$((fails + 1)); fi
}
need() { command -v "$1" >/dev/null || { echo "nedostaje $1" >&2; exit 2; }; }
need curl; need jq

code=$(curl -s -o /dev/null -w '%{http_code}' -m 10 "$URL/" || true)
[ "$code" = 200 ] && check "GUI odgovara ($URL)" ok || check "GUI odgovara ($URL)" "HTTP $code"

[ -s "$CREDS" ] || { check "prijava" "nema $CREDS"; exit 1; }
pw=$(sed -n 's/^demo //p' "$CREDS")
code=$(curl -s -o /dev/null -w '%{http_code}' -m 20 -c "$JAR" -H 'Content-Type: application/json' \
  --data-binary "$(jq -nc --arg p "$pw" '{username: "demo", password: $p}')" "$URL/api/auth/login" || true)
[ "$code" = 204 ] && check "prijava demo" ok || check "prijava demo" "HTTP $code"
api() { curl -sf -m 30 -b "$JAR" "$URL$1"; }

nodes=$(api /api/nodes | jq -r '[.[].name] | sort | join(",")' || echo "?")
[ "$nodes" = "gateway,node-1,node-2" ] && check "3 noda ($nodes)" ok || check "3 noda" "$nodes"
# kolektor: stanje noda nakon prvog čitanja (do ~1 min nakon pokretanja kontrolera)
states=""
for _ in $(seq 1 45); do
  states=$(api /api/metrics/nodes | jq -r '[.nodes[] | .state] | join(",")' || echo "?")
  [ "$states" = "ok,ok,ok" ] && break
  sleep 2
done
[ "$states" = "ok,ok,ok" ] && check "nodeovi up ($states)" ok || check "nodeovi up" "$states"

svcs=$(api /api/services | jq 'length' || echo 0)
[ "$svcs" -ge 6 ] && check "servisi >= 6 ($svcs)" ok || check "servisi >= 6" "$svcs"

pts=$(api '/api/metrics/nodes/node-1?range=30d' | jq '[.series.cpu.values[]? | select(. != null)] | length' || echo 0)
[ "$pts" -ge 300 ] && check "metrike node-1, 30 dana ($pts točaka)" ok || check "metrike node-1, 30 dana" "$pts točaka"
spts=$(api '/api/metrics/services/api?range=7d' | jq '[.. | numbers] | length' || echo 0)
[ "$spts" -ge 100 ] && check "metrike servisa api ($spts vrijednosti)" ok || check "metrike servisa api" "$spts"

backups=$(api /api/services/postgres/backups | jq 'length' || echo 0)
# 30 iz povijesti (seeder) + prvi pravi backup pri deployu
[ "$backups" -ge 30 ] && check "backupi postgres (>= 30: $backups)" ok || check "backupi postgres (>= 30)" "$backups"

echo
[ "$fails" = 0 ] && echo "smoke: sve prolazi" || { echo "smoke: $fails neuspjelih provjera"; exit 1; }
