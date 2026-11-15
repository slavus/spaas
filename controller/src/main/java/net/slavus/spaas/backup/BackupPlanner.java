package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Iz {@code app.yml} i labela u composeu gradi korake backupa po spec 11 (načini online, app-stop, full-stop i
 * strategije po kontejneru). Koraci su bash isječci za {@link BackupScript}: koriste varijable skripte
 * ({@code $SNAP}, {@code $SVC}, {@code $MODE}, ...) i nikad ne sadrže tajne; vjerodajnice baza razrješavaju se
 * unutar kontejnera ({@code sh -c '...'}).
 */
public final class BackupPlanner {

    public static final String ONLINE = "online";
    public static final String APP_STOP = "app-stop";
    public static final String FULL_STOP = "full-stop";
    public static final List<String> MODES = List.of(ONLINE, APP_STOP, FULL_STOP);
    public static final int DEFAULT_KEEP_LOCAL = 3;
    public static final int REDIS_WAIT_SECONDS = 300;
    static final String SQLITE_TMP = ".spaas-backup.sqlite3";

    private static final String DATA_PREFIX = "./_data/";
    /** Bez {@code SPAAS_KEEP_UNTIL} se proširuje u ništa (KEEP_UNTIL je provjeren: samo znamenke). */
    static final String KEEP_TAG = "${KEEP_UNTIL:+--tag " + BackupScript.FINAL_TAG + " --tag \""
            + BackupScript.KEEP_TAG_PREFIX + "$KEEP_UNTIL\"}";
    private static final ObjectMapper JSON = new ObjectMapper();

    private BackupPlanner() {}

    /** Plan bez offsite cilja (restic se preskače). */
    public static BackupPlan plan(ServiceSpec spec, ComposeFile compose, ClusterConfig c, NodeConfig node,
            String commit) {
        return plan(spec, compose, c, node, commit, null);
    }

    /** {@code targetUrl} je URL resticovog cilja (repozitorij je {@code <targetUrl>/spaas/<svc>}) ili null. */
    public static BackupPlan plan(ServiceSpec spec, ComposeFile compose, ClusterConfig c, NodeConfig node,
            String commit, String targetUrl) {
        String base = node.basePath() != null && !node.basePath().isBlank() ? node.basePath() : c.basePath();
        Ctx x = new Ctx(spec, compose, base, targetUrl);
        String mode = mode(spec.backup());
        VerifyService.verifySetting(spec.backup()); // nepoznata vrijednost backup.verify je greška instalacije

        Map<String, List<BackupStep>> byMode = new LinkedHashMap<>();
        for (String m : MODES) {
            byMode.put(m, List.copyOf(steps(m, x)));
        }
        ServiceSpec.Backup b = spec.backup();
        int keepLocal = b != null && b.keep() != null && b.keep().local() > 0 ? b.keep().local() : DEFAULT_KEEP_LOCAL;
        return new BackupPlan(spec.name(), mode, byMode.get(mode), snapshotTree(mode, x), node.name(),
                Objects.requireNonNullElse(commit, ""), keepLocal, Collections.unmodifiableMap(byMode),
                x.postHooks());
    }

    private static String mode(ServiceSpec.Backup b) {
        if (b == null || b.mode() == null || b.mode().isBlank()) {
            return FULL_STOP;
        }
        if (!MODES.contains(b.mode())) {
            throw new IllegalArgumentException("Nepoznat način backupa: " + b.mode());
        }
        return b.mode();
    }

