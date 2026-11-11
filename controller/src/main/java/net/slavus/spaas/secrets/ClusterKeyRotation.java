package net.slavus.spaas.secrets;

import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.SyncResult;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.jboss.logging.Logger;

/**
 * Rotacija ključa klastera kao posao (spec §14):
 * <ol>
 *   <li>„novi ključ“: {@link AgeKeys#generate()} u {@code age.key.next} (0600, fsync) prije ikakvog šifriranja;</li>
 *   <li>„ponovno šifriranje“: {@link ReencryptService#reencryptAll} za novi ključ klastera i iste recovery ključeve,
 *       jedan commit s pushom, pod RepoLockom;</li>
 *   <li>„zamjena ključa“: pod istim RepoLockom stari ključ ide u {@code retired/<yyyyMMdd-HHmmss>.key}, novi postaje
 *       {@code age.key} ({@link AgeIdentity#promoteNext}).</li>
 * </ol>
 * Nakon toga se osvježavaju kopije {@code env.age} na nodeovima (backup), izvan RepoLocka. Nodeovi inače dobivaju samo
 * dešifrirane tajne pa ih rotacija ne dira.
 *
 * <p>Kad korak 2 ne uspije, odluka ovisi o tome je li commit rotacije na remoteu ({@link #reconcile}): odbijen push ili
 * greška prije commita brišu {@code age.key.next}; push koji je stigao na remote unatoč grešci dovršava zamjenu; ako
 * se remote ne može ni dohvatiti, {@code age.key.next} ostaje (ne smije se izgubiti ključ za koji je možda šifriran
 * HEAD) do usklađivanja pri pokretanju ili sljedeće rotacije. Isto usklađivanje se radi pri pokretanju kontrolera,
 * prije ostalih poslova.
 */
@ApplicationScoped
public class ClusterKeyRotation {

    public static final String AUDIT_ROTATED = "ključ klastera rotiran";
    public static final String AUDIT_RECOVERED = "rotacija dovršena pri pokretanju";
    public static final String AUDIT_DISCARDED = "nedovršena rotacija odbačena";
    public static final String PENDING = "ROTATION_PENDING";
    public static final String RUNNING = "ROTATION_RUNNING";
    static final String TITLE = "Rotacija ključa klastera";
    static final String MESSAGE = "tajne: rotacija ključa klastera";
    private static final Logger LOG = Logger.getLogger(ClusterKeyRotation.class);

    private final GitStore git;
    private final AgeIdentity identity;
    private final ReencryptService reencrypt;
    private final JobService jobs;
    private final Audit audit;
    /** Osvježavanje kopija env.age na nodeovima; vraća grešku ili null. */
    private final Supplier<String> refreshNodes;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean();

    @Inject
    public ClusterKeyRotation(GitStore git, AgeIdentity identity, ReencryptService reencrypt, JobService jobs,
            Audit audit, BackupInstaller installer,
            @org.eclipse.microprofile.config.inject.ConfigProperty(name = "spaas.secrets.refresh-nodes",
                    defaultValue = "true") boolean refresh) {
        this(git, identity, reencrypt, jobs, audit, () -> {
            if (!refresh) return null;
            installer.installAll();
            Map<String, String> failed = installer.errors().entrySet().stream()
                    .filter(e -> e.getKey().startsWith(BackupInstaller.NODE_ERROR_PREFIX))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            return failed.isEmpty() ? null : String.join("; ", failed.values());
        }, Clock.systemUTC());
    }

    public ClusterKeyRotation(GitStore git, AgeIdentity identity, ReencryptService reencrypt, JobService jobs,
            Audit audit, Supplier<String> refreshNodes, Clock clock) {
        this.git = git;
        this.identity = identity;
        this.reencrypt = reencrypt;
        this.jobs = jobs;
        this.audit = audit;
        this.refreshNodes = refreshNodes;
        this.clock = clock;
    }

