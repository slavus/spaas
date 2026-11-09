#!/usr/bin/env bash
# Bez argumenata pokreće supercronic nad crontabom koji generira kontroler (prazan crontab je u redu).
# S argumentima izvodi zadanu naredbu (npr. pomoćni kontejner `docker run spaas/node sqlite3 ...`).
set -euo pipefail

if [ "$#" -gt 0 ]; then
  exec "$@"
fi

CRONTAB="${SPAAS_CRONTAB:-/etc/spaas/backup/crontab}"
BACKUPS="${SPAAS_BACKUPS:-/backups}"
# isto kao BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES u kontroleru
RESTORE_MARKER_MAX_AGE_MINUTES=720

log() {
  printf '%s [spaas-node] %s\n' "$(date -u +%H:%M:%S)" "$*"
}

# Backup prekinut dok su kontejneri bili zaustavljeni (SIGKILL, restart noda, obnova spaas-node) ostavlja popis u
# /backups/<servis>/.stopped (BackupScript.STOPPED_FILE). Pri pokretanju spaas-node, prije schedulera, ti se
# kontejneri pokreću (najbolje što se može: neuspjeh se samo bilježi, a popis ostaje za sljedeći backup servisa).
# Servis s oznakom vraćanja u tijeku se ne dira: njegove kontejnere je zaustavilo vraćanje.
recover_stopped() {
  local f dir svc name id ids ok
  for f in "$BACKUPS"/*/.stopped; do
    [ -f "$f" ] || continue
    dir="${f%/.stopped}"
    svc="${dir##*/}"
    if [ -n "$(find "$dir/.restore-running" -maxdepth 0 -mmin "-$RESTORE_MARKER_MAX_AGE_MINUTES" 2>/dev/null)" ]; then
      log "$svc: vraćanje u tijeku, zaustavljeni kontejneri iz $f se ne pokreću"
      continue
    fi
    ok=1
    while IFS= read -r name; do
      [ -n "$name" ] || continue
      if ! ids="$(docker ps -aq --filter "label=com.docker.compose.project=$svc" \
          --filter "label=com.docker.compose.service=$name")"; then
        log "$svc: popis kontejnera za $name nije dostupan" | tee -a "$dir/backup.log"
        ok=0
        continue
      fi
      if [ -z "$ids" ]; then
        # kao skripta backupa: servis bez kontejnera (uklonjen iz composea) se izbacuje iz popisa
        log "$svc: $name više nema kontejner, izbacujem ga iz popisa zaustavljenih" | tee -a "$dir/backup.log"
        continue
      fi
      for id in $ids; do
        if docker start "$id" >/dev/null; then
          log "$svc: pokrenut $name ($id) koji je zaustavio prekinuti backup" | tee -a "$dir/backup.log"
        else
          log "$svc: pokretanje $name ($id) nije uspjelo" | tee -a "$dir/backup.log"
          ok=0
        fi
      done
    done < "$f"
    if [ "$ok" -eq 1 ]; then
      rm -f -- "$f"
    fi
  done
}

recover_stopped || log "Pokretanje kontejnera prekinutih backupa nije uspjelo"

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
