package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.deploy.ComposeCmd;

/**
 * Generira bash skriptu backupa ({@code /etc/spaas/backup/<svc>.sh}) koja se izvodi u kontejneru {@code spaas/node}:
 * flock, pokretanje kontejnera koje je ostavio prekinuti backup ({@link #STOPPED_FILE}), trap (post hookovi, pokretanje
 * zaustavljenog, {@code last.json} s {@code failed}, brisanje nepotpune snimke), koraci načina, manifest, lokalna
 * retencija, restic i {@code last.json} s {@code ok}.
 *
 * <p>Okolina: {@code SPAAS_MODE} (online|app-stop|full-stop) nadjačava planirani način;
 * {@code SPAAS_IGNORE_RESTORE_MARKER} (neprazno) zaobilazi oznaku vraćanja (sigurnosna snimka samog vraćanja);
 * {@code SPAAS_KEEP_UNTIL} (YYYYMMDD) označava završnu snimku ({@link #KEEP_UNTIL_FILE});
 * {@code SPAAS_REASON} (schedule|manual|final|safety|verify|upgrade|move, zadano schedule) je povod snimke u
 * manifestu; {@code SPAAS_LEAVE_STOPPED} (neprazno, samo uz način full-stop) ostavlja servis zaustavljen nakon kopije
 * (premještanje): ni korak pokretanja ni trap ga ne pokreću, a o pokretanju odlučuje kontroler;
 * {@code progress.json} ({@code ts}, {@code phase}, neobavezno {@code percent}) postoji dok backup traje
 * (postotak dolazi iz rsyncova {@code --info=progress2}, bez {@code du}; {@code SPAAS_PROGRESS_EVERY} sekundi je
 * najmanji razmak zapisa postotka, zadano 30, manje samo u testovima);
 * {@code SPAAS_BACKUPS} i {@code SPAAS_ETC} (zadano {@code /backups} i {@code /etc/spaas}) postoje zbog testova.
 */
public final class BackupScript {

    /**
     * Oznaka {@code /backups/<svc>/.restore-running}: dok je vraćanje servisa u tijeku (između sigurnosne snimke i
     * pokretanja), skripta odmah nakon flocka izlazi sa statusom {@code skipped}, bez snimke i lokalne retencije.
     * Oznaka starija od {@value #RESTORE_MARKER_MAX_AGE_MINUTES} min (kontroler pao usred vraćanja) se zanemaruje.
     */
    public static final String RESTORE_MARKER = ".restore-running";
    public static final int RESTORE_MARKER_MAX_AGE_MINUTES = 720;
    /**
     * Oznaka {@code /backups/<svc>/.spaas-hold}, bez roka: nedovršena nova glavna verzija Postgresa (stari podaci u
     * {@code _old/}). Dok postoji, skripta nakon flocka izlazi sa statusom {@code skipped} (i ne pokreće kontejnere
     * koje je ostavio prekinuti backup), da snimka praznog ili novog {@code _data} ne potisne retencijom dobre.
     * Postavlja je posao nadogradnje prije premještanja podataka, briše čuvar kad više nema nedovršenih upisa.
     */
    public static final String HOLD_MARKER = ".spaas-hold";

    /**
     * {@code /backups/<svc>/.stopped}: servisi (compose) koje je backup zaustavio, red po red. Zapisuje se atomski prije
     * zaustavljanja i briše tek nakon uspješnog pokretanja. Ako backup prekine nešto što trap ne vidi (SIGKILL,
     * restart noda, obnova {@code spaas-node}), sljedeće izvođenje skripte pod flockom (i {@code entrypoint.sh} pri
     * pokretanju {@code spaas/node}) ih pokreće i briše popis.
     */
    public static final String STOPPED_FILE = ".stopped";

