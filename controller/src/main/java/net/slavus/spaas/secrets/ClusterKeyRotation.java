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
 * <p>Kad korak 2 ne uspije, odluka ovisi o tome je li commit rotacije potvrđeno na remoteu ({@link #reconcile}):
 * odbijen push ili greška prije commita odbacuju {@code age.key.next} u {@code retired/discarded-<ts>.key} (ključevi se
 * nikad ne brišu); push koji je stigao na remote unatoč grešci dovršava zamjenu; ako se remote ne može dohvatiti,
 * {@code age.key.next} ostaje i usklađuje se pri svakoj sinkronizaciji s remoteom i pri pokretanju. Dok postoji, svi
 * čitači HEAD-a dešifriraju svim ključevima ({@link KeyringAgeCrypto}).
 */
@ApplicationScoped
public class ClusterKeyRotation {

    public static final String AUDIT_ROTATED = "ključ klastera rotiran";
    public static final String AUDIT_RECOVERED = "rotacija dovršena pri pokretanju";
    public static final String AUDIT_DISCARDED = "nedovršena rotacija odbačena";
    public static final String PENDING = "ROTATION_PENDING";
    public static final String RUNNING = "ROTATION_RUNNING";
    public static final String ATTENTION = "key-rotation-pending";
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
    /** Zamjena nije uspjela, a novi ključ nije pronađen (pažnja klastera, error); trajno u {@link #SWAP_ERROR_FLAG}. */
    private volatile String swapError;
    /** Trajni zapis {@link #swapError} (preživi restart); null u testovima bez baze. */
    volatile net.slavus.spaas.auth.AuthFlags flags;
    static final String SWAP_ERROR_FLAG = "key-rotation-swap-error";

    @Inject
    public ClusterKeyRotation(GitStore git, AgeIdentity identity, ReencryptService reencrypt, JobService jobs,
            Audit audit, BackupInstaller installer, net.slavus.spaas.auth.AuthFlags flags,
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
        this.flags = flags;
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
    /** Posao rotacije koji upravo traje (za GUI nakon povratka na stranicu); prazno kad ga nema. */
    public java.util.Optional<String> runningJobId() {
        return jobs.runningJobs().stream().filter(j -> TITLE.equals(j.title()))
                .map(net.slavus.spaas.jobs.Job::id).findFirst();
    }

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
        AgeKeys.KeyPair fresh = AgeKeys.generate();
        // novi ključ, ponovno šifriranje i zamjena pod jednim RepoLockom: usklađivanje (watcher) ne smije vidjeti
        // age.key.next prije commita i odbaciti ga kao nedovršenu rotaciju
        boolean swapped = RepoLock.run(() -> {
            JobStep keyStep = job.step("novi ključ");
            identity.writeNext(fresh.identity());
            keyStep.ok(fresh.recipient());
            JobStep reStep = job.step("ponovno šifriranje");
            ReencryptService.Result result;
            try {
                // dohvat pa primatelji: novi popis se gradi iz istog HEAD-a koji se ponovno šifrira
                List<Entry> current = reencrypt.syncedEntries();
                List<Entry> next = new ArrayList<>();
                next.add(new Entry(RecipientsFile.CLUSTER_LABEL, fresh.recipient(), Kind.CLUSTER));
                current.stream().filter(e -> e.kind() == Kind.RECOVERY).forEach(next::add);
                result = reencrypt.reencryptAll(next, fresh.identity(), MESSAGE, user, CommitSource.JOB);
            } catch (RuntimeException e) {
                return afterFailure(job, reStep, e, user, fresh.recipient());
            }
            reStep.ok(result.commit() + (result.skipped().isEmpty() ? ""
                    : "; nisu tajne klastera, ostaju kakve jesu: " + String.join(", ", result.skipped())));
            // push je prošao: commit je potvrđeno na remoteu
            JobStep swap = job.step("zamjena ključa");
            try {
                promoteOrRestore(fresh);
            } catch (RuntimeException e) {
                // HEAD je za novi ključ, a čitači ga i dalje nalaze u age.key.next ili retired/ (KeyringAgeCrypto);
                // zamjenu ponavlja usklađivanje pri sljedećoj sinkronizaciji s remoteom i pri pokretanju
                LOG.error("Zamjena ključa klastera nije uspjela; ponavlja se pri sljedećoj sinkronizaciji", e);
                if (!identity.hasNext()) {
                    setSwapError("HEAD je šifriran za novi ključ klastera " + fresh.recipient() + ", ali on nije ni u "
                            + AgeIdentity.NEXT + " ni u " + AgeIdentity.RETIRED_DIR + "/; provjeri direktorij ključeva");
                }
                swap.fail("zamjena nije uspjela (" + e.getMessage() + "); ponavlja se pri sljedećoj sinkronizaciji,"
                        + " novi ključ je u " + AgeIdentity.NEXT);
                return false;
            }
            swap.ok("stari ključ je u " + AgeIdentity.RETIRED_DIR + "/ (samo za čitanje povijesti)");
            safeAudit(user, AUDIT_ROTATED, fresh.recipient() + " " + result.commit());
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
                safeAudit(user, AUDIT_ROTATED, recipient);
                return true;
            }
            case PENDING -> reStep.fail(reason + "; ishod pusha nije poznat (remote nedostupan), novi ključ ostaje u "
                    + AgeIdentity.NEXT + " i usklađuje se pri sljedećoj sinkronizaciji");
            default -> reStep.fail(reason + "; ništa nije promijenjeno, trenutni ključ ostaje");
        }
        return false;
    }

    // ---- usklađivanje ----

    void onStart(@Observes @Priority(10) StartupEvent ev) {
        reconcileIfPending();
    }

    /**
     * Usklađivanje kad postoji {@code age.key.next}; nikad ne baca. Zove se pri pokretanju i prije svakog kruga
     * praćenja remotea ({@code RepoWatcher}), pa se nedovršena zamjena ponavlja dok ne uspije.
     */
    public void reconcileIfPending() {
        // rotacija koja upravo radi sama vodi svoj age.key.next (i usklađuje ga nakon greške)
        if (running.get()) return;
        try {
            if (identity.hasNext()) reconcile(Audit.SYSTEM_USER);
        } catch (RuntimeException e) {
            LOG.error("Usklađivanje nedovršene rotacije ključa klastera nije uspjelo", e);
        }
    }

    /**
     * Nedovršena rotacija ({@code age.key.next} postoji), pod RepoLockom. Zamjena ključa se dovršava samo kad je commit
     * rotacije <b>potvrđeno na remoteu</b>: primatelj {@code # cluster} u commitu reference praćenja
     * ({@link GitStore#remoteHead()}, nakon dohvata ili pusha) je novi ključ.
     * <ul>
     *   <li>lokalni HEAD ima nepotvrđeni commit rotacije (pad između commita i pusha): uz dostupan remote push (pa
     *       potvrda); odbijen push ili nedostupan remote vraćaju lokalnu granu na referencu praćenja, a novi ključ
     *       ostaje (nedostupan remote) ili se odbacuje (odbijen push);</li>
     *   <li>potvrđen: zamjena; lokalna grana koja ga nema (nije se moglo dohvatiti) postavlja se na referencu
     *       praćenja;</li>
     *   <li>nije potvrđen, a dohvat je uspio: novi ključ se odbacuje u {@code retired/discarded-<ts>.key}; bez
     *       dohvata ostaje do sljedećeg pokušaja.</li>
     * </ul>
     * Nečitljiv {@code age.key.next} ostaje za ručnu provjeru (pažnja klastera), prazan se odbacuje.
     */
    public AgeIdentity.Recovery reconcile(String user) {
        return RepoLock.run(() -> {
            AgeIdentity.NextState state = identity.nextState();
            if (state == AgeIdentity.NextState.NONE) return AgeIdentity.Recovery.NONE;
            String nextRecipient = state == AgeIdentity.NextState.VALID
                    ? identity.next().map(AgeIdentity::recipientOf).orElse(null) : null;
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
            if (nextRecipient != null && !nextRecipient.equals(remoteCluster())
                    && nextRecipient.equals(headCluster())) {
                // lokalni commit rotacije koji remote (prema zadnjem dohvatu) nema
                if (fetched) {
                    try {
                        git.push();
                    } catch (PushRejectedException e) {
                        SyncResult reset = git.resetToRemote();
                        LOG.warnf("Push commita rotacije odbijen; odbačen %s", reset.oldHead());
                    } catch (RuntimeException e) {
                        LOG.warnf("Push commita rotacije nije uspio (%s); lokalna grana se vraća na remote",
                                e.getMessage());
                        resetToTracking();
                        fetched = false;
                    }
                } else {
                    // čitači HEAD-a rade s trenutnim ključem dok se ne zna je li commit stigao
                    resetToTracking();
                }
            }
            String confirmed = remoteCluster();
            AgeIdentity.Recovery outcome = identity.recoverOnStartup(confirmed, fetched, clock.instant());
            switch (outcome) {
                case PROMOTED -> {
                    clearSwapError();
                    if (!confirmed.equals(headCluster())) resetToTracking();
                    safeAudit(user, AUDIT_RECOVERED, confirmed);
                    LOG.infof("Rotacija ključa klastera dovršena pri usklađivanju (%s)", confirmed);
                }
                case DISCARDED -> {
                    safeAudit(user, AUDIT_DISCARDED, nextRecipient == null ? AgeIdentity.NEXT : nextRecipient);
                    LOG.infof("Nedovršena rotacija ključa klastera odbačena (ključ je u %s/)", AgeIdentity.RETIRED_DIR);
                }
                case PENDING -> LOG.warn("Nedovršena rotacija ključa klastera čeka dostupan remote ili ručnu provjeru");
                default -> {}
            }
            return outcome;
        });
    }

    /** Pažnja klastera dok rotacija nije usklađena. */
    public List<net.slavus.spaas.change.Attention> attention() {
        String error = swapError();
        if (error != null) {
            return List.of(new net.slavus.spaas.change.Attention(ATTENTION, "error", error));
        }
        return switch (identity.nextState()) {
            case NONE -> List.of();
            case INVALID -> List.of(new net.slavus.spaas.change.Attention(ATTENTION, "error", "Datoteka "
                    + AgeIdentity.NEXT + " u direktoriju ključeva nije čitljiv age ključ; kontroler je ne briše ni ne"
                    + " koristi. Provjeri je ručno (je li HEAD šifriran za nju) i premjesti je."));
            default -> List.of(new net.slavus.spaas.change.Attention(ATTENTION, "warn", "Rotacija ključa klastera"
                    + " nije dovršena (čeka potvrdu da je commit na remoteu); usklađuje se pri svakoj sinkronizaciji."));
        };
    }

    /**
     * Korak 3. Ako {@code age.key.next} u međuvremenu nije na mjestu (odbačen u {@code retired/}), a HEAD je šifriran
     * za taj ključ, ključ se vraća iz {@code retired/} pa se zamjena dovršava.
     */
    private void promoteOrRestore(AgeKeys.KeyPair fresh) {
        if (!identity.hasNext() && fresh.recipient().equals(headCluster())) {
            if (identity.restoreArchivedAsNext(fresh.recipient())) {
                LOG.warn("age.key.next je bio odbačen usred rotacije; vraćen iz retired/");
            }
        }
        identity.promoteNext(clock.instant());
        clearSwapError();
    }

    private void setSwapError(String message) {
        swapError = message;
        net.slavus.spaas.auth.AuthFlags f = flags;
        if (f == null) return;
        try {
            f.set(SWAP_ERROR_FLAG, message);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Greška zamjene ključa nije trajno zapisana");
        }
    }

    private void clearSwapError() {
        swapError = null;
        net.slavus.spaas.auth.AuthFlags f = flags;
        if (f == null) return;
        try {
            f.clear(SWAP_ERROR_FLAG);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Greška zamjene ključa nije obrisana iz baze");
        }
    }

    /** Zadnja neispravljena greška zamjene (memorija, inače baza: preživi restart). */
    private String swapError() {
        String e = swapError;
        if (e != null) return e;
        net.slavus.spaas.auth.AuthFlags f = flags;
        if (f == null) return null;
        try {
            return f.get(SWAP_ERROR_FLAG).orElse(null);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /** Audit nakon commita ili zamjene: greška zapisa se logira, a ishod (već u gitu i na disku) ostaje uspjeh. */
    private void safeAudit(String user, String action, String object) {
        try {
            audit.record(user, action, object);
        } catch (RuntimeException e) {
            LOG.errorf(e, "Audit „%s“ nije zapisan (%s)", action, object);
        }
    }

    /** Lokalna grana na referencu praćenja (bez mreže); ništa kad je nema. */
    private void resetToTracking() {
        String remote = git.remoteHead();
        if (remote != null) git.resetHard(remote);
    }

    /** {@code # cluster} u commitu reference praćenja (potvrđeno na remoteu) ili null. */
    private String remoteCluster() {
        String remote = git.remoteHead();
        if (remote == null) return null;
        try {
            return git.readAt(remote, net.slavus.spaas.change.Recipients.PATH)
                    .map(b -> RecipientsFile.cluster(RecipientsFile.parse(b))).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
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
