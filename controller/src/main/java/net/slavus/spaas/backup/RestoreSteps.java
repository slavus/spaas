package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;

/**
 * Bash isječci vraćanja snimke (spec 11, tablica strategija) za kontejner {@code spaas/node}, gdje su
 * {@code /backups}, bazna putanja servisa (ista putanja kao na hostu), docker compose, rsync, zstd i jq.
 * Dijele ih vraćanje ({@link RestoreService}) i tjedna provjera vraćanja.
 *
 * <p>Snimka je u radnom direktoriju {@code work} (kopija iz koje se vraća), ciljni servis u {@code targetDir}
 * ({@code <base>/<svc>}) s compose prefiksom {@code cmd}. Što se vraća određuju strategije iz manifesta
 * (kontejner → strategija), popis datoteka iz manifesta i {@code compose.yml} iz snimke ({@code config/}).
 * Svaka vrijednost iz snimke ide u naredbu samo citirana ({@link net.slavus.spaas.deploy.ComposeCmd#quote}).
 */
public final class RestoreSteps {

    /** Izlazni kod skripte provjere manifesta kad se snimka ne slaže s manifestom. */
    public static final int MANIFEST_MISMATCH_EXIT = 3;
    public static final String MANIFEST_MISMATCH = "MANIFEST_MISMATCH";
    /** Ista imena kao backup ({@link BackupPlanner#DB_NAME_REGEX}): bez vodećeg {@code -}. */
    static final Pattern DB_NAME = Pattern.compile(BackupPlanner.DB_NAME_REGEX);
    private static final String TMP_SUFFIX = ".spaas-restore";

    private final String work;
    private final String targetDir;
    private final String cmd;
    private final ComposeFile snapshotCompose;
    private final Map<String, Strategy> strategies;
    private final Set<String> files;
    private final boolean restoreDb;
    private final boolean restoreFiles;
    private final boolean restoreGlobals;

    /**
     * @param strategies     strategije iz manifesta; kontejner kojeg nema uzima strategiju iz compose.yml snimke
     * @param files          relativne putanje iz manifesta ({@code files})
     * @param restoreGlobals vraćaju se i globalni objekti postgresa (uloge s lozinkama); samo kad se vraća i
     *                       {@code .env} iz iste snimke, inače bi lozinke u bazi i u {@code .env} bile različite
     */
    public RestoreSteps(String work, String targetDir, String cmd, ComposeFile snapshotCompose,
            Map<String, String> strategies, Set<String> files, boolean restoreDb, boolean restoreFiles,
            boolean restoreGlobals) {
        this.work = work;
        this.targetDir = targetDir;
        this.cmd = cmd;
        this.snapshotCompose = snapshotCompose;
        this.files = Set.copyOf(files);
        this.restoreDb = restoreDb;
        this.restoreFiles = restoreFiles;
        this.restoreGlobals = restoreGlobals;
        this.strategies = new LinkedHashMap<>();
        for (String k : snapshotCompose.containers()) {
            Strategy s = null;
            String label = strategies.get(k);
            if (label != null) {
                for (Strategy v : Strategy.values()) {
                    if (v.label().equals(label)) {
                        s = v;
                    }
                }
            }
            this.strategies.put(k, s != null ? s : Strategy.of(snapshotCompose, k));
        }
    }

    // ---- priprema i provjera snimke ----

    /** Tvrda kopija lokalne snimke u radni direktorij (lokalna retencija tada ne može obrisati izvor vraćanja). */
    public static String prepareLocal(String snapDir, String work) {
        return "set -euo pipefail\nrm -rf -- " + quote(work) + "\ncp -al -- " + quote(snapDir) + " " + quote(work)
                + "\n";
    }

    /**
     * Snimka iz resticovog repozitorija servisa u radni direktorij, s vjerodajnicama noda i lozinkom repozitorija
     * iz {@code /etc/spaas/restic} (ništa tajno u naredbi).
     */
    public static String prepareRestic(String repository, String svc, String snapDir, String work) {
        return "set -euo pipefail\n"
                + "set -a\n. " + BackupInstaller.NODE_ENV + "\nset +a\n"
                + "export RESTIC_REPOSITORY=" + quote(repository) + "\n"
                + "export RESTIC_PASSWORD_FILE=" + quote(BackupInstaller.ETC_RESTIC + "/" + svc + ".pass") + "\n"
                + "rm -rf -- " + quote(work) + "\n"
                + "restic" + SftpTarget.resticOption(repository) + " restore " + restoreArgs(svc, snapDir, work);
    }