    /**
     * Završna snimka (brisanje servisa): {@code SPAAS_KEEP_UNTIL=<YYYYMMDD>} zapisuje datum u {@code <snimka>/.keep-until}
     * (prije manifesta, pa je datoteka u manifestu) i dodaje resticove oznake {@value #FINAL_TAG} i
     * {@value #KEEP_TAG_PREFIX}{@code <datum>}. Lokalna retencija snimku s oznakom koja još vrijedi (datum je danas ili
     * kasnije, UTC) ne broji i ne briše. {@link ResticMaintenance} čuva snimke s {@value #FINAL_TAG}
     * ({@code --keep-tag}) i skida tu oznaku kad datum prođe. Nakon tog datuma vrijede uobičajena pravila.
     */
    public static final String KEEP_UNTIL_FILE = ".keep-until";
    public static final String KEEP_TAG_PREFIX = "keep-until-";
    public static final String FINAL_TAG = "spaas-final";
    /** Koliko se dana čuva završna snimka obrisanog servisa. */
    public static final int FINAL_KEEP_DAYS = 30;

    private BackupScript() {}

    public static String render(BackupPlan p, String basePath) {
        String cmd = ComposeCmd.of(basePath, p.service());
        StringBuilder sb = new StringBuilder();
        sb.append("#!/usr/bin/env bash\n")
                .append("# Backup servisa ").append(p.service()).append(". Generirao spaas; ne uređivati ručno.\n")
                .append("set -euo pipefail\n\n")
                .append("SVC=").append(quote(p.service())).append('\n')
                .append("NODE=").append(quote(p.node())).append('\n')
                .append("COMMIT=").append(quote(p.commit())).append('\n')
                .append("PLANNED_MODE=").append(quote(p.mode())).append('\n')
                .append("KEEP_LOCAL=").append(p.keepLocal()).append('\n')
                .append("""
                        BACKUPS="${SPAAS_BACKUPS:-/backups}"
                        ETC="${SPAAS_ETC:-/etc/spaas}"
                        MODE="${SPAAS_MODE:-$PLANNED_MODE}"
                        KEEP_UNTIL="${SPAAS_KEEP_UNTIL:-}"
                        REASON="${SPAAS_REASON:-schedule}"
                        LEAVE_STOPPED="${SPAAS_LEAVE_STOPPED:-}"
                        PROGRESS_EVERY="${SPAAS_PROGRESS_EVERY:-30}"
                        SVC_DIR="$BACKUPS/$SVC"
                        PROGRESS_FILE="$SVC_DIR/progress.json"
                        HEARTBEAT_PID=""
                        """)
                .append("STOPPED_FILE=\"$SVC_DIR/").append(STOPPED_FILE).append("\"\n")
                .append("""
                        TS="$(date -u +%Y%m%dT%H%M%SZ)"
                        TS_ISO="${TS:0:4}-${TS:4:2}-${TS:6:2}T${TS:9:2}:${TS:11:2}:${TS:13:2}Z"
                        SNAP="$SVC_DIR/$TS"
                        STARTED="$(date +%s)"
                        CURRENT_STEP="priprema"
                        FAIL_REASON=""
                        STOPPED=()
                        RECOVERED=""
                        PREV=""
                        POST_DONE=0
                        SNAP_CREATED=0
                        COMPLETE=0

                        log() {
                          printf '%s [%s] %s\\n' "$(date -u +%H:%M:%S)" "$SVC" "$*"
                        }

                        # write_last <ok|failed|skipped> [greška] [veličina u bajtovima]
                        write_last() {
                          local status="$1" error="${2:-}" size="${3:-0}" dur
                          dur=$(( $(date +%s) - STARTED ))
                          mkdir -p "$SVC_DIR"
                          # povod i način: neuspjeli pokušaj nema manifest, pa ih tablica snimki čita odavde
                          jq -n --arg ts "$TS_ISO" --arg status "$status" --argjson durationSec "$dur" \\
                              --argjson sizeBytes "$size" --arg error "$error" --arg recovered "$RECOVERED" \\
                              --arg reason "$REASON" --arg mode "$MODE" \\
                              '{ts: $ts, status: $status, durationSec: $durationSec, sizeBytes: $sizeBytes,
                                reason: $reason, mode: $mode}
                               + (if $error == "" then {} else {error: $error} end)
                               + (if $recovered == "" then {} else {recovered: ($recovered | split(" "))} end)' \\
                              > "$SVC_DIR/.last.tmp"
                          mv -f "$SVC_DIR/.last.tmp" "$SVC_DIR/last.json"
                        }

                        # progress <korak> [postotak]: oznaka backupa u tijeku ($PROGRESS_FILE). Čita je sinkronizacija
                        # stanja u kontroleru (popis servisa pokazuje "u tijeku", s postotkom kad je poznat). Pogreška
                        # pri pisanju nikad ne ruši backup.
                        progress() {
                          local tmp="$SVC_DIR/.progress.$BASHPID.tmp"
                          jq -nc --arg ts "$TS_ISO" --arg phase "$1" --arg pct "${2:-}" \\
                              '{ts: $ts, phase: $phase} + (if $pct == "" then {} else {percent: ($pct | tonumber)} end)' \\
                              > "$tmp" 2>/dev/null && mv -f "$tmp" "$PROGRESS_FILE" || true
                        }

                        # Oznaka vrijedi dok joj je mtime svjež: srce kuca (touch) dok god skripta živi, pa oznaka koju
                        # ostavi SIGKILL zastari sama. Pozadinski procesi ne drže flock (fd 9) ni izlaz.
                        start_heartbeat() {
                          local parent=$$
                          (
                            exec 9>&- </dev/null >/dev/null 2>&1
                            while kill -0 "$parent" 2>/dev/null; do
                              sleep 30
                              touch -c -- "$PROGRESS_FILE" 2>/dev/null || true
                            done
                          ) &
                          HEARTBEAT_PID=$!
                        }

                        stop_watchers() {
                          if [ -n "$HEARTBEAT_PID" ]; then
                            kill "$HEARTBEAT_PID" 2>/dev/null || true
                            wait "$HEARTBEAT_PID" 2>/dev/null || true
                          fi
                          HEARTBEAT_PID=""
                        }

                        # Popis kontejnera koje backup zaustavlja, atomski i prije zaustavljanja: ako backup prekine
                        # SIGKILL, restart noda ili obnova spaas-node, pokreće ih sljedeći backup (i entrypoint).
                        remember_stopped() {
                          if [ "${#STOPPED[@]}" -eq 0 ]; then
                            return 0
                          fi
                          printf '%s\\n' "${STOPPED[@]}" > "$SVC_DIR/.stopped.tmp"
                          mv -f "$SVC_DIR/.stopped.tmp" "$STOPPED_FILE"
                        }

                        # snap_rsync <izvor/> <putanja u data/, '' za cijeli data/> [rsync opcije...]
                        # Nepromijenjene datoteke postaju tvrde poveznice na prethodnu potpunu snimku ($PREV).
                        # rsync izmijenjenu datoteku piše kao novu i preimenuje je, pa se starija
                        # snimka ne mijenja (zato ovdje nikad opcija za pisanje na mjestu).
                        snap_rsync() {
                          local src="$1" rel="$2" link=() rc=0
                          shift 2
                          if [ -n "$PREV" ] && [ -d "$PREV/data/$rel" ]; then
                            link=("--link-dest=$PREV/data/$rel")
                          fi
                          mkdir -p "$SNAP/data/$rel"
                          # napredak iz samog rsynca (--info=progress2), bez du preko izvora ili kopije: dok su
                          # kontejneri zaustavljeni, svaki dodatni prolaz po disku produžuje zastoj
                          rsync -a --delete --info=progress2 "${link[@]}" "$@" "$src" "$SNAP/data/$rel" \\
                              | watch_rsync_progress || rc=$?
                          return "$rc"
                        }

                        # watch_rsync_progress: čita stdout rsynca --info=progress2 (retci odvojeni s \\r) i zapisuje
                        # postotak najčešće svakih $PROGRESS_EVERY s, najviše 99 % i nikad manji od prethodnog
                        # (rsync s inkrementalnom rekurzijom zna procjenu smanjiti). Radi pod nice/ionice, ne drži
                        # flock (fd 9) i uvijek završava s 0, pa izlaz cjevovoda ostaje rsyncov (pipefail).
                        watch_rsync_progress() {
                          (
                            exec 9>&-
                            renice -n 19 -p "$BASHPID" >/dev/null 2>&1 || true
                            ionice -c 3 -p "$BASHPID" >/dev/null 2>&1 || true
                            local line pct best=-1 last=0 now
                            while IFS= read -r -d $'\\r' line || [ -n "$line" ]; do
                              if [[ "$line" =~ [[:space:]]([0-9]{1,3})%[[:space:]] ]]; then
                                pct="${BASH_REMATCH[1]}"
                                pct=$(( pct > 99 ? 99 : pct ))
                                now="$EPOCHSECONDS"
                                if [ "$pct" -gt "$best" ] && [ $(( now - last )) -ge "$PROGRESS_EVERY" ]; then
                                  best="$pct"
                                  last="$now"
                                  progress "$CURRENT_STEP" "$pct"
                                fi
                              fi
                              line=""
                            done
                          ) || true
                        }

                        # dir_kb <direktorij>...: zbroj du -sk postojećih direktorija u KiB
                        dir_kb() {
                          local total=0 d kb
                          for d in "$@"; do
                            if [ -d "$d" ]; then
                              kb="$(du -sk -- "$d" 2>/dev/null | cut -f1)" || true
                              total=$(( total + ${kb:-0} ))
                            fi
                          done
                          echo "$total"
                        }

                        """);

        // svi post hookovi se izvode i kad neki ne uspije; neuspjeh se vraća tek na kraju
        sb.append("run_post_hooks() {\n  local failed=0\n");
        for (BackupStep h : p.postHooks()) {
            sb.append("  log ").append(quote(h.description())).append('\n');
            sb.append("  if ! ").append(h.shell().strip()).append("; then\n");
            sb.append("    log ").append(quote("Post hook nije uspio: " + h.description())).append('\n');
            sb.append("    failed=1\n");
            sb.append("  fi\n");
        }
        sb.append("  POST_DONE=1\n  return \"$failed\"\n}\n\n");

        sb.append("on_exit() {\n")
                .append("  local rc=$?\n")
                .append("  set +e\n")
                .append("  if [ \"${#STOPPED[@]}\" -gt 0 ] && [ -n \"$LEAVE_STOPPED\" ]; then\n")
                // premještanje/nadogradnja: o pokretanju odlučuje kontroler; popis ostaje kao zadnja zaštita
                .append("    log \"Kontejneri ostaju zaustavljeni (SPAAS_LEAVE_STOPPED); popis ostaje u $STOPPED_FILE\"\n")
                .append("  elif [ \"${#STOPPED[@]}\" -gt 0 ]; then\n")
                .append("    if ").append(cmd).append(" start \"${STOPPED[@]}\"; then\n")
                .append("      rm -f -- \"$STOPPED_FILE\"\n")
                .append("    else\n")
                .append("      log \"Pokretanje kontejnera nije uspjelo; popis ostaje u $STOPPED_FILE\"\n")
                .append("    fi\n")
                .append("  fi\n")
                .append("  if [ \"$POST_DONE\" -eq 0 ]; then\n")
                .append("    run_post_hooks || log \"Post hookovi nisu uspjeli\"\n")
                .append("  fi\n")
                .append("""
                          stop_watchers
                          rm -f -- "$PROGRESS_FILE" "$SVC_DIR"/.progress.*.tmp
                          if [ "$rc" -ne 0 ]; then
                            if [ "$SNAP_CREATED" -eq 1 ] && [ "$COMPLETE" -eq 0 ]; then
                              rm -rf -- "$SNAP"
                            fi
                            write_last failed "${FAIL_REASON:-korak nije uspio: $CURRENT_STEP (izlaz $rc)}"
                            log "Backup nije uspio: ${FAIL_REASON:-$CURRENT_STEP (izlaz $rc)}"
                          fi
                          exit "$rc"
                        }

                        """);

        for (Map.Entry<String, List<BackupStep>> e : p.stepsByMode().entrySet()) {
            sb.append(function(e.getKey())).append("() {\n");
            boolean postEmitted = false;
            for (BackupStep s : e.getValue()) {
                if (p.postHooks().contains(s)) {
                    // post hookovi (uzastopni u koracima) izvode se zajedno kroz run_post_hooks
                    if (!postEmitted) {
                        sb.append("  CURRENT_STEP='Post hookovi'\n");
                        sb.append("  log \"$CURRENT_STEP\"\n");
                        sb.append("  progress \"$CURRENT_STEP\"\n");
                        sb.append("  run_post_hooks\n");
                        postEmitted = true;
                    }
                    continue;
                }
                sb.append("  CURRENT_STEP=").append(quote(s.description())).append('\n');
                sb.append("  log \"$CURRENT_STEP\"\n");
                sb.append("  progress \"$CURRENT_STEP\"\n");
                sb.append(indent(s.shell(), "  ")).append('\n');
            }
            sb.append("}\n\n");
        }

        sb.append("""
                mkdir -p "$SVC_DIR"
                exec 9>"$SVC_DIR/.lock"
                if ! flock -n 9; then
                  log "Backup servisa $SVC već radi"
                  write_last failed "backup već radi"
                  exit 1
                fi
                if [ -z "${SPAAS_IGNORE_RESTORE_MARKER:-}" ] \\
                    && [ -n "$(find "$SVC_DIR/%s" -maxdepth 0 -mmin -%d 2>/dev/null)" ]; then
                  log "Backup servisa $SVC preskočen: vraćanje u tijeku"
                  write_last skipped "preskočeno: vraćanje u tijeku"
                  exit 0
                fi
                if [ -e "$SVC_DIR/%s" ]; then
                  log "Backup servisa $SVC preskočen: nedovršena nova glavna verzija Postgresa"
                  write_last skipped "preskočeno: nedovršena nova glavna verzija Postgresa"
                  exit 0
                fi
                if [ -n "$KEEP_UNTIL" ]; then
                  if [[ ! "$KEEP_UNTIL" =~ ^[0-9]{8}$ ]]; then
                    log "Neispravan SPAAS_KEEP_UNTIL (očekivano YYYYMMDD)"
                    write_last failed "neispravan SPAAS_KEEP_UNTIL (očekivano YYYYMMDD)"
                    exit 1
                  fi
                fi
                case "$REASON" in
                  schedule|manual|final|safety|verify|upgrade|move) ;;
                  *)
                    log "Neispravan SPAAS_REASON (očekivano schedule, manual, final, safety, verify, upgrade ili move)"
                    write_last failed \\
                        "neispravan SPAAS_REASON (očekivano schedule, manual, final, safety, verify, upgrade ili move)"
                    exit 1
                    ;;
                esac
                if [ -n "$LEAVE_STOPPED" ] && [ "$MODE" != "full-stop" ]; then
                  log "SPAAS_LEAVE_STOPPED radi samo uz SPAAS_MODE=full-stop (način je $MODE)"
                  write_last failed "SPAAS_LEAVE_STOPPED radi samo uz SPAAS_MODE=full-stop (način je $MODE)"
                  exit 1
                fi
                """.formatted(RESTORE_MARKER, RESTORE_MARKER_MAX_AGE_MINUTES, HOLD_MARKER));
        // kontejneri koje je zaustavio prekinuti backup (SIGKILL, restart noda): najprije se pokreću
        // Ime koje više nije servis s kontejnerom (uklonjen iz composea) bi inače zauvijek rušilo pokretanje, pa se
        // izbacuje; ako compose ne odgovara, popis ostaje cijel (pokretanje tada padne i popis ostaje).
        sb.append("if [ -f \"$STOPPED_FILE\" ]; then\n")
                .append("  mapfile -t LEFTOVER < \"$STOPPED_FILE\"\n")
                .append("  if [ \"${#LEFTOVER[@]}\" -gt 0 ] \\\n")
                .append("      && known_svcs=\"$(").append(cmd).append(" config --services)\" \\\n")
                .append("      && known_ctrs=\"$(").append(cmd).append(" ps -a --services)\"; then\n")
                .append("    kept=()\n")
                .append("    for c in \"${LEFTOVER[@]}\"; do\n")
                .append("      if grep -qxF -- \"$c\" <<<\"$known_svcs\" && grep -qxF -- \"$c\" <<<\"$known_ctrs\"; then\n")
                .append("        kept+=(\"$c\")\n")
                .append("      elif [ -n \"$c\" ]; then\n")
                .append("        log \"Zaostali popis zaustavljenih: $c više nije servis s kontejnerom, izbacujem\"\n")
                .append("      fi\n")
                .append("    done\n")
                .append("    LEFTOVER=(\"${kept[@]}\")\n")
                .append("  fi\n")
                .append("  if [ \"${#LEFTOVER[@]}\" -gt 0 ]; then\n")
                .append("    log \"Prekinuti backup ostavio je zaustavljene kontejnere, pokrećem ih: ${LEFTOVER[*]}\"\n")
                .append("    if ! ").append(cmd).append(" start \"${LEFTOVER[@]}\"; then\n")
                .append("      write_last failed \\\n")
                .append("          \"pokretanje kontejnera koje je zaustavio prekinuti backup nije uspjelo:")
                .append(" ${LEFTOVER[*]}\"\n")
                .append("      exit 1\n")
                .append("    fi\n")
                .append("    RECOVERED=\"${LEFTOVER[*]}\"\n")
                .append("  fi\n")
                .append("  rm -f -- \"$STOPPED_FILE\"\n")
                .append("fi\n");
        sb.append("""
                # Snimke bez manifesta ostavio je prekinuti backup (trap ih briše, ali SIGKILL ne prođe kroz trap).
                # Pod flockom nijedna druga ne nastaje; dira se samo direktorij s imenom snimke (TS), nikad tekuća.
                # Ujedno: najnovija potpuna snimka je izvor tvrdih poveznica za nepromijenjene datoteke.
                for d in "$SVC_DIR"/*/; do
                  d="${d%/}"
                  if [[ ! "${d##*/}" =~ ^[0-9]{8}T[0-9]{6}Z$ ]] || [ "$d" = "$SNAP" ]; then
                    continue
                  fi
                  if [ -f "$d/manifest.json" ]; then
                    PREV="$d"
                  else
                    log "Brišem nepotpunu snimku $d"
                    rm -rf -- "$d"
                  fi
                done
                trap on_exit EXIT
                trap 'exit 130' INT
                trap 'exit 143' TERM

                progress "priprema"
                start_heartbeat
                mkdir "$SNAP"
                SNAP_CREATED=1
                mkdir "$SNAP/config" "$SNAP/db" "$SNAP/data"
                """);
        // oznaka završne snimke prije koraka i manifesta: manifest je navodi, pa provjera vraćanja prolazi
        sb.append("if [ -n \"$KEEP_UNTIL\" ]; then\n")
                .append("  printf '%s\\n' \"$KEEP_UNTIL\" > \"$SNAP/").append(KEEP_UNTIL_FILE).append("\"\n")
                .append("  log \"Završna snimka: čuva se do $KEEP_UNTIL\"\n")
                .append("fi\n");
        sb.append("""
                log "Backup servisa $SVC na nodeu $NODE počinje (način $MODE, snimka $TS)"
                case "$MODE" in
                """);
        for (String mode : p.stepsByMode().keySet()) {
            sb.append("  ").append(mode).append(") ").append(function(mode)).append(" ;;\n");
        }
        sb.append("""
                  *)
                    CURRENT_STEP="nepoznat način $MODE"
                    exit 2
                    ;;
                esac
                CURRENT_STEP="završetak"
                write_last ok "" "${SIZE_BYTES:-0}"
                if [ -n "$LEAVE_STOPPED" ]; then
                  # tek uz ok: do tada popis zaustavljenih štiti servis ako kontroler stane
                  rm -f -- "$STOPPED_FILE"
                  STOPPED=()
                fi
                log "Backup gotov: $SNAP"
                """);
        return sb.toString();
    }

    private static String function(String mode) {
        return "steps_" + mode.replace('-', '_');
    }

    private static String indent(String shell, String prefix) {
        return shell.lines().map(l -> l.isEmpty() ? l : prefix + l).reduce((a, b) -> a + "\n" + b).orElse(prefix + ":");
    }
}
