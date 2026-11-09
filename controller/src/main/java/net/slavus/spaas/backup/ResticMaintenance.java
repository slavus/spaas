package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Održavanje restic repozitorija svakog usklađenog servisa s restic lozinkom: tjedno {@code restic check
 * --read-data-subset=5%}, mjesečno {@code restic forget ... --prune} po pravilima čuvanja.
 *
 * <p>Izvodi se s kontrolera na edge nodeu ({@code cluster.yml: edgeNode}) u jednokratnom kontejneru
 * {@link SpaasImages#NODE}. Administratorske vjerodajnice ({@code secrets/backup-admin.age}) i lozinka repozitorija
 * idu samo u privremene datoteke (0600) u privatnom direktoriju ({@code mktemp -d} pod {@code umask 077}, po
 * mogućnosti u RAM-u {@code /dev/shm}) koji se briše u {@code finally}; nikad u naredbu, tablicu ni log. Rezultati
 * su u {@code restic_maintenance}, a zadnji neuspjeh po vrsti je upozorenje servisa.
 */
@ApplicationScoped
public class ResticMaintenance {

    /** Vrsta održavanja; {@code id} je u tablici i u putanji API-ja. */
    public enum Kind {
        CHECK,
        PRUNE;

        public String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    static final Duration TIMEOUT = Duration.ofHours(6);
    static final Duration SHORT_TIMEOUT = Duration.ofSeconds(60);
    static final int MAX_OUTPUT = 4000;
    /** Čekanje na zaključan repozitorij (npr. backup noda u tijeku) prije neuspjeha. */
    static final String RETRY_LOCK = "30m";
    static final int MAX_ATTENTION = 200;
    static final String NO_ADMIN = "administratorske vjerodajnice backupa nisu postavljene";

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();
    private static final Logger LOG = Logger.getLogger(ResticMaintenance.class);
    private static final Pattern TMP_NAME = Pattern.compile("^spaas-restic\\.[a-z0-9]+$");
    /** Mogući roditelji privremenog direktorija, redom (RAM pa disk). */
    private static final List<String> TMP_PARENTS = List.of("/dev/shm", "/tmp");
    /**
     * restic < 0.17 nema poseban izlazni kod za nepostojeći repozitorij, a savjet „Is there a repository…“ ispiše
     * uz svaku grešku otvaranja configa (i uz 403), pa treba i oznaka nepostojanja i izostanak oznake pristupa.
     */
    private static final String NO_REPOSITORY_HINT = "Is there a repository at the following location?";
    private static final Pattern NOT_EXIST = Pattern.compile(
            "(?i)does not exist|no such file or directory|NoSuchKey|status code 404|404 Not Found");
    private static final Pattern ACCESS_ERROR = Pattern.compile("(?i)access denied|AccessDenied|permission denied"
            + "|forbidden|unauthori[sz]ed|\\b40[13]\\b|InvalidAccessKeyId|SignatureDoesNotMatch"
            + "|authentication failed|wrong password|no key found");
    private static final int EXIT_NO_REPOSITORY = 10;

    private final GitStore git;
    private final NodeExecutors executors;
    private final DataSource ds;
    private final JobService jobs;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final Supplier<Instant> now;
    private final ReentrantLock runLock = new ReentrantLock();
    /** Ime privremenog direktorija na edge nodeu; nasumično, testovi ga fiksiraju. */
    Supplier<String> tempNames = ResticMaintenance::randomTempName;

    @Inject
    public ResticMaintenance(GitStore git, NodeExecutors executors, DataSource ds, JobService jobs,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, executors, ds, jobs, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")),
                Instant::now);
    }

    public ResticMaintenance(GitStore git, NodeExecutors executors, DataSource ds, JobService jobs, AgeCrypto crypto,
            Supplier<String> identity, Supplier<Instant> now) {
        this.git = git;
        this.executors = executors;
        this.ds = ds;
        this.jobs = jobs;
        this.crypto = crypto;
        this.identity = identity;
        this.now = now;
    }

    @Scheduled(cron = "0 0 4 ? * SUN", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledCheck() {
        scheduled(Kind.CHECK);
    }

    @Scheduled(cron = "0 0 5 1 * ?", timeZone = "UTC", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledPrune() {
        scheduled(Kind.PRUNE);
    }

    private void scheduled(Kind kind) {
        try {
            run(kind, null);
        } catch (RuntimeException e) {
            LOG.warnf(e, "restic %s nije uspio", kind.id());
        }
    }

    /** Ručno pokretanje kao posao; vraća id posla. Posao je neuspješan ako ijedan servis nije uspio. */
    public String start(Kind kind, String user) {
        return jobs.start("restic " + kind.id(), user, job -> run(kind, job));
    }

    /**
     * Održavanje svih repozitorija (jedno po jedno, nikad dva istovremeno). Bez cilja backupa ne radi ništa.
     *
     * @param job posao za korake i log ili null (raspored)
     * @return servis → uspjeh; servis čiji repozitorij još ne postoji (nema offsite snimke) se izostavlja
     */
    public Map<String, Boolean> run(Kind kind, Job job) {
        runLock.lock();
        try {
            Inputs in = RepoLock.run(this::inputs);
            Map<String, Boolean> result = new TreeMap<>();
            if (in == null || in.services().isEmpty()) {
                if (job != null) {
                    job.log(in == null ? "Cilj backupa nije postavljen" : "Nema servisa s restic repozitorijem");
                }
                return result;
            }
            if (in.adminCreds() == null) {
                failRemaining(kind, job, in, result, NO_ADMIN);
                return result;
            }
            runOnEdge(kind, job, in, result);
            return result;
        } finally {
            runLock.unlock();
        }
    }

    // ---- ulazi iz gita ----

    private record Svc(String name, String repo, byte[] passwordCipher, ServiceSpec.Keep keep) {}

    private record Inputs(String edgeNode, byte[] adminCreds, List<Svc> services) {}

    /** Snimka gita pod RepoLockom (bez dohvata); null bez cilja backupa. */
    private Inputs inputs() {
        ClusterState state = ClusterState.load(git);
        BackupTarget target = state.cluster().backup();
        if (target == null || target.url() == null || target.url().isBlank()) {
            return null;
        }
        String base = target.url().replaceAll("/+$", "") + "/spaas/";
        List<Svc> services = new ArrayList<>();
        for (ServiceSpec s : state.services().values()) {
            if (!s.isManaged()) {
                continue;
            }
            git.read(RepoPaths.resticPassword(s.name())).ifPresent(cipher -> services.add(
                    new Svc(s.name(), base + s.name(), cipher, keep(s, target.defaults()))));
        }
        return new Inputs(state.cluster().edgeNode(), git.read(RepoPaths.backupAdmin()).orElse(null),
                List.copyOf(services));
    }

    /** Pravila čuvanja servisa (app.yml {@code backup.keep}); polje koje nije veće od 0 uzima se iz cilja. */
    static ServiceSpec.Keep keep(ServiceSpec spec, ServiceSpec.Keep defaults) {
        ServiceSpec.Keep k = spec.backup() == null ? null : spec.backup().keep();
        if (k == null) {
            return defaults;
        }
        return new ServiceSpec.Keep(k.local(), k.daily() > 0 ? k.daily() : defaults.daily(),
                k.weekly() > 0 ? k.weekly() : defaults.weekly(), k.monthly() > 0 ? k.monthly() : defaults.monthly());
    }

    // ---- na edge nodeu ----

    private void runOnEdge(Kind kind, Job job, Inputs in, Map<String, Boolean> result) {
        List<String> adminValues;
        byte[] envFile;
        String name = tempNames.get();
        try {
            if (name == null || !TMP_NAME.matcher(name).matches()) {
                throw new IllegalStateException("Neispravno ime privremenog direktorija: " + name);
            }
            if (in.edgeNode() == null || in.edgeNode().isBlank()) {
                throw new IllegalStateException("edge node nije postavljen u cluster.yml");
            }
            EnvFile admin = EnvFile.parse(crypto.decrypt(in.adminCreds(), identity.get()));
            adminValues = admin.entries().stream().map(EnvEntry::value).toList();
            envFile = dockerEnvFile(admin);
        } catch (RuntimeException e) {
            failRemaining(kind, job, in, result, message(e));
            return;
        }
        try (NodeExecutor ex = executors.forNode(in.edgeNode())) {
            try {
                String dir = tempDir(ex, name);
                ex.write(dir + "/env", envFile, "600");
                for (Svc svc : in.services()) {
                    runService(kind, job, ex, dir, svc, adminValues, result);
                }
            } catch (RuntimeException e) {
                failRemaining(kind, job, in, result, redact(message(e), adminValues));
            } finally {
                // ime je poznato unaprijed, pa se briše i kad stvaranje nije uspjelo ili je izlaz bio neočekivan
                removeTempDir(ex, name);
            }
        } catch (RuntimeException e) {
            failRemaining(kind, job, in, result, redact(message(e), adminValues));
        }
    }

    private void runService(Kind kind, Job job, NodeExecutor ex, String dir, Svc svc, List<String> adminValues,
            Map<String, Boolean> result) {
        var step = job == null ? null : job.step("restic " + kind.id() + " " + svc.name());
        List<String> secrets = new ArrayList<>(adminValues);
        String output;
        boolean ok;
        try {
            byte[] password = crypto.decrypt(svc.passwordCipher(), identity.get());
            secrets.add(new String(password, StandardCharsets.UTF_8).strip());
            ex.write(dir + "/pass", password, "600");
            ExecResult r = ex.exec(command(kind, dir, svc), TIMEOUT);
            output = (r.stdout().strip() + "\n" + r.stderr().strip()).strip();
            if (!r.ok() && repositoryMissing(r.exitCode(), output) && !hasOffsiteSnapshot(svc.name())) {
                // stara greška iste vrste ne smije ostati kao upozorenje
                deleteRows(svc.name(), kind);
                if (step != null) {
                    step.ok("repozitorij još ne postoji (nema offsite snimke), preskačem");
                }
                return;
            }
            ok = r.ok();
            if (!ok && output.isEmpty()) {
                output = "restic je izašao s kodom " + r.exitCode();
            }
        } catch (RuntimeException e) {
            ok = false;
            output = message(e);
        }
        output = truncate(redact(output, secrets));
        record(svc.name(), kind, ok, output);
        result.put(svc.name(), ok);
        if (job != null && !output.isEmpty()) {
            job.log(output);
        }
        if (step != null) {
            if (ok) {
                step.ok("u redu");
            } else {
                step.fail(summary(output));
            }
        }
        if (!ok) {
            LOG.warnf("restic %s za %s nije uspio: %s", kind.id(), svc.name(), summary(output));
        }
    }

    /** Naredba bez ijedne tajne: vjerodajnice iz {@code --env-file}, lozinka iz montirane datoteke. */
    static String command(Kind kind, String dir, Svc svc) {
        String restic = switch (kind) {
            case CHECK -> "check --read-data-subset=5%";
            // snimke servisa imaju različite putanje (/backups/<svc>/<ts>), pa se grupiraju po oznaci servisa
            case PRUNE -> "forget --group-by tags --keep-daily " + svc.keep().daily() + " --keep-weekly "
                    + svc.keep().weekly() + " --keep-monthly " + svc.keep().monthly() + " --prune";
        };
        return "docker run --rm --pull never --env-file " + quote(dir + "/env") + " -v " + quote(dir + "/pass:/p:ro")
                + " -e RESTIC_PASSWORD_FILE=/p " + SpaasImages.NODE + " restic -r " + quote(svc.repo())
                + " --retry-lock " + RETRY_LOCK + " " + restic;
    }

    /**
     * Privatni direktorij (0700) zadanog imena na edge nodeu, po mogućnosti u RAM-u ({@code /dev/shm}). Ime je
     * nasumično s kontrolera, pa {@code mkdir} (bez {@code -p}) ne može preuzeti postojeći direktorij.
     */
    private static String tempDir(NodeExecutor ex, String name) {
        ExecResult r = ex.exec("umask 077 && for b in " + String.join(" ", TMP_PARENTS) + "; do"
                + " if mkdir -m 700 \"$b\"/" + name + " 2>/dev/null; then echo \"$b\"/" + name + "; exit 0; fi;"
                + " done; exit 1", SHORT_TIMEOUT);
        String dir = r.stdout().strip();
        if (!r.ok() || TMP_PARENTS.stream().noneMatch(p -> dir.equals(p + "/" + name))) {
            throw new IllegalStateException("Privremeni direktorij na edge nodeu nije napravljen"
                    + (r.stderr().isBlank() ? "" : ": " + r.stderr().strip()));
        }
        return dir;
    }

    private static void removeTempDir(NodeExecutor ex, String name) {
        String paths = String.join(" ", TMP_PARENTS.stream().map(p -> quote(p + "/" + name)).toList());
        try {
            ExecResult r = ex.exec("rm -rf -- " + paths, SHORT_TIMEOUT);
            if (!r.ok()) {
                LOG.errorf("Brisanje privremenog direktorija %s na edge nodeu nije uspjelo: %s", name,
                        r.stderr().strip());
            }
        } catch (RuntimeException e) {
            LOG.errorf("Brisanje privremenog direktorija %s na edge nodeu nije uspjelo: %s", name, e.getMessage());
        }
    }

    /** {@code docker run --env-file} uzima vrijednost doslovno (bez navodnika), pa se ne koristi EnvFile.serialize. */
    static byte[] dockerEnvFile(EnvFile env) {
        StringBuilder sb = new StringBuilder();
        for (EnvEntry e : env.entries()) {
            sb.append(e.key()).append('=').append(e.value()).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Servisi bez rezultata (nisu stigli na red) dobivaju istu grešku. */
    private void failRemaining(Kind kind, Job job, Inputs in, Map<String, Boolean> result, String error) {
        String output = truncate(error);
        LOG.warnf("restic %s nije uspio: %s", kind.id(), summary(output));
        for (Svc svc : in.services()) {
            if (result.containsKey(svc.name())) {
                continue;
            }
            record(svc.name(), kind, false, output);
            result.put(svc.name(), false);
            if (job != null) {
                job.step("restic " + kind.id() + " " + svc.name()).fail(summary(output));
            }
        }
    }

    // ---- upozorenja i tablica ----

    /** Upozorenja servisa: zadnja provjera ili zadnji prune nisu uspjeli. */
    public List<String> attention(String svc) {
        return attention(ds, svc);
    }

    /** Isto kao {@link #attention(String)}, za {@link BackupStatusService} (ista baza). Ne baca. */
    static List<String> attention(DataSource ds, String svc) {
        List<String> out = new ArrayList<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT ok, output FROM restic_maintenance"
                        + " WHERE service = ? AND kind = ? ORDER BY ts DESC LIMIT 1")) {
            for (Kind kind : Kind.values()) {
                ps.setString(1, svc);
                ps.setString(2, kind.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        String s = summary(rs.getString(2));
                        out.add("restic " + kind.id() + " nije uspio" + (s.isEmpty() ? "" : ": " + s));
                    }
                }
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje održavanja restic repozitorija nije uspjelo", e);
        }
        return out;
    }

    /** Repozitorij ne postoji (a nije greška pristupa ili vjerodajnica, koje se uvijek bilježe kao neuspjeh). */
    static boolean repositoryMissing(int exitCode, String output) {
        if (ACCESS_ERROR.matcher(output).find()) {
            return false;
        }
        return exitCode == EXIT_NO_REPOSITORY
                || (output.contains(NO_REPOSITORY_HINT) && NOT_EXIST.matcher(output).find());
    }

    private void deleteRows(String svc, Kind kind) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM restic_maintenance WHERE service = ?"
                        + " AND kind = ?")) {
            ps.setString(1, svc);
            ps.setString(2, kind.id());
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("Brisanje održavanja restic repozitorija nije uspjelo", e);
        }
    }

    /**
     * Je li ikad viđena offsite snimka servisa ({@code backup_snapshot}): tada nepostojeći repozitorij nije
     * „još nema backupa“ nego greška (npr. pogrešan cilj ili obrisan bucket).
     */
    private boolean hasOffsiteSnapshot(String svc) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT 1 FROM backup_snapshot WHERE service = ?"
                        + " AND location <> 'local' LIMIT 1")) {
            ps.setString(1, svc);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            LOG.warn("Čitanje snimki backupa nije uspjelo", e);
            return true;
        }
    }

    private void record(String svc, Kind kind, boolean ok, String output) {
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("INSERT OR REPLACE INTO restic_maintenance(service, kind,"
                        + " ts, ok, output) VALUES (?,?,?,?,?)")) {
            ps.setString(1, svc);
            ps.setString(2, kind.id());
            ps.setString(3, now.get().truncatedTo(ChronoUnit.SECONDS).toString());
            ps.setInt(4, ok ? 1 : 0);
            ps.setString(5, output);
            ps.executeUpdate();
        } catch (SQLException e) {
            LOG.warn("Zapis održavanja restic repozitorija nije uspio", e);
        }
    }

    // ---- izlaz ----

    /** Svaka vrijednost tajne (barem 4 znaka) zamijenjena s {@code ***}. */
    static String redact(String text, List<String> secrets) {
        String out = text == null ? "" : text;
        for (String s : secrets) {
            if (s != null && s.length() >= 4) {
                out = out.replace(s, "***");
            }
        }
        return out;
    }

    /** Zadnjih {@value #MAX_OUTPUT} znakova (greške su na kraju). */
    static String truncate(String s) {
        return s.length() <= MAX_OUTPUT ? s : "…" + s.substring(s.length() - MAX_OUTPUT);
    }

    /** Za upozorenje: prvi redak s {@code Fatal:} ili zadnji neprazan redak, skraćen. */
    static String summary(String output) {
        if (output == null || output.isBlank()) {
            return "";
        }
        List<String> lines = Arrays.stream(output.split("\n")).map(String::strip).filter(l -> !l.isEmpty()).toList();
        String line = lines.stream().filter(l -> l.startsWith("Fatal:")).findFirst()
                .orElse(lines.get(lines.size() - 1));
        return line.length() <= MAX_ATTENTION ? line : line.substring(0, MAX_ATTENTION) + "…";
    }

    static String randomTempName() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return "spaas-restic." + java.util.HexFormat.of().formatHex(b);
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }
}