    private static String restoreArgs(String svc, String snapDir, String work) {
        return quote("latest:" + snapDir) + " --tag " + quote(svc) + " --path " + quote(snapDir) + " --target "
                + quote(work) + " --retry-lock 30m\n";
    }

    /**
     * Snimka servisa {@code svc} iz njegova restic repozitorija na drugom nodeu (kopija na drugi node), na hostu tog
     * noda u jednokratnom kontejneru ({@link BackupInstaller#nodeImageRef()}): vjerodajnice za čitanje iz
     * {@code <tmpDir>/env} ({@code --env-file}; za SFTP prazno, vrijedi ključ ciljnog noda montiran samo za čitanje)
     * i lozinka repozitorija iz {@code <tmpDir>/pass}. Ništa tajno nije u naredbi.
     */
    public static String fetchResticWithTempCreds(String repository, String svc, String snapDir, String work,
            String tmpDir) {
        String parent = work.substring(0, work.lastIndexOf('/'));
        String script = "set -euo pipefail\n"
                + "rm -rf -- " + quote(work) + "\n"
                + "mkdir -p -- " + quote(parent) + "\n"
                + "restic" + SftpTarget.resticOption(repository) + " -r " + quote(repository) + " restore "
                + restoreArgs(svc, snapDir, work);
        return withTempCreds(repository, tmpDir, script);
    }

    /** Provjera čitanja repozitorija ({@code restic cat config}) s istim privremenim vjerodajnicama, bez promjene. */
    public static String probeResticWithTempCreds(String repository, String tmpDir) {
        return withTempCreds(repository, tmpDir, "set -euo pipefail\nrestic" + SftpTarget.resticOption(repository)
                + " -r " + quote(repository) + " cat config >/dev/null && echo 'repozitorij čitljiv'");
    }

    private static String withTempCreds(String repository, String tmpDir, String script) {
        return BackupInstaller.nodeImageSelect() + "docker run --rm --pull never --env-file "
                + quote(tmpDir + "/env") + " -v "
                + quote(tmpDir + "/pass:/p:ro") + " -e RESTIC_PASSWORD_FILE=/p -v " + BackupInstaller.BACKUPS + ":"
                + BackupInstaller.BACKUPS + sshMount(repository) + " " + BackupInstaller.nodeImageRef()
                + " bash -c " + quote(script);
    }

    /** Ključ noda i known_hosts za SFTP, samo za čitanje; inače ništa. */
    static String sshMount(String repository) {
        return SftpTarget.isSftp(repository)
                ? " -v " + SftpTarget.SSH_DIR + ":" + SftpTarget.SSH_DIR + ":ro" : "";
    }

    public static String cleanup(String work) {
        return "rm -rf -- " + quote(work);
    }