    /**
     * Koraci načina. Najprije provjera slobodnog mjesta (prije hookova i zaustavljanja). Kad se kontejneri
     * zaustavljaju, datoteke se kopiraju u dva prolaza: vruća predkopija dok servis radi, a nakon zaustavljanja
     * samo razlike ({@code rsync --delete}), pa je servis zaustavljen kraće. Dumpovi baza su nepromijenjeni.
     */
    private static List<BackupStep> steps(String mode, Ctx x) {
        List<BackupStep> s = new ArrayList<>();
        s.add(spaceStep(mode, x));
        s.addAll(x.preHooks());
        s.add(configStep(x));
        if (mode.equals(FULL_STOP)) {
            String data = x.svcDir + "/_data/";
            s.add(new BackupStep("presync", "Vruća predkopija cijelog _data (servis još radi)",
                    presyncShell(Map.of(data, new Copy("", List.of(CERTS_EXCLUDE))))));
            s.add(new BackupStep("stop", "Zaustavljanje cijelog servisa",
                    runningPrefix(x)
                            + "while IFS= read -r c; do\n"
                            + "  if [ -n \"$c\" ]; then\n"
                            + "    STOPPED+=(\"$c\")\n"
                            + "  fi\n"
                            + "done <<<\"$running\"\n"
                            + "remember_stopped\n"
                            + x.cmd + " stop"));
            s.add(new BackupStep("copy", "Hladna kopija cijelog _data (razlike od predkopije)",
                    "if [ -d " + quote(data) + " ]; then\n  " + snapRsync(data, new Copy("", List.of(CERTS_EXCLUDE)))
                            + "\nfi"));
            s.add(new BackupStep("start", "Pokretanje kontejnera koji su radili", startShell(x)));
        } else {
            List<String> apps = mode.equals(APP_STOP)
                    ? x.containers.stream().filter(k -> !x.strategy(k).isDatabase()).toList()
                    : List.of();
            String quoted = apps.stream().map(ComposeCmd::quote).collect(Collectors.joining(" "));
            if (!apps.isEmpty() && !x.fileDirs().isEmpty()) {
                Map<String, Copy> copies = new LinkedHashMap<>();
                x.fileDirs().forEach((d, ex) -> copies.put(x.svcDir + "/_data/" + d + "/", new Copy(d + "/", ex)));
                s.add(new BackupStep("presync", "Vruća predkopija datoteka (aplikacija još radi)",
                        presyncShell(copies)));
            }
            if (!apps.isEmpty()) {
                s.add(new BackupStep("stop", "Zaustavljanje aplikacijskih kontejnera: " + String.join(", ", apps),
                        runningPrefix(x)
                                + "for c in " + quoted + "; do\n"
                                + "  if grep -qxF -- \"$c\" <<<\"$running\"; then\n"
                                + "    STOPPED+=(\"$c\")\n"
                                + "  fi\n"
                                + "done\n"
                                + "if [ \"${#STOPPED[@]}\" -gt 0 ]; then\n"
                                + "  remember_stopped\n"
                                + "  " + x.cmd + " stop \"${STOPPED[@]}\"\n"
                                + "fi"));
            }
            for (String k : x.containers) {
                s.addAll(dumpSteps(k, x));
            }
            for (Map.Entry<String, List<String>> e : x.fileDirs().entrySet()) {
                s.add(copyStep(e.getKey(), e.getValue(), x));
            }
            if (!apps.isEmpty()) {
                s.add(new BackupStep("start", "Pokretanje aplikacijskih kontejnera koji su radili", startShell(x)));
            }
        }
        s.addAll(x.postHooks());
        s.add(manifestStep(x));
        s.add(pruneStep());
        s.add(offsiteStep(x));
        return s;
    }

    /** Kontejneri koji rade prije zaustavljanja; samo se oni kasnije pokreću (i u trapu). */
    private static String runningPrefix(Ctx x) {
        return "running=\"$(" + x.cmd + " ps --services --status running)\"\nSTOPPED=()\n";
    }

    /**
     * Pokreće zaustavljene; tek nakon uspjeha briše popis {@code .stopped} ({@link BackupScript#STOPPED_FILE}). Uz
     * {@code SPAAS_LEAVE_STOPPED} (samo full-stop) servis ostaje zaustavljen, a popis ostaje sve do zapisa {@code ok}
     * u last.json ({@link BackupScript}): kasniji neuspjeh (post hookovi, manifest, offsite) ostavlja popis, pa
     * sljedeći backup ili entrypoint servis ipak pokrenu ako kontroler stane.
     */
    private static String startShell(Ctx x) {
        return "if [ -n \"$LEAVE_STOPPED\" ]; then\n"
                + "  log \"Servis ostaje zaustavljen (SPAAS_LEAVE_STOPPED); popis zaustavljenih ostaje do uspjeha\"\n"
                + "else\n"
                + "  if [ \"${#STOPPED[@]}\" -gt 0 ]; then\n"
                + "    " + x.cmd + " start \"${STOPPED[@]}\"\n"
                + "  fi\n"
                + "  STOPPED=()\n"
                + "  rm -f -- \"$STOPPED_FILE\"\n"
                + "fi";
    }

    private static BackupStep configStep(Ctx x) {
        String envAge = "\"$ETC\"/backup/" + quote(x.svc) + "/env.age";
        return new BackupStep("config", "Kopija compose.yml, app.yml i env.age u config/",
                "cp " + quote(x.svcDir + "/compose.yml") + " " + quote(x.svcDir + "/app.yml") + " \"$SNAP\"/config/\n"
                        + "if [ -f " + envAge + " ]; then\n"
                        + "  cp " + envAge + " \"$SNAP\"/config/env.age\n"
                        + "else\n"
                        + "  log \"Nema env.age za servis $SVC; config/ je bez tajni\"\n"
                        + "fi");
    }

