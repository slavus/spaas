package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.JsonNode;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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
 * --read-data-subset=5%}, mjesečno {@code restic forget ... --prune} po pravilima čuvanja. Završna snimka (oznake
 * {@code spaas-final} i {@code keep-until-<datum>}, {@link BackupScript#KEEP_UNTIL_FILE}) ostaje do tog datuma, a
 * zatim joj se skida {@code spaas-final}. Repozitorij obrisanog servisa ({@link DeletedServices}) održava se do isteka
 * čuvanja; nakon toga čeka trajno brisanje ({@link DeletedServicePurge}, {@link #forgetAll}).
 *
 * <p>Izvodi se s kontrolera na edge nodeu ({@code cluster.yml: edgeNode}) u jednokratnom kontejneru
 * {@link SpaasImages#NODE}. Administratorske vjerodajnice ({@code secrets/backup-admin.age}) i lozinka repozitorija
 * idu samo u privremene datoteke (0600) u privatnom direktoriju ({@code mktemp -d} pod {@code umask 077}, po
 * mogućnosti u RAM-u {@code /dev/shm}) koji se briše u {@code finally}; nikad u naredbu, tablicu ni log. Rezultati
 * su u {@code restic_maintenance}, a zadnji neuspjeh po vrsti je upozorenje servisa.
 *
 * <p>SFTP cilj nema razdvojena prava admina i noda: održavanje ide SSH ključem backupa edge noda
 * ({@link SftpTarget}), bez administratorskih vjerodajnica. Zato SFTP ne štiti od ransomwarea (provaljeni node može
 * brisati); za to treba rest-server {@code --append-only} ili S3 s object lockom (upozorenje u GUI-ju).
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

    private static final Logger LOG = Logger.getLogger(ResticMaintenance.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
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
    private final DeletedServices deleted;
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
        this.deleted = new DeletedServices(ds);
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
            if (in.adminCreds() == null && !in.sftp()) {
                failRemaining(kind, job, in, result, NO_ADMIN);
                return result;
            }
            runOnEdge(kind, job, in, result);
            return result;
        } finally {
            runLock.unlock();
        }
    }

    /**
     * Trajno brisanje ({@link DeletedServicePurge}): sve snimke iz repozitorija {@code repo} obrisanog servisa
     * ({@code restic snapshots}, pa {@code forget --prune <id>...}, radi i sa starijim resticom bez
     * {@code --unsafe-allow-remove-all}). Isti način kao održavanje: na edge nodeu, administratorske vjerodajnice i
     * lozinka samo u privremenim datotekama. Nepostojeći repozitorij nije greška.
     *
     * @param job posao za log ili null
     * @return broj obrisanih snimki
     * @throws IllegalStateException ako brisanje ne uspije (poruka bez tajni)
     */
    public int forgetAll(String svc, String repo, Job job) {
        runLock.lock();
        try {
            Inputs in = RepoLock.run(() -> {
                ClusterState state = ClusterState.load(git);
                byte[] cipher = git.read(RepoPaths.resticPassword(svc)).orElseThrow(() -> new IllegalStateException(
                        "Nema restic lozinke servisa " + svc + " (" + RepoPaths.resticPassword(svc) + ")"));
                return new Inputs(state.cluster().edgeNode(), git.read(RepoPaths.backupAdmin()).orElse(null),
                        SftpTarget.isSftp(repo), List.of(new Svc(svc, repo, cipher, null)));
            });
            if (in.adminCreds() == null && !in.sftp()) {
                throw new IllegalStateException(NO_ADMIN);
            }
            if (in.edgeNode() == null || in.edgeNode().isBlank()) {
                throw new IllegalStateException("edge node nije postavljen u cluster.yml");
            }
            Svc s = in.services().get(0);
            String name = tempNames.get();
            NodeTempDir.validate(name);
            EnvFile admin = in.adminCreds() == null ? new EnvFile(List.of())
                    : EnvFile.parse(crypto.decrypt(in.adminCreds(), identity.get()));
            List<String> secrets = new ArrayList<>(admin.entries().stream().map(EnvEntry::value).toList());
            byte[] password = crypto.decrypt(s.passwordCipher(), identity.get());
            secrets.add(new String(password, StandardCharsets.UTF_8).strip());
            try (NodeExecutor ex = executors.forNode(in.edgeNode())) {
                try {
                    String dir = NodeTempDir.create(ex, name, "edge nodeu");
                    ex.write(dir + "/env", dockerEnvFile(admin), "600");
                    ex.write(dir + "/pass", password, "600");
                    ExecResult l = ex.exec(resticRun(dir, s, "snapshots --json"), TIMEOUT);
                    if (!l.ok()) {
                        if (repositoryMissing(l.exitCode(), output(l))) {
                            return 0;
                        }
                        throw new IllegalStateException("restic snapshots: " + summary(redact(output(l), secrets)));
                    }
                    List<String> ids = new ArrayList<>();
                    for (JsonNode n : JSON.readTree(l.stdout().isBlank() ? "[]" : l.stdout())) {
                        String id = n.path("id").asText("");
                        if (!id.matches("[0-9a-f]{6,64}")) {
                            throw new IllegalStateException("restic snapshots: neočekivan id snimke");
                        }
                        ids.add(id);
                    }
                    if (ids.isEmpty()) {
                        return 0;
                    }
                    ExecResult f = ex.exec(resticRun(dir, s, "forget --prune " + String.join(" ", ids)), TIMEOUT);
                    String out = truncate(redact(output(f), secrets));
                    if (job != null) {
                        job.log(out);
                    }
                    if (!f.ok()) {
                        throw new IllegalStateException("restic forget: " + summary(out));
                    }
                    return ids.size();
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("restic snapshots: izlaz nije JSON", e);
                } finally {
                    NodeTempDir.remove(ex, name, "edge nodeu");
                }
            }
        } finally {
            runLock.unlock();
        }
    }

    // ---- ulazi iz gita ----

    record Svc(String name, String repo, byte[] passwordCipher, ServiceSpec.Keep keep) {}

    /** {@code sftp}: cilj nema administratorske vjerodajnice (vrijedi ključ edge noda). */
    private record Inputs(String edgeNode, byte[] adminCreds, boolean sftp, List<Svc> services) {}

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
        // obrisani servisi: repozitorij (iz vremena brisanja) se održava dok se završna snimka čuva
        LocalDate today = LocalDate.ofInstant(now.get(), ZoneOffset.UTC);
        for (DeletedServices.Entry d : deleted.list(state.services().keySet())) {
            if (d.repository() != null && !d.expired(today)) {
                git.read(RepoPaths.resticPassword(d.service())).ifPresent(cipher -> services.add(
                        new Svc(d.service(), d.repository(), cipher, target.defaults())));
            }
        }
        return new Inputs(state.cluster().edgeNode(), git.read(RepoPaths.backupAdmin()).orElse(null),
                SftpTarget.isSftp(target.url()), List.copyOf(services));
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
            NodeTempDir.validate(name);
            if (in.edgeNode() == null || in.edgeNode().isBlank()) {
                throw new IllegalStateException("edge node nije postavljen u cluster.yml");
            }
            // SFTP nema razdvojena prava: bez vjerodajnica, restic koristi ključ edge noda
            EnvFile admin = in.adminCreds() == null ? new EnvFile(List.of())
                    : EnvFile.parse(crypto.decrypt(in.adminCreds(), identity.get()));
            adminValues = admin.entries().stream().map(EnvEntry::value).toList();
            envFile = dockerEnvFile(admin);
        } catch (RuntimeException e) {
            failRemaining(kind, job, in, result, message(e));
            return;
        }
        try (NodeExecutor ex = executors.forNode(in.edgeNode())) {
            try {
                String dir = NodeTempDir.create(ex, name, "edge nodeu");
                ex.write(dir + "/env", envFile, "600");
                for (Svc svc : in.services()) {
                    runService(kind, job, ex, dir, svc, adminValues, result);
                }
            } catch (RuntimeException e) {
                failRemaining(kind, job, in, result, redact(message(e), adminValues));
            } finally {
                // ime je poznato unaprijed, pa se briše i kad stvaranje nije uspjelo ili je izlaz bio neočekivan
                NodeTempDir.remove(ex, name, "edge nodeu");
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
            Outcome pre = kind == Kind.PRUNE ? expireFinal(ex, dir, svc) : new Outcome(true, "");
            ExecResult r = ex.exec(command(kind, dir, svc), TIMEOUT);
            output = (pre.output() + "\n" + r.stdout().strip() + "\n" + r.stderr().strip()).strip();
            if (!r.ok() && repositoryMissing(r.exitCode(), output) && !hasOffsiteSnapshot(svc.name())) {
                // stara greška iste vrste ne smije ostati kao upozorenje
                deleteRows(svc.name(), kind);
                if (step != null) {
                    step.ok("repozitorij još ne postoji (nema offsite snimke), preskačem");
                }
                return;
            }
            ok = r.ok() && pre.ok();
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

    /**
     * Naredba bez ijedne tajne: vjerodajnice iz {@code --env-file}, lozinka iz montirane datoteke; za SFTP ključ
     * edge noda i known_hosts montirani samo za čitanje i isti {@code sftp.command} kao na nodeovima.
     */
    static String command(Kind kind, String dir, Svc svc) {
        String restic = switch (kind) {
            case CHECK -> "check --read-data-subset=5%";
            // repozitorij je po servisu, a snimke imaju različite putanje (/backups/<svc>/<ts>) i završna snimka
            // dodatne oznake: jedna grupa (--group-by ''), da završna snimka nakon isteka ide pod ista pravila;
            // dok ima oznaku spaas-final (skida je expireFinal kad prođe njezin datum), forget je čuva
            case PRUNE -> "forget --group-by '' --keep-daily " + svc.keep().daily() + " --keep-weekly "
                    + svc.keep().weekly() + " --keep-monthly " + svc.keep().monthly() + " --keep-tag "
                    + BackupScript.FINAL_TAG + " --prune";
        };
        return resticRun(dir, svc, restic);
    }

    /** {@code restic -r <repo> <args>} u jednokratnom kontejneru, bez ijedne tajne u naredbi. */
    static String resticRun(String dir, Svc svc, String args) {
        return "docker run --rm --pull never --env-file " + quote(dir + "/env") + " -v " + quote(dir + "/pass:/p:ro")
                + " -e RESTIC_PASSWORD_FILE=/p" + RestoreSteps.sshMount(svc.repo()) + " " + SpaasImages.NODE
                + " restic" + SftpTarget.resticOption(svc.repo()) + " -r " + quote(svc.repo())
                + " --retry-lock " + RETRY_LOCK + " " + args;
    }

    /** Ishod pomoćnog koraka održavanja. */
    private record Outcome(boolean ok, String output) {}

    /**
     * Prije forgeta: sa završnih snimki ({@value BackupScript#FINAL_TAG}) čiji je {@code keep-until-<datum>} prošao
     * (UTC) skida se {@value BackupScript#FINAL_TAG}, pa ih forget dalje tretira kao obične snimke. Lokalna oznaka
     * {@link BackupScript#KEEP_UNTIL_FILE} u snimci ostaje (retencija na nodeu sama gleda datum).
     */
    private Outcome expireFinal(NodeExecutor ex, String dir, Svc svc) {
        ExecResult l = ex.exec(resticRun(dir, svc, "snapshots --tag " + BackupScript.FINAL_TAG + " --json"), TIMEOUT);
        if (!l.ok()) {
            return new Outcome(false, output(l));
        }
        LocalDate today = LocalDate.ofInstant(now.get(), ZoneOffset.UTC);
        java.util.Set<String> expired = new java.util.TreeSet<>();
        try {
            for (JsonNode s : JSON.readTree(l.stdout().isBlank() ? "[]" : l.stdout())) {
                for (JsonNode t : s.path("tags")) {
                    String d = keepUntilDate(t.asText());
                    if (d != null && LocalDate.parse(d, DateTimeFormatter.BASIC_ISO_DATE).isBefore(today)) {
                        expired.add(d);
                    }
                }
            }
        } catch (java.io.IOException e) {
            return new Outcome(false, "Popis završnih snimki nije čitljiv: " + e.getMessage());
        }
        StringBuilder log = new StringBuilder();
        for (String d : expired) {
            ExecResult t = ex.exec(resticRun(dir, svc, "tag --tag " + BackupScript.FINAL_TAG + ","
                    + BackupScript.KEEP_TAG_PREFIX + d + " --remove " + BackupScript.FINAL_TAG), TIMEOUT);
            if (!t.ok()) {
                return new Outcome(false, (log + output(t)).strip());
            }
            log.append("Završna snimka (čuvana do ").append(d).append(") ide pod uobičajena pravila\n");
        }
        return new Outcome(true, log.toString().strip());
    }

    /** {@code YYYYMMDD} iz oznake {@code keep-until-<datum>} (ispravan datum) ili null. */
    private static String keepUntilDate(String tag) {
        if (!tag.startsWith(BackupScript.KEEP_TAG_PREFIX)) {
            return null;
        }
        String d = tag.substring(BackupScript.KEEP_TAG_PREFIX.length());
        try {
            LocalDate.parse(d, DateTimeFormatter.BASIC_ISO_DATE);
            return d.matches("\\d{8}") ? d : null;
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    private static String output(ExecResult r) {
        String out = (r.stdout().strip() + "\n" + r.stderr().strip()).strip();
        return out.isEmpty() ? "restic je izašao s kodom " + r.exitCode() : out;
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
        return NodeTempDir.randomName("restic");
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }
}
