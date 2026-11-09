#!/usr/bin/env bash
# Pokreće supercronic nad crontabom koji generira kontroler. Prazan crontab je u redu.
set -euo pipefail

CRONTAB="${SPAAS_CRONTAB:-/etc/spaas/backup/crontab}"

if [ ! -f "$CRONTAB" ]; then
  mkdir -p "$(dirname "$CRONTAB")" 2>/dev/null || true
  if ! : > "$CRONTAB" 2>/dev/null; then
    # direktorij nije zapisiv: koristi prazan crontab izvan njega
    CRONTAB=/tmp/crontab
    : > "$CRONTAB"
  fi
fi

# -inotify: promjena crontaba (novi raspored iz kontrolera) vrijedi bez restarta kontejnera
exec supercronic -inotify "$CRONTAB"