    private static List<BackupStep> dumpSteps(String k, Ctx x) {
        String exec = x.cmd + " exec -T " + quote(k) + " sh -c ";
        String db = "\"$SNAP\"/db/";
        return switch (x.strategy(k)) {
            case POSTGRES -> List.of(
                    postgresStep(k, exec, db),
                    new BackupStep("dump", "pg_dumpall --globals-only u kontejneru " + k,
                            exec + "'pg_dumpall --globals-only -U \"$POSTGRES_USER\"' > " + db
                                    + quote(k + "-globals.sql")));
            // MYSQL_PWD umjesto -p: lozinka nije ni u argumentima procesa unutar kontejnera (vidljivi su u ps na
            // hostu). Isti korak radi i za mysql image (mysqldump, MYSQL_ROOT_PASSWORD) i za *_FILE varijante.
            case MARIADB -> List.of(new BackupStep("dump", "mariadb-dump/mysqldump svih baza u kontejneru " + k,
                    exec + "'pw=\"${MARIADB_ROOT_PASSWORD:-${MYSQL_ROOT_PASSWORD:-}}\";"
                            + " f=\"${MARIADB_ROOT_PASSWORD_FILE:-${MYSQL_ROOT_PASSWORD_FILE:-}}\";"
                            + " if [ -n \"$f\" ]; then pw=\"$(cat \"$f\")\"; fi;"
                            + " bin=\"$(command -v mariadb-dump || command -v mysqldump)\";"
                            + " MYSQL_PWD=\"$pw\" exec \"$bin\" --single-transaction --routines --triggers"
                            + " --all-databases -uroot' | zstd -q > " + db + quote(k + ".sql.zst")));
            case REDIS -> List.of(redisStep(k, exec, x));
            case SQLITE -> List.of(sqliteStep(k, x));
            case FILES, NONE -> List.of();
        };
    }

    /** Ime baze koje smije u naredbu i u ime datoteke dumpa; ne počinje s {@code -} (bilo bi opcija). */
    static final String DB_NAME_REGEX = "^[A-Za-z0-9_.][A-Za-z0-9_.-]*$";

    /**
     * Svaka baza koja nije predložak u svoj {@code <c>-<baza>.dump}. Imena se provjeravaju na hostu, a u kontejner
     * idu kao pozicijski argument ({@code sh -c '... -d "$1"' sh <ime>}), pa ime ne može ubaciti naredbu. Baza
     * neispravnog imena se ne dumpa, ali ruši korak (nakon ostalih baza): snimka bez nje ne smije izgledati potpuno.
     */
    private static BackupStep postgresStep(String k, String exec, String db) {
        String shell = "dbs=\"$(" + exec + "'psql -U \"$POSTGRES_USER\" -d postgres -Atc"
                + " \"select datname from pg_database where not datistemplate\"')\"\n"
                + "bad_dbs=()\n"
                + "while IFS= read -r dbname; do\n"
                + "  if [ -z \"$dbname\" ]; then\n"
                + "    continue\n"
                + "  fi\n"
                + "  if [[ ! \"$dbname\" =~ " + DB_NAME_REGEX + " ]]; then\n"
                + "    bad_dbs+=(\"$dbname\")\n"
                + "    continue\n"
                + "  fi\n"
                + "  " + exec + "'pg_dump -Fc -U \"$POSTGRES_USER\" -d \"$1\"' sh \"$dbname\" </dev/null > " + db
                + quote(k + "-") + "\"$dbname\".dump\n"
                + "done <<<\"$dbs\"\n"
                + "if [ \"${#bad_dbs[@]}\" -gt 0 ]; then\n"
                + "  FAIL_REASON=" + quote("baze neispravnog imena u kontejneru " + k + " ne mogu u snimku:")
                + "\" ${bad_dbs[*]}\"\n"
                + "  exit 1\n"
                + "fi";
        return new BackupStep("dump", "pg_dump svake baze u kontejneru " + k, shell);
    }

