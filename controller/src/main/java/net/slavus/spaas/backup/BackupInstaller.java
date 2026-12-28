package net.slavus.spaas.backup;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.deploy.ImageEnsure;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeIdentity;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.jboss.logging.Logger;

/**
 * Instalacija backupa na node: skripte usklađenih servisa, lozinke restic repozitorija, vjerodajnice noda,
 * crontab za {@code spaas-node} (supercronic ga sam ponovno učitava) i sam kontejner {@code spaas-node}.
 *
 * <p>Na node idu samo: {@code /etc/spaas/backup/<svc>.sh} (0700), {@code /etc/spaas/backup/<svc>/env.age},
 * {@code /etc/spaas/restic/<svc>.pass} (0600), {@code /etc/spaas/restic/node.env} (0600, iz
 * {@code secrets/backup/<node>.age}; prazno ako ga nema), {@code /etc/spaas/backup/crontab} i
 * {@code /etc/spaas/node/{compose.yml,.env}} te, za node u agent načinu, {@code /etc/spaas/agent/key} (0600, iz
 * {@code secrets/agent/<node>.age}; u SSH načinu se briše). Administratorske vjerodajnice ({@code secrets/backup-admin.age})
 * nikad se ne čitaju ovdje.
 *
 * <p>Instalacija nikad ne ruši operaciju koja ju je pokrenula: greške se bilježe u {@link #errors()} i logiraju.
 * Ako plan ili raspored servisa nije valjan, ili generirana skripta ne prolazi {@code bash -n} ({@link ScriptSyntax}),
 * na nodeu ostaju postojeća skripta i redak crontaba.
 *
 * <p>Raspored: {@code backup.schedule} iz {@code app.yml}, inače <code>0 *&#47;6 * * *</code> kad je {@code _data}
 * servisa manji od 100 GB ({@code du -sb}; ako ne uspije, isto), a inače {@code 0 3 * * *}. Na minutu se dodaje
 * stabilan pomak 0–9 iz imena servisa ({@link #withOffset}).
 */
@ApplicationScoped
public class BackupInstaller {

    static final String ETC_BACKUP = "/etc/spaas/backup";
    static final String ETC_RESTIC = "/etc/spaas/restic";
    static final String ETC_NODE = "/etc/spaas/node";
    static final String CRONTAB = ETC_BACKUP + "/crontab";
    static final String NODE_ENV = ETC_RESTIC + "/node.env";
    static final String NODE_COMPOSE = ETC_NODE + "/compose.yml";
    static final String NODE_DOTENV = ETC_NODE + "/.env";
    /** Ključ agenta na nodeu (kolektor ga čita kroz mount {@code /etc/spaas/agent:ro}). */
    static final String ETC_AGENT = "/etc/spaas/agent";
    public static final String AGENT_KEY = ETC_AGENT + "/key";
    /** Port slušatelja agenata na edgeu (preko wg0): {@code spaas.agent.public-port}, objava u compose kontrolera. */
    private volatile int agentPort = 7080;

