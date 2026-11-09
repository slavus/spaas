#!/usr/bin/env bash
# Bez argumenata pokreće supercronic nad crontabom koji generira kontroler (prazan crontab je u redu).
# S argumentima izvodi zadanu naredbu (npr. pomoćni kontejner `docker run spaas/node sqlite3 ...`).
set -euo pipefail

if [ "$#" -gt 0 ]; then
  exec "$@"
fi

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
