#!/usr/bin/env bash
# Zaustavlja razvojno okruženje. S --reset briše i sve podatke (volumeni edgea i restica, git remote, ključeve,
# stanje kontrolera), pa sljedeći up.sh radi init ispočetka.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export SPAAS_DEV_AUTHORIZED_KEY=x
cd "$HERE"
if [ "${1:-}" = --reset ]; then
  docker compose down -v
  rm -rf "$HERE/.data"
  echo "Okruženje i podaci obrisani."
else
  docker compose down
  echo "Okruženje zaustavljeno; podaci su sačuvani (dev/stack/.data i Docker volumeni)."
fi
