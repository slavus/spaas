#!/usr/bin/env bash
# Gasi demo klaster Northwind i briše sve što je dev/demo/up.sh stvorio: kontejnere, mreže, volumene i imageove s
# labelom net.slavus.spaas.demo=1 (samo po labeli, nikad prune), te dev/demo/.data i dev/demo/seed/credentials.txt.
#   --keep-images  imageovi ostaju (brži sljedeći up.sh)
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
LABEL="net.slavus.spaas.demo=1"
START=$(date +%s)

SPAAS_DEMO_AUTHORIZED_KEY=x docker compose -f "$HERE/compose.yml" down -v --remove-orphans --timeout 5 \
  >/dev/null 2>&1 || true
# ostaci po labeli (npr. prekinuti up.sh)
ids=$(docker ps -aq --filter "label=$LABEL")
[ -z "$ids" ] || docker rm -fv $ids >/dev/null
ids=$(docker network ls -q --filter "label=$LABEL")
[ -z "$ids" ] || docker network rm $ids >/dev/null
ids=$(docker volume ls -q --filter "label=$LABEL")
[ -z "$ids" ] || docker volume rm $ids >/dev/null
if [ "${1:-}" != --keep-images ]; then
  # samo vlastiti imageovi: labela I ime spaas-demo* (labele se nasljeđuju u imageove izgrađene FROM demo imagea);
  # bez -f, pa image koji još nešto koristi ostaje i vidi se u brojanju na kraju
  refs=$(docker images --filter "label=$LABEL" --format '{{.Repository}}:{{.Tag}}' | grep '^spaas-demo' | sort -u || true)
  [ -z "$refs" ] || docker rmi $refs >/dev/null
fi
rm -rf "$HERE/.data" "$HERE/seed/credentials.txt"

left=$(( $(docker ps -aq --filter "label=$LABEL" | wc -l) + $(docker network ls -q --filter "label=$LABEL" | wc -l) \
  + $(docker volume ls -q --filter "label=$LABEL" | wc -l) ))
[ "${1:-}" = --keep-images ] || left=$((left + $(docker images -q --filter "label=$LABEL" | wc -l)))
echo "Demo klaster obrisan ($(($(date +%s) - START)) s); preostalo objekata s labelom $LABEL: $left"
[ "$left" = 0 ]