    /**
     * Provjera radnog direktorija prema {@code manifest.json} prije ikakve promjene: svaka datoteka iz manifesta
     * postoji kao obična datoteka točno na toj putanji unutar snimke (bez {@code ..}, apsolutnih putanja i
     * simboličkih poveznica u putanji) i ima isti sha256, a svaka obična datoteka u snimci je u manifestu.
     * Simboličke poveznice smiju biti samo pod {@code data/} (rsync ih vraća kao poveznice), ostale vrste datoteka
     * nisu dopuštene. Neslaganje ispisuje retke {@code MANIFEST_MISMATCH: ...} i izlazi s
     * {@value #MANIFEST_MISMATCH_EXIT}; uspjeh ispisuje {@code ok <broj datoteka>}.
     */
    public static String verifyManifest(String work) {
        return "set -euo pipefail\n"
                + "cd -- " + quote(work) + "\n"
                + """
                WR="$(pwd -P)"
                bad=0
                fail() {
                  printf 'MANIFEST_MISMATCH: %s\\n' "$*"
                  bad=1
                }
                if ! jq -e 'type == "object" and (.files | type == "object")
                    and ([.files[] | type == "string"] | all)' manifest.json >/dev/null 2>&1; then
                  printf 'MANIFEST_MISMATCH: %s\\n' "manifest.json nedostaje ili nije ispravan"
                  exit 3
                fi
                declare -A listed=()
                n=0
                while IFS= read -r -d '' rec; do
                  h="${rec%%$'\\t'*}"
                  f="${rec#*$'\\t'}"
                  n=$((n + 1))
                  case "/$f/" in
                    //* | */../* | */./* | *//*)
                      fail "putanja nije unutar snimke: $f"
                      continue
                      ;;
                  esac
                  listed["$f"]=1
                  if [ "$f" = manifest.json ]; then
                    fail "manifest.json ne smije biti u popisu datoteka"
                    continue
                  fi
                  if [[ ! "$h" =~ ^[0-9a-f]{64}$ ]]; then
                    fail "neispravan kontrolni zbroj: $f"
                    continue
                  fi
                  if ! real="$(realpath -e -- "$f" 2>/dev/null)" || [ "$real" != "$WR/$f" ] || [ ! -f "$real" ]; then
                    fail "nema obične datoteke na putanji iz manifesta: $f"
                    continue
                  fi
                  got="$(sha256sum < "$f")"
                  if [ "${got%% *}" != "$h" ]; then
                    fail "kontrolni zbroj se ne slaže: $f"
                  fi
                done < <(jq -j '.files | to_entries[] | "\\(.value)\\t\\(.key)\\u0000"' manifest.json)
                while IFS= read -r -d '' p; do
                  p="${p#./}"
                  if [ "$p" = manifest.json ]; then
                    continue
                  fi
                  if [ -L "$p" ]; then
                    case "$p" in
                      data/*) continue ;;
                    esac
                    fail "simbolička poveznica izvan data/: $p"
                    continue
                  fi
                  if [ ! -f "$p" ]; then
                    fail "datoteka koja nije obična: $p"
                    continue
                  fi
                  if [ -z "${listed["$p"]:-}" ]; then
                    fail "datoteka nije u manifestu: $p"
                  fi
                done < <(find . -mindepth 1 ! -type d -print0)
                if [ "$bad" -ne 0 ]; then
                  exit 3
                fi
                echo "ok $n"
                """;
    }

    // ---- što se vraća ----

    /**
     * Problemi zbog kojih se vraćanje ne smije ni započeti: kontejner iz snimke čija se baza vraća kroz
     * {@code docker compose exec} ne postoji u composeu cilja ({@code targetContainers}), redis bez volumena na
     * {@code /data}, sqlite bez ispravne putanje.
     */
    /**
     * Kao {@link #problems(List)} s kontejnerima iz composea cilja (u kojem servis radi nakon vraćanja; za
     * inplace trenutni compose), uz provjeru appendonly i u njemu: redis koji se pokreće s AOF-om zanemario bi
     * vraćeni {@code dump.rdb} i kad ga snimka nema.
     */
    public List<String> problems(ComposeFile targetCompose) {
        List<String> out = problems(targetCompose.containers());
        if (!out.isEmpty() || !restoreDb) {
            return out;
        }
        strategies.forEach((k, s) -> {
            if (s == Strategy.REDIS && files.contains("db/" + k + ".rdb") && !appendOnly(k)
                    && targetCompose.containers().contains(k) && appendOnly(targetCompose.command(k))) {
                out.add("Redis " + k + " u trenutnom compose.yml ima uključen appendonly: redis bi pri pokretanju"
                        + " učitao AOF i zanemario vraćeni dump.rdb. Isključi appendonly ili vrati samo datoteke.");
            }
        });
        return out;
    }

    public List<String> problems(List<String> targetContainers) {
        List<String> out = new ArrayList<>(pathProblems());
        if (!out.isEmpty()) {
            return out;
        }
        for (String k : liveDbContainers()) {
            if (!targetContainers.contains(k)) {
                out.add("Kontejner " + k + " iz snimke ne postoji u compose.yml cilja, baza se ne može vratiti");
            }
        }
        if (!restoreDb) {
            return out;
        }
        strategies.forEach((k, s) -> {
            if (s == Strategy.REDIS && files.contains("db/" + k + ".rdb")) {
                if (BackupPlanner.hostDir(snapshotCompose, k, targetDir, "/data") == null) {
                    out.add("Redis " + k + " nema volumen pod ./_data montiran na /data, dump.rdb se ne može vratiti");
                }
                if (appendOnly(k)) {
                    out.add("Redis " + k + " ima uključen appendonly: redis bi pri pokretanju učitao AOF i zanemario"
                            + " vraćeni dump.rdb. Isključi appendonly ili vrati samo datoteke.");
                }
            }
            if (s == Strategy.SQLITE) {
                try {
                    BackupPlanner.sqlite(snapshotCompose, k, targetDir);
                } catch (IllegalArgumentException e) {
                    out.add(e.getMessage());
                }
            }
        });
        return out;
    }

