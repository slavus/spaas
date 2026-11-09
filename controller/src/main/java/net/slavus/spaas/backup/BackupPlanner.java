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
    /** Pomoćni image za sqlite3 (isti image u kojem se skripta izvodi). */
    public static final String NODE_IMAGE = "spaas/node";
    static final String HOST_HOOK_PREFIX = "host:";
    static final String SQLITE_TMP = ".spaas-backup.sqlite3";

    private static final String DATA_PREFIX = "./_data/";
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

    private static List<BackupStep> steps(String mode, Ctx x) {
        List<BackupStep> s = new ArrayList<>(x.preHooks());
        s.add(configStep(x));
        if (mode.equals(FULL_STOP)) {
            s.add(new BackupStep("stop", "Zaustavljanje cijelog servisa", "STOP_ALL=1\n" + x.cmd + " stop"));
            String data = x.svcDir + "/_data/";
            s.add(new BackupStep("copy", "Hladna kopija cijelog _data",
                    "if [ -d " + quote(data) + " ]; then\n  rsync -a " + quote(data) + " \"$SNAP\"/data/\nfi"));
            s.add(new BackupStep("start", "Pokretanje servisa", x.cmd + " start\nSTOP_ALL=0"));
        } else {
            List<String> apps = mode.equals(APP_STOP)
                    ? x.containers.stream().filter(k -> !x.strategy(k).isDatabase()).toList()
                    : List.of();
            String quoted = apps.stream().map(ComposeCmd::quote).collect(Collectors.joining(" "));
            if (!apps.isEmpty()) {
                s.add(new BackupStep("stop", "Zaustavljanje aplikacijskih kontejnera: " + String.join(", ", apps),
                        "STOPPED=(" + quoted + ")\n" + x.cmd + " stop " + quoted));
            }
            for (String k : x.containers) {
                s.addAll(dumpSteps(k, x));
            }
            for (Map.Entry<String, List<String>> e : x.fileDirs().entrySet()) {
                s.add(copyStep(e.getKey(), e.getValue(), x));
            }
            if (!apps.isEmpty()) {
                s.add(new BackupStep("start", "Pokretanje aplikacijskih kontejnera: " + String.join(", ", apps),
                        x.cmd + " start " + quoted + "\nSTOPPED=()"));
            }
        }
        s.addAll(x.postHooks());
        s.add(manifestStep(x));
        s.add(pruneStep());
        s.add(offsiteStep(x));
        return s;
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
                    new BackupStep("dump", "pg_dump baze u kontejneru " + k,
                            exec + "'pg_dump -Fc -U \"$POSTGRES_USER\" \"$POSTGRES_DB\"' > " + db + quote(k + ".dump")),
                    new BackupStep("dump", "pg_dumpall --globals-only u kontejneru " + k,
                            exec + "'pg_dumpall --globals-only -U \"$POSTGRES_USER\"' > " + db
                                    + quote(k + "-globals.sql")));
            // MYSQL_PWD umjesto -p: lozinka nije ni u argumentima procesa unutar kontejnera (vidljivi su u ps na hostu)
            case MARIADB -> List.of(new BackupStep("dump", "mariadb-dump svih baza u kontejneru " + k,
                    exec + "'MYSQL_PWD=\"$MARIADB_ROOT_PASSWORD\" mariadb-dump --single-transaction --routines"
                            + " --triggers --all-databases -uroot' | zstd -q > " + db + quote(k + ".sql.zst")));
            case REDIS -> List.of(redisStep(k, exec, x));
            case SQLITE -> List.of(sqliteStep(k, x));
            case FILES, NONE -> List.of();
        };
    }

    private static BackupStep redisStep(String k, String exec, Ctx x) {
        String auth = "if [ -n \"${REDIS_PASSWORD:-}\" ]; then export REDISCLI_AUTH=\"$REDIS_PASSWORD\"; fi; ";
        String lastsave = exec + "'" + auth + "redis-cli LASTSAVE'";
        String shell = "before=\"$(" + lastsave + ")\"\n"
                + exec + "'" + auth + "redis-cli BGSAVE' >/dev/null\n"
                + "waited=0\n"
                + "while [ \"$(" + lastsave + ")\" = \"$before\" ]; do\n"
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
                + "docker run --rm -v " + quote(f.hostDir + ":/d") + " " + NODE_IMAGE + " sqlite3 "
                + quote("/d/" + f.fileName) + " \".backup '/d/" + SQLITE_TMP + "'\"\n"
                + "mv " + quote(tmp) + " \"$SNAP\"/db/" + quote(k + ".sqlite3");
        return new BackupStep("dump", "sqlite .backup baze " + f.containerPath + " iz kontejnera " + k, shell);
    }

    private static BackupStep copyStep(String dir, List<String> excludes, Ctx x) {
        StringBuilder sb = new StringBuilder("rsync -a --delete");
        for (String e : excludes) {
            sb.append(' ').append(quote("--exclude=" + e));
        }
        sb.append(' ').append(quote(x.svcDir + "/_data/" + dir + "/")).append(" \"$SNAP\"/data/")
                .append(quote(dir + "/"));
        return new BackupStep("copy", "Kopija _data/" + dir, sb.toString());
    }

    private static BackupStep manifestStep(Ctx x) {
        String containers = x.containers.stream().map(ComposeCmd::quote).collect(Collectors.joining(" "));
        Map<String, String> strategies = new LinkedHashMap<>();
        x.containers.forEach(k -> strategies.put(k, x.strategy(k).label()));
        String strategiesJson;
        try {
            strategiesJson = JSON.writeValueAsString(strategies);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String shell = "IMAGES='{}'\n"
                + "for c in " + containers + "; do\n"
                + "  cid=\"$(" + x.cmd + " ps -q \"$c\" 2>/dev/null || true)\"\n"
                + "  img=\"\"\n"
                + "  if [ -n \"$cid\" ]; then\n"
                + "    img=\"$(docker inspect --format '{{.Image}}' \"$cid\" 2>/dev/null || true)\"\n"
                + "  fi\n"
                + "  IMAGES=\"$(jq -c --arg k \"$c\" --arg v \"$img\" '. + {($k): $v}' <<<\"$IMAGES\")\"\n"
                + "done\n"
                + "SIZE_BYTES=$(( $(du -sk \"$SNAP\" | cut -f1) * 1024 ))\n"
                + "(cd \"$SNAP\" && find . -type f -exec sha256sum {} +) \\\n"
                + "  | jq -Rn --arg service \"$SVC\" --arg ts \"$TS_ISO\" --arg commit \"$COMMIT\" --arg mode \"$MODE\" \\\n"
                + "      --argjson images \"$IMAGES\" --argjson strategies " + quote(strategiesJson)
                + " --argjson sizeBytes \"$SIZE_BYTES\" \\\n"
                + "      '{service: $service, ts: $ts, commit: $commit, mode: $mode, images: $images,"
                + " strategies: $strategies,\n"
                + "        files: (reduce (inputs | capture(\"^(?<h>[0-9a-f]{64}) [ *]\\\\./(?<p>.*)$\")) as $f"
                + " ({}; . + {($f.p): $f.h})),\n"
                + "        sizeBytes: $sizeBytes}' > \"$SVC_DIR\"/.manifest.tmp\n"
                + "mv \"$SVC_DIR\"/.manifest.tmp \"$SNAP\"/manifest.json\n"
                + "COMPLETE=1";
        return new BackupStep("manifest", "manifest.json sa sha256 svih datoteka", shell);
    }

    private static BackupStep pruneStep() {
        String shell = """
                snaps=()
                for d in "$SVC_DIR"/*/; do
                  if [ -f "${d}manifest.json" ]; then
                    snaps+=("${d%/}")
                  fi
                done
                excess=$(( ${#snaps[@]} - KEEP_LOCAL ))
                for (( i = 0; i < excess; i++ )); do
                  log "Brišem staru snimku ${snaps[$i]}"
                  rm -rf -- "${snaps[$i]}"
                done""";
        return new BackupStep("prune", "Lokalna retencija: zadnjih N potpunih snimki", shell);
    }

    private static BackupStep offsiteStep(Ctx x) {
        if (x.targetUrl == null || x.targetUrl.isBlank()) {
            return new BackupStep("offsite", "Offsite cilj nije postavljen",
                    "log \"Offsite cilj nije postavljen, restic se preskače\"");
        }
        String repo = x.targetUrl.replaceAll("/+$", "") + "/spaas/" + x.svc;
        String shell = "(\n"
                + "  export RESTIC_REPOSITORY=" + quote(repo) + "\n"
                + "  export RESTIC_PASSWORD_FILE=\"$ETC\"/restic/" + quote(x.svc + ".pass") + "\n"
                + "  set -a\n"
                + "  # shellcheck source=/dev/null\n"
                + "  . \"$ETC\"/restic/node.env\n"
                + "  set +a\n"
                + "  restic backup \"$SNAP\" --tag " + quote(x.svc) + " --host \"$NODE\"\n"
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
                case POSTGRES -> t.addAll(List.of("db/" + k + ".dump", "db/" + k + "-globals.sql"));
                case MARIADB -> t.add("db/" + k + ".sql.zst");
                case REDIS -> t.add("db/" + k + ".rdb");
                case SQLITE -> t.add("db/" + k + ".sqlite3");
                case FILES, NONE -> {}
            }
        }
        x.fileDirs().keySet().forEach(d -> t.add("data/" + d + "/"));
        return t;
    }

    private record SqliteFile(String containerPath, String hostDir, String fileName, String dir, String relToDir) {}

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
            Set<String> out = new LinkedHashSet<>();
            for (String v : compose.volumes(k)) {
                Volume vol = Volume.parse(v);
                if (vol != null) {
                    out.add(vol.dir);
                }
            }
            return List.copyOf(out);
        }

        /** Direktoriji za rsync (kontejneri files i sqlite) s isključenim datotekama sqlite baza. */
        Map<String, List<String>> fileDirs() {
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (String k : containers) {
                Strategy st = strategy(k);
                if (st == Strategy.FILES || st == Strategy.SQLITE) {
                    dataDirs(k).forEach(d -> out.computeIfAbsent(d, x -> new ArrayList<>()));
                }
                if (st == Strategy.SQLITE) {
                    SqliteFile f = sqlite(k);
                    for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
                        out.computeIfAbsent(f.dir, x -> new ArrayList<>()).add(f.relToDir + suffix);
                    }
                }
            }
            return out;
        }

        SqliteFile sqlite(String k) {
            String path = compose.labels(k).get(Strategy.SQLITE_PATH_LABEL);
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("Za sqlite nedostaje labela spaas.backup.sqlite (kontejner " + k
                        + ")");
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
            throw new IllegalArgumentException("Sqlite baza " + path + " (kontejner " + k
                    + ") nije na volumenu pod ./_data");
        }

        List<BackupStep> preHooks() {
            return hooks(spec.backup() == null ? null : spec.backup().pre(), "Pre");
        }

        List<BackupStep> postHooks() {
            return hooks(spec.backup() == null ? null : spec.backup().post(), "Post");
        }

        /**
         * Hook {@code host:<naredba>} izvodi se u direktoriju servisa; {@code <kontejner>: <naredba>} u tom
         * kontejneru; ostali u izloženom kontejneru (ili prvom ako servis nije izložen).
         */
        private List<BackupStep> hooks(List<String> hooks, String which) {
            if (hooks == null) {
                return List.of();
            }
            List<BackupStep> out = new ArrayList<>();
            for (String h : hooks) {
                if (h.startsWith(HOST_HOOK_PREFIX)) {
                    String c = h.substring(HOST_HOOK_PREFIX.length()).trim();
                    out.add(new BackupStep("hook", which + " hook na nodeu: " + c,
                            "(cd " + quote(svcDir) + " && " + c + ")"));
                    continue;
                }
                String target = spec.expose() != null && containers.contains(spec.expose().container())
                        ? spec.expose().container()
                        : containers.getFirst();
                String c = h.trim();
                int colon = h.indexOf(':');
                if (colon > 0 && containers.contains(h.substring(0, colon).trim())) {
                    target = h.substring(0, colon).trim();
                    c = h.substring(colon + 1).trim();
                }
                out.add(new BackupStep("hook", which + " hook u kontejneru " + target + ": " + c,
                        cmd + " exec -T " + quote(target) + " sh -c " + quote(c)));
            }
            return out;
        }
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
