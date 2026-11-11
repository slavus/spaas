package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeEdit;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Nova glavna verzija Postgresa (spec 12) kroz dump i restore, kao dio posla nadogradnje ({@link UpgradeService}): ona
 * prije ovoga provjeri node, napravi backup, zapiše novi {@code compose.yml} i povuče novi image, a poslije pokrene
 * ostale kontejnere, provjeri HTTPS i commita.
 *
 * <p>Koraci ({@link #run}):
 * <ol>
 *   <li>provjera, bez zaustavljanja: veličina baza i mjesto na disku; direktorij podataka postoji, nije simbolička veza
 *       (ni dio putanje), nije mount i na istom je mountu kao {@code _old/} (preimenovanje, ne kopija); stvarni
 *       {@code data_directory} je ispod mounta; lozinke {@code md5} se odbijaju kad nova verzija (14+) prijavu traži
 *       sa {@code scram-sha-256}; {@code ALTER SYSTEM} postavke se samo javljaju</li>
 *   <li>zaustavljanje ostalih kontejnera servisa, da aplikacija ne piše u bazu za vrijeme dumpa</li>
 *   <li>popis baza (i broj tablica u svakoj) prije</li>
 *   <li>{@code pg_dumpall} u {@code /backups/<svc>/upgrade-<ts>/dumpall.sql} (0600), s provjerom da je potpun. Dump
 *       radi binarna datoteka stare verzije (iz starog kontejnera); upstream preporučuje {@code pg_dumpall} nove
 *       verzije, što bi tražilo privremeni kontejner novog imagea s pristupom starom klasteru (nije napravljeno).
 *       Neočekivane greške restorea zato ruše korak i vraćaju stari direktorij.</li>
 *   <li>{@code stop}; trajan upis ({@link KeptDirs#RUNNING}, s uređajem i inodeom) prije premještanja, pa
 *       preimenovanje u {@code <base>/<svc>/_old/<dir>.<stara>-<ts>} (rename bez kopiranja; nakon njega cilj mora
 *       imati isti inode) i novi prazni direktorij s vlasnikom iz {@code spaas.owner} (inače vlasnikom starog)</li>
 *   <li>{@code up -d --no-deps <k>}, čekanje da je inicijalizacija gotova i da je {@code data_directory} ispod novog
 *       mounta</li>
 *   <li>restore ({@code psql -v ON_ERROR_STOP=0 -v VERBOSITY=sqlstate}): izlaz 0, a od grešaka smiju biti samo jedna
 *       42710 (superkorisnik već postoji) i jedna 42P04 ({@code $POSTGRES_DB} već postoji); u log posla idu samo
 *       SQLSTATE kodovi</li>
 *   <li>popis baza poslije mora sadržavati sve baze, s barem jednakim brojem tablica</li>
 * </ol>
 * Lozinka baze nikad nije u naredbi: sve ide kroz {@code exec -T} i lokalni socket u kontejneru.
 *
 * <p>Povratak ({@link #rollback}) se ravna po trajnom upisu i stanju na nodeu, ne po onome što kontroler misli: ako
 * upis postoji, servis se zaustavlja, a direktorij se vraća samo ako u {@code _old/} ima isti inode kao upisani (novi
 * ide u {@code _old/<dir>.<nova>-failed-<ts>}); zatim stari compose, {@code up -d --pull never} i zdravlje.
 * Ponavljanje je sigurno. Dok upis {@link KeptDirs#RUNNING} postoji, servis je zauzet ({@link KeptDirs#guard}).
 */
@ApplicationScoped
public class PostgresMajorUpgrade {

    static final String REASON = "pg-major";
    static final int KEEP_DAYS = 7;
    static final String DUMP_COMPLETE = "PostgreSQL database cluster dump complete";
    static final String TARGET_OLD = "/var/lib/postgresql/data";
    static final String TARGET_18 = "/var/lib/postgresql";
    /** Image 18+ ima {@code PGDATA=/var/lib/postgresql/<major>/docker} i odbija stari mount. */
    static final int NEW_LAYOUT_MAJOR = 18;
    /** Image 14+ u {@code pg_hba.conf} traži {@code scram-sha-256}; lozinke {@code md5} tada ne vrijede. */
    static final int SCRAM_MAJOR = 14;
    /** Najstarija nova verzija: psql 12+ zna {@code VERBOSITY=sqlstate}. */
    public static final int MIN_TARGET_MAJOR = 12;
    static final int INODE_MISMATCH_EXIT = DataDirShell.INODE_MISMATCH_EXIT;
    static final Duration SHORT = Duration.ofMinutes(2);
    static final Duration STOP = Duration.ofMinutes(10);
    static final Duration MOVE = Duration.ofMinutes(5);
    static final Duration PLAN_CACHE = Duration.ofSeconds(60);
    static final String USER = "\"${POSTGRES_USER:-postgres}\"";
    private static final long GB = 1_000_000_000L;
    private static final long MARGIN = 256L * 1024 * 1024;
    private static final Pattern DIR = Pattern.compile("^[a-z0-9_.-]+$");
    private static final Pattern DATA_VOLUME = Pattern.compile(
            "^\\./_data/([^/:]+)/?:(/var/lib/postgresql(?:/data)?)/?(:[A-Za-z,]+)?$");
    private static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");
    private static final Pattern INODE = Pattern.compile("^\\d+:\\d+$");
    private static final Pattern SQLSTATE_COUNT = Pattern.compile("^\\s*(\\d+)\\s+([0-9A-Z]{5})$");
    /** Premještanje nije ni počelo (provjere prije preimenovanja ili neuspjeli {@code rename(2)}): sigurno ništa. */
    static final int NOT_MOVED_EXIT = DataDirShell.NOT_MOVED_EXIT;
    static final int RENAME_FAILED_EXIT = DataDirShell.RENAME_FAILED_EXIT;

    /**
     * Jedan posao: {@code ex} je otvorena veza s nodeom, {@code dataDir} ime direktorija u {@code _data},
     * {@code newCompose} compose s novim imageom (i mountom), {@code oldCompose} compose koji je bio na nodeu prije
     * posla (za povratak), {@code ts} oznaka ovog posla u imenima direktorija.
     */
    public record Context(NodeExecutor ex, Job job, String base, String svc, String container, String dataDir,
            String fromTag, String toTag, byte[] newCompose, byte[] oldCompose, String node, String ts) {

        Context withExecutor(NodeExecutor fresh) {
            return new Context(fresh, job, base, svc, container, dataDir, fromTag, toTag, newCompose, oldCompose,
                    node, ts);
        }

        String cmd() {
            return ComposeCmd.of(base, svc);
        }

        String data() {
            return base + "/" + svc + "/_data/" + dataDir;
        }

        String oldParent() {
            return base + "/" + svc + "/_old";
        }

        String oldDir() {
            return oldParent() + "/" + dataDir + "." + major(fromTag) + "-" + ts;
        }

        String failedDir() {
            return oldParent() + "/" + dataDir + "." + major(toTag) + "-failed-" + ts;
        }

        String dumpDir() {
            return "/backups/" + svc + "/upgrade-" + ts;
        }

        String dump() {
            return dumpDir() + "/dumpall.sql";
        }

        String holdMarker() {
            return "/backups/" + svc + "/" + KeptDirs.HOLD_MARKER;
        }
    }

    /** Ishod povratka. */
    public enum Rollback {
        /** Podaci nisu ni premješteni; servis radi sa starim composeom. */
        NOTHING_MOVED,
        /** Stari direktorij je vraćen i servis radi sa starim imageom. */
        ROLLED_BACK,
        /** Povratak nije uspio; razlog je u koraku posla. */
        FAILED
    }

    /** Podaci za pregled nadogradnje (null kad nisu pročitani). */
    public record PlanInfo(Integer minutes, Integer md5Roles, Integer systemSettings) {
        static final PlanInfo UNKNOWN = new PlanInfo(null, null, null);
    }

    /** Stanje klastera: lozinke md5, {@code ALTER SYSTEM} postavke, stvarni {@code data_directory}. */
    record ClusterInfo(int md5Roles, int systemSettings, String dataDirectory) {}

    private record Cached(PlanInfo info, Instant at) {}

    private final KeptDirs kept;
    private final ServiceDeployer deployer;
    private final Clock clock;
    private final int readyAttempts;
    private final Duration readyDelay;
    private final Map<String, Cached> planCache = new ConcurrentHashMap<>();

    @Inject
    public PostgresMajorUpgrade(KeptDirs kept) {
        // inicijalizacija novog klastera: do 10 min (300 x 2 s)
        this(kept, new ServiceDeployer(), Clock.systemUTC(), 300, Duration.ofSeconds(2));
    }

    public PostgresMajorUpgrade(KeptDirs kept, ServiceDeployer deployer, Clock clock, int readyAttempts,
            Duration readyDelay) {
        this.kept = kept;
        this.deployer = deployer;
        this.clock = clock;
        this.readyAttempts = readyAttempts;
        this.readyDelay = readyDelay;
    }

    /** Oznaka posla za imena direktorija ({@link KeptDirs#ts}). */
    public String newTs() {
        return KeptDirs.ts(clock.instant());
    }

    /** Nakon što posao pusti servis: nedovršen posao (upis prije premještanja) ga ostavlja zauzetim. Ne baca. */
    public void guard(String svc) {
        try {
            kept.guard(svc);
        } catch (RuntimeException e) {
            org.jboss.logging.Logger.getLogger(PostgresMajorUpgrade.class)
                    .warnf("Provjera nedovršene nadogradnje %s nije uspjela: %s", svc, e.getMessage());
        }
    }

    /** Posao pušta servis: s nedovršenim upisima ga predaje čuvaru ({@link KeptDirs#handOver}). Ne baca. */
    public void handOver(String svc) {
        kept.handOver(svc);
    }

    // ---- provjere bez noda ----

    /** Kontejner je Postgres (labela {@code spaas.backup=postgres} ili image) i glavna verzija se mijenja. */
    public static boolean applies(ComposeFile cf, String container, String fromTag, String toTag) {
        String label = cf.labels(container).get("spaas.backup");
        boolean postgres = label != null ? label.equals(BackupKind.POSTGRES.label())
                : BackupKind.detect(cf.image(container), !cf.volumes(container).isEmpty()) == BackupKind.POSTGRES;
        Optional<Integer> a = TagScheme.major(fromTag);
        Optional<Integer> b = TagScheme.major(toTag);
        return postgres && a.isPresent() && b.isPresent() && !a.get().equals(b.get());
    }

    /** Procjena zastoja: 1,5 min po GB, najmanje 1 min. */
    public static int estimateMinutes(long dbBytes) {
        return (int) Math.max(1, Math.round(dbBytes / 1e9 * 1.5));
    }

    /**
     * Ime direktorija podataka: jedini volumen {@code ./_data/<dir>:/var/lib/postgresql[/data]} kontejnera, s
     * {@code <dir>} iz {@code [a-z0-9_.-]+} (bez {@code ..}). Prazno kad ga nema, ima ih više ili compose sam
     * postavlja {@code PGDATA} (PGDATA iz {@code env_file} otkriva provjera {@code data_directory} na nodeu).
     */
    public static Optional<String> dataDir(ComposeFile cf, String container) {
        return dataVolume(cf, container).map(m -> m.group(1));
    }

    private static Optional<Matcher> dataVolume(ComposeFile cf, String container) {
        Object env = cf.raw(container, "environment");
        if (env != null && env.toString().contains("PGDATA")) return Optional.empty();
        Matcher found = null;
        for (String v : cf.volumes(container)) {
            Matcher m = DATA_VOLUME.matcher(v);
            if (!m.matches()) continue;
            if (found != null) return Optional.empty();
            found = m;
        }
        if (found == null) return Optional.empty();
        String dir = found.group(1);
        return DIR.matcher(dir).matches() && !dir.contains("..") ? Optional.of(found) : Optional.empty();
    }

    /** Mount direktorija podataka u composeu ({@code /var/lib/postgresql/data} ili {@code /var/lib/postgresql}). */
    static String mountTarget(byte[] compose, String container) {
        return dataVolume(ComposeFile.parse(compose), container).map(m -> m.group(2)).orElse(TARGET_OLD);
    }

    /**
     * Mount direktorija podataka za novu verziju: {@code /var/lib/postgresql} za 18+, inače
     * {@code /var/lib/postgresql/data}. Mijenja samo taj zapis; false kad se zapis ne može promijeniti.
     */
    public static boolean editMount(ComposeEdit edit, ComposeFile cf, String container, String toTag) {
        Optional<Matcher> m = dataVolume(cf, container);
        if (m.isEmpty()) return false;
        String target = major(toTag) >= NEW_LAYOUT_MAJOR ? TARGET_18 : TARGET_OLD;
        String entry = m.get().group(0);
        String wanted = "./_data/" + m.get().group(1) + ":" + target + (m.get().group(3) == null ? ""
                : m.get().group(3));
        return entry.equals(wanted) || edit.setVolume(container, entry, wanted);
    }

    static int major(String tag) {
        return TagScheme.major(tag).orElseThrow(() -> new IllegalArgumentException("Tag bez glavne verzije: " + tag));
    }

    /** Opis koraka za pregled nadogradnje (umjesto pokretanja kontejnera iz Taska 5). */
    public static List<String> steps(String svc, String k, String dataDir, String fromTag, String toTag,
            Integer minutes) {
        String old = "_old/" + dataDir + "." + major(fromTag) + "-<ts>";
        List<String> s = new ArrayList<>();
        s.add("Zastoj servisa" + (minutes == null ? "" : " oko " + minutes + " min") + " (dump i restore baze)");
        s.add("Provjera direktorija _data/" + dataDir + " (isti mount kao _old/, preimenovanje bez kopiranja), mjesta"
                + " na disku i lozinki (md5 se odbija za verziju " + SCRAM_MAJOR + "+)");
        s.add("Zaustavljanje ostalih kontejnera (aplikacija ne piše u bazu za vrijeme dumpa)");
        s.add("Popis baza prije");
        s.add("pg_dumpall iz " + k + " (" + fromTag + ") u /backups/" + svc + "/upgrade-<ts>/dumpall.sql i provjera"
                + " da je dump potpun");
        s.add("Zaustavljanje servisa; _data/" + dataDir + " se preimenuje u " + old + " (čuva se " + KEEP_DAYS
                + " dana), novi prazni direktorij s istim vlasnikom");
        if (major(toTag) >= NEW_LAYOUT_MAJOR && major(fromTag) < NEW_LAYOUT_MAJOR) {
            s.add("Mount ./_data/" + dataDir + " ide na " + TARGET_18 + " (image " + NEW_LAYOUT_MAJOR + "+)");
        }
        s.add("Pokretanje " + k + " (" + toTag + ") s praznim direktorijem i restore dumpa");
        s.add("Popis baza poslije mora sadržavati sve baze iz popisa prije");
        return s;
    }

    /** Zadnji redak pregleda: što radi povratak. */
    public static String rollbackStep(String dataDir, String toTag) {
        return "Ako bilo što od zaustavljanja do commita ne uspije: novi direktorij u _old/" + dataDir + "."
                + major(toTag) + "-failed-<ts>, stari natrag na mjesto, stari compose.yml i pokretanje sa starim"
                + " imageom, bez commita";
    }

    // ---- na nodeu ----

    /** {@code sum(pg_database_size)} svih baza, kroz {@code exec -T} i korisnika iz {@code $POSTGRES_USER}. */
    public static long databaseBytes(NodeExecutor ex, String cmd, String container) {
        ExecResult r = ex.exec(inContainer(cmd, container, "psql -U " + USER + " -d postgres -Atc \"select"
                + " sum(pg_database_size(datname)) from pg_database\""), SHORT);
        String out = r.stdout().strip();
        if (!r.ok() || !out.matches("\\d{1,19}")) {
            throw new IllegalStateException("Veličina baza u " + container + " nije pročitana: " + tail(r));
        }
        return Long.parseLong(out);
    }

    /** Lozinke md5, broj {@code ALTER SYSTEM} postavki i {@code data_directory} klastera u kontejneru. */
    static ClusterInfo clusterInfo(NodeExecutor ex, String cmd, String container) {
        ExecResult r = ex.exec(inContainer(cmd, container, "psql -U " + USER + " -d postgres -Atc \"select (select"
                + " count(*) from pg_authid where rolpassword like 'md5%'), (select count(*) from pg_file_settings"
                + " where sourcefile like '%postgresql.auto.conf'), current_setting('data_directory')\""), SHORT);
        String[] f = r.stdout().strip().split("\\|", 3);
        if (!r.ok() || f.length != 3 || !f[0].matches("\\d{1,9}") || !f[1].matches("\\d{1,9}")
                || !f[2].startsWith("/")) {
            throw new IllegalStateException("Stanje klastera u " + container + " nije pročitano: " + tail(r));
        }
        return new ClusterInfo(Integer.parseInt(f[0]), Integer.parseInt(f[1]), f[2].strip());
    }

    /**
     * Procjena zastoja, broj md5 lozinki i {@code ALTER SYSTEM} postavki za pregled; rezultat vrijedi
     * {@link #PLAN_CACHE} po servisu i kontejneru (pregled se otvara često). Greška daje nepoznato.
     */
    public PlanInfo planInfo(String svc, String container, Supplier<NodeExecutor> ex, String cmd) {
        String key = svc + "/" + container;
        Cached c = planCache.get(key);
        if (c != null && c.at().plus(PLAN_CACHE).isAfter(clock.instant())) return c.info();
        PlanInfo info;
        try (NodeExecutor e = ex.get()) {
            long bytes = databaseBytes(e, cmd, container);
            ClusterInfo ci = clusterInfo(e, cmd, container);
            info = new PlanInfo(estimateMinutes(bytes), ci.md5Roles(), ci.systemSettings());
        } catch (RuntimeException e) {
            info = PlanInfo.UNKNOWN;
        }
        planCache.put(key, new Cached(info, clock.instant()));
        return info;
    }

    /**
     * Koraci 1–8 (vidi opis klase). Novi compose je već na nodeu i image je povučen. Baca
     * {@link UpgradeService.StepFailed} kad provjera ne prođe; pozivatelj tada zove {@link #rollback}.
     */
    public void run(Context c) {
        Job job = c.job();
        String cmd = c.cmd();
        String k = c.container();
        List<String> all = ComposeFile.parse(c.newCompose()).containers();
        List<String> others = all.stream().filter(x -> !x.equals(k)).toList();

        // 1. provjere; ništa se još ne zaustavlja
        JobStep s = job.step("Provjera direktorija podataka, mjesta na disku i lozinki");
        long dbBytes;
        ClusterInfo info;
        String initDb;
        try {
            dbBytes = databaseBytes(c.ex(), cmd, k);
            info = clusterInfo(c.ex(), cmd, k);
            initDb = postgresDb(c.ex(), cmd, k);
        } catch (IllegalStateException e) {
            throw fail(s, e.getMessage());
        }
        String oldTarget = mountTarget(c.oldCompose(), k);
        if (!under(info.dataDirectory(), oldTarget)) {
            throw fail(s, "data_directory " + info.dataDirectory() + " nije ispod mounta " + oldTarget + " (PGDATA"
                    + " iz .env?); podaci nisu u _data/" + c.dataDir() + ". Ništa nije zaustavljeno.");
        }
        if (info.md5Roles() > 0 && major(c.toTag()) >= SCRAM_MAJOR) {
            throw fail(s, md5Message(info.md5Roles(), c.toTag()) + " Ništa nije zaustavljeno.");
        }
        if (info.systemSettings() > 0) {
            job.log("Upozorenje: " + info.systemSettings() + " postavki iz ALTER SYSTEM (postgresql.auto.conf) ne"
                    + " prenosi se u novi klaster; ostaju u " + c.oldDir() + ". Isto vrijedi za izmjene"
                    + " postgresql.conf i pg_hba.conf u direktoriju podataka.");
        }
        ExecResult pre = c.ex().exec(preflight(c), SHORT);
        if (!pre.ok()) throw fail(s, "Direktorij podataka " + c.data() + ": " + tail(pre) + ". Ništa nije"
                + " zaustavljeno.");
        String[] f = pre.stdout().strip().split("\\s+");
        if (f.length != 4 || !f[0].matches("\\d+") || !f[1].matches("\\d+") || !INODE.matcher(f[3]).matches()) {
            throw fail(s, "Stanje direktorija podataka nije pročitano: " + pre.stdout().strip());
        }
        long needDump = dbBytes + dbBytes / 5 + MARGIN;
        long needCluster = dbBytes + dbBytes / 5 + MARGIN;
        long freeBackups = Long.parseLong(f[0]) * 1024;
        long freeData = Long.parseLong(f[1]) * 1024;
        boolean sameDevice = f[2].equals("1");
        String inode = f[3];
        if (sameDevice ? freeBackups < needDump + needCluster : freeBackups < needDump || freeData < needCluster) {
            throw fail(s, "Premalo mjesta na disku: baze " + mb(dbBytes) + " MB, za dump treba oko " + mb(needDump)
                    + " MB, za novi klaster oko " + mb(needCluster) + " MB, slobodno " + mb(freeBackups) + " MB u "
                    + "/backups" + (sameDevice ? " (isti disk kao _data)" : " i " + mb(freeData) + " MB u _data")
                    + ". Ništa nije zaustavljeno.");
        }
        s.ok("baze " + mb(dbBytes) + " MB, procjena zastoja " + estimateMinutes(dbBytes) + " min");

        // 2. aplikacija ne piše za vrijeme dumpa
        if (!others.isEmpty()) {
            s = job.step("Zaustavljanje ostalih kontejnera");
            StringBuilder stop = new StringBuilder(cmd).append(" stop");
            others.forEach(o -> stop.append(' ').append(quote(o)));
            exec(c, s, RegistryPull.bounded(STOP, stop.toString()), STOP.plusMinutes(1), "stop");
            s.ok(String.join(", ", others));
        }

        // 3. popis baza prije
        s = job.step("Popis baza prije");
        Map<String, Integer> before = inventory(c, s);
        if (before.isEmpty()) throw fail(s, "Popis baza je prazan");
        s.ok(describe(before));

        // 4. dump i provjera da je potpun
        Duration longOp = longOp(dbBytes);
        s = job.step("pg_dumpall iz " + k + " (" + c.fromTag() + ")");
        exec(c, s, "umask 077 && " + RegistryPull.bounded(longOp, inContainer(cmd, k, "pg_dumpall -U " + USER))
                + " > " + quote(c.dump()), longOp.plusMinutes(1), "pg_dumpall");
        ExecResult check = c.ex().exec("f=" + quote(c.dump()) + "; test -s \"$f\" && tail -c 4096 -- \"$f\" | grep"
                + " -q " + quote(DUMP_COMPLETE) + " && wc -c < \"$f\"", SHORT);
        if (!check.ok()) {
            throw fail(s, "Dump " + c.dump() + " je prazan ili nepotpun (nema „" + DUMP_COMPLETE + "“); baza se ne"
                    + " dira");
        }
        s.ok(c.dump() + " (" + mb(parseLong(check.stdout())) + " MB)");

        // 5. stop; trajan upis prije premještanja; preimenovanje s provjerom inodea; novi prazni s vlasnikom
        s = job.step("Zaustavljanje servisa");
        exec(c, s, RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1), "stop");
        s.ok("");
        s = job.step("Stari direktorij podataka u _old/");
        try {
            String op = KeptDirs.pgMajorOp(c.ts());
            kept.keep(c.svc(), c.node(), c.oldDir(), KeptDirs.RUNNING, KeptDirs.NEVER, inode, KeptDirs.ROLE_OLD,
                    List.of(inode), op);
            kept.keep(c.svc(), c.node(), c.dumpDir(), KeptDirs.RUNNING, KeptDirs.NEVER, null, KeptDirs.ROLE_DUMP,
                    null, op);
        } catch (RuntimeException e) {
            throw fail(s, "Upis starog direktorija nije uspio, podaci se ne premještaju: " + message(e));
        }
        // backup bez roka staje dok posao nije dovršen (snimka praznog ili novog _data ne smije potisnuti dobre)
        ExecResult hold = c.ex().exec("touch -- " + quote(c.holdMarker()), SHORT);
        if (!hold.ok()) {
            try {
                kept.forget(c.node(), c.oldDir());
            } catch (RuntimeException e) {
                job.log("Upis " + c.oldDir() + " nije obrisan: " + message(e));
            }
            throw fail(s, "Oznaka " + c.holdMarker() + " nije zapisana, podaci se ne premještaju: " + tail(hold));
        }
        ExecResult mv = c.ex().exec(DataDirShell.bounded(MOVE, move(c, owner(c), inode)), MOVE.plusMinutes(1));
        if (!mv.ok()) {
            if (mv.exitCode() == NOT_MOVED_EXIT || mv.exitCode() == RENAME_FAILED_EXIT) {
                // sigurno ništa nije premješteno: povratak samo ponovno pokreće servis sa starim composeom
                try {
                    kept.forget(c.node(), c.oldDir());
                } catch (RuntimeException e) {
                    job.log("Upis " + c.oldDir() + " nije obrisan: " + message(e));
                }
                throw fail(s, "Podaci nisu premješteni: " + tail(mv));
            }
            throw fail(s, (mv.exitCode() == INODE_MISMATCH_EXIT ? "Premještanje nije bilo preimenovanje (inode se"
                    + " promijenio); " : "Premještanje nije uspjelo: ") + tail(mv));
        }
        s.ok(c.data() + " → " + c.oldDir());

        // 6. novi image s praznim direktorijem
        s = job.step("Pokretanje " + k + " (" + c.toTag() + ")");
        exec(c, s, RegistryPull.bounded(STOP, cmd + " up -d --no-deps " + quote(k)), STOP.plusMinutes(1), "up -d");
        DeployResult d = deployer.waitReady(c.ex(), cmd, List.of(k));
        if (!d.ok()) throw fail(s, d.error());
        waitInitialized(c, s);
        String newTarget = mountTarget(c.newCompose(), k);
        String newData;
        try {
            newData = clusterInfo(c.ex(), cmd, k).dataDirectory();
        } catch (IllegalStateException e) {
            throw fail(s, e.getMessage());
        }
        if (!under(newData, newTarget)) {
            throw fail(s, "Novi data_directory " + newData + " nije ispod mounta " + newTarget + " (PGDATA iz .env?)");
        }
        s.ok(k + " radi (" + newData + ")");

        // 7. restore
        s = job.step("Restore dumpa u " + k);
        String log = c.dumpDir() + "/restore.log";
        ExecResult restore = c.ex().exec("umask 077 && " + RegistryPull.bounded(longOp, inContainer(cmd, k,
                "psql -q -v ON_ERROR_STOP=0 -v VERBOSITY=sqlstate -U " + USER + " -d postgres -f - 2>&1"
                        + " >/dev/null")) + " < " + quote(c.dump()) + " > " + quote(log), longOp.plusMinutes(1));
        if (!restore.ok()) throw fail(s, "psql nije uspio (izlaz " + restore.exitCode() + "), vidi " + log);
        ExecResult errors = c.ex().exec(errorSummary(log), SHORT);
        if (!errors.ok()) throw fail(s, "Greške restorea nisu pročitane: " + tail(errors));
        String unexpected = unexpectedErrors(errors.stdout(), !"postgres".equals(initDb) && before.containsKey(initDb)
                ? 1 : 0);
        if (unexpected != null) {
            job.log("Restore: " + unexpected);
            throw fail(s, "Restore je javio neočekivane greške (" + unexpected + "; tekst u " + log + ")");
        }
        s.ok("bez neočekivanih grešaka");

        // 8. popis baza poslije
        s = job.step("Popis baza poslije");
        Map<String, Integer> after = inventory(c, s);
        List<String> missing = new ArrayList<>();
        for (var e : before.entrySet()) {
            Integer n = after.get(e.getKey());
            if (n == null) missing.add(e.getKey());
            else if (n < e.getValue()) missing.add(e.getKey() + " (tablica " + n + " od " + e.getValue() + ")");
        }
        if (!missing.isEmpty()) throw fail(s, "Nakon restorea nedostaje: " + String.join(", ", missing));
        s.ok(describe(after));
    }

    static String md5Message(int roles, String toTag) {
        return roles + " uloga ima lozinku md5, a Postgres " + toTag + " prijavu traži sa scram-sha-256 (prijava"
                + " preko mreže ne bi radila). Najprije u postojećoj verziji postavi password_encryption ="
                + " 'scram-sha-256' i ponovno postavi lozinke tih uloga (ALTER ROLE … PASSWORD), pa nadogradi.";
    }

    /** {@code dir} je {@code target} ili ispod njega. */
    static boolean under(String dir, String target) {
        String d = dir.endsWith("/") && dir.length() > 1 ? dir.substring(0, dir.length() - 1) : dir;
        return d.equals(target) || d.startsWith(target + "/");
    }

    /** Na nodeu: broj redaka po SQLSTATE kodu i ukupan broj redaka s greškom (bez teksta grešaka). */
    static String errorSummary(String log) {
        String l = quote(log);
        return "grep -E -o '(ERROR|FATAL|PANIC): +[0-9A-Z]{5}' " + l + " | awk '{print $2}' | sort | uniq -c;"
                + " echo \"total $(grep -c -i -E '(error|fatal|panic)' " + l + ")\"";
    }

    /**
     * Null kad su greške točno očekivane: jedna 42710 (superkorisnik iz dumpa već postoji) i {@code expected42P04}
     * puta 42P04 (1 kad {@code $POSTGRES_DB} nije {@code postgres} i postojao je u starom klasteru, inače 0); inače
     * kratak opis (samo kodovi i brojevi). Nedostaje li očekivana greška, restore možda nije ni izveden.
     */
    static String unexpectedErrors(String summary, int expected42P04) {
        Map<String, Integer> expected = Map.of("42710", 1, "42P04", expected42P04);
        Map<String, Integer> seen = new LinkedHashMap<>();
        int coded = 0;
        int total = -1;
        List<String> bad = new ArrayList<>();
        for (String line : summary.split("\n")) {
            String t = line.strip();
            if (t.startsWith("total ")) {
                total = (int) parseLong(t.substring(6));
                continue;
            }
            Matcher m = SQLSTATE_COUNT.matcher(t);
            if (!m.matches()) continue;
            int n = Integer.parseInt(m.group(1));
            coded += n;
            seen.merge(m.group(2), n, Integer::sum);
        }
        if (total < 0) return "sažetak grešaka nije pročitan";
        seen.forEach((code, n) -> {
            if (n > expected.getOrDefault(code, 0)) bad.add("SQLSTATE " + code + ": " + n);
        });
        expected.forEach((code, n) -> {
            if (seen.getOrDefault(code, 0) < n) bad.add("očekivani SQLSTATE " + code + " nedostaje");
        });
        if (total > coded) bad.add((total - coded) + " redaka s greškom bez SQLSTATE koda");
        return bad.isEmpty() ? null : String.join(", ", bad);
    }

    /** {@code $POSTGRES_DB} kontejnera (zadano {@code $POSTGRES_USER}, pa {@code postgres}); ime nije tajna. */
    static String postgresDb(NodeExecutor ex, String cmd, String container) {
        ExecResult r = ex.exec(inContainer(cmd, container, "printf '%s' \"${POSTGRES_DB:-${POSTGRES_USER:-postgres}}\""),
                SHORT);
        if (!r.ok() || r.stdout().isBlank()) {
            throw new IllegalStateException("POSTGRES_DB u " + container + " nije pročitan: " + tail(r));
        }
        return r.stdout().strip();
    }

    /**
     * Nakon uspješnog commita: stari direktorij i dump čuvaju se {@value #KEEP_DAYS} dana (upis prije premještanja
     * dobiva rok). Ne baca.
     */
    public boolean keepAfterSuccess(Context c) {
        try {
            kept.keep(c.svc(), c.node(), c.oldDir(), REASON, today().plusDays(KEEP_DAYS));
            kept.keep(c.svc(), c.node(), c.dumpDir(), REASON, today().plusDays(KEEP_DAYS));
        } catch (RuntimeException e) {
            // upisi ostaju pg-major-running: servis ostaje zauzet, a usklađivanje po Spaas-UpgradeTs ga pušta
            // (predaja servisa nakon posla, potvrda ili pokretanje kontrolera)
            JobStep s = c.job().step("Upis starog direktorija za čišćenje");
            s.fail("Upis nije uspio (" + message(e) + "); servis ostaje zauzet dok se upis ne uskladi s commitom");
            return false;
        }
        c.job().log("Stari direktorij " + c.oldDir() + " i dump " + c.dump() + " čuvaju se do "
                + today().plusDays(KEEP_DAYS));
        return true;
    }

    /**
     * Povratak preko nove veze ({@code fresh}, do {@code delays.size()} pokušaja): vidi opis klase. Kad ostali
     * kontejneri ni prije nadogradnje nisu bili zdravi ({@code baselineHealthy} false), njihovo zdravlje ne odlučuje.
     */
    public Rollback rollback(Context c, Supplier<NodeExecutor> fresh, List<Duration> delays, boolean baselineHealthy) {
        Job job = c.job();
        JobStep s = job.step("Povratak na " + c.fromTag() + " i stari direktorij podataka");
        Optional<KeptDirs.Entry> record;
        try {
            record = kept.find(c.node(), c.oldDir()).filter(e -> KeptDirs.RUNNING.equals(e.reason()));
        } catch (RuntimeException e) {
            s.fail("Upis starog direktorija nije pročitan (" + message(e) + "); direktoriji se ne diraju");
            job.log(manual(c));
            return Rollback.FAILED;
        }
        boolean recorded = record.isPresent();
        String problem = "nema pokušaja";
        boolean swapped = false;
        boolean failedKept = false;
        for (Duration wait : delays) {
            sleep(wait);
            try (NodeExecutor ex = fresh.get()) {
                Context r = c.withExecutor(ex);
                String cmd = r.cmd();
                if (recorded && !swapped) {
                    ExecResult stop = ex.exec(RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1));
                    if (!stop.ok()) {
                        problem = "stop nije uspio: " + tail(stop);
                        continue;
                    }
                    String inode = record.get().inode();
                    if (inode == null || !INODE.matcher(inode).matches()) {
                        problem = "upis starog direktorija nema inode; direktoriji se ne diraju";
                        break;
                    }
                    ExecResult swap = ex.exec(DataDirShell.bounded(MOVE, swap(r, inode)), MOVE.plusMinutes(1));
                    if (!swap.ok()) {
                        // stari direktorij ostaje gdje jest; nikad se ne spaja, ne prepisuje ni ne upisuje za brisanje
                        problem = "stari direktorij nije vraćen (" + tail(swap) + ")";
                        // novi direktorij je možda već u -failed- (upisan bez roka, ne briše se)
                        if (swap.stdout().contains("FAILED_KEPT")) keep(r, r.failedDir(), REASON, KeptDirs.NEVER);
                        break;
                    }
                    swapped = true;
                    failedKept = swap.stdout().contains("FAILED_KEPT");
                    try {
                        if (swap.stdout().contains("SOURCE_LEFT")) {
                            // izvorni je na mjestu, a na putanji starog je nešto drugo (npr. ostatak kopije)
                            kept.hold(c.svc(), c.node(), c.oldDir(), "na putanji je direktorij s drugim inodeom"
                                    + " (izvorni podaci su vraćeni u " + c.data() + ")");
                        } else {
                            kept.forget(c.node(), c.oldDir());
                        }
                    } catch (RuntimeException e) {
                        job.log("Upis " + c.oldDir() + " nije ažuriran: " + message(e));
                    }
                }
                ex.write(r.base() + "/" + r.svc() + "/compose.yml", r.oldCompose(), "0644");
                ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, cmd + " up -d --pull never"),
                        UpgradeService.TIMEOUT.plusMinutes(1));
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    break;
                }
                DeployResult d = deployer.waitReady(ex, cmd, ComposeFile.parse(r.oldCompose()).containers());
                if (!d.ok() && baselineHealthy) {
                    problem = "stari image sa starim podacima nije zdrav: " + d.error();
                    break;
                }
                if (!d.ok()) job.log("Upozorenje: " + d.error() + " (ni prije nadogradnje nisu svi bili zdravi)");
                if (failedKept) keep(r, r.failedDir(), REASON, today().plusDays(KEEP_DAYS));
                keep(r, r.dumpDir(), REASON, today().plusDays(KEEP_DAYS));
                s.ok(recorded ? "servis radi na " + c.fromTag() + " sa starim podacima" + (failedKept ? "; novi"
                        + " direktorij je u " + r.failedDir() + " (čuva se " + KEEP_DAYS + " dana)" : "")
                        : "podaci nisu premješteni; servis radi sa starim composeom");
                return recorded ? Rollback.ROLLED_BACK : Rollback.NOTHING_MOVED;
            } catch (RuntimeException e) {
                // veza s nodeom: novi pokušaj; svaki korak povratka smije se ponoviti
                problem = "veza s nodeom: " + message(e);
                job.log("Povratak: " + problem);
            }
        }
        s.fail("Povratak nije uspio: " + problem);
        if (swapped) {
            // podaci su na mjestu; novi direktorij i dump ostaju bez roka (ne brišu se automatski)
            if (failedKept) keep(c, c.failedDir(), REASON, KeptDirs.NEVER);
            keep(c, c.dumpDir(), REASON, KeptDirs.NEVER);
            job.log("Stari podaci su vraćeni u " + c.data() + ", ali servis ne radi: provjeri kontejnere. Dump: "
                    + c.dump() + (failedKept ? ", novi direktorij: " + c.failedDir() : "") + " (ne brišu se"
                    + " automatski).");
        } else {
            job.log(manual(c));
        }
        return Rollback.FAILED;
    }

    private static String manual(Context c) {
        return "Servis " + c.svc() + " možda ne radi. Stari podaci: " + c.oldDir() + " (ako postoji) ili " + c.data()
                + "; dump: " + c.dump() + ". Ništa od toga se ne briše automatski; servis ostaje zauzet dok se pažnja"
                + " ne odbaci.";
    }

    // ---- skripte ----

    /**
     * {@link DataDirShell#dataChecks} (direktorij podataka, isti uređaj i mount kao {@code _old/}), cilj u
     * {@code _old/} ne postoji; stvara direktorij dumpa (0700). Ispisuje slobodno mjesto u {@code /backups} i u
     * {@code _data} (KiB), 1 kad su na istom uređaju, i {@code dev:inode} direktorija podataka.
     */
    static String preflight(Context c) {
        String d = quote(c.data());
        String b = quote(c.dumpDir());
        String t = quote(c.oldDir());
        return DataDirShell.dataChecks(c.base() + "/" + c.svc(), c.dataDir())
                + "if [ -e " + t + " ] || [ -L " + t + " ]; then echo 'cilj u _old već postoji' >&2; exit 4; fi; "
                + "mkdir -p -m 700 -- " + b + " || exit 1; "
                + "fb=\"$(df -Pk -- " + b + " | awk 'NR==2{print $4}')\"; "
                + "fd=\"$(df -Pk -- " + d + " | awk 'NR==2{print $4}')\"; "
                + "if [ \"$(stat -c %d -- " + b + ")\" = \"$(stat -c %d -- " + d + ")\" ]; then same=1; else same=0;"
                + " fi; echo \"$fb $fd $same \"" + DataDirShell.inodeOf(d);
    }

    /**
     * Preimenovanje starog direktorija u {@code _old/} (samo {@code rename(2)}; {@code inode} se provjerava prije i
     * poslije) i novi prazni (0700) s vlasnikom. Izlaz {@value #NOT_MOVED_EXIT} (provjera prije preimenovanja) ili
     * {@value #RENAME_FAILED_EXIT} (preimenovanje nije uspjelo, npr. nema alata ili drugi mount) znači da sigurno
     * ništa nije premješteno; {@value #INODE_MISMATCH_EXIT} nakon preimenovanja da cilj nije izvorni direktorij.
     */
    static String move(Context c, String owner, String inode) {
        return DataDirShell.putAside(c.data(), c.oldDir(), inode) + "; "
                + DataDirShell.mkEmpty(c.data(), owner, c.oldDir());
    }

    /**
     * Povratak direktorija, samo za direktorij s upisanim {@code inode}:
     * <ul>
     *   <li>ako je u {@code _data/<dir>} već izvorni direktorij (premještanje se nije dogodilo ili je povratak već
     *       prošao), ništa se ne premješta;</li>
     *   <li>inače {@code _old/<dir>.<stara>-<ts>} mora imati upisani inode; novi direktorij (ako postoji) ide u
     *       {@code _old/<dir>.<nova>-failed-<ts>}, a stari natrag na mjesto.</li>
     * </ul>
     * Ništa se ne briše ni ne prepisuje; postojeći cilj, simbolička veza ili drugi inode su greška. Na kraju u
     * {@code _data/<dir>} mora biti izvorni inode; ispisuje {@code FAILED_KEPT} kad direktorij {@code -failed-} postoji.
     */
    static String swap(Context c, String inode) {
        return DataDirShell.restoreAside(c.data(), c.oldDir(), inode, c.failedDir());
    }

    /** Baza → broj tablica, za svaku bazu koja nije predložak. */
    private Map<String, Integer> inventory(Context c, JobStep s) {
        String q = "select count(*) from pg_class c join pg_namespace n on n.oid = c.relnamespace where c.relkind in"
                + " ('r','p') and n.nspname not in ('pg_catalog','information_schema') and n.nspname not like"
                + " 'pg_toast%'";
        String script = "dbs=\"$(psql -U " + USER + " -d postgres -Atc \"select datname from pg_database where not"
                + " datistemplate\")\" || exit 1; printf '%s\\n' \"$dbs\" | while IFS= read -r d; do [ -n \"$d\" ] ||"
                + " continue; n=\"$(psql -U " + USER + " -d \"$d\" -Atc \"" + q + "\" </dev/null)\" || exit 1;"
                + " printf '%s\\t%s\\n' \"$d\" \"$n\"; done";
        ExecResult r = c.ex().exec(inContainer(c.cmd(), c.container(), script), SHORT);
        if (!r.ok()) throw fail(s, "Popis baza nije pročitan: " + tail(r));
        Map<String, Integer> out = new LinkedHashMap<>();
        for (String line : r.stdout().split("\n")) {
            if (line.isBlank()) continue;
            int tab = line.lastIndexOf('\t');
            String n = tab < 0 ? "" : line.substring(tab + 1).strip();
            if (tab <= 0 || !n.matches("\\d{1,9}")) throw fail(s, "Neočekivan redak popisa baza: " + line);
            out.put(line.substring(0, tab), Integer.parseInt(n));
        }
        return out;
    }

    /** Nakon {@code up -d}: Postgres prima veze i inicijalizacija praznog klastera je gotova (PID 1 je postgres). */
    void waitInitialized(Context c, JobStep s) {
        String script = "pg_isready -q -U " + USER + " && { [ \"$(cat /proc/1/comm 2>/dev/null)\" = postgres ] ||"
                + " pg_isready -q -h 127.0.0.1 -U " + USER + "; }";
        String last = "";
        for (int i = 0; i < readyAttempts; i++) {
            if (i > 0) sleep(readyDelay);
            ExecResult r = c.ex().exec(inContainer(c.cmd(), c.container(), script), SHORT);
            if (r.ok()) return;
            last = tail(r);
        }
        throw fail(s, "Postgres " + c.toTag() + " nije spreman nakon inicijalizacije (" + last + ")");
    }

    private static String owner(Context c) {
        String o = ComposeFile.parse(c.newCompose()).labels(c.container()).get(ServiceDeployer.OWNER_LABEL);
        return o != null && OWNER.matcher(o).matches() ? o : null;
    }

    private void keep(Context c, String path, String reason, LocalDate until) {
        try {
            kept.keep(c.svc(), c.node(), path, reason, until);
        } catch (RuntimeException e) {
            c.job().log("Upis " + path + " za čišćenje nije uspio (ostaje dok se ne ukloni ručno): " + message(e));
        }
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), java.time.ZoneOffset.UTC);
    }

    private static String inContainer(String cmd, String k, String script) {
        return cmd + " exec -T " + quote(k) + " sh -c " + quote(script);
    }

    /** Dump i restore: 15 min po GB, najmanje 30 min, najviše 24 h. */
    static Duration longOp(long dbBytes) {
        long minutes = Math.max(30, Math.min(24 * 60, dbBytes / GB * 15 + 15));
        return Duration.ofMinutes(minutes);
    }

    private static void exec(Context c, JobStep s, String command, Duration timeout, String what) {
        ExecResult r = c.ex().exec(command, timeout);
        if (!r.ok()) throw fail(s, what + " nije uspio: " + tail(r));
    }

    private static UpgradeService.StepFailed fail(JobStep s, String msg) {
        s.fail(msg);
        return new UpgradeService.StepFailed(msg);
    }

    private static String describe(Map<String, Integer> dbs) {
        List<String> parts = new ArrayList<>();
        dbs.forEach((db, n) -> parts.add(db + " (" + n + ")"));
        return String.join(", ", parts);
    }

    private static long mb(long bytes) {
        return bytes / (1024 * 1024);
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s.strip());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static void sleep(Duration d) {
        StepSupport.sleep(d);
    }

    private static String tail(ExecResult r) {
        return StepSupport.tail(r);
    }

    private static String message(RuntimeException e) {
        return StepSupport.message(e);
    }
}
