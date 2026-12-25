package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.JsonNode;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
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
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.jboss.logging.Logger;

/**
 * Održavanje restic repozitorija svakog usklađenog servisa s restic lozinkom: tjedno {@code restic check
 * --read-data-subset=5%}, mjesečno {@code restic forget ... --prune} po pravilima čuvanja. Završna snimka (oznake
 * {@code spaas-final} i {@code keep-until-<datum>}, {@link BackupScript#KEEP_UNTIL_FILE}) ostaje do tog datuma, a
 * zatim joj se skida {@code spaas-final}. Repozitorij obrisanog servisa ({@link DeletedServices}) održava se do isteka
 * čuvanja; nakon toga čeka trajno brisanje ({@link DeletedServicePurge}, {@link #forgetAll}).
 *
 * <p>S3 i rest cilj: restic se izvodi u procesu kontrolera ({@link ResticProcess}, binary iz imagea kontrolera).
 * Administratorske vjerodajnice ({@code secrets/backup-admin.age}, samo ključevi cilja: {@link #adminEnv}), lozinka i
 * adresa repozitorija idu samo u okolinu podprocesa ({@code RESTIC_REPOSITORY}, {@code RESTIC_PASSWORD}); nikad na
 * node (ni na edge), u argv, datoteku, tablicu ni log. Kontroler je na edgeu i do cilja dolazi kao edge (cilj u
 * klasteru preko wg rute hosta); kad cilj nije dostupan, poruka to kaže, bez povratka na izvođenje na nodeu.
 *
 * <p>SFTP cilj nema razdvojena prava admina i noda: održavanje ostaje na edge nodeu ({@code cluster.yml: edgeNode}) u
 * jednokratnom kontejneru ({@link BackupInstaller#nodeImageRef()}) sa SSH ključem backupa edge noda ({@link SftpTarget}), bez
 * administratorskih vjerodajnica. Lozinka repozitorija tamo ide samo u privremenu datoteku (0600) u privatnom
 * direktoriju ({@link NodeTempDir}) koji se briše u {@code finally}. SFTP zato ne štiti od ransomwarea (provaljeni
 * node može brisati); za to treba rest-server {@code --append-only} ili S3 s object lockom (upozorenje u GUI-ju).
 *
 * <p>Rezultati su u {@code restic_maintenance}, a zadnji neuspjeh po vrsti je upozorenje servisa. Istodobni backup
 * noda u isti repozitorij: restic lock, uz čekanje {@code --retry-lock} {@value #RETRY_LOCK}.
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
    private static final tools.jackson.databind.ObjectMapper JSON =
            net.slavus.spaas.Mappers.json();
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
    /** Cilj nije dostupan s kontrolera (DNS, ruta, vatrozid, cilj ne radi). */
    private static final Pattern UNREACHABLE = Pattern.compile("(?i)dial tcp|connection refused|no such host"
            + "|i/o timeout|network is unreachable|no route to host|TLS handshake timeout");
    static final String UNREACHABLE_HINT = "Fatal: cilj backupa nije dostupan s kontrolera (restic se za S3 i rest"
            + " izvodi u kontroleru na gatewayu; cilj u klasteru mora biti dostupan preko wg rute hosta)";
    /**
     * Ključevi administratorskih vjerodajnica koji idu u okolinu restica: točno vjerodajnice i regija S3 te
     * rest-servera. Ostalo (npr. {@code RESTIC_PASSWORD_COMMAND}, {@code LD_PRELOAD}, {@code AWS_*_FILE},
     * {@code AWS_CONTAINER_CREDENTIALS_*} s adresom za SSRF) bi u kontroleru pokretalo naredbe, čitalo datoteke ili
     * slalo zahtjeve, pa se ne prosljeđuje.
     */
    static final java.util.Set<String> ADMIN_KEYS = java.util.Set.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY",
            "AWS_SESSION_TOKEN", "AWS_DEFAULT_REGION", "AWS_REGION", "RESTIC_REST_USERNAME", "RESTIC_REST_PASSWORD");
    /** Ime repozitorija kontrolera u rezultatu i tablici održavanja ({@link ControllerBackupService}). */
    static final String CONTROLLER = "_controller";
    static final String UNSUPPORTED = "nepodržan tip repozitorija (održavaju se samo s3:, rest: i sftp:)";

    private final GitStore git;
    private final NodeExecutors executors;
    private final DataSource ds;
    private final JobService jobs;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final Supplier<Instant> now;
    private final ResticProcess process;
    private final DeletedServices deleted;
    private final ReentrantLock runLock = new ReentrantLock();
    /** Ime privremenog direktorija na edge nodeu (samo SFTP); nasumično, testovi ga fiksiraju. */
    Supplier<String> tempNames = ResticMaintenance::randomTempName;

    @Inject
    public ResticMaintenance(GitStore git, NodeExecutors executors, DataSource ds, JobService jobs,
            AgeIdentity identity, ResticProcess process) {
        this(git, executors, ds, jobs, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current,
                Instant::now, process);
    }

    public ResticMaintenance(GitStore git, NodeExecutors executors, DataSource ds, JobService jobs, AgeCrypto crypto,
            Supplier<String> identity, Supplier<Instant> now, ResticProcess process) {
        this.git = git;
        this.executors = executors;
        this.ds = ds;
        this.jobs = jobs;
        this.crypto = crypto;
        this.identity = identity;
        this.now = now;
        this.process = process;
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
            // po repozitoriju, ne po trenutnom cilju: obrisani servis zadržava repozitorij sa starog cilja
            List<Svc> onController = new ArrayList<>();
            List<Svc> onEdge = new ArrayList<>();
            List<Svc> unsupported = new ArrayList<>();
            for (Svc svc : in.services()) {
                (SftpTarget.isSftp(svc.repo()) ? onEdge : onController(svc.repo()) ? onController : unsupported)
                        .add(svc);
            }
            if (!unsupported.isEmpty()) {
                failRemaining(kind, job, unsupported, result, UNSUPPORTED);
            }
            if (!onController.isEmpty()) {
                if (in.adminCreds() == null) {
                    failRemaining(kind, job, onController, result, NO_ADMIN);
                } else {
                    runOnController(kind, job, in.adminCreds(), onController, result);
                }
            }
            if (!onEdge.isEmpty()) {
                runOnEdge(kind, job, in.edgeNode(), onEdge, result);
            }
            return result;
        } finally {
            runLock.unlock();
        }
    }

    /**
     * Trajno brisanje ({@link DeletedServicePurge}): sve snimke iz repozitorija {@code repo} obrisanog servisa
     * ({@code restic snapshots}, pa {@code forget --prune <id>...}, radi i sa starijim resticom bez
     * {@code --unsafe-allow-remove-all}). Isti način kao održavanje: S3 i rest u procesu kontrolera (tajne samo u
     * okolini), SFTP na edge nodeu bez administratorskih vjerodajnica. Nepostojeći repozitorij nije greška.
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
                        List.of(new Svc(svc, repo, cipher, null)));
            });
            boolean sftp = SftpTarget.isSftp(repo);
            if (!sftp && !onController(repo)) {
                throw new IllegalStateException(UNSUPPORTED);
            }
            if (in.adminCreds() == null && !sftp) {
                throw new IllegalStateException(NO_ADMIN);
            }
            Svc s = in.services().get(0);
            byte[] password = crypto.decrypt(s.passwordCipher(), identity.get());
            if (!sftp) {
                EnvFile admin = EnvFile.parse(crypto.decrypt(in.adminCreds(), identity.get()));
                List<String> secrets = new ArrayList<>(values(admin));
                secrets.add(passwordText(password));
                try {
                    return forgetAll(controllerRestic(adminEnv(admin, job), s, password), job, secrets);
                } catch (RuntimeException e) {
                    // bez uzroka: njegova poruka ili trag mogu nositi tajnu
                    throw new IllegalStateException(redact(message(e), secrets));
                }
            }
            if (in.edgeNode() == null || in.edgeNode().isBlank()) {
                throw new IllegalStateException("gateway nije postavljen u cluster.yml");
            }
            String name = tempNames.get();
            NodeTempDir.validate(name);
            try (NodeExecutor ex = executors.forNode(in.edgeNode())) {
                try {
                    String dir = NodeTempDir.create(ex, name, "gatewayu");
                    return forgetAll(edgeRestic(ex, dir, s, password), job, List.of(passwordText(password)));
                } catch (RuntimeException e) {
                    throw new IllegalStateException(redact(message(e), List.of(passwordText(password))));
                } finally {
                    NodeTempDir.remove(ex, name, "gatewayu");
                }
            }
        } finally {
            runLock.unlock();
        }
    }

    private int forgetAll(Restic restic, Job job, List<String> secrets) {
        ExecResult l = restic.run(List.of("snapshots", "--json"));
        if (!l.ok()) {
            if (repositoryMissing(l.exitCode(), output(l))) {
                return 0;
            }
            throw new IllegalStateException("restic snapshots: " + summary(redact(output(restic, l), secrets)));
        }
        List<String> ids = new ArrayList<>();
        try {
            for (JsonNode n : JSON.readTree(l.stdout().isBlank() ? "[]" : l.stdout())) {
                String id = n.path("id").asText("");
                if (!id.matches("[0-9a-f]{6,64}")) {
                    throw new IllegalStateException("restic snapshots: neočekivan id snimke");
                }
                ids.add(id);
            }
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException("restic snapshots: izlaz nije JSON", e);
        }
        if (ids.isEmpty()) {
            return 0;
        }
        unlockStale(restic);
        List<String> args = new ArrayList<>(List.of("forget", "--prune"));
        args.addAll(ids);
        ExecResult f = restic.run(args);
        String out = truncate(redact(output(restic, f), secrets));
        if (job != null) {
            job.log(out);
        }
        if (!f.ok()) {
            throw new IllegalStateException("restic forget: " + summary(out));
        }
        return ids.size();
    }

    // ---- ulazi iz gita ----

    record Svc(String name, String repo, byte[] passwordCipher, ServiceSpec.Keep keep) {}

    private record Inputs(String edgeNode, byte[] adminCreds, List<Svc> services) {}

    /** Repozitorij koji se održava u procesu kontrolera ({@link ResticProcess#checkRepository}). */
    static boolean onController(String repo) {
        return repo != null && (repo.startsWith("s3:") || repo.startsWith("rest:"));
    }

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
        // repozitorij kontrolera (spaas.db i keys/): samo s3/rest, kao i backup kontrolera
        if (onController(target.url().strip())) {
            git.read(RepoPaths.controllerResticPassword()).ifPresent(cipher -> services.add(new Svc(CONTROLLER,
                    ControllerBackupService.repository(target.url()), cipher, new ServiceSpec.Keep(1,
                            ControllerBackupService.KEEP_DAILY, ControllerBackupService.KEEP_WEEKLY,
                            ControllerBackupService.KEEP_MONTHLY))));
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

    // ---- izvođenje restica ----

    /** Poziv restica nad jednim repozitorijem; {@code args} bez repozitorija i bez ijedne tajne. */
    @FunctionalInterface
    private interface Restic {
        ExecResult run(List<String> args);
    }

    /** restic u procesu kontrolera (S3, rest): repozitorij, lozinka i vjerodajnice samo u okolini podprocesa. */
    private record ControllerRestic(ResticProcess process, Map<String, String> env) implements Restic {
        @Override
        public ExecResult run(List<String> args) {
            // --cleanup-cache: stari direktoriji cachea (npr. repozitorij koji više ne postoji) se brišu
            List<String> all = new ArrayList<>(List.of("--cleanup-cache", "--retry-lock", RETRY_LOCK));
            all.addAll(args);
            return process.run(all, env, TIMEOUT);
        }
    }

    private Restic controllerRestic(Map<String, String> admin, Svc svc, byte[] password) {
        Map<String, String> env = new java.util.LinkedHashMap<>(admin);
        env.put("RESTIC_REPOSITORY", svc.repo());
        // restic iz datoteke lozinke skida bjeline s krajeva (strings.TrimSpace), iz okoline ne
        env.put("RESTIC_PASSWORD", passwordText(password));
        return new ControllerRestic(process, Map.copyOf(env));
    }

    /** restic na edge nodeu (SFTP): lozinka u datoteci 0600 u privremenom direktoriju, bez vjerodajnica. */
    private static Restic edgeRestic(NodeExecutor ex, String dir, Svc svc, byte[] password) {
        ex.write(dir + "/pass", password, "600");
        return args -> ex.exec(resticRun(dir, svc, args), TIMEOUT);
    }

    /**
     * Administratorske vjerodajnice za okolinu restica: samo ključevi cilja ({@link #ADMIN_KEYS}); imena ostalih
     * (nikad vrijednosti) idu u log posla i log kontrolera.
     */
    static Map<String, String> adminEnv(EnvFile admin, Job job) {
        Map<String, String> env = new java.util.LinkedHashMap<>();
        List<String> ignored = new ArrayList<>();
        for (EnvEntry e : admin.entries()) {
            if (ADMIN_KEYS.contains(e.key())) {
                env.put(e.key(), e.value());
            } else {
                ignored.add(e.key());
            }
        }
        if (!ignored.isEmpty()) {
            String msg = "Ključevi administratorskih vjerodajnica koji ne idu u restic (nisu vjerodajnice cilja): "
                    + String.join(", ", ignored);
            LOG.warn(msg);
            if (job != null) {
                job.log(msg);
            }
        }
        return env;
    }

    private static List<String> values(EnvFile env) {
        return env.entries().stream().map(EnvEntry::value).toList();
    }

    private static String passwordText(byte[] password) {
        return new String(password, StandardCharsets.UTF_8).strip();
    }

    /** S3 i rest: svaki servis redom u procesu kontrolera; ništa ne ide na node. */
    private void runOnController(Kind kind, Job job, byte[] adminCreds, List<Svc> services,
            Map<String, Boolean> result) {
        Map<String, String> admin;
        List<String> adminValues;
        try {
            EnvFile env = EnvFile.parse(crypto.decrypt(adminCreds, identity.get()));
            adminValues = values(env);
            admin = adminEnv(env, job);
        } catch (RuntimeException e) {
            failRemaining(kind, job, services, result, message(e));
            return;
        }
        for (Svc svc : services) {
            runService(kind, job, svc, adminValues, result, password -> controllerRestic(admin, svc, password));
        }
    }

    /** SFTP: na edge nodeu, ključem backupa edge noda; administratorske vjerodajnice se ni ne čitaju. */
    private void runOnEdge(Kind kind, Job job, String edgeNode, List<Svc> services, Map<String, Boolean> result) {
        String name = tempNames.get();
        try {
            NodeTempDir.validate(name);
            if (edgeNode == null || edgeNode.isBlank()) {
                throw new IllegalStateException("gateway nije postavljen u cluster.yml");
            }
        } catch (RuntimeException e) {
            failRemaining(kind, job, services, result, message(e));
            return;
        }
        try (NodeExecutor ex = executors.forNode(edgeNode)) {
            try {
                String dir = NodeTempDir.create(ex, name, "gatewayu");
                for (Svc svc : services) {
                    runService(kind, job, svc, List.of(), result, password -> edgeRestic(ex, dir, svc, password));
                }
            } catch (RuntimeException e) {
                failRemaining(kind, job, services, result, message(e));
            } finally {
                // ime je poznato unaprijed, pa se briše i kad stvaranje nije uspjelo ili je izlaz bio neočekivan
                NodeTempDir.remove(ex, name, "gatewayu");
            }
        } catch (RuntimeException e) {
            failRemaining(kind, job, services, result, message(e));
        }
    }

    private void runService(Kind kind, Job job, Svc svc, List<String> adminValues, Map<String, Boolean> result,
            java.util.function.Function<byte[], Restic> open) {
        var step = job == null ? null : job.step("restic " + kind.id() + " " + svc.name());
        List<String> secrets = new ArrayList<>(adminValues);
        String output;
        boolean ok;
        try {
            byte[] password = crypto.decrypt(svc.passwordCipher(), identity.get());
            secrets.add(passwordText(password));
            Restic restic = open.apply(password);
            if (kind == Kind.PRUNE) {
                unlockStale(restic);
            }
            Outcome pre = kind == Kind.PRUNE ? expireFinal(restic, svc) : new Outcome(true, "");
            ExecResult r = restic.run(args(kind, svc));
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
            if (!ok) {
                output = unreachableHint(restic, output);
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

    /** Argumenti održavanja (bez repozitorija i tajni). */
    static List<String> args(Kind kind, Svc svc) {
        return switch (kind) {
            case CHECK -> List.of("check", "--read-data-subset=5%");
            // repozitorij je po servisu, a snimke imaju različite putanje (/backups/<svc>/<ts>) i završna snimka
            // dodatne oznake: jedna grupa (--group-by ''), da završna snimka nakon isteka ide pod ista pravila;
            // dok ima oznaku spaas-final (skida je expireFinal kad prođe njezin datum), forget je čuva
            case PRUNE -> List.of("forget", "--group-by", "", "--keep-daily", String.valueOf(svc.keep().daily()),
                    "--keep-weekly", String.valueOf(svc.keep().weekly()), "--keep-monthly",
                    String.valueOf(svc.keep().monthly()), "--keep-tag", BackupScript.FINAL_TAG, "--prune");
        };
    }

    /**
     * Naredba na edge nodeu (SFTP) bez ijedne tajne: lozinka iz montirane datoteke, ključ edge noda i known_hosts
     * montirani samo za čitanje i isti {@code sftp.command} kao na nodeovima.
     */
    static String command(Kind kind, String dir, Svc svc) {
        return resticRun(dir, svc, args(kind, svc));
    }

    /** {@code restic -r <repo> <args>} u jednokratnom kontejneru na nodeu, bez ijedne tajne u naredbi. */
    static String resticRun(String dir, Svc svc, List<String> args) {
        StringBuilder sb = new StringBuilder(BackupInstaller.nodeImageSelect())
                .append("docker run --rm --pull never -v ").append(quote(dir + "/pass:/p:ro"))
                .append(" -e RESTIC_PASSWORD_FILE=/p").append(RestoreSteps.sshMount(svc.repo())).append(' ')
                .append(BackupInstaller.nodeImageRef()).append(" restic").append(SftpTarget.resticOption(svc.repo()))
                .append(" -r ").append(quote(svc.repo())).append(" --retry-lock ").append(RETRY_LOCK);
        for (String a : args) {
            sb.append(' ').append(quote(a));
        }
        return sb.toString();
    }

    /** Ishod pomoćnog koraka održavanja. */
    private record Outcome(boolean ok, String output) {}

    /**
     * Prije brisanja ({@code forget --prune}): {@code restic unlock} bez {@code --remove-all} miče samo zastarjele
     * lockove (npr. restica ubijenog zbog isteka vremena ili OOM-a); lock živog backupa noda ostaje, a na njega se
     * čeka s {@code --retry-lock}. Neuspjeh nije greška (vidi se u sljedećem koraku).
     */
    private static void unlockStale(Restic restic) {
        ExecResult u = restic.run(List.of("unlock"));
        if (!u.ok()) {
            LOG.debugf("restic unlock nije uspio (izlaz %d)", u.exitCode());
        }
    }

    /**
     * Prije forgeta: sa završnih snimki ({@value BackupScript#FINAL_TAG}) čiji je {@code keep-until-<datum>} prošao
     * (UTC) skida se {@value BackupScript#FINAL_TAG}, pa ih forget dalje tretira kao obične snimke. Lokalna oznaka
     * {@link BackupScript#KEEP_UNTIL_FILE} u snimci ostaje (retencija na nodeu sama gleda datum).
     */
    private Outcome expireFinal(Restic restic, Svc svc) {
        ExecResult l = restic.run(List.of("snapshots", "--tag", BackupScript.FINAL_TAG, "--json"));
        if (!l.ok()) {
            return new Outcome(false, output(l));
        }
        LocalDate today = LocalDate.ofInstant(now.get(), ZoneOffset.UTC);
        java.util.Set<String> expired = new java.util.TreeSet<>();
        try {
            for (JsonNode s : JSON.readTree(l.stdout().isBlank() ? "[]" : l.stdout())) {
                for (JsonNode t : s.path("tags")) {
                    String d = keepUntilDate(t.asString(""));
                    if (d != null && LocalDate.parse(d, DateTimeFormatter.BASIC_ISO_DATE).isBefore(today)) {
                        expired.add(d);
                    }
                }
            }
        } catch (tools.jackson.core.JacksonException e) {
            return new Outcome(false, "Popis završnih snimki nije čitljiv: " + e.getMessage());
        }
        StringBuilder log = new StringBuilder();
        for (String d : expired) {
            ExecResult t = restic.run(List.of("tag", "--tag", BackupScript.FINAL_TAG + ","
                    + BackupScript.KEEP_TAG_PREFIX + d, "--remove", BackupScript.FINAL_TAG));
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

    /** Kao {@link #output(ExecResult)}, s uputom kad cilj nije dostupan iz procesa kontrolera. */
    private static String output(Restic restic, ExecResult r) {
        return r.ok() ? output(r) : unreachableHint(restic, output(r));
    }

    /** Neuspjeh restica u kontroleru zbog mreže: prvi redak kaže da cilj nije dostupan s kontrolera. */
    private static String unreachableHint(Restic restic, String output) {
        if (restic instanceof ControllerRestic && UNREACHABLE.matcher(output).find()) {
            return UNREACHABLE_HINT + "\n" + output;
        }
        return output;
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
    private void failRemaining(Kind kind, Job job, List<Svc> services, Map<String, Boolean> result, String error) {
        String output = truncate(error);
        LOG.warnf("restic %s nije uspio: %s", kind.id(), summary(output));
        for (Svc svc : services) {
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
        return new ArrayList<>(attentionByKind(ds, svc).values());
    }

    /** Kao {@link #attention}, po vrsti održavanja ({@code check}, {@code forget}, …), redom vrsta. */
    static java.util.Map<String, String> attentionByKind(DataSource ds, String svc) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        try (Connection c = ds.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT ok, output FROM restic_maintenance"
                        + " WHERE service = ? AND kind = ? ORDER BY ts DESC LIMIT 1")) {
            for (Kind kind : Kind.values()) {
                ps.setString(1, svc);
                ps.setString(2, kind.id());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getInt(1) == 0) {
                        String s = summary(rs.getString(2));
                        out.put(kind.id(), "restic " + kind.id() + " nije uspio" + (s.isEmpty() ? "" : ": " + s));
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
