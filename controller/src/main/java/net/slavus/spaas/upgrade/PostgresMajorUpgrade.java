package net.slavus.spaas.upgrade;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
 *   <li>provjera direktorija podataka (postoji, nije simbolička veza, isti datotečni sustav kao {@code _old/}) i
 *       mjesta na disku (procjena dumpa i novog klastera prema veličini baza)</li>
 *   <li>zaustavljanje ostalih kontejnera servisa, da aplikacija ne piše u bazu za vrijeme dumpa (inače bi se ti
 *       zapisi izgubili)</li>
 *   <li>popis baza (i broj tablica u svakoj) prije</li>
 *   <li>{@code pg_dumpall} iz starog kontejnera u {@code /backups/<svc>/upgrade-<ts>/dumpall.sql} (0600), s provjerom
 *       da nije prazan i da završava s {@code PostgreSQL database cluster dump complete}</li>
 *   <li>{@code stop}; stari direktorij se preimenuje ({@code mv -T}, nikad kopija ni brisanje) u
 *       {@code <base>/<svc>/_old/<dir>.<stara>-<ts>}, a novi prazni dobiva vlasnika iz {@code spaas.owner} (inače
 *       vlasnika starog)</li>
 *   <li>{@code up -d --no-deps <k>} s novim imageom, čekanje da je spreman i da je inicijalizacija gotova</li>
 *   <li>restore dumpa ({@code psql -v ON_ERROR_STOP=0}): izlaz psql-a mora biti 0, a jedine dopuštene greške su
 *       „role … already exists“ za {@code $POSTGRES_USER} i „database … already exists“ za {@code $POSTGRES_DB}
 *       (oboje stvara inicijalizacija novog klastera)</li>
 *   <li>popis baza poslije mora sadržavati sve baze iz popisa prije, s barem jednakim brojem tablica</li>
 * </ol>
 * Lozinka baze nikad nije u naredbi: sve ide kroz {@code exec -T} i lokalni socket u kontejneru.
 *
 * <p>Povratak ({@link #rollback}) ne ovisi o tome što kontroler misli da se dogodilo, nego o stanju na nodeu: ako
 * stari direktorij postoji u {@code _old/}, servis se zaustavlja, novi direktorij ide u
 * {@code _old/<dir>.<nova>-failed-<ts>}, a stari se vraća na mjesto; zatim stari compose, {@code up -d --pull never}
 * i zdravlje. Ponavljanje je sigurno (npr. nakon prekinute SSH veze).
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
    static final Duration SHORT = Duration.ofMinutes(2);
    static final Duration STOP = Duration.ofMinutes(10);
    static final String USER = "\"${POSTGRES_USER:-postgres}\"";
    static final String DB = "\"${POSTGRES_DB:-${POSTGRES_USER:-postgres}}\"";
    private static final long GB = 1_000_000_000L;
    private static final long MARGIN = 256L * 1024 * 1024;
    private static final Pattern DIR = Pattern.compile("^[a-z0-9_.-]+$");
    private static final Pattern DATA_VOLUME = Pattern.compile(
            "^\\./_data/([^/:]+)/?:(/var/lib/postgresql(?:/data)?)/?(:[A-Za-z,]+)?$");
    private static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");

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

        String oldDir() {
            return base + "/" + svc + "/_old/" + dataDir + "." + major(fromTag) + "-" + ts;
        }

        String failedDir() {
            return base + "/" + svc + "/_old/" + dataDir + "." + major(toTag) + "-failed-" + ts;
        }

        String dumpDir() {
            return "/backups/" + svc + "/upgrade-" + ts;
        }

        String dump() {
            return dumpDir() + "/dumpall.sql";
        }
    }

    private final KeptDirs kept;
    private final ServiceDeployer deployer;
    private final Clock clock;
    private final int readyAttempts;
    private final Duration readyDelay;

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
     * postavlja {@code PGDATA}.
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
        s.add("Provjera direktorija _data/" + dataDir + " i mjesta na disku za dump i novi klaster");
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

        // 1. direktorij podataka i mjesto na disku; ništa se još ne zaustavlja
        JobStep s = job.step("Provjera direktorija podataka i mjesta na disku");
        long dbBytes;
        try {
            dbBytes = databaseBytes(c.ex(), cmd, k);
        } catch (IllegalStateException e) {
            throw fail(s, e.getMessage());
        }
        ExecResult pre = c.ex().exec(preflight(c), SHORT);
        if (!pre.ok()) throw fail(s, "Direktorij podataka " + c.data() + ": " + tail(pre) + ". Ništa nije"
                + " zaustavljeno.");
        String[] f = pre.stdout().strip().split("\\s+");
        if (f.length != 3 || !f[0].matches("\\d+") || !f[1].matches("\\d+")) {
            throw fail(s, "Slobodno mjesto na disku nije pročitano: " + pre.stdout().strip());
        }
        long needDump = dbBytes + dbBytes / 5 + MARGIN;
        long needCluster = dbBytes + dbBytes / 5 + MARGIN;
        long freeBackups = Long.parseLong(f[0]);
        long freeData = Long.parseLong(f[1]);
        boolean sameDevice = f[2].equals("1");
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
                + " -q " + quote(DUMP_COMPLETE) + " && stat -c %s -- \"$f\"", SHORT);
        if (!check.ok()) {
            throw fail(s, "Dump " + c.dump() + " je prazan ili nepotpun (nema „" + DUMP_COMPLETE + "“); baza se ne"
                    + " dira");
        }
        s.ok(c.dump() + " (" + mb(parseLong(check.stdout())) + " MB)");

        // 5. stop, stari direktorij u _old/, novi prazni s vlasnikom
        s = job.step("Zaustavljanje servisa");
        exec(c, s, RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1), "stop");
        s.ok("");
        s = job.step("Stari direktorij podataka u _old/");
        exec(c, s, move(c, owner(c)), SHORT, "premještanje");
        s.ok(c.data() + " → " + c.oldDir());

        // 6. novi image s praznim direktorijem
        s = job.step("Pokretanje " + k + " (" + c.toTag() + ")");
        exec(c, s, RegistryPull.bounded(STOP, cmd + " up -d --no-deps " + quote(k)), STOP.plusMinutes(1), "up -d");
        DeployResult d = deployer.waitReady(c.ex(), cmd, List.of(k));
        if (!d.ok()) throw fail(s, d.error());
        waitInitialized(c, s);
        s.ok(k + " radi");

        // 7. restore
        s = job.step("Restore dumpa u " + k);
        String log = c.dumpDir() + "/restore.log";
        ExecResult restore = c.ex().exec("umask 077 && " + RegistryPull.bounded(longOp, inContainer(cmd, k,
                "psql -q -v ON_ERROR_STOP=0 -U " + USER + " -d postgres -f - 2>&1 >/dev/null")) + " < "
                + quote(c.dump()) + " > " + quote(log), longOp.plusMinutes(1));
        if (!restore.ok()) throw fail(s, "psql nije uspio (izlaz " + restore.exitCode() + "), vidi " + log);
        ExecResult errors = c.ex().exec(inContainer(cmd, k, "grep -E -i '(error|fatal):' | grep -v -F -e \"role "
                + "\\\"${POSTGRES_USER:-postgres}\\\" already exists\" -e \"database \\\""
                + "${POSTGRES_DB:-${POSTGRES_USER:-postgres}}\\\" already exists\" | head -n 5") + " < " + quote(log),
                SHORT);
        if (!errors.ok()) throw fail(s, "Greške restorea nisu pročitane: " + tail(errors));
        if (!errors.stdout().isBlank()) {
            job.log(errors.stdout().strip());
            throw fail(s, "Restore je javio greške (prvih pet u logu posla, sve u " + log + ")");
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

    /** Nakon uspješnog commita: stari direktorij i dump čuvaju se {@value #KEEP_DAYS} dana. Ne baca. */
    public void keepAfterSuccess(Context c) {
        keep(c, c.oldDir());
        keep(c, c.dumpDir());
        c.job().log("Stari direktorij " + c.oldDir() + " i dump " + c.dump() + " čuvaju se do "
                + today().plusDays(KEEP_DAYS));
    }

    /**
     * Povratak preko nove veze ({@code fresh}, do {@code delays.size()} pokušaja): vidi opis klase. Vraća true kad
     * servis radi sa starim imageom i starim podacima; inače korak posla ima razlog.
     */
    public boolean rollback(Context c, Supplier<NodeExecutor> fresh, List<Duration> delays) {
        Job job = c.job();
        JobStep s = job.step("Povratak na " + c.fromTag() + " i stari direktorij podataka");
        String problem = "nema pokušaja";
        for (Duration wait : delays) {
            sleep(wait);
            try (NodeExecutor ex = fresh.get()) {
                Context r = c.withExecutor(ex);
                String cmd = r.cmd();
                ExecResult moved = ex.exec("if [ -e " + quote(r.oldDir()) + " ] || [ -L " + quote(r.oldDir())
                        + " ]; then echo MOVED; fi", SHORT);
                if (!moved.ok()) {
                    problem = "stanje direktorija nije pročitano: " + tail(moved);
                    continue;
                }
                boolean failedKept = false;
                if (moved.stdout().contains("MOVED")) {
                    ExecResult stop = ex.exec(RegistryPull.bounded(STOP, cmd + " stop"), STOP.plusMinutes(1));
                    if (!stop.ok()) {
                        problem = "stop nije uspio: " + tail(stop);
                        continue;
                    }
                    ExecResult swap = ex.exec(swap(r), SHORT);
                    if (!swap.ok()) {
                        // stari direktorij ostaje gdje jest; nikad se ne spaja ni ne prepisuje
                        problem = "stari direktorij nije vraćen (" + tail(swap) + "); ostaje u " + r.oldDir();
                        failedKept = swap.stdout().contains("FAILED_KEPT");
                        if (failedKept) keep(r, r.failedDir());
                        break;
                    }
                    failedKept = swap.stdout().contains("FAILED_KEPT");
                }
                ex.write(r.base() + "/" + r.svc() + "/compose.yml", r.oldCompose(), "0644");
                ExecResult up = ex.exec(RegistryPull.bounded(UpgradeService.TIMEOUT, cmd + " up -d --pull never"),
                        UpgradeService.TIMEOUT.plusMinutes(1));
                if (!up.ok()) {
                    problem = "up -d nije uspio: " + tail(up);
                    if (failedKept) keep(r, r.failedDir());
                    break;
                }
                DeployResult d = deployer.waitReady(ex, cmd, ComposeFile.parse(r.oldCompose()).containers());
                if (failedKept) keep(r, r.failedDir());
                keep(r, r.dumpDir());
                if (!d.ok()) {
                    problem = "stari image sa starim podacima nije zdrav: " + d.error();
                    break;
                }
                s.ok("servis radi na " + c.fromTag() + " sa starim podacima"
                        + (failedKept ? "; novi direktorij je u " + r.failedDir() + " (čuva se " + KEEP_DAYS
                                + " dana)" : ""));
                return true;
            } catch (RuntimeException e) {
                // veza s nodeom: novi pokušaj; svaki korak povratka smije se ponoviti
                problem = "veza s nodeom: " + message(e);
                job.log("Povratak: " + problem);
            }
        }
        s.fail("Povratak nije uspio: " + problem);
        job.log("Servis " + c.svc() + " možda ne radi. Stari podaci: " + c.oldDir() + " (ako postoji) ili " + c.data()
                + "; dump: " + c.dump() + ". Ništa od toga se ne briše automatski.");
        return false;
    }

    // ---- skripte ----

    /**
     * Direktorij podataka postoji, nije simbolička veza (ni dio putanje), na istom je datotečnom sustavu kao
     * {@code _old/}, cilj u {@code _old/} ne postoji; stvara {@code _old/} i direktorij dumpa (0700). Ispisuje
     * slobodno mjesto u {@code /backups} i u {@code _data} (bajtovi) te 1 kad su na istom uređaju.
     */
    static String preflight(Context c) {
        String d = quote(c.data());
        String svcDir = quote(c.base() + "/" + c.svc());
        String old = quote(c.base() + "/" + c.svc() + "/_old");
        String b = quote(c.dumpDir());
        return "if [ -L " + d + " ] || [ ! -d " + d + " ]; then echo 'ne postoji ili je simbolička veza' >&2; exit 5;"
                + " fi; "
                + "if [ -L " + old + " ] || [ -e " + quote(c.oldDir()) + " ]; then echo '_old je simbolička veza ili"
                + " cilj već postoji' >&2; exit 4; fi; "
                + "r=\"$(readlink -f -- " + svcDir + ")\"; if [ \"$(readlink -f -- " + d + ")\" != \"$r\"/_data/"
                + quote(c.dataDir()) + " ]; then echo 'putanja prolazi kroz simboličku vezu' >&2; exit 5; fi; "
                + "mkdir -p -- " + old + " && mkdir -p -m 700 -- " + b + " || exit 1; "
                + "if [ \"$(stat -c %d -- " + d + ")\" != \"$(stat -c %d -- " + old + ")\" ]; then echo '_data/"
                + c.dataDir() + " nije na istom datotečnom sustavu kao _old' >&2; exit 3; fi; "
                + "fb=\"$(df -PB1 -- " + b + " | awk 'NR==2{print $4}')\"; "
                + "fd=\"$(df -PB1 -- " + d + " | awk 'NR==2{print $4}')\"; "
                + "if [ \"$(stat -c %d -- " + b + ")\" = \"$(stat -c %d -- " + d + ")\" ]; then same=1; else same=0;"
                + " fi; echo \"$fb $fd $same\"";
    }

    /** {@code mv -T} starog direktorija u {@code _old/} i novi prazni (0700) s vlasnikom. */
    static String move(Context c, String owner) {
        String d = quote(c.data());
        String t = quote(c.oldDir());
        String chown = owner != null ? "chown " + owner + " -- " + d : "chown \"$(stat -c %u:%g -- " + t + ")\" -- " + d;
        return "if [ -L " + d + " ] || [ ! -d " + d + " ] || [ -e " + t + " ]; then echo 'direktorij podataka se"
                + " promijenio' >&2; exit 4; fi; "
                + "mv -T -- " + d + " " + t + " && mkdir -m 700 -- " + d + " && " + chown;
    }

    /**
     * Povratak direktorija: novi (ako postoji) u {@code _old/<dir>.<nova>-failed-<ts>} (ispisuje
     * {@code FAILED_KEPT}), stari natrag na mjesto. Ništa se ne briše ni ne prepisuje: postojeći cilj je greška.
     */
    static String swap(Context c) {
        String d = quote(c.data());
        String t = quote(c.oldDir());
        String failed = quote(c.failedDir());
        return "if [ -L " + d + " ] || [ -L " + t + " ]; then echo 'simbolička veza' >&2; exit 5; fi; "
                + "if [ -e " + d + " ]; then if [ -e " + failed + " ]; then echo 'cilj već postoji: " + c.failedDir()
                + "' >&2; exit 4; fi; mv -T -- " + d + " " + failed + " || exit 1; echo FAILED_KEPT; fi; "
                + "mv -T -- " + t + " " + d;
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
    private void waitInitialized(Context c, JobStep s) {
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

    private void keep(Context c, String path) {
        try {
            kept.keep(c.svc(), c.node(), path, REASON, today().plusDays(KEEP_DAYS));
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
        if (d.isZero()) return;
        try {
            Thread.sleep(d);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String tail(ExecResult r) {
        String out = r.stderr().isBlank() ? r.stdout().strip() : r.stderr().strip();
        if (out.isEmpty()) return "izlaz " + r.exitCode();
        String[] lines = out.split("\n");
        String last = lines[lines.length - 1].strip();
        return last.length() <= 300 ? last : last.substring(0, 300) + "…";
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }
}