    /**
     * Datoteke: {@code rsync -a --delete data/<dir>/ _data/<dir>/} uz ista isključenja kao backup (sqlite baze se
     * vraćaju kao baze, a isključene datoteke rsync ne briše). Null ako nema ništa.
     */
    public String filesShell() {
        if (!restoreFiles) {
            return null;
        }
        requireSafePaths();
        Map<String, List<String>> dirs = new LinkedHashMap<>(BackupPlanner.fileDirs(snapshotCompose, targetDir));
        if (isColdCopy() && restoreDb) {
            // scope=all iz full-stop snimke: cijeli _data, i direktoriji kontejnera bez strategije (npr. cache)
            strategies.forEach((k, s) -> {
                if (s == Strategy.NONE) {
                    BackupPlanner.dataDirs(snapshotCompose, k).forEach(d -> dirs.putIfAbsent(d, List.of()));
                }
            });
        }
        if (dirs.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("set -euo pipefail\n");
        dirs.forEach((d, excludes) -> sb.append(rsync(d, excludes)));
        return sb.toString();
    }

    /**
     * Baze koje se vraćaju dok je servis zaustavljen: redis ({@code dump.rdb}), sqlite (zamjena datoteke) i
     * direktoriji baza iz hladne kopije (full-stop snimka nema dumpove). Null ako nema ništa.
     */
    public String stoppedDbShell() {
        if (!restoreDb) {
            return null;
        }
        requireSafePaths();
        StringBuilder sb = new StringBuilder();
        strategies.forEach((k, s) -> {
            switch (s) {
                case POSTGRES -> {
                    if (postgresDumps(k).isEmpty()) {
                        BackupPlanner.dataDirs(snapshotCompose, k).forEach(d -> sb.append(rsync(d, List.of())));
                    }
                }
                case MARIADB -> {
                    if (!files.contains("db/" + k + ".sql.zst")) {
                        BackupPlanner.dataDirs(snapshotCompose, k).forEach(d -> sb.append(rsync(d, List.of())));
                    }
                }
                case REDIS -> {
                    if (files.contains("db/" + k + ".rdb")) {
                        String dir = BackupPlanner.hostDir(snapshotCompose, k, targetDir, "/data");
                        sb.append("echo ").append(quote("Redis " + k + ": dump.rdb")).append('\n');
                        sb.append(replaceFile(work + "/db/" + k + ".rdb", dir, "dump.rdb", List.of()));
                    } else {
                        BackupPlanner.dataDirs(snapshotCompose, k).forEach(d -> sb.append(rsync(d, List.of())));
                    }
                }
                case SQLITE -> {
                    BackupPlanner.SqliteFile f = BackupPlanner.sqlite(snapshotCompose, k, targetDir);
                    String src = files.contains("db/" + k + ".sqlite3") ? "db/" + k + ".sqlite3"
                            : "data/" + f.dir() + f.relToDir();
                    if (files.contains(src)) {
                        sb.append("echo ").append(quote("sqlite " + k + ": " + f.containerPath())).append('\n');
                        sb.append(replaceFile(work + "/" + src, f.hostDir(), f.fileName(),
                                List.of("-wal", "-shm", "-journal")));
                    } else {
                        sb.append("echo ").append(quote("sqlite " + k + ": baze nema u snimci, preskačem"))
                                .append('\n');
                    }
                }
                case FILES, NONE -> {}
            }
        });
        return sb.isEmpty() ? null : "set -euo pipefail\n" + sb;
    }

    /**
     * Putanje iz compose.yml snimke koje bi izašle iz {@code _data} cilja: volumen pod {@code ./_data/} sa segmentom
     * {@code .}, {@code ..} ili praznim, i sqlite labela s takvim segmentom. Snimka je provjerena prema manifestu,
     * ali compose u njoj nije prošao validaciju (mogla bi ga podmetnuti i krivotvorena snimka).
     */
    public List<String> pathProblems() {
        List<String> out = new ArrayList<>();
        for (String k : snapshotCompose.containers()) {
            for (String v : snapshotCompose.volumes(k)) {
                if (!v.startsWith("./_data/")) {
                    continue;
                }
                int colon = v.indexOf(':');
                String source = (colon < 0 ? v : v.substring(0, colon)).substring("./_data/".length())
                        .replaceAll("/+$", "");
                if (!safeSegments(source)) {
                    out.add("Volumen " + v + " (kontejner " + k + ") izlazi iz _data, vraćanje odbijeno");
                }
            }
            String sqlite = snapshotCompose.labels(k).get(Strategy.SQLITE_PATH_LABEL);
            if (sqlite != null && !sqlite.isBlank() && !safeSegments(sqlite.replaceAll("^/+", ""))) {
                out.add("Putanja sqlite baze " + sqlite + " (kontejner " + k + ") nije ispravna, vraćanje odbijeno");
            }
        }
        return out;
    }

    private static boolean safeSegments(String path) {
        if (path.isEmpty()) {
            return false;
        }
        for (String seg : path.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private void requireSafePaths() {
        List<String> p = pathProblems();
        if (!p.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", p));
        }
    }

    /** {@code redis-server ... --appendonly yes} u {@code command} kontejnera snimke. */
    boolean appendOnly(String k) {
        return appendOnly(snapshotCompose.command(k));
    }

    /**
     * {@code --appendonly yes} u naredbi, i unutar {@code sh -c "..."}: svaka riječ se još dijeli po razmacima i
     * skidaju joj se navodnici.
     */
    static boolean appendOnly(List<String> command) {
        List<String> cmd = new ArrayList<>();
        for (String word : command) {
            for (String t : word.strip().split("\\s+")) {
                String bare = t.replaceAll("^[\"']+|[\"';]+$", "");
                if (!bare.isEmpty()) {
                    cmd.add(bare);
                }
            }
        }
        for (int i = 0; i < cmd.size(); i++) {
            String t = cmd.get(i).toLowerCase(java.util.Locale.ROOT);
            if (t.equals("--appendonly=yes") || (t.equals("--appendonly") && i + 1 < cmd.size()
                    && cmd.get(i + 1).equalsIgnoreCase("yes"))) {
                return true;
            }
        }
        return false;
    }

    /** Kontejneri baza koji moraju raditi za vraćanje dumpa (postgres, mariadb), redom iz compose.yml snimke. */
    public List<String> liveDbContainers() {
        if (!restoreDb) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        strategies.forEach((k, s) -> {
            if ((s == Strategy.POSTGRES && !postgresDumps(k).isEmpty())
                    || (s == Strategy.MARIADB && files.contains("db/" + k + ".sql.zst"))) {
                out.add(k);
            }
        });
        return out;
    }

    /** Vraćanje dumpova u pokrenute kontejnere baza ({@link #liveDbContainers()}); null ako nema ništa. */
    public String liveDbShell() {
        List<String> live = liveDbContainers();
        if (live.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("set -euo pipefail\n");
        for (String k : live) {
            String exec = cmd + " exec -T " + quote(k) + " sh -c ";
            if (strategies.get(k) == Strategy.MARIADB) {
                sb.append("echo ").append(quote("mariadb " + k + ": " + k + ".sql.zst")).append('\n');
                sb.append("zstd -dc -- ").append(quote(work + "/db/" + k + ".sql.zst")).append(" | ").append(exec)
                        .append("'pw=\"${MARIADB_ROOT_PASSWORD:-${MYSQL_ROOT_PASSWORD:-}}\";"
                                + " f=\"${MARIADB_ROOT_PASSWORD_FILE:-${MYSQL_ROOT_PASSWORD_FILE:-}}\";"
                                + " if [ -n \"$f\" ]; then pw=\"$(cat \"$f\")\"; fi;"
                                + " bin=\"$(command -v mariadb || command -v mysql)\";"
                                + " MYSQL_PWD=\"$pw\" exec \"$bin\" -uroot'\n");
                // dump vraća i tablice korisnika; tek ponovno pokretanje učitava vraćena prava (i lozinke)
                sb.append(cmd).append(" restart ").append(quote(k)).append('\n');
                continue;
            }
            String globals = "db/" + k + "-globals.sql";
            if (restoreGlobals && files.contains(globals)) {
                sb.append("echo ").append(quote("postgres " + k + ": globalni objekti")).append('\n');
                sb.append(exec).append("'psql -q -U \"$POSTGRES_USER\" -d postgres' < ")
                        .append(quote(work + "/" + globals)).append('\n');
            }
            for (Map.Entry<String, String> e : postgresDumps(k).entrySet()) {
                String db = e.getKey();
                sb.append("echo ").append(quote("postgres " + k + ": baza " + db)).append('\n');
                sb.append(exec).append("'psql -U \"$POSTGRES_USER\" -d \"$1\" -Atc \"select 1\" >/dev/null 2>&1"
                        + " || createdb -U \"$POSTGRES_USER\" \"$1\"' sh ").append(quote(db)).append(" </dev/null\n");
                sb.append(exec).append("'pg_restore --clean --if-exists -U \"$POSTGRES_USER\" -d \"$1\"' sh ")
                        .append(quote(db)).append(" < ").append(quote(work + "/" + e.getValue())).append('\n');
            }
        }
        return sb.toString();
    }

    /** Ime baze → datoteka dumpa ({@code db/<k>-<baza>.dump}); ime mora biti ono koje backup smije dumpati. */
    Map<String, String> postgresDumps(String k) {
        Map<String, String> out = new java.util.TreeMap<>();
        String prefix = "db/" + k + "-";
        for (String f : files) {
            if (!f.startsWith(prefix) || !f.endsWith(".dump") || ownedByLongerContainer(f, k)) {
                continue;
            }
            String db = f.substring(prefix.length(), f.length() - ".dump".length());
            if (DB_NAME.matcher(db).matches()) {
                out.put(db, f);
            }
        }
        return out;
    }

    /** {@code db/db-x-baza.dump} pripada kontejneru {@code db-x}, a ne kontejneru {@code db}. */
    private boolean ownedByLongerContainer(String f, String k) {
        return strategies.keySet().stream().anyMatch(o -> !o.equals(k) && o.startsWith(k + "-")
                && f.startsWith("db/" + o + "-"));
    }

    /** Full-stop snimka: hladna kopija {@code _data} bez dumpova. */
    private boolean isColdCopy() {
        return files.stream().noneMatch(f -> f.startsWith("db/"));
    }

    private String rsync(String dir, List<String> excludes) {
        String src = work + "/data/" + dir;
        String dst = targetDir + "/_data/" + dir;
        StringBuilder sb = new StringBuilder();
        sb.append("if [ -d ").append(quote(src)).append(" ]; then\n");
        sb.append("  echo ").append(quote("_data/" + dir)).append('\n');
        sb.append("  mkdir -p -- ").append(quote(dst)).append('\n');
        sb.append("  rsync -a --delete");
        for (String e : excludes) {
            sb.append(' ').append(quote("--exclude=" + e));
        }
        sb.append(' ').append(quote(src + "/")).append(' ').append(quote(dst + "/")).append('\n');
        sb.append("else\n");
        sb.append("  echo ").append(quote("U snimci nema data/" + dir + ", preskačem")).append('\n');
        sb.append("fi\n");
        return sb.toString();
    }

    /** Zamjena datoteke kopijom iz snimke uz vlasnika i prava postojeće; uz nju se brišu zastarjele pratnje. */
    private static String replaceFile(String src, String dir, String name, List<String> staleSuffixes) {
        String dst = dir + "/" + name;
        String tmp = dst + TMP_SUFFIX;
        StringBuilder sb = new StringBuilder();
        sb.append("mkdir -p -- ").append(quote(dir)).append('\n');
        sb.append("cp -- ").append(quote(src)).append(' ').append(quote(tmp)).append('\n');
        sb.append("if [ -e ").append(quote(dst)).append(" ]; then\n");
        sb.append("  chown --reference=").append(quote(dst)).append(" -- ").append(quote(tmp)).append('\n');
        sb.append("  chmod --reference=").append(quote(dst)).append(" -- ").append(quote(tmp)).append('\n');
        sb.append("fi\n");
        sb.append("mv -f -- ").append(quote(tmp)).append(' ').append(quote(dst)).append('\n');
        if (!staleSuffixes.isEmpty()) {
            sb.append("rm -f --");
            staleSuffixes.forEach(s -> sb.append(' ').append(quote(dst + s)));
            sb.append('\n');
        }
        return sb.toString();
    }
}
