package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.deploy.ComposeCmd;

/**
 * Generira bash skriptu backupa ({@code /etc/spaas/backup/<svc>.sh}) koja se izvodi u kontejneru {@code spaas/node}:
 * flock, trap (post hookovi, pokretanje zaustavljenog, {@code last.json} s {@code failed}, brisanje nepotpune
 * snimke), koraci načina, manifest, lokalna retencija, restic i {@code last.json} s {@code ok}.
 *
 * <p>Okolina: {@code SPAAS_MODE} (online|app-stop|full-stop) nadjačava planirani način;
 * {@code SPAAS_IGNORE_RESTORE_MARKER} (neprazno) zaobilazi oznaku vraćanja (sigurnosna snimka samog vraćanja);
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
                        SVC_DIR="$BACKUPS/$SVC"
                        TS="$(date -u +%Y%m%dT%H%M%SZ)"
                        TS_ISO="${TS:0:4}-${TS:4:2}-${TS:6:2}T${TS:9:2}:${TS:11:2}:${TS:13:2}Z"
                        SNAP="$SVC_DIR/$TS"
                        STARTED="$(date +%s)"
                        CURRENT_STEP="priprema"
                        STOPPED=()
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
                              --argjson sizeBytes "$size" --arg error "$error" \\
                              '{ts: $ts, status: $status, durationSec: $durationSec, sizeBytes: $sizeBytes}
                               + (if $error == "" then {} else {error: $error} end)' > "$SVC_DIR/.last.tmp"
                          mv -f "$SVC_DIR/.last.tmp" "$SVC_DIR/last.json"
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
                .append("    ").append(cmd)
                .append(" start \"${STOPPED[@]}\" || log \"Pokretanje kontejnera nije uspjelo\"\n")
                .append("  fi\n")
                .append("  if [ \"$POST_DONE\" -eq 0 ]; then\n")
                .append("    run_post_hooks || log \"Post hookovi nisu uspjeli\"\n")
                .append("  fi\n")
                .append("""
                          if [ "$rc" -ne 0 ]; then
                            if [ "$SNAP_CREATED" -eq 1 ] && [ "$COMPLETE" -eq 0 ]; then
                              rm -rf -- "$SNAP"
                            fi
                            write_last failed "korak nije uspio: $CURRENT_STEP (izlaz $rc)"
                            log "Backup nije uspio: $CURRENT_STEP (izlaz $rc)"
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
                trap on_exit EXIT
                trap 'exit 130' INT
                trap 'exit 143' TERM

                mkdir "$SNAP"
                SNAP_CREATED=1
                mkdir "$SNAP/config" "$SNAP/db" "$SNAP/data"
                log "Backup servisa $SVC na nodeu $NODE počinje (način $MODE, snimka $TS)"
                case "$MODE" in
                """.formatted(RESTORE_MARKER, RESTORE_MARKER_MAX_AGE_MINUTES));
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