    /**
     * Provjerava potvrdu (ime klastera) i pokreće posao; vraća id posla.
     *
     * @throws ValidationException CONFIRM_MISMATCH, ROTATION_RUNNING, ROTATION_PENDING
     */
    public String start(String confirm, String user) {
        String name = RepoLock.run(() -> ClusterState.load(git).cluster().name());
        if (name == null || !name.equals(confirm)) {
            throw invalid("CONFIRM_MISMATCH", "Za rotaciju upiši ime klastera (" + name + ")");
        }
        if (!running.compareAndSet(false, true)) {
            throw invalid(RUNNING, "Rotacija ključa klastera je već u tijeku");
        }
        try {
            if (identity.hasNext() && reconcile(user) == AgeIdentity.Recovery.PENDING) {
                throw invalid(PENDING, "Prethodna rotacija nije usklađena (remote nedostupan); pokušaj ponovno kad"
                        + " remote bude dostupan");
            }
            return jobs.start(TITLE, user, job -> {
                try {
                    run(job, user);
                } finally {
                    running.set(false);
                }
            });
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    /** Koraci posla (vidi opis klase). */
    public void run(Job job, String user) {
        JobStep keyStep = job.step("novi ključ");
        AgeKeys.KeyPair fresh = AgeKeys.generate();
        identity.writeNext(fresh.identity());
        keyStep.ok(fresh.recipient());

        JobStep reStep = job.step("ponovno šifriranje");
        boolean swapped = RepoLock.run(() -> {
            String commit;
            try {
                List<Entry> current = reencrypt.currentEntries();
                List<Entry> next = new ArrayList<>();
                next.add(new Entry(RecipientsFile.CLUSTER_LABEL, fresh.recipient(), Kind.CLUSTER));
                current.stream().filter(e -> e.kind() == Kind.RECOVERY).forEach(next::add);
                commit = reencrypt.reencryptAll(next, fresh.identity(), MESSAGE, user, CommitSource.JOB);
            } catch (RuntimeException e) {
                return afterFailure(job, reStep, e, user, fresh.recipient());
            }
            reStep.ok(commit);
            JobStep swap = job.step("zamjena ključa");
            identity.promoteNext(clock.instant());
            swap.ok("stari ključ je u " + AgeIdentity.RETIRED_DIR + "/ (samo za čitanje povijesti)");
            audit.record(user, AUDIT_ROTATED, fresh.recipient() + " " + commit);
            return true;
        });
        if (!swapped) return;

        // izvan RepoLocka: SSH na nodeove
        JobStep nodes = job.step("osvježavanje kopija na nodeovima");
        try {
            String error = refreshNodes.get();
            // rotacija je gotova; kopija env.age na nodeu je za stari ključ dok se instalacija ne ponovi
            nodes.ok(error == null ? "env.age za backup na svim nodeovima" : "upozorenje: " + error);
        } catch (RuntimeException e) {
            nodes.ok("upozorenje: " + e.getMessage());
        }
    }

    /** Korak 2 nije uspio: usklađivanje prema remoteu; vraća je li zamjena ipak dovršena. Pod RepoLockom. */
    private boolean afterFailure(Job job, JobStep reStep, RuntimeException e, String user, String recipient) {
        String reason = e instanceof ConflictException ? "push odbijen: remote je ispred" : e.getMessage();
        AgeIdentity.Recovery outcome;
        try {
            outcome = reconcile(user);
        } catch (RuntimeException r) {
            LOG.error("Usklađivanje nakon neuspjele rotacije nije uspjelo", r);
            outcome = AgeIdentity.Recovery.PENDING;
        }
        switch (outcome) {
            case PROMOTED -> {
                reStep.ok("commit je na remoteu unatoč grešci (" + reason + ")");
                job.step("zamjena ključa").ok("stari ključ je u " + AgeIdentity.RETIRED_DIR + "/");
                audit.record(user, AUDIT_ROTATED, recipient);
                return true;
            }
            case PENDING -> reStep.fail(reason + "; ishod pusha nije poznat (remote nedostupan), novi ključ ostaje u "
                    + AgeIdentity.NEXT + " do usklađivanja");
            default -> reStep.fail(reason + "; ništa nije promijenjeno, trenutni ključ ostaje");
        }
        return false;
    }

    // ---- usklađivanje ----

    void onStart(@Observes @Priority(10) StartupEvent ev) {
        try {
            if (identity.hasNext()) reconcile(Audit.SYSTEM_USER);
        } catch (RuntimeException e) {
            LOG.error("Usklađivanje nedovršene rotacije ključa klastera nije uspjelo", e);
        }
    }

    /**
     * Nedovršena rotacija ({@code age.key.next} postoji): pod RepoLockom dohvat s remotea, pa:
     * <ul>
     *   <li>lokalni HEAD ima novi ključ kao {@code # cluster} (pad nakon commita): push (ako ga remote još nema), pa
     *       zamjena ključa; ako remote odbije push (razišao se), lokalni commit se odbacuje i novi ključ se briše;</li>
     *   <li>inače: uz uspješan dohvat novi ključ se briše (commit nije stigao), a bez dohvata ostaje.</li>
     * </ul>
     */
    public AgeIdentity.Recovery reconcile(String user) {
        return RepoLock.run(() -> {
            if (!identity.hasNext()) return AgeIdentity.Recovery.NONE;
            String nextRecipient = identity.next().map(AgeIdentity::recipientOf).orElse(null);
            boolean fetched;
            try {
                SyncResult sync = git.fetchAndFastForward();
                if (sync.diverged() && nextRecipient != null && nextRecipient.equals(headCluster())) {
                    // commit rotacije je samo lokalno, a remote je otišao dalje: nije stigao i neće
                    SyncResult reset = git.resetToRemote();
                    LOG.warnf("Commit rotacije %s nije na remoteu (razišli su se); odbačen", reset.oldHead());
                }
                fetched = true;
            } catch (RuntimeException e) {
                LOG.warnf("Dohvat s remotea pri usklađivanju rotacije nije uspio: %s", e.getMessage());
                fetched = false;
            }
            if (nextRecipient != null && nextRecipient.equals(headCluster()) && fetched) {
                try {
                    git.push();
                } catch (PushRejectedException e) {
                    SyncResult reset = git.resetToRemote();
                    LOG.warnf("Push commita rotacije odbijen; odbačen %s", reset.oldHead());
                } catch (RuntimeException e) {
                    // lokalni HEAD ga ima i čitači ga trebaju; push ponavlja sljedeći commit
                    LOG.warnf("Push commita rotacije nije uspio (%s); zamjena se dovršava", e.getMessage());
                }
            }
            String head = headCluster();
            AgeIdentity.Recovery outcome = identity.recoverOnStartup(head, fetched, clock.instant());
            switch (outcome) {
                case PROMOTED -> {
                    audit.record(user, AUDIT_RECOVERED, head);
                    LOG.infof("Rotacija ključa klastera dovršena pri usklađivanju (%s)", head);
                }
                case DISCARDED -> {
                    audit.record(user, AUDIT_DISCARDED, nextRecipient == null ? AgeIdentity.NEXT : nextRecipient);
                    LOG.infof("Nedovršena rotacija ključa klastera odbačena");
                }
                case PENDING -> LOG.warn("Nedovršena rotacija ključa klastera čeka dostupan remote");
                default -> {}
            }
            return outcome;
        });
    }

    private String headCluster() {
        try {
            return RecipientsFile.cluster(RecipientsFile.read(git));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static ValidationException invalid(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
