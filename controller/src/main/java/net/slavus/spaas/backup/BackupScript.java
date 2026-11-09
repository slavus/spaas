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
                        SVC_DIR="$BACKUPS/$SVC"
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
                          jq -n --arg ts "$TS_ISO" --arg status "$status" --argjson durationSec "$dur" \\
                              --argjson sizeBytes "$size" --arg error "$error" --arg recovered "$RECOVERED" \\
                              '{ts: $ts, status: $status, durationSec: $durationSec, sizeBytes: $sizeBytes}
                               + (if $error == "" then {} else {error: $error} end)
                               + (if $recovered == "" then {} else {recovered: ($recovered | split(" "))} end)' \\
                              > "$SVC_DIR/.last.tmp"
                          mv -f "$SVC_DIR/.last.tmp" "$SVC_DIR/last.json"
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
                          local src="$1" rel="$2" link=()
                          shift 2
                          if [ -n "$PREV" ] && [ -d "$PREV/data/$rel" ]; then
                            link=("--link-dest=$PREV/data/$rel")
                          fi
                          mkdir -p "$SNAP/data/$rel"
                          rsync -a --delete "${link[@]}" "$@" "$src" "$SNAP/data/$rel"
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
                .append("  if [ \"${#STOPPED[@]}\" -gt 0 ]; then\n")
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
                        sb.append("  run_post_hooks\n");
                        postEmitted = true;
                    }
                    continue;
                }
                sb.append("  CURRENT_STEP=").append(quote(s.description())).append('\n');
                sb.append("  log \"$CURRENT_STEP\"\n");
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
                if [ -n "$KEEP_UNTIL" ]; then
                  if [[ ! "$KEEP_UNTIL" =~ ^[0-9]{8}$ ]]; then
                    log "Neispravan SPAAS_KEEP_UNTIL (očekivano YYYYMMDD)"
                    write_last failed "neispravan SPAAS_KEEP_UNTIL (očekivano YYYYMMDD)"
                    exit 1
                  fi
                fi
                """.formatted(RESTORE_MARKER, RESTORE_MARKER_MAX_AGE_MINUTES));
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