    @Inject
    void agentPort(@org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.agent.public-port",
            defaultValue = "7080") int port) {
        this.agentPort = port;
    }
    /** Interval uzorkovanja kolektora u agent načinu (uzorak ide odmah na edge). */
    static final int AGENT_INTERVAL = 5;
    static final String NODE_PROJECT = "spaas-node";
    /** Kontejner kolektora metrika (servis {@code metrics} u {@code deploy/node/compose.yml}, image {@link SpaasImages#node()}). */
    public static final String METRICS_CONTAINER = "spaas-metrics";
    static final String BACKUPS = "/backups";
    static final String SCHEDULE_SMALL = "0 */6 * * *";
    static final String SCHEDULE_LARGE = "0 3 * * *";
    static final long LARGE_DATA_BYTES = 100L * 1000 * 1000 * 1000;
    /** Klasni resurs: kopija {@code deploy/node/compose.yml} (Maven je kopira pri buildu). */
    static final String NODE_COMPOSE_RESOURCE = "/deploy/node/compose.yml";
    /** Klasni resursi: build kontekst {@code images/node} (Dockerfile, entrypoint.sh). */
    static final String NODE_IMAGE_RESOURCE = "/images/node";
    public static final String NODE_ERROR_PREFIX = "node:";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration DU_TIMEOUT = Duration.ofMinutes(5);
    private static final Pattern CRON_LINE = Pattern.compile("^\\S.* " + Pattern.quote(ETC_BACKUP) + "/(\\S+)\\.sh .*$");
    private static final Logger LOG = Logger.getLogger(BackupInstaller.class);

    private final GitStore git;
    private final NodeExecutors executors;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final BackupSecrets secrets;
    /** Servis (ili {@code node:<ime>}) → zadnja greška instalacije (trajno); uspješna instalacija briše unos. */
    private final BackupInstallErrors errors;
    private final Map<String, ReentrantLock> nodeLocks = new ConcurrentHashMap<>();

    @Inject
    public BackupInstaller(GitStore git, NodeExecutors executors, BackupInstallErrors errors,
            AgeIdentity identity) {
        this(git, executors, new net.slavus.spaas.secrets.KeyringAgeCrypto(identity), identity::current, errors);
    }

    public BackupInstaller(GitStore git, NodeExecutors executors, AgeCrypto crypto, Supplier<String> identity,
            BackupInstallErrors errors) {
        this.errors = errors;
        this.git = git;
        this.executors = executors;
        this.crypto = crypto;
        this.identity = identity;
        this.secrets = new BackupSecrets(git, crypto);
    }

    /**
     * Servisi koje instalacija cijelog noda ({@link #installNode}, {@link #installAll}) uvijek preskače: zauzeti
     * (posao, čuvar premještanja ili Postgresa), samo commitani i s primjenom koja čeka. Njihov compose iz gita na
     * nodeu ne radi (npr. commit premještanja s nepoznatim stanjem), pa skripta i redak crontaba ostaju kakvi jesu.
     */
    private volatile Supplier<Set<String>> alwaysSkip = Set::of;

    @Inject
    void skipBusyAndUnapplied(net.slavus.spaas.change.ServiceBusy busy, net.slavus.spaas.change.ApplyState applyState) {
        skipWith(() -> {
            Set<String> out = new TreeSet<>(busy.claimed());
            out.addAll(applyState.commitOnlyServices());
            out.addAll(applyState.pendingServices());
            return out;
        });
    }

    /** Za testove i ručno spajanje: izvor servisa koje instalacija noda preskače. */
    public void skipWith(Supplier<Set<String>> skip) {
        this.alwaysSkip = skip == null ? Set::of : skip;
    }

    /**
     * Zadnja greška pokretanja kolektora metrika na nodeu (od pokretanja kontrolera; uspješno pokretanje je briše).
     * Neuspjeh kolektora ne ruši pripremu noda: uklanja se samo njegov kontejner, a ponovni pokušaj čeka promjenu
     * compose datoteke ili {@code .env} (ili restart kontrolera).
     */
    public Optional<String> metricsError(String node) {
        return Optional.ofNullable(metricsFailures.get(node)).map(MetricsFailure::error);
    }

    private final Map<String, MetricsFailure> metricsFailures = new ConcurrentHashMap<>();

    /** Sljedeća instalacija noda ponovno pokušava kolektor i s istim composeom i .env (izričit ili odgođen pokušaj). */
    public void retryCollector(String node) {
        metricsFailures.remove(node);
    }

    /** Zadnje greške instalacije po servisu ({@code backupInstallError}) ili nodeu ({@code node:<ime>}). */
    public Map<String, String> errors() {
        return errors.all();
    }

    /**
     * Skripta, tajne i redak crontaba za servis na njegovu nodeu (uz {@code spaas-node} i {@code node.env}); servis
     * koji nije usklađen izlazi iz rasporeda. Nikad ne baca.
     */
    public void installService(String svc) {
        try {
            // snimka iz gita pod RepoLockom (bez dohvata s remotea), rad na nodeu izvan njega
            Inputs in = RepoLock.run(() -> {
                ClusterState state = ClusterState.load(git);
                ServiceSpec spec = state.services().get(svc);
                return spec == null ? null : inputs(state, spec.node(), Set.of(svc));
            });
            if (in == null) {
                errors.remove(svc);
                return;
            }
            install(in);
        } catch (RuntimeException e) {
            record(svc, "Instalacija backupa nije uspjela: " + message(e), e);
        }
    }

    /**
     * Nakon uspješne primjene servisa (spremanje, watcher), izvan RepoLocka: servisu bez restic lozinke (novi iz git
     * pusha ili iz vremena prije backupa) najprije je generira ({@link BackupSecrets#ensurePassword}: vlastiti
     * dohvat i commit), pa {@link #installService}. Unutar RepoLocka lozinku ne generira (to bi pomaknulo radnu kopiju
     * usred tuđeg toka). Nikad ne baca.
     */
    public void installAfterApply(String svc) {
        if (!RepoLock.heldByCurrentThread()) {
            try {
                if (RepoLock.run(() -> git.read(RepoPaths.resticPassword(svc)).isEmpty())) {
                    secrets.ensurePassword(svc);
                }
            } catch (RuntimeException e) {
                // installService zabilježi da lozinka nedostaje
                LOG.warnf("Generiranje restic lozinke za %s nije uspjelo: %s", svc, message(e));
            }
        }
        installService(svc);
    }

    /**
     * {@code spaas-node}, {@code node.env} i svi usklađeni servisi noda. Servisima bez restic lozinke generira je
     * (commit), ali samo kad pozivatelj ne drži RepoLock (nije usred drugog toka nad radnom kopijom). Nikad ne baca.
     */
    public void installNode(String node) {
        installNodeResult(node);
    }

    /** Kao {@link #installNode(String)}; vraća grešku pripreme noda (i bilježi je) ili null. */
    private String installNodeResult(String node) {
        return installNodeResult(node, Set.of());
    }

    /** {@code skip}: servisi kojima skripta i redak crontaba ostaju kakvi su na nodeu. */
    private String installNodeResult(String node, Set<String> requested) {
        Set<String> skip = new TreeSet<>(requested);
        try {
            skip.addAll(alwaysSkip.get());
        } catch (RuntimeException e) {
            LOG.warnf("Popis zauzetih servisa za instalaciju backupa nije pročitan: %s", message(e));
        }
        boolean nested = RepoLock.heldByCurrentThread();
        try {
            Inputs in = RepoLock.run(() -> {
                if (!nested) {
                    ensurePasswords(ClusterState.load(git), node);
                }
                ClusterState state = ClusterState.load(git);
                Set<String> only = null;
                boolean anyOnNode = state.services().values().stream()
                        .anyMatch(s -> node.equals(s.node()) && skip.contains(s.name()));
                if (anyOnNode) {
                    only = new TreeSet<>();
                    for (ServiceSpec s : state.services().values()) {
                        if (node.equals(s.node()) && !skip.contains(s.name())) only.add(s.name());
                    }
                }
                return inputs(state, node, only);
            });
            return install(in);
        } catch (RuntimeException e) {
            String error = "Instalacija backupa na node nije uspjela: " + message(e);
            record(NODE_ERROR_PREFIX + node, error, e);
            return error;
        }
    }

    /**
     * {@link #installNode(String)} kao korak posla (build imagea {@code spaas/node} može trajati minutama, pa ne
     * smije biti u HTTP zahtjevu): korak je neuspio kad priprema noda za backup nije uspjela. Ishod je ishod ove
     * instalacije, ne zajednička tablica grešaka (u nju istodobno pišu i druge instalacije). Nikad ne baca.
     *
     * @return true ako je priprema noda uspjela
     */
    public boolean installNode(String node, JobStep step) {
        return installNode(node, step, Set.of());
    }

    /**
     * Kao {@link #installNode(String, JobStep)}; servisima iz {@code skip} (samo commitani ili s neuspjelom primjenom)
     * skripta i redak crontaba ostaju kakvi su na nodeu: njihov compose iz gita na nodeu još ne radi. Drift noda.
     */
    public boolean installNode(String node, JobStep step, Set<String> skip) {
        // izričita instalacija ponovno pokušava i kolektor koji se s istim composeom i .env već nije pokrenuo
        metricsFailures.remove(node);
        imageNotes.remove(node);
        String error = installNodeResult(node, skip == null ? Set.of() : skip);
        String image = imageNotes.remove(node);
        String note = image == null ? "" : "; image " + SpaasImages.node() + ": " + image;
        if (error == null) {
            String metrics = metricsError(node).orElse(null);
            step.ok((metrics == null ? "spaas-node radi"
                    : "spaas-node radi, ali kolektor metrika nije pokrenut: " + metrics) + note);
            return true;
        }
        step.fail(error + note);
        return false;
    }

    /**
     * Instalacija noda za uvođenje ({@code CollectorRollout}): greška ove instalacije (priprema noda ili kolektor),
     * null kad je uspjela. Ne čita zajedničku tablicu grešaka (istodobna instalacija bi je mogla obrisati).
     */
    public String installNodeChecked(String node) {
        metricsFailures.remove(node);
        String error = installNodeResult(node);
        return error != null ? error : metricsError(node).orElse(null);
    }

    /** Ishod imagea zadnje instalacije po nodeu (samo kad image nije već bio na nodeu), za detalj koraka posla. */
    private final Map<String, String> imageNotes = new ConcurrentHashMap<>();

    /** Nakon promjene cilja backupa: svi nodeovi. Nikad ne baca. */
    public void installAll() {
        List<String> nodes;
        try {
            nodes = RepoLock.run(() -> List.copyOf(ClusterState.load(git).nodes().keySet()));
        } catch (RuntimeException e) {
            LOG.warn("Instalacija backupa: čitanje repoa nije uspjelo", e);
            return;
        }
        nodes.forEach(this::installNode);
    }

    /**
     * Nakon brisanja servisa: s noda miče redak crontaba (prvo, da raspored ne pokrene skriptu koje nema), skriptu
     * {@code /etc/spaas/backup/<svc>.sh}, {@code /etc/spaas/backup/<svc>/} ({@code env.age}) i lozinku
     * {@code /etc/spaas/restic/<svc>.pass}. Snimke u {@code /backups/<svc>/} i lozinka u gitu ostaju (završna snimka
     * mora ostati čitljiva). Ne drži RepoLock.
     *
     * @throws IllegalStateException ako uklanjanje na nodeu ne uspije
     */
    public void uninstallService(String nodeName, String svc) {
        ServiceName.validate(svc);
        ReentrantLock lock = nodeLocks.computeIfAbsent(nodeName, k -> new ReentrantLock());
        lock.lock();
        touchNode(nodeName);
        try (NodeExecutor ex = executors.forNode(nodeName)) {
            Map<String, String> lines = readCrontab(ex);
            if (lines.remove(svc) != null) {
                writeCrontab(ex, nodeName, lines);
            }
            must(ex, "rm -rf -- " + quote(scriptPath(svc)) + " " + quote(ETC_BACKUP + "/" + svc) + " "
                    + quote(ETC_RESTIC + "/" + svc + ".pass"));
        } finally {
            touchNode(nodeName);
            lock.unlock();
        }
        errors.remove(svc);
    }

    // ---- ulazi iz gita (pod RepoLockom) ----

    /** Lozinke za usklađene servise noda koji je još nemaju (iz vremena prije backupa); svaka je zaseban commit. */
    private void ensurePasswords(ClusterState state, String nodeName) {
        for (ServiceSpec s : state.services().values()) {
            if (nodeName.equals(s.node()) && s.isManaged() && git.read(RepoPaths.resticPassword(s.name())).isEmpty()) {
                try {
                    secrets.ensurePassword(s.name());
                } catch (RuntimeException e) {
                    LOG.warnf("Generiranje restic lozinke za %s nije uspjelo: %s", s.name(), message(e));
                }
            }
        }
    }

    /** Sve što instalacija treba iz gita; {@code only == null}: svi servisi noda. */
    private record Inputs(ClusterConfig cluster, NodeConfig node, String commit, List<ServiceSpec> services,
            Set<String> only, Map<String, byte[]> composes, Map<String, byte[]> envAges,
            Map<String, byte[]> passwords, Map<String, String> passwordErrors, byte[] nodeCreds, Agent agent) {}

    private static final Pattern IPV4 = Pattern.compile("^(25[0-5]|2[0-4][0-9]|1?[0-9]?[0-9])(\\.(25[0-5]|2[0-4][0-9]"
            + "|1?[0-9]?[0-9])){3}$");

    /** Agent način noda: adresa slušatelja na edgeu (preko wg0) i šifrirani ključ noda; null: SSH način. */
    private record Agent(String url, byte[] key) {}

    /**
     * Agent način samo kad je sve na mjestu: {@code mode: agent}, node nije edge, node i edge imaju wg IP i ključ je u
     * repou. Inače node radi kao SSH node (kolektor bez slanja, kontroler čita SSH-om), uz upozorenje u logu.
     */
    private Agent agent(ClusterState state, NodeConfig node) {
        if (node.mode() != NodeConfig.Mode.AGENT) return null;
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        byte[] key = git.read(RepoPaths.agentKey(node.name())).orElse(null);
        if (node.name().equals(state.cluster().edgeNode()) || node.wgIp() == null || edge == null
                || edge.wgIp() == null || !IPV4.matcher(edge.wgIp()).matches() || key == null) {
            LOG.warnf("Node %s je u agent načinu, ali agent se ne može postaviti (gateway, wg IP ili ključ "
                    + "secrets/agent/%s.age): kolektor radi bez slanja", node.name(), node.name());
            return null;
        }
        return new Agent("http://" + edge.wgIp() + ":" + agentPort, key);
    }

    private Inputs inputs(ClusterState state, String nodeName, Set<String> only) {
        NodeConfig node = state.nodes().get(nodeName);
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + nodeName);
        }
        List<ServiceSpec> onNode = state.services().values().stream()
                .filter(s -> nodeName.equals(s.node())).toList();
        Map<String, byte[]> composes = new LinkedHashMap<>();
        Map<String, byte[]> envAges = new LinkedHashMap<>();
        Map<String, byte[]> passwords = new LinkedHashMap<>();
        Map<String, String> passwordErrors = new LinkedHashMap<>();
        for (ServiceSpec s : onNode) {
            String svc = s.name();
            if (!s.isManaged() || (only != null && !only.contains(svc))) {
                continue;
            }
            byte[] compose = state.compose(svc);
            if (compose != null) {
                composes.put(svc, compose);
            }
            git.read(RepoPaths.envAge(svc)).ifPresent(b -> envAges.put(svc, b));
            git.read(RepoPaths.resticPassword(svc)).ifPresentOrElse(b -> passwords.put(svc, b),
                    () -> passwordErrors.put(svc, "Za " + svc + " nedostaje restic lozinka (" + RepoPaths
                            .resticPassword(svc) + "); generira se pri instalaciji backupa na node"));
        }
        byte[] creds = git.read(RepoPaths.nodeBackupCreds(nodeName)).orElse(null);
        return new Inputs(state.cluster(), node, git.head(), onNode, only, composes, envAges, passwords,
                passwordErrors, creds, agent(state, node));
    }

    // ---- na nodeu ----

    /** Ishod rada na nodeu: greška pripreme noda (ili null) i javni ključ backupa s noda (ili null). */
    private record NodeResult(String nodeError, String backupKey) {}

    /**
     * Rad na nodeu, serijaliziran po nodeu (crontab je čitaj-promijeni-piši); ne drži RepoLock. Javni ključ backupa
     * zapisuje se u git tek nakon otpuštanja brave noda (redoslijed brava je RepoLock pa brava noda).
     *
     * @return greška pripreme noda ({@code spaas-node}, {@code node.env}) ili null; greške servisa se samo bilježe
     */
    private String install(Inputs in) {
        String nodeName = in.node().name();
        ReentrantLock lock = nodeLocks.computeIfAbsent(nodeName, k -> new ReentrantLock());
        NodeResult r;
        lock.lock();
        touchNode(nodeName);
        try {
            r = installLocked(in);
        } finally {
            touchNode(nodeName);
            lock.unlock();
        }
        if (r.backupKey() != null && !r.backupKey().equals(in.node().backupSshKey())) {
            recordBackupKey(nodeName, r.backupKey());
        }
        return r.nodeError();
    }

    /**
     * {@code nodes/<n>.yml backupSshKey} (zaseban commit, samo kad se promijenio). Unutar tuđeg RepoLocka se ne
     * commita odmah (pomaknulo bi radnu kopiju usred tuđeg toka): zapis čeka u zasebnoj niti dok pozivatelj ne otpusti
     * RepoLock. Nikad ne baca.
     */
    private void recordBackupKey(String nodeName, String pub) {
        if (RepoLock.heldByCurrentThread()) {
            // jedna nit po nodeu; novija javna polovica zamjenjuje onu koja još čeka
            if (pendingKeys.put(nodeName, pub) == null) {
                Thread.ofVirtual().name("backup-key-" + nodeName).start(() -> {
                    RepoLock.run(() -> {
                        String latest = pendingKeys.remove(nodeName);
                        if (latest != null) {
                            commitBackupKey(nodeName, latest);
                        }
                    });
                });
            }
            return;
        }
        RepoLock.run(() -> commitBackupKey(nodeName, pub));
    }

    /** Javni ključ backupa koji čeka da pozivatelj otpusti RepoLock (zapis nakon brave), po nodeu. */
    private final Map<String, String> pendingKeys = new ConcurrentHashMap<>();

    /** Zovi pod RepoLockom. Nikad ne baca. */
    private void commitBackupKey(String nodeName, String pub) {
        try {
            RepoLock.run(() -> {
                git.fetchAndFastForward();
                String path = RepoPaths.nodeYml(nodeName);
                var raw = git.read(path);
                if (raw.isEmpty()) {
                    return;
                }
                ObjectNode yml = RepoYaml.read(raw.get(), ObjectNode.class);
                if (pub.equals(yml.path("backupSshKey").asText(null))) {
                    return;
                }
                yml.put("backupSshKey", pub);
                CommitPush.run(git, git.head(), Map.of(path, RepoYaml.write(yml)), Set.of(),
                        "nodeovi: " + nodeName + " ključ backupa", BackupSecrets.SYSTEM_AUTHOR);
            });
        } catch (RuntimeException e) {
            LOG.warnf("Zapis javnog ključa backupa noda %s nije uspio: %s", nodeName, message(e));
        }
    }

    private NodeResult installLocked(Inputs in) {
        String nodeName = in.node().name();
        String nodeError = null;
        String backupKey = null;
        try (NodeExecutor ex = executors.forNode(nodeName)) {
            try {
                backupKey = prepareNode(ex, in);
                errors.remove(NODE_ERROR_PREFIX + nodeName);
            } catch (RuntimeException e) {
                nodeError = "Priprema noda " + nodeName + " za backup nije uspjela: " + message(e);
                record(NODE_ERROR_PREFIX + nodeName, nodeError, e);
                // skripte i raspored ovise o spaas-node (image, kontejner): bez njega ostaju kakvi jesu na nodeu
                return new NodeResult(nodeError, backupKey);
            }
            Map<String, String> lines = readCrontab(ex);
            for (ServiceSpec s : in.services()) {
                if (s.isManaged() && (in.only() == null || in.only().contains(s.name()))) {
                    installOne(ex, in, s, lines);
                }
            }
            // samo usklađeni servisi ovog noda; preuzeti, obrisani i premješteni izlaze iz rasporeda
            Set<String> managed = new TreeSet<>();
            in.services().stream().filter(ServiceSpec::isManaged).forEach(s -> managed.add(s.name()));
            lines.keySet().retainAll(managed);
            writeCrontab(ex, nodeName, lines);
        }
        return new NodeResult(nodeError, backupKey);
    }

    /** @return javni ključ backupa noda ili null kad nije dostupan (bez SFTP cilja to nije greška) */
    private String prepareNode(NodeExecutor ex, Inputs in) {
        // ključ agenta prije kolektora (čita ga pri svakom slanju); u SSH načinu ga nema
        must(ex, "mkdir -p " + ETC_BACKUP + " " + ETC_RESTIC + " " + ETC_NODE + " " + BACKUPS + " " + ETC_AGENT
                + " && chmod 700 " + ETC_RESTIC + " " + ETC_AGENT + (in.agent() == null ? " && rm -f " + AGENT_KEY : ""));
        byte[] creds = in.nodeCreds() == null ? new byte[0] : crypto.decrypt(in.nodeCreds(), identity.get());
        ex.write(NODE_ENV, creds, "600");
        if (in.agent() != null) {
            byte[] key = crypto.decrypt(in.agent().key(), identity.get());
            ex.write(AGENT_KEY, new String(key, StandardCharsets.UTF_8).strip().getBytes(StandardCharsets.UTF_8),
                    "600");
        }
        // spaas-node (novi image) prije SFTP koraka: neuspjeh ključa ili host ključa ne smije ostaviti stari kontejner
        ensureSpaasNode(ex, in.node(), in.cluster(), in.agent() == null ? null : in.agent().url());
        ClusterConfig.BackupTarget target = in.cluster().backup();
        boolean sftp = target != null && SftpTarget.isSftp(target.url());
        String pub;
        try {
            pub = ensureBackupKey(ex, in.node().name());
        } catch (RuntimeException e) {
            if (sftp) {
                throw e;
            }
            LOG.debugf("SSH ključ backupa na nodeu %s nije napravljen (potreban samo za SFTP cilj): %s",
                    in.node().name(), message(e));
            pub = null;
        }
        if (sftp) {
            if (target.sftpHostKey() == null || target.sftpHostKey().isBlank()) {
                throw new IllegalStateException("SFTP cilj nema potvrđeni host ključ (backup.sftpHostKey)");
            }
            ex.write(SftpTarget.KNOWN_HOSTS, SftpTarget.parse(target.url()).knownHostsLine(target.sftpHostKey())
                    .getBytes(StandardCharsets.UTF_8), "644");
        }
        return pub;
    }

    private static final Pattern BACKUP_PUB = Pattern.compile("^ssh-ed25519 [A-Za-z0-9+/]+={0,2}( [A-Za-z0-9@._-]+)?$");

    /**
     * SSH ključ backupa ({@link SftpTarget#KEY}) generira se na nodeu pod {@code umask 077}, samo kad ga nema (nikad
     * se ne prepisuje), i ne napušta node: kontroler čita samo {@code .pub}.
     *
     * @return javni ključ ({@code ssh-ed25519 ... spaas-backup@<node>})
     */
    private static String ensureBackupKey(NodeExecutor ex, String nodeName) {
        String key = SftpTarget.KEY;
        ExecResult r = ex.exec("umask 077 && mkdir -p " + SftpTarget.SSH_DIR + " && chmod 700 " + SftpTarget.SSH_DIR
                + " && if [ -f " + key + " ]; then { [ -f " + key + ".pub ] || ssh-keygen -y -f " + key + " > " + key
                + ".pub; }; else ssh-keygen -q -t ed25519 -N '' -C spaas-backup@" + nodeName + " -f " + key
                + "; fi && cat " + key + ".pub", TIMEOUT);
        if (!r.ok()) {
            String err = r.stderr().strip();
            throw new IllegalStateException("ssh-keygen (ključ backupa " + key + "): "
                    + (err.isEmpty() ? "izlaz " + r.exitCode() : err));
        }
        String pub = r.stdout().strip();
        pub = pub.lines().reduce((a, b) -> b).orElse("").strip();
        if (!BACKUP_PUB.matcher(pub).matches()) {
            throw new IllegalStateException("ssh-keygen (ključ backupa " + key + "): neočekivan javni ključ");
        }
        return pub;
    }

    /**
     * (Ponovni) deploy {@code spaas-node} samo kad ne radi ili su se compose/.env promijenili.
     *
     * <p>Kontejner koji radi ne obnavlja se dok neki backup drži svoj flock ({@code /backups/<svc>/.lock}) ili postoji
     * svježa oznaka vraćanja ({@link #busyCheck}): obnova bi ubila backup, možda dok su kontejneri servisa
     * zaustavljeni, odnosno korake vraćanja koji se izvode u {@code spaas-node}. Tada instalacija noda završava greškom noda, a
     * obnovu ponavlja sljedeća instalacija na tom nodeu (spremanje servisa, watcher, ponovna instalacija noda).
     * Backup koji počne između provjere i obnove i dalje može biti prekinut; njegove zaustavljene kontejnere pokreće
     * {@code entrypoint.sh} novog kontejnera ({@link BackupScript#STOPPED_FILE}).
     *
     * <p>Servisi se pokreću zasebno, {@code node} pa {@code metrics}, i samo unutar projekta {@code spaas-node}:
     * <ul>
     *   <li>novi {@code node} koji se ne pokrene vraća prijašnji compose i {@code .env} (stari image je lokalno) i
     *       ponovno ga pokreće; instalacija tada završava greškom noda;</li>
     *   <li>kolektor ({@link #METRICS_CONTAINER}) nije obavezan: ako se ne pokrene (npr. {@code /} hosta nije shared
     *       mount, pa {@code rslave} ne prolazi), uklanja se samo njegov kontejner i greška ide u
     *       {@link #metricsError}; priprema noda uspijeva;</li>
     *   <li>nepromijenjen {@code spaas-node} koji radi uz kolektor koji ne radi: pokreće se samo kolektor, osim kad
     *       se s istim compose i {@code .env} već nije pokrenuo (ponovni pokušaj tek nakon promjene);</li>
     *   <li>promjena samo varijabli kolektora u {@code .env} (npr. {@code SPAAS_CADDY_COMPOSE}): novi {@code .env} i
     *       ponovno samo kolektor, bez provjere backupa i bez obnove {@code spaas-node}.</li>
     * </ul>
     * Kontejner se smatra našim samo kad radi i ima oznaku compose projekta {@code spaas-node} (tuđi kontejner istog
     * imena se ne dira; {@code up} tada ne uspije zbog imena).
     */
    private void ensureSpaasNode(NodeExecutor ex, NodeConfig node, ClusterConfig cluster, String agentUrl) {
        byte[] compose = resource(NODE_COMPOSE_RESOURCE);
        // uz korisnikov Caddy kolektor nema cilj, ni kad je na gatewayu ostao compose spaas Caddyja
        boolean spaasCaddy = node.name().equals(cluster.edgeNode()) && !cluster.externalCaddy()
                && CaddyApplier.isSpaasCaddy(ex.read(caddyCompose(node, cluster)).orElse(null));
        String envText = nodeEnv(node, cluster, spaasCaddy, metricsInterval, metricsDuInterval, agentUrl);
        byte[] env = envText.getBytes(StandardCharsets.UTF_8);
        Optional<byte[]> oldCompose = ex.read(NODE_COMPOSE);
        Optional<byte[]> oldEnv = ex.read(NODE_DOTENV);
        boolean sameCompose = oldCompose.map(b -> Arrays.equals(b, compose)).orElse(false);
        boolean sameEnv = oldEnv.map(b -> Arrays.equals(b, env)).orElse(false);
        boolean sameNode = sameCompose && oldEnv.map(b -> nodePart(new String(b, StandardCharsets.UTF_8))
                .equals(nodePart(envText))).orElse(false);
        String key = CaddyApplier.sha256(compose) + ":" + CaddyApplier.sha256(env);
        boolean isRunning = running(ex, NODE_PROJECT);
        if (sameNode && isRunning) {
            if (!sameEnv) {
                ex.write(NODE_DOTENV, env, "644");
                startMetrics(ex, node.name(), key);
            } else if (!running(ex, METRICS_CONTAINER)) {
                startMetrics(ex, node.name(), key);
            }
            return;
        }
        if (isRunning) {
            requireNoBackupRunning(ex);
        }
        ensureNodeImage(ex, node.name());
        ex.write(NODE_COMPOSE, compose, "644");
        ex.write(NODE_DOTENV, env, "644");
        ExecResult up = ex.exec(COMPOSE_UP + "node", TIMEOUT);
        if (!up.ok()) {
            String error = COMPOSE_UP + "node: " + output(up);
            if (oldCompose.isPresent() && oldEnv.isPresent()) {
                ex.write(NODE_COMPOSE, oldCompose.get(), "644");
                ex.write(NODE_DOTENV, oldEnv.get(), "644");
                ExecResult back = ex.exec(COMPOSE_UP + "node", TIMEOUT);
                error += back.ok() ? "; vraćen prijašnji spaas-node"
                        : "; vraćanje prijašnjeg spaas-node nije uspjelo: " + output(back);
            }
            throw new IllegalStateException(error);
        }
        startMetrics(ex, node.name(), key);
    }

    /** Varijable {@code .env} koje koristi servis {@code node} (ostale su samo za kolektor). */
    private static final Set<String> NODE_VARS = Set.of("SPAAS_BASE", "SPAAS_NODE_IMAGE", "TZ");

    private static List<String> nodePart(String env) {
        return env.lines().filter(l -> {
            int eq = l.indexOf('=');
            return eq < 0 || NODE_VARS.contains(l.substring(0, eq).strip());
        }).toList();
    }

    /** {@code compose.yml} spaas Caddyja na edgeu (putanja na hostu). */
    static String caddyCompose(NodeConfig node, ClusterConfig cluster) {
        return node.basePath() + "/" + cluster.caddyDir() + "/compose.yml";
    }

    private static final String COMPOSE = "docker compose -f " + NODE_COMPOSE + " --project-name " + NODE_PROJECT;
    private static final String COMPOSE_UP = COMPOSE + " up -d ";

    /** Interval uzorkovanja kolektora u sekundama (kontroler čita pakete svakih 60 s). */
    static final int METRICS_INTERVAL = 15;
    /** Interval mjerenja {@code du} po servisu u sekundama. */
    static final int METRICS_DU_INTERVAL = 1800;

    /** {@code spaas.metrics.sample-interval} (zadano {@value #METRICS_INTERVAL} s). */
    private volatile int metricsInterval = METRICS_INTERVAL;

    @Inject
    void metricsInterval(@org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.metrics.sample-interval",
            defaultValue = "15") int seconds) {
        this.metricsInterval = Math.max(5, seconds);
    }

    /** {@code spaas.metrics.du-interval} u sekundama (zadano {@value #METRICS_DU_INTERVAL}). */
    private volatile int metricsDuInterval = METRICS_DU_INTERVAL;

    @Inject
    void metricsDuInterval(@org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.metrics.du-interval",
            defaultValue = "1800") int seconds) {
        this.metricsDuInterval = duInterval(seconds);
    }

    /** Interval {@code du} kakav ga kolektor prihvaća: najmanje 60 s (manji skripta zamjenjuje zadanim). */
    static int duInterval(int seconds) {
        return Math.max(60, seconds);
    }

    /**
     * {@code .env} projekta {@code spaas-node}: bazna putanja, image, intervali kolektora i, samo na edgeu čiji
     * {@code <basePath>/<caddyDir>/compose.yml} pokreće {@code spaas/caddy} (Caddy kojim spaas upravlja),
     * {@code SPAAS_CADDY_COMPOSE} (putanja na hostu; kolektor je čita ispod {@code /host}). Caddy koji spaas još nije
     * preuzeo kolektor nikad ne dira.
     */
    static String nodeEnv(NodeConfig node, ClusterConfig cluster, boolean spaasCaddy) {
        return nodeEnv(node, cluster, spaasCaddy, METRICS_INTERVAL, METRICS_DU_INTERVAL);
    }

    /**
     * Kao {@link #nodeEnv(NodeConfig, ClusterConfig, boolean)}, s intervalom uzorkovanja i mjerenja {@code du} u
     * sekundama.
     */
    static String nodeEnv(NodeConfig node, ClusterConfig cluster, boolean spaasCaddy, int interval, int duInterval) {
        return nodeEnv(node, cluster, spaasCaddy, interval, duInterval, null);
    }

    /**
     * Kao {@link #nodeEnv(NodeConfig, ClusterConfig, boolean, int, int)}; uz {@code agentUrl} (agent način) i
     * {@code SPAAS_NODE}, {@code SPAAS_AGENT_URL} te interval uzorkovanja {@value #AGENT_INTERVAL} s.
     */
    static String nodeEnv(NodeConfig node, ClusterConfig cluster, boolean spaasCaddy, int interval, int duInterval,
            String agentUrl) {
        StringBuilder sb = new StringBuilder()
                .append("SPAAS_BASE=").append(node.basePath()).append('\n')
                .append("SPAAS_NODE_IMAGE=").append(SpaasImages.node()).append('\n')
                .append("SPAAS_METRICS_INTERVAL=").append(agentUrl == null ? interval : AGENT_INTERVAL).append('\n')
                .append("SPAAS_METRICS_DU_INTERVAL=").append(duInterval).append('\n');
        if (agentUrl != null) {
            sb.append("SPAAS_NODE=").append(node.name()).append('\n')
                    .append("SPAAS_AGENT_URL=").append(agentUrl).append('\n');
        }
        if (spaasCaddy && node.name().equals(cluster.edgeNode())) {
            sb.append("SPAAS_CADDY_COMPOSE=").append(caddyCompose(node, cluster)).append('\n');
        }
        return sb.toString();
    }

    /** Radi li kontejner {@code container} i je li iz compose projekta {@code spaas-node}. */
    private static boolean running(NodeExecutor ex, String container) {
        ExecResult r = ex.exec("docker inspect --type container -f '{{.State.Running}} "
                + "{{index .Config.Labels \"com.docker.compose.project\"}}' " + container, TIMEOUT);
        return r.ok() && r.stdout().strip().equals("true " + NODE_PROJECT);
    }

    /**
     * Pokreće kolektor; neuspjeh uklanja samo njegov kontejner (ne ostaje u petlji ponovnog pokretanja) i pamti se uz
     * {@code key} (compose i {@code .env}): s istim ključem se ne pokušava ponovno.
     */
    private void startMetrics(NodeExecutor ex, String nodeName, String key) {
        MetricsFailure failed = metricsFailures.get(nodeName);
        if (failed != null && failed.key().equals(key)) {
            return;
        }
        ExecResult r = ex.exec(COMPOSE_UP + "metrics", TIMEOUT);
        if (r.ok()) {
            metricsFailures.remove(nodeName);
            return;
        }
        String error = "Kolektor metrika " + METRICS_CONTAINER + " na nodeu " + nodeName + " se nije pokrenuo: "
                + output(r);
        ExecResult rm = ex.exec(COMPOSE + " rm -fs metrics", TIMEOUT);
        if (!rm.ok()) {
            error += "; uklanjanje kontejnera nije uspjelo: " + output(rm);
        }
        metricsFailures.put(nodeName, new MetricsFailure(key, error));
        LOG.warn(error);
    }

    private record MetricsFailure(String key, String error) {}

    // ---- cilj kolektora na edgeu ----

    /** Zadnji viđeni (edge, direktorij Caddyja, preuzet, korisnikov) iz cluster.yml; null do prvog čitanja. */
    private volatile CollectorTarget collectorTarget;

    private record CollectorTarget(String edge, String caddyDir, boolean takenOver, boolean external) {}

    /**
     * Nakon usklađivanja s remoteom ({@code RepoWatcher}) i periodično iz {@code MetricsCollector} (i bez remotea),
     * izvan RepoLocka (pozivi su serijalizirani): ako se od zadnjeg poziva promijenio edge
     * node, direktorij spaas Caddyja ili stanje preuzimanja, {@code spaas-node} (ustvari samo {@code .env} i kolektor)
     * se u pozadini ponovno instalira na starom i novom edgeu, da kolektor ne čita zastarjelu ili tuđu Caddy putanju.
     * Prvi poziv samo pamti stanje. Nikad ne baca.
     *
     * @return nodeovi za ponovnu instalaciju (prazno: nema promjene)
     */
    public List<String> refreshCollectorTarget() {
        return refreshCollectorTarget(n -> Thread.ofVirtual().name("spaas-metrics-" + n).start(() -> installNode(n)));
    }

    /** Kao {@link #refreshCollectorTarget()}; {@code install} pokreće ponovnu instalaciju noda. */
    synchronized List<String> refreshCollectorTarget(java.util.function.Consumer<String> install) {
        CollectorTarget now;
        try {
            ClusterConfig c = git.read(RepoPaths.clusterYml())
                    .map(b -> RepoYaml.read(b, ClusterConfig.class)).orElse(null);
            if (c == null) return List.of();
            now = new CollectorTarget(c.edgeNode(), c.caddyDir(), c.caddy() != null && c.caddy().takenOver(),
                    c.externalCaddy());
        } catch (RuntimeException e) {
            LOG.debugf("cluster.yml za cilj kolektora nije pročitan: %s", message(e));
            return List.of();
        }
        CollectorTarget before = collectorTarget;
        collectorTarget = now;
        if (before == null || before.equals(now)) return List.of();
        Set<String> nodes = new TreeSet<>();
        if (before.edge() != null) nodes.add(before.edge());
        if (now.edge() != null) nodes.add(now.edge());
        List<String> out = nodes.stream().filter(n -> ServiceName.isValid(n)
                && git.read(RepoPaths.nodeYml(n)).isPresent()).toList();
        out.forEach(install);
        return out;
    }

    private static String output(ExecResult r) {
        String err = r.stderr().strip();
        String out = err.isEmpty() ? r.stdout().strip() : err;
        return out.isEmpty() ? "izlaz " + r.exitCode() : out;
    }

    /**
     * Bash provjera nad {@code backups}: servisi čiji backup drži flock i servisi sa svježom oznakom vraćanja
     * ({@link BackupScript#RESTORE_MARKER}, vraćanje ili provjera vraćanja u tijeku, koji rade kroz
     * {@code docker exec spaas-node}). Ispisuje ih i izlazi s {@link #BACKUP_RUNNING_EXIT}.
     */
    static String busyCheck(String backups) {
        return "busy=''; for f in " + quote(backups) + "/*/.lock; do [ -e \"$f\" ] || continue; "
                + "if ! flock -n \"$f\" true; then d=\"${f%/.lock}\"; busy=\"$busy ${d##*/}\"; fi; done; "
                + "for f in " + quote(backups) + "/*/" + BackupScript.RESTORE_MARKER + "; do "
                + "if [ -n \"$(find \"$f\" -maxdepth 0 -mmin -" + BackupScript.RESTORE_MARKER_MAX_AGE_MINUTES
                + " 2>/dev/null)\" ]; then d=\"${f%/*}\"; busy=\"$busy ${d##*/}\"; fi; done; "
                + "if [ -n \"$busy\" ]; then echo $busy; exit " + BACKUP_RUNNING_EXIT + "; fi";
    }

    /** Izlaz provjere flockova kad backup radi; ostali neuspjesi provjere ne sprječavaju obnovu. */
    private static final int BACKUP_RUNNING_EXIT = 3;

    /**
     * {@code flock -n} na svakom {@code /backups/*}{@code /.lock} unutar {@code spaas-node}: zauzet lock znači da
     * backup tog servisa radi. Ako se provjera ne može izvesti (npr. kontejner se upravo ruši), obnova se ne blokira.
     */
    private static void requireNoBackupRunning(NodeExecutor ex) {
        ExecResult r = ex.exec("docker exec " + NODE_PROJECT + " bash -c " + quote(busyCheck(BACKUPS)), TIMEOUT);
        if (r.exitCode() == BACKUP_RUNNING_EXIT) {
            throw new IllegalStateException("spaas-node se ne obnavlja dok radi backup ili vraćanje servisa: "
                    + r.stdout().strip() + "; obnova se ponavlja pri sljedećoj instalaciji backupa na nodeu");
        }
        if (!r.ok()) {
            LOG.warnf("Provjera backupa u tijeku nije uspjela (%s), spaas-node se ipak obnavlja",
                    r.stderr().strip());
        }
    }

    /**
     * Image {@link SpaasImages#node()} mora postojati lokalno (skripte ga pokreću s {@code --pull never}): povlači se iz
     * registryja, a kad to ne uspije gradi se na nodeu iz ugrađenog build konteksta ({@code images/node}).
     */
    private void ensureNodeImage(NodeExecutor ex, String node) {
        ImageEnsure.Result r = ImageEnsure.ensure(ex, SpaasImages.node(), SpaasImages.NODE_CONTEXT_SHA256,
                BackupInstaller::nodeImageContext, line -> LOG.debug(line));
        if (r.outcome() != ImageEnsure.Outcome.PRESENT) {
            imageNotes.put(node, r.detail());
            LOG.infof("Image %s na %s: %s", SpaasImages.node(), node, r.detail());
        }
    }

    /**
     * Izbor imagea za jednokratne kontejnere na nodeu (vraćanje, SFTP održavanje), kao naredbe ljuske koje prethode
     * {@code docker run … }{@link #nodeImageRef()}: {@link SpaasImages#node()} kad postoji, inače
     * {@code SPAAS_NODE_IMAGE} iz {@value #NODE_DOTENV} (datoteka koju piše spaas) — samo ime spaas-node imagea koje na
     * nodeu postoji (node koji još nije prešao na novi image, npr. {@code spaas/node:0.5.0}). Ti kontejneri dobivaju
     * vjerodajnice backupa, pa image tuđeg kontejnera istog imena nikad ne dolazi u obzir. Bez imagea: jasna greška i
     * izlaz 1 (docker run se ne izvodi).
     */
    public static String nodeImageSelect() {
        return nodeImageSelect(NODE_DOTENV);
    }

    static String nodeImageSelect(String dotenv) {
        return "spaas_img=" + quote(SpaasImages.node()) + "; docker image inspect \"$spaas_img\" >/dev/null 2>&1"
                + " || spaas_img=$(sed -n 's/^SPAAS_NODE_IMAGE=//p' " + quote(dotenv) + " 2>/dev/null"
                + " | grep -Ex '([a-z0-9.:_-]+/)*spaas[/-]node:[A-Za-z0-9._-]+' | head -n 1); [ -n \"$spaas_img\" ]"
                + " && docker image inspect \"$spaas_img\" >/dev/null 2>&1 || { echo 'spaas-node image nije na nodeu ("
                + SpaasImages.node() + " ni SPAAS_NODE_IMAGE iz " + dotenv + ")' >&2; exit 1; }; ";
    }

    /** Image koji je odabrao {@link #nodeImageSelect()}. */
    public static String nodeImageRef() {
        return "\"$spaas_img\"";
    }

    /** Build kontekst {@code images/node} iz resursa kontrolera. */
    public static Map<String, byte[]> nodeImageContext() {
        Map<String, byte[]> out = new java.util.LinkedHashMap<>();
        for (String f : List.of("Dockerfile", "entrypoint.sh", "spaas-metrics", "spaas-self-upgrade")) {
            out.put(f, resource(NODE_IMAGE_RESOURCE + "/" + f));
        }
        return out;
    }

    /**
     * Radi li {@code spaas-node} na nodeu s imageom različitim od {@link SpaasImages#node()} (npr.
     * {@code spaas/node:0.5.0} nakon nadogradnje kontrolera): {@code SPAAS_NODE_IMAGE} iz {@value #NODE_DOTENV}.
     * Bez te datoteke: true (spaas-node nije instaliran). Baca kad node nije dostupan.
     */
    public boolean nodeImageOutdated(String node) {
        try (NodeExecutor ex = executors.forNode(node)) {
            Optional<byte[]> env = ex.read(NODE_DOTENV);
            if (env.isEmpty()) return true;
            String image = new String(env.get(), StandardCharsets.UTF_8).lines()
                    .filter(l -> l.startsWith("SPAAS_NODE_IMAGE=")).map(l -> l.substring("SPAAS_NODE_IMAGE=".length()))
                    .map(String::strip).findFirst().orElse("");
            return !image.equals(SpaasImages.node());
        }
    }

    private void installOne(NodeExecutor ex, Inputs in, ServiceSpec spec, Map<String, String> lines) {
        String svc = spec.name();
        String base = in.node().basePath();
        String script;
        String cron;
        try {
            byte[] compose = in.composes().get(svc);
            if (compose == null) {
                throw new IllegalArgumentException("U repou nedostaje compose.yml");
            }
            String target = in.cluster().backup() == null ? null : in.cluster().backup().url();
            BackupPlan plan = BackupPlanner.plan(spec, ComposeFile.parse(compose), in.cluster(), in.node(),
                    in.commit(), target);
            script = BackupScript.render(plan, base);
            ScriptSyntax.check(script);
            cron = schedule(ex, spec, base, lines.get(svc));
        } catch (RuntimeException e) {
            // postojeća skripta i redak crontaba ostaju
            record(svc, "Plan backupa za " + svc + " nije valjan, ostaje prethodna skripta: " + message(e), e);
            return;
        }
        try {
            must(ex, "mkdir -p " + quote(ETC_BACKUP + "/" + svc) + " " + quote(BACKUPS + "/" + svc));
            byte[] envAge = in.envAges().get(svc);
            if (envAge != null) {
                ex.write(ETC_BACKUP + "/" + svc + "/env.age", envAge, "600");
            }
            byte[] pass = in.passwords().get(svc);
            if (pass != null) {
                ex.write(ETC_RESTIC + "/" + svc + ".pass", crypto.decrypt(pass, identity.get()), "600");
            }
            ex.write(scriptPath(svc), script.getBytes(StandardCharsets.UTF_8), "700");
            lines.put(svc, cronLine(svc, cron));
        } catch (RuntimeException e) {
            record(svc, "Instalacija backupa za " + svc + " nije uspjela: " + message(e), e);
            return;
        }
        String passError = in.passwordErrors().get(svc);
        if (passError != null) {
            record(svc, passError, null);
        } else {
            errors.remove(svc);
        }
    }

    /**
     * Bez izričitog rasporeda i s postojećim retkom koji je jedan od zadanih (s pomakom) zadržava se taj redak, bez
     * {@code du} (odluka 6 h / 3 h se ne mjeri pri svakom spremanju).
     */
    private String schedule(NodeExecutor ex, ServiceSpec spec, String base, String existingLine) {
        String svc = spec.name();
        int offset = minuteOffset(svc);
        String s = spec.backup() == null ? null : spec.backup().schedule();
        if (s == null || s.isBlank()) {
            if (existingLine != null) {
                String[] f = existingLine.split(" ", 6);
                String expr = f.length == 6 ? String.join(" ", Arrays.copyOf(f, 5)) : "";
                if (expr.equals(withOffset(SCHEDULE_SMALL, offset)) || expr.equals(withOffset(SCHEDULE_LARGE, offset))) {
                    return expr;
                }
            }
            s = dataBytes(ex, base + "/" + svc + "/_data") >= LARGE_DATA_BYTES ? SCHEDULE_LARGE : SCHEDULE_SMALL;
        }
        return withOffset(s, offset);
    }

    /** Veličina direktorija ili 0 kad {@code du} ne uspije. */
    private static long dataBytes(NodeExecutor ex, String dir) {
        try {
            ExecResult r = ex.exec("du -sb " + quote(dir), DU_TIMEOUT);
            if (r.ok()) {
                String first = r.stdout().strip().split("\\s+", 2)[0];
                return Long.parseLong(first);
            }
        } catch (RuntimeException e) {
            LOG.debugf("du za %s nije uspio: %s", dir, e.getMessage());
        }
        return 0;
    }

    /** Redovi crontaba po servisu (iz putanje skripte); nepoznati redovi se ne prenose. */
    private static Map<String, String> readCrontab(NodeExecutor ex) {
        return ex.read(CRONTAB).map(BackupInstaller::crontabLines).orElseGet(TreeMap::new);
    }

    private static Map<String, String> crontabLines(byte[] content) {
        Map<String, String> out = new TreeMap<>();
        new String(content, StandardCharsets.UTF_8).lines().forEach(l -> {
            Matcher m = CRON_LINE.matcher(l);
            if (m.matches() && ServiceName.isValid(m.group(1))) {
                out.put(m.group(1), l);
            }
        });
        return out;
    }

    private static void writeCrontab(NodeExecutor ex, String node, Map<String, String> lines) {
        byte[] content = crontab(node, lines);
        if (ex.read(CRONTAB).map(b -> Arrays.equals(b, content)).orElse(false)) {
            return;
        }
        ex.write(CRONTAB, content, "644");
    }

    private static byte[] crontab(String node, Map<String, String> lines) {
        StringBuilder sb = new StringBuilder("# Raspored backupa noda ").append(node)
                .append(". Generirao spaas; ne uređivati ručno.\n");
        new TreeMap<>(lines).values().forEach(l -> sb.append(l).append('\n'));
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static String cronLine(String svc, String cron) {
        return cron + " " + scriptPath(svc) + " >> " + BACKUPS + "/" + svc + "/backup.log 2>&1";
    }

    // ---- usporedba (drift noda) ----

    /** Putanja generirane skripte backupa servisa na nodeu. */
    public static String scriptPath(String svc) {
        return ETC_BACKUP + "/" + svc + ".sh";
    }

    /** Crontab {@code spaas-node} na nodeu. */
    public static final String NODE_CRONTAB = CRONTAB;
    /** Direktorij generiranih skripti backupa na nodeu. */
    public static final String SCRIPT_DIR = ETC_BACKUP;

    /**
     * Servisi čija skripta ({@code <svc>.sh} iz {@code names}, imena datoteka u {@link #SCRIPT_DIR}) ostaje na nodeu,
     * a servis nije usklađeni servis tog noda (obrisan, premješten ili preuzet; uklanjanje nije uspjelo).
     */
    public static Set<String> leftoverScripts(ClusterState state, String nodeName, java.util.Collection<String> names) {
        Set<String> out = new TreeSet<>();
        for (String n : names) {
            if (!n.endsWith(".sh")) continue;
            String svc = n.substring(0, n.length() - 3);
            if (!ServiceName.isValid(svc)) continue;
            ServiceSpec s = state.services().get(svc);
            if (s == null || !nodeName.equals(s.node()) || !s.isManaged()) out.add(svc);
        }
        return out;
    }

    private static final Pattern COMMIT_LINE = Pattern.compile("(?m)^COMMIT=.*$");

    /**
     * Generirane datoteke koje bi instalacija upravo zapisala na node {@code nodeName} prema gitu {@code state}
     * (putanja → bajtovi), za usporedbu s nodeom (drift noda): skripta {@code /etc/spaas/backup/<svc>.sh} svakog
     * usklađenog servisa noda i crontab {@value #CRONTAB}. Bez SSH-a; {@code onNode} čita trenutne datoteke noda:
     * <ul>
     *   <li>redak {@code COMMIT=} skripte se uzima s noda (skripta pamti commit zadnje instalacije tog servisa, a
     *       ostali commitovi je ne obnavljaju);</li>
     *   <li>servis bez izričitog rasporeda zadržava zadani redak crontaba s noda (6 h ili 3 h prema veličini
     *       {@code _data}); bez njega se očekuje raspored od 6 h;</li>
     *   <li>servis čiji plan nije valjan nema očekivanu skriptu (instalacija ostavlja postojeću), a njegov redak
     *       crontaba ostaje kakav je;</li>
     *   <li>node bez usklađenih servisa i bez crontaba nema što usporediti.</li>
     * </ul>
     *
     * <p>Ne uspoređuje se (namjerno ili zasad): izmjena samo retka {@code COMMIT=}, {@code /etc/spaas/node/compose.yml}
     * i {@code .env} kontejnera {@code spaas-node}, {@code node.env}, lozinke i {@code env.age} (tajne), te ostali
     * redovi crontaba koji ne pokreću skriptu backupa (instalacija ih ionako ne prenosi). Skripte servisa kojih na
     * nodeu više nema traži pozivatelj ({@link #leftoverScripts}).
     */
    public Map<String, byte[]> expectedNodeFiles(ClusterState state, String nodeName,
            Function<String, Optional<byte[]>> onNode) {
        return expectedNodeFiles(state, nodeName, onNode, Set.of());
    }

    /**
     * Kao {@link #expectedNodeFiles(ClusterState, String, Function)}; servisi iz {@code keepOnNode} (samo commitani ili
     * s neuspjelom primjenom: na nodeu radi stanje prije gita) nemaju očekivanu skriptu, a njihov redak crontaba ostaje
     * kakav je na nodeu, kao što ih ostavlja i {@link #installNode(String, JobStep, Set)}.
     */
    public Map<String, byte[]> expectedNodeFiles(ClusterState state, String nodeName,
            Function<String, Optional<byte[]>> onNode, Set<String> keepOnNode) {
        NodeConfig node = state.nodes().get(nodeName);
        if (node == null) {
            throw new IllegalStateException("Node ne postoji u nodes/: " + nodeName);
        }
        Map<String, String> existing = new TreeMap<>();
        Optional<byte[]> currentCrontab = onNode.apply(CRONTAB);
        currentCrontab.ifPresent(b -> existing.putAll(crontabLines(b)));
        Map<String, byte[]> out = new LinkedHashMap<>();
        Map<String, String> lines = new TreeMap<>();
        String target = state.cluster().backup() == null ? null : state.cluster().backup().url();
        for (ServiceSpec s : state.services().values()) {
            if (!nodeName.equals(s.node()) || !s.isManaged()) {
                continue;
            }
            String svc = s.name();
            String rendered;
            String cron;
            try {
                if (keepOnNode.contains(svc)) {
                    throw new IllegalStateException("stanje noda je prije gita");
                }
                byte[] compose = state.compose(svc);
                if (compose == null) {
                    throw new IllegalArgumentException("U repou nedostaje compose.yml");
                }
                BackupPlan plan = BackupPlanner.plan(s, ComposeFile.parse(compose), state.cluster(), node, "",
                        target);
                rendered = BackupScript.render(plan, node.basePath());
                // kao instalacija: skripta koja ne prolazi bash -n se ne instalira, pa nije ni očekivana
                ScriptSyntax.check(rendered);
                cron = expectedSchedule(s, existing.get(svc));
            } catch (RuntimeException e) {
                // instalacija ostavlja postojeću skriptu i redak
                if (existing.containsKey(svc)) lines.put(svc, existing.get(svc));
                continue;
            }
            Optional<byte[]> script = onNode.apply(scriptPath(svc));
            String commitLine = script.map(b -> {
                Matcher m = COMMIT_LINE.matcher(new String(b, StandardCharsets.UTF_8));
                return m.find() ? m.group() : null;
            }).orElse(null);
            if (commitLine != null) {
                rendered = COMMIT_LINE.matcher(rendered).replaceFirst(Matcher.quoteReplacement(commitLine));
            }
            out.put(scriptPath(svc), rendered.getBytes(StandardCharsets.UTF_8));
            lines.put(svc, cronLine(svc, cron));
        }
        if (!lines.isEmpty() || currentCrontab.isPresent()) {
            out.put(CRONTAB, crontab(nodeName, lines));
        }
        return out;
    }

    /** Kao {@link #schedule}, bez {@code du}: zadani raspored s noda ili 6 h. */
    private static String expectedSchedule(ServiceSpec spec, String existingLine) {
        int offset = minuteOffset(spec.name());
        String s = spec.backup() == null ? null : spec.backup().schedule();
        if (s != null && !s.isBlank()) {
            return withOffset(s, offset);
        }
        if (existingLine != null) {
            String[] f = existingLine.split(" ", 6);
            String expr = f.length == 6 ? String.join(" ", Arrays.copyOf(f, 5)) : "";
            if (expr.equals(withOffset(SCHEDULE_LARGE, offset))) {
                return expr;
            }
        }
        return withOffset(SCHEDULE_SMALL, offset);
    }

    /** Raste pri početku i kraju svake instalacije i uklanjanja na nodeu (provjera drifta usred instalacije). */
    public long installGeneration() {
        return installGeneration.get();
    }

    /** Je li se na nodeu instaliralo ili uklanjalo nakon generacije {@code since}. */
    public boolean installedSince(String node, long since) {
        return installedAt.getOrDefault(node, 0L) > since;
    }

    private void touchNode(String node) {
        installedAt.put(node, installGeneration.incrementAndGet());
    }

    private final java.util.concurrent.atomic.AtomicLong installGeneration =
            new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, Long> installedAt = new ConcurrentHashMap<>();

    /** Instalira li se backup na node upravo sada (skripte i crontab se mijenjaju). */
    public boolean installing(String node) {
        ReentrantLock lock = nodeLocks.get(node);
        return lock != null && lock.isLocked();
    }

    private static byte[] resource(String name) {
        try (InputStream in = BackupInstaller.class.getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("U kontroleru nedostaje " + name);
            }
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void must(NodeExecutor ex, String command) {
        must(ex, command, TIMEOUT);
    }

    private static void must(NodeExecutor ex, String command, Duration timeout) {
        ExecResult r = ex.exec(command, timeout);
        if (!r.ok()) {
            String err = r.stderr().strip();
            throw new IllegalStateException(command + ": " + (err.isEmpty() ? r.stdout().strip() : err));
        }
    }

    private void record(String key, String error, RuntimeException e) {
        errors.put(key, error);
        LOG.warn(error);
        if (e != null) {
            LOG.debug(error, e);
        }
    }

    private static String message(RuntimeException e) {
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    // ---- raspored ----

    /** Stabilan pomak minute 0–9 iz imena servisa (CRC32), da se backupi servisa ne pokreću u istoj minuti. */
    static int minuteOffset(String svc) {
        CRC32 crc = new CRC32();
        crc.update(svc.getBytes(StandardCharsets.UTF_8));
        return (int) (crc.getValue() % 10);
    }

    private static final Map<String, String> MACROS = Map.of(
            "@hourly", "0 * * * *",
            "@daily", "0 0 * * *",
            "@midnight", "0 0 * * *",
            "@weekly", "0 0 * * 0",
            "@monthly", "0 0 1 * *",
            "@yearly", "0 0 1 1 *",
            "@annually", "0 0 1 1 *");
    private static final int[][] RANGES = {{0, 59}, {0, 23}, {1, 31}, {1, 12}, {0, 7}};
    private static final List<String> MONTHS =
            List.of("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec");
    private static final List<String> DAYS = List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat");
    private static final Pattern ITEM = Pattern.compile("(\\*|[0-9]{1,2}(?:-[0-9]{1,2})?|[A-Za-z]{3}(?:-[A-Za-z]{3})?)"
            + "(?:/([0-9]{1,2}))?");

    /**
     * Provjereni izraz s 5 polja (makroi {@code @daily} itd. pretvaraju se u 5 polja) s pomakom minute:
     * <ul>
     *   <li>broj: {@code (minuta + pomak) mod 60};</li>
     *   <li><code>*&#47;n</code>: {@code p-59/n} uz {@code p = pomak mod n} (ostaje <code>*&#47;n</code> kad je p 0);</li>
     *   <li>{@code *}, popisi i rasponi: bez pomaka.</li>
     * </ul>
     *
     * @throws IllegalArgumentException neispravan raspored (crontab bi inače mogao srušiti supercronic)
     */
    static String withOffset(String cron, int offset) {
        String expr = cron.strip();
        expr = MACROS.getOrDefault(expr.toLowerCase(Locale.ROOT), expr);
        String[] f = expr.split("[ \t]+");
        if (expr.contains("\n") || expr.contains("\r") || f.length != 5) {
            throw invalidSchedule(cron, "očekuje se 5 polja (minuta sat dan mjesec dan-u-tjednu)");
        }
        for (int i = 0; i < 5; i++) {
            validateField(cron, f[i], i);
        }
        f[0] = offsetMinute(f[0], offset);
        return String.join(" ", f);
    }

    private static String offsetMinute(String minute, int offset) {
        if (minute.matches("[0-9]{1,2}")) {
            return String.valueOf((Integer.parseInt(minute) + offset) % 60);
        }
        Matcher m = Pattern.compile("\\*/([0-9]{1,2})").matcher(minute);
        if (m.matches()) {
            int step = Integer.parseInt(m.group(1));
            int start = offset % step;
            return start == 0 ? minute : start + "-59/" + step;
        }
        return minute;
    }

    private static void validateField(String cron, String field, int index) {
        for (String item : field.split(",", -1)) {
            Matcher m = ITEM.matcher(item);
            if (!m.matches()) {
                throw invalidSchedule(cron, "neispravno polje " + field);
            }
            int min = RANGES[index][0];
            int max = RANGES[index][1];
            if (m.group(2) != null) {
                int step = Integer.parseInt(m.group(2));
                if (step == 0 || step > max - min) {
                    throw invalidSchedule(cron, "korak " + step + " mora biti između 1 i " + (max - min));
                }
            }
            if (m.group(1).equals("*")) {
                continue;
            }
            String[] parts = m.group(1).split("-");
            int[] values = new int[parts.length];
            for (int i = 0; i < parts.length; i++) {
                values[i] = value(cron, parts[i], index);
                if (values[i] < min || values[i] > max) {
                    throw invalidSchedule(cron, "vrijednost " + parts[i] + " izvan raspona " + min + "-" + max);
                }
            }
            if (values.length == 2 && values[0] > values[1]) {
                throw invalidSchedule(cron, "obrnut raspon " + m.group(1));
            }
        }
    }

    /** Broj ili ime mjeseca (1–12) / dana u tjednu (0–6). */
    private static int value(String cron, String part, int index) {
        if (!Character.isLetter(part.charAt(0))) {
            return Integer.parseInt(part);
        }
        String name = part.toLowerCase(Locale.ROOT);
        if (index == 3 && MONTHS.contains(name)) {
            return MONTHS.indexOf(name) + 1;
        }
        if (index == 4 && DAYS.contains(name)) {
            return DAYS.indexOf(name);
        }
        throw invalidSchedule(cron, "nepoznato ime " + part);
    }

    private static IllegalArgumentException invalidSchedule(String cron, String why) {
        return new IllegalArgumentException("Neispravan raspored backupa [" + cron.strip() + "]: " + why);
    }
}