    private static BackupStep redisStep(String k, String exec, Ctx x) {
        String auth = "if [ -n \"${REDIS_PASSWORD:-}\" ]; then export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; fi; ";
        String lastsave = exec + "'" + auth + "redis-cli LASTSAVE'";
        String notNumber = "  echo " + quote("Redis " + k + ": LASTSAVE nije broj:");
        String shell = "before=\"$(" + lastsave + ")\"\n"
                + "if [[ ! \"$before\" =~ ^[0-9]+$ ]]; then\n"
                + notNumber + " \"$before\" >&2\n"
                + "  exit 1\n"
                + "fi\n"
                + "reply=\"$(" + exec + "'" + auth + "redis-cli BGSAVE')\"\n"
                + "case \"$reply\" in\n"
                + "  *\"Background saving started\"* | *\"already in progress\"*) ;;\n"
                + "  *)\n"
                + "    echo " + quote("Redis " + k + ": BGSAVE nije pokrenut:") + " \"$reply\" >&2\n"
                + "    exit 1\n"
                + "    ;;\n"
                + "esac\n"
                + "waited=0\n"
                + "while true; do\n"
                + "  now=\"$(" + lastsave + ")\"\n"
                + "  if [[ ! \"$now\" =~ ^[0-9]+$ ]]; then\n"
                + "  " + notNumber + " \"$now\" >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "  if [ \"$now\" != \"$before\" ]; then\n"
                + "    break\n"
                + "  fi\n"
                + "  if [ \"$waited\" -ge " + REDIS_WAIT_SECONDS + " ]; then\n"
                + "    echo " + quote("Redis " + k + ": BGSAVE nije završio u " + REDIS_WAIT_SECONDS + " s") + " >&2\n"
                + "    exit 1\n"
                + "  fi\n"
                + "  sleep 1\n"
                + "  waited=$((waited + 1))\n"
                + "done\n"
                + "docker cp \"$(" + x.cmd + " ps -q " + quote(k) + ")\":/data/dump.rdb \"$SNAP\"/db/"
                + quote(k + ".rdb");
        return new BackupStep("dump", "Redis BGSAVE i kopija dump.rdb iz kontejnera " + k, shell);
    }

    /**
     * sqlite: {@code .backup} (konzistentna kopija i dok aplikacija piše) iz jednokratnog kontejnera
     * {@code spaas/node} nad host direktorijem baze; kopija nastaje uz bazu pa se premješta u snimku.
     */
    private static BackupStep sqliteStep(String k, Ctx x) {
        SqliteFile f = x.sqlite(k);
        String tmp = f.hostDir + "/" + SQLITE_TMP;
        String shell = "rm -f " + quote(tmp) + "\n"
                + "docker run --rm --pull never -v " + quote(f.hostDir + ":/d") + " " + SpaasImages.node() + " sqlite3 "
                + quote("/d/" + f.fileName) + " \".backup '/d/" + SQLITE_TMP + "'\"\n"
                + "mv " + quote(tmp) + " \"$SNAP\"/db/" + quote(k + ".sqlite3");
        return new BackupStep("dump", "sqlite .backup baze " + f.containerPath + " iz kontejnera " + k, shell);
    }

    private static BackupStep copyStep(String dir, List<String> excludes, Ctx x) {
        return new BackupStep("copy", "Kopija _data/" + dir,
                snapRsync(x.svcDir + "/_data/" + dir + "/", new Copy(dir + "/", excludes)));
    }

    /** Odredište {@code rel} u {@code $SNAP/data/} ({@code ""} je cijeli {@code data/}) i rsync isključenja. */
    private record Copy(String rel, List<String> excludes) {}

    /**
     * {@code snap_rsync} iz skripte ({@link BackupScript}): rsync s tvrdim poveznicama na prethodnu snimku.
     *
     * <p>Poznato ograničenje: tvrdo povezana datoteka dijeli inode sa starijim snimkama. Ako se izvoru između vruće
     * predkopije i prolaza nakon zaustavljanja promijene samo atributi (chmod/chown, isti sadržaj i mtime), drugi prolaz
     * ih primijeni na dijeljeni inode, pa se promijene i u starijim snimkama. Sadržaj i sha256 iz manifesta time nisu pogođeni; vraćanje starije snimke tada vraća nova prava.
     */
    private static String snapRsync(String src, Copy c) {
        StringBuilder sb = new StringBuilder("snap_rsync ").append(quote(src)).append(' ')
                .append(c.rel().isEmpty() ? "''" : quote(c.rel()));
        for (String e : c.excludes()) {
            sb.append(' ').append(quote("--exclude=" + e));
        }
        return sb.toString();
    }

    /**
     * Vruća predkopija u novu snimku. Datoteke čiji je mtime od (približno) početka predkopije se iz nje brišu, pa ih
     * prolaz nakon zaustavljanja kopira ponovno: izmjena nakon predkopije uz istu veličinu i mtime unutar grube
     * granularnosti vremena datoteka bila bi inače skrivena od rsyncove brze provjere (veličina + mtime).
     */
    private static String presyncShell(Map<String, Copy> copies) {
        StringBuilder sb = new StringBuilder("PRESYNC_START=\"$(date +%s)\"\n");
        // rsync 24: datoteke nestale tijekom prijenosa (pg_wal, privremene datoteke žive baze); u vrućem prolazu je
        // to očekivano, a prolaz nakon zaustavljanja ionako kopira stanje mirnog servisa i ostaje strog
        copies.forEach((src, c) -> sb.append("if [ -d ").append(quote(src)).append(" ]; then\n  ")
                .append(snapRsync(src, c)).append(" || {\n    rc=$?\n    [ \"$rc\" -eq 24 ]\n")
                .append("    log ").append(quote("Vruća predkopija: neke datoteke su nestale tijekom kopiranja"))
                .append("\n  }\nfi\n"));
        sb.append("find \"$SNAP\"/data -type f -newermt \"@$(( PRESYNC_START - 2 ))\" -delete");
        return sb.toString();
    }

    /** Rezerva povrh procjene: 1 GiB (u KiB). */
    static final long SPACE_MARGIN_KB = 1024L * 1024;

    /**
     * Provjera slobodnog mjesta prije ičega (hookovi, zaustavljanje). Procjena je namjerno jednostavna: datoteke koje
     * se kopiraju ({@code du}) cijele za prvu snimku, a 10 % uz prethodnu potpunu snimku (nepromijenjene datoteke su
     * tvrde poveznice); dumpovi baza najviše koliko su veliki njihovi direktoriji podataka; plus 1 GiB. Premalo mjesta:
     * {@code last.json} s {@code failed} i razlogom, bez zaustavljanja ičega i bez hookova.
     */
    private static BackupStep spaceStep(String mode, Ctx x) {
        Set<String> copied = new LinkedHashSet<>();
        Set<String> dumped = new LinkedHashSet<>();
        if (mode.equals(FULL_STOP)) {
            copied.add(x.svcDir + "/_data");
        } else {
            x.fileDirs().keySet().forEach(d -> copied.add(x.svcDir + "/_data/" + d));
            for (String k : x.containers) {
                Strategy st = x.strategy(k);
                if (st == Strategy.POSTGRES || st == Strategy.MARIADB || st == Strategy.REDIS) {
                    x.dataDirs(k).forEach(d -> dumped.add(x.svcDir + "/_data/" + d));
                }
            }
            dumped.removeAll(copied);
        }
        String shell = "copy_kb=\"$(dir_kb" + args(copied) + ")\"\n"
                + "if [ -n \"$PREV\" ]; then\n"
                + "  copy_kb=$(( copy_kb / 10 ))\n"
                + "fi\n"
                + "dump_kb=\"$(dir_kb" + args(dumped) + ")\"\n"
                + "need_kb=$(( copy_kb + dump_kb + " + SPACE_MARGIN_KB + " ))\n"
                + "avail_kb=\"$(df -Pk -- \"$SVC_DIR\" | awk 'NR == 2 {print $4}')\"\n"
                + "if [ \"$avail_kb\" -lt \"$need_kb\" ]; then\n"
                + "  FAIL_REASON=\"nema dovoljno mjesta na disku za snimku: slobodno $(( avail_kb / 1024 )) MiB u"
                + " $SVC_DIR, potrebno barem $(( need_kb / 1024 )) MiB\"\n"
                + "  POST_DONE=1 # pre hookovi se još nisu izveli, pa ni post hookovi\n"
                + "  exit 1\n"
                + "fi";
        return new BackupStep("space", "Provjera slobodnog mjesta za snimku", shell);
    }

    private static String args(Set<String> dirs) {
        return dirs.stream().map(d -> " " + quote(d)).collect(Collectors.joining());
    }

    private static BackupStep manifestStep(Ctx x) {
        String containers = x.containers.stream().map(ComposeCmd::quote).collect(Collectors.joining(" "));
        Map<String, String> strategies = new LinkedHashMap<>();
        x.containers.forEach(k -> strategies.put(k, x.strategy(k).label()));
        // image s tagom (za oznaku „prije nadogradnje“ i vraćanje na stari tag): čita se s kontejnera u trenutku
        // snimke (.Config.Image); compose iz vremena instalacije skripte je samo zamjena za kontejner kojeg nema
        Map<String, String> imageRefs = new LinkedHashMap<>();
        x.containers.forEach(k -> {
            String image = x.compose.image(k);
            if (image != null) imageRefs.put(k, image);
        });
        String strategiesJson;
        String imageRefsJson;
        try {
            strategiesJson = JSON.writeValueAsString(strategies);
            imageRefsJson = JSON.writeValueAsString(imageRefs);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        // Zapisi "<sha256>\t<putanja>\0": putanja smije sadržavati bilo što osim NUL-a; zapis koji ne odgovara
        // obliku ruši jq (i backup), pa nijedna datoteka ne može tiho ispasti iz manifesta.
        // ps -a: i zaustavljeni kontejner (full-stop uz SPAAS_LEAVE_STOPPED) ima image
        String shell = "IMAGES='{}'\n"
                + "REFS=" + quote(imageRefsJson) + "\n"
                + "for c in " + containers + "; do\n"
                + "  cid=\"$(" + x.cmd + " ps -a -q \"$c\" 2>/dev/null || true)\"\n"
                + "  cid=\"${cid%%$'\\n'*}\"\n"
                + "  id=\"\"\n"
                + "  digest=\"\"\n"
                + "  ref=\"\"\n"
                + "  if [ -n \"$cid\" ]; then\n"
                + "    id=\"$(docker inspect --format '{{.Image}}' \"$cid\" 2>/dev/null || true)\"\n"
                + "    ref=\"$(docker inspect --format '{{.Config.Image}}' \"$cid\" 2>/dev/null || true)\"\n"
                + "  fi\n"
                + "  if [ -n \"$ref\" ]; then\n"
                + "    REFS=\"$(jq -c --arg k \"$c\" --arg r \"$ref\" '. + {($k): $r}' <<<\"$REFS\")\"\n"
                + "  fi\n"
                + "  if [ -n \"$id\" ]; then\n"
                + "    digest=\"$(docker image inspect --format '{{if .RepoDigests}}{{index .RepoDigests 0}}{{end}}'"
                + " \"$id\" 2>/dev/null || true)\"\n"
                + "  fi\n"
                + "  IMAGES=\"$(jq -c --arg k \"$c\" --arg id \"$id\" --arg d \"$digest\" \\\n"
                + "      '. + {($k): {id: (if $id == \"\" then null else $id end),"
                + " repoDigest: (if $d == \"\" then null else $d end)}}' <<<\"$IMAGES\")\"\n"
                + "done\n"
                + "SIZE_BYTES=$(( $(du -sk \"$SNAP\" | cut -f1) * 1024 ))\n"
                + "(\n"
                + "  cd \"$SNAP\"\n"
                + "  find . -type f -print0 | while IFS= read -r -d '' f; do\n"
                + "    h=\"$(sha256sum < \"$f\")\"\n"
                + "    printf '%s\\t%s\\0' \"${h%% *}\" \"${f#./}\"\n"
                + "  done\n"
                + ") | jq -Rs --arg service \"$SVC\" --arg ts \"$TS_ISO\" --arg commit \"$COMMIT\" --arg mode \"$MODE\""
                + " --arg reason \"$REASON\" \\\n"
                + "      --argjson images \"$IMAGES\" --argjson strategies " + quote(strategiesJson)
                + " --argjson imageRefs \"$REFS\""
                + " --argjson sizeBytes \"$SIZE_BYTES\" \\\n"
                + "      '{service: $service, ts: $ts, commit: $commit, mode: $mode, reason: $reason, images: $images,"
                + " imageRefs: $imageRefs, strategies: $strategies,\n"
                + "        files: (split(\"\\u0000\") | map(select(. != \"\")) | map(\n"
                + "          if test(\"^[0-9a-f]{64}\\t.\"; \"s\") then {key: .[65:], value: .[0:64]}\n"
                + "          else error(\"neispravan zapis kontrolnog zbroja: \" + .) end) | from_entries),\n"
                + "        sizeBytes: $sizeBytes}' > \"$SVC_DIR\"/.manifest.tmp\n"
                + "mv \"$SVC_DIR\"/.manifest.tmp \"$SNAP\"/manifest.json\n"
                + "COMPLETE=1";
        return new BackupStep("manifest", "manifest.json sa sha256 svih datoteka", shell);
    }

    /**
     * Zadnjih N potpunih snimki. Završna snimka obrisanog servisa ({@link BackupScript#KEEP_UNTIL_FILE} s datumom koji
     * je danas ili kasnije, UTC) se ne broji i ne briše; s isteklim datumom je obična snimka.
     */
    private static BackupStep pruneStep() {
        String shell = """
                today="$(date -u +%Y%m%d)"
                snaps=()
                for d in "$SVC_DIR"/*/; do
                  if [ -f "${d}manifest.json" ]; then
                    keep=""
                    if [ -f "${d}KEEP_FILE" ]; then
                      keep="$(head -c 8 -- "${d}KEEP_FILE")" || keep=""
                    fi
                    if [[ "$keep" =~ ^[0-9]{8}$ ]] && [[ ! "$keep" < "$today" ]]; then
                      log "Završna snimka ${d%/} čuva se do $keep"
                      continue
                    fi
                    snaps+=("${d%/}")
                  fi
                done
                excess=$(( ${#snaps[@]} - KEEP_LOCAL ))
                for (( i = 0; i < excess; i++ )); do
                  log "Brišem staru snimku ${snaps[$i]}"
                  rm -rf -- "${snaps[$i]}"
                done""".replace("KEEP_FILE", BackupScript.KEEP_UNTIL_FILE);
        return new BackupStep("prune", "Lokalna retencija: zadnjih N potpunih snimki", shell);
    }

    private static BackupStep offsiteStep(Ctx x) {
        if (x.targetUrl == null || x.targetUrl.isBlank()) {
            return new BackupStep("offsite", "Offsite cilj nije postavljen",
                    "log \"Offsite cilj nije postavljen, restic se preskače\"");
        }
        String repo = x.targetUrl.replaceAll("/+$", "") + "/spaas/" + x.svc;
        // sftp: ključ noda i pinani known_hosts (SftpTarget), isti kao kod vraćanja, stanja i održavanja
        String restic = "restic" + SftpTarget.resticOption(repo);
        String shell = "(\n"
                + "  export RESTIC_REPOSITORY=" + quote(repo) + "\n"
                + "  export RESTIC_PASSWORD_FILE=\"$ETC\"/restic/" + quote(x.svc + ".pass") + "\n"
                + "  set -a\n"
                + "  # shellcheck source=/dev/null\n"
                + "  . \"$ETC\"/restic/node.env\n"
                + "  set +a\n"
                // prvi backup servisa: repozitorij još ne postoji (spec 7, korak 4). init sam odbija postojeći
                // repozitorij, pa ga neuspjeli cat config (mreža, kriva lozinka) ne može prepisati.
                + "  if ! " + restic + " cat config >/dev/null 2>&1; then\n"
                + "    log \"Inicijalizacija restic repozitorija $RESTIC_REPOSITORY\"\n"
                + "    " + restic + " init\n"
                + "  fi\n"
                // čeka tuđi zaključan repozitorij (check/prune iz kontrolera) umjesto da odmah padne
                // završna snimka (BackupScript.KEEP_UNTIL_FILE) dobiva i oznaku keep-until-<datum>
                + "  " + restic + " backup \"$SNAP\" --tag " + quote(x.svc) + " " + KEEP_TAG
                + " --host \"$NODE\" --retry-lock 30m\n"
                + ")";
        return new BackupStep("offsite", "restic backup u " + repo, shell);
    }

    private static List<String> snapshotTree(String mode, Ctx x) {
        List<String> t = new ArrayList<>(List.of("manifest.json", "config/compose.yml", "config/app.yml",
                "config/env.age"));
        if (mode.equals(FULL_STOP)) {
            Set<String> all = new LinkedHashSet<>();
            x.containers.forEach(k -> all.addAll(x.dataDirs(k)));
            all.forEach(d -> t.add("data/" + d + "/"));
            return t;
        }
        for (String k : x.containers) {
            switch (x.strategy(k)) {
                case POSTGRES -> t.addAll(List.of("db/" + k + "-*.dump", "db/" + k + "-globals.sql"));
                case MARIADB -> t.add("db/" + k + ".sql.zst");
                case REDIS -> t.add("db/" + k + ".rdb");
                case SQLITE -> t.add("db/" + k + ".sqlite3");
                case FILES, NONE -> {}
            }
        }
        x.fileDirs().keySet().forEach(d -> t.add("data/" + d + "/"));
        return t;
    }

    /**
     * sqlite baza kontejnera: {@code hostDir}/{@code fileName} na hostu, {@code dir} je {@code _data/<dir>} u kojem
     * je, a {@code relToDir} putanja unutar njega (s vodećom {@code /}, kao rsync isključenje).
     */
    record SqliteFile(String containerPath, String hostDir, String fileName, String dir, String relToDir) {}

    /**
     * Isporučeni certifikati ({@code _data/certs}, plan 12) nisu u backupu: privatni ključ ne ide u snimku, a nakon
     * vraćanja ih spaas ponovno isporuči.
     */
    static final String CERTS_EXCLUDE = "/" + net.slavus.spaas.tls.TlsRequests.CERTS_DIR + "/";

    /** Direktoriji {@code _data/<dir>} koje kontejner montira, bez {@code _data/certs}. */
    static List<String> dataDirs(ComposeFile compose, String k) {
        Set<String> out = new LinkedHashSet<>();
        for (String v : compose.volumes(k)) {
            Volume vol = Volume.parse(v);
            if (vol != null && !vol.dir.equals(net.slavus.spaas.tls.TlsRequests.CERTS_DIR)) {
                out.add(vol.dir);
            }
        }
        return List.copyOf(out);
    }

    /** Direktoriji za rsync (kontejneri files i sqlite) s isključenim datotekama sqlite baza. */
    static Map<String, List<String>> fileDirs(ComposeFile compose, String svcDir) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String k : compose.containers()) {
            Strategy st = Strategy.of(compose, k);
            if (st == Strategy.FILES || st == Strategy.SQLITE) {
                dataDirs(compose, k).forEach(d -> out.computeIfAbsent(d, x -> new ArrayList<>()));
            }
            if (st == Strategy.SQLITE) {
                SqliteFile f = sqlite(compose, k, svcDir);
                for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
                    out.computeIfAbsent(f.dir, x -> new ArrayList<>()).add(f.relToDir + suffix);
                }
            }
        }
        return out;
    }

    static SqliteFile sqlite(ComposeFile compose, String k, String svcDir) {
        String path = compose.labels(k).get(Strategy.SQLITE_PATH_LABEL);
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("Za sqlite nedostaje labela spaas.backup.sqlite (kontejner " + k + ")");
        }
        for (String v : compose.volumes(k)) {
            Volume vol = Volume.parse(v);
            if (vol != null && path.startsWith(vol.target + "/")) {
                String rest = path.substring(vol.target.length());
                String hostFile = svcDir + "/_data/" + vol.source + rest;
                int slash = hostFile.lastIndexOf('/');
                String relToDir = (vol.subPath.isEmpty() ? "" : "/" + vol.subPath) + rest;
                return new SqliteFile(path, hostFile.substring(0, slash), hostFile.substring(slash + 1), vol.dir,
                        relToDir);
            }
        }
        throw new IllegalArgumentException("Sqlite baza " + path + " (kontejner " + k + ") nije na volumenu pod ./_data");
    }

    /** Host direktorij ({@code <svcDir>/_data/...}) montiran točno na {@code target} u kontejneru, ili null. */
    static String hostDir(ComposeFile compose, String k, String svcDir, String target) {
        for (String v : compose.volumes(k)) {
            Volume vol = Volume.parse(v);
            if (vol != null && vol.target.equals(target)) {
                return svcDir + "/_data/" + vol.source;
            }
        }
        return null;
    }

    /** Ulazni podaci plana i izvedene vrijednosti. */
    private static final class Ctx {
        final ServiceSpec spec;
        final ComposeFile compose;
        final String svc;
        final String svcDir;
        final String cmd;
        final String targetUrl;
        final List<String> containers;

        Ctx(ServiceSpec spec, ComposeFile compose, String base, String targetUrl) {
            this.spec = spec;
            this.compose = compose;
            this.svc = spec.name();
            this.svcDir = base + "/" + svc;
            this.cmd = ComposeCmd.of(base, svc);
            this.targetUrl = targetUrl;
            this.containers = compose.containers();
        }

        Strategy strategy(String k) {
            return Strategy.of(compose, k);
        }

        /** Direktoriji {@code _data/<dir>} koje kontejner montira. */
        List<String> dataDirs(String k) {
            return BackupPlanner.dataDirs(compose, k);
        }

        /** Direktoriji za rsync (kontejneri files i sqlite) s isključenim datotekama sqlite baza. */
        Map<String, List<String>> fileDirs() {
            return BackupPlanner.fileDirs(compose, svcDir);
        }

        SqliteFile sqlite(String k) {
            return BackupPlanner.sqlite(compose, k, svcDir);
        }

        List<BackupStep> preHooks() {
            return hooks(spec.backup() == null ? null : spec.backup().pre(), "Pre");
        }

        List<BackupStep> postHooks() {
            return hooks(spec.backup() == null ? null : spec.backup().post(), "Post");
        }

        /**
         * Hook je shell naredba koja se izvodi u direktoriju servisa (unutar {@code spaas/node}), pa
         * {@code docker compose ...} u hooku nalazi {@code compose.yml} servisa (spec 5, primjer {@code app.yml}).
         * Zagrada koja ga zatvara je u novom retku: komentar na kraju hooka ({@code ... # objašnjenje}) je inače
         * proguta i cijela skripta se ne može parsirati.
         */
        private List<BackupStep> hooks(List<String> hooks, String which) {
            if (hooks == null) {
                return List.of();
            }
            return hooks.stream()
                    .map(String::trim)
                    .map(h -> new BackupStep("hook", which + " hook: " + h, hookShell(svcDir, h)))
                    .toList();
        }
    }

    /**
     * Hook kao shell u direktoriju servisa (unutar {@code spaas/node}). Zagrada koja ga zatvara je u novom retku:
     * komentar na kraju hooka ({@code ... # objašnjenje}) je inače proguta. Dijeli ga vraćanje
     * ({@link RestoreService}) i premještanje ({@code change.MoveJob}), koji nakon pokretanja izvode post hookove.
     */
    public static String hookShell(String svcDir, String hook) {
        return "(cd " + quote(svcDir) + " && " + hook.trim() + "\n)";
    }

    /** Bind mount {@code ./_data/<dir>[/<subPath>]:<target>[:opcije]}. */
    private record Volume(String source, String dir, String subPath, String target) {
        static Volume parse(String v) {
            if (!v.startsWith(DATA_PREFIX)) {
                return null;
            }
            String[] parts = v.split(":");
            if (parts.length < 2) {
                return null;
            }
            String source = parts[0].substring(DATA_PREFIX.length()).replaceAll("/+$", "");
            if (source.isEmpty()) {
                return null;
            }
            int slash = source.indexOf('/');
            String dir = slash < 0 ? source : source.substring(0, slash);
            String sub = slash < 0 ? "" : source.substring(slash + 1);
            String target = parts[1].length() > 1 ? parts[1].replaceAll("/+$", "") : parts[1];
            return new Volume(source, dir, sub, target);
        }
    }
}
