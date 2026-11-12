package net.slavus.spaas.secrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.secrets.RecipientsFile.Entry;
import net.slavus.spaas.secrets.RecipientsFile.Kind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ClusterKeyRotation}: novi ključ, ponovno šifriranje, zamjena ključa i oporavak nakon pada. */
class ClusterKeyRotationTest {

    static final Instant NOW = Instant.parse("2026-11-11T10:20:30Z");

    @TempDir
    Path tmp;

    KeyTestRepo repo;
    JobService jobs;
    ReencryptService reencrypt;
    final AtomicInteger refreshed = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        repo = new KeyTestRepo(tmp);
        jobs = new JobService(repo.auditLog);
        reencrypt = new ReencryptService(repo.git, repo.crypto, repo.identity, repo.auditLog);
    }

    private ClusterKeyRotation rotation(AgeIdentity identity) {
        ReencryptService r = identity == repo.identity ? reencrypt
                : new ReencryptService(repo.git, repo.crypto, identity, repo.auditLog);
        return new ClusterKeyRotation(repo.git, identity, r, jobs, repo.auditLog, () -> {
            refreshed.incrementAndGet();
            return null;
        }, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private Job await(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(30)), "posao nije završio");
        return job;
    }

    private String keyFile(String name) throws Exception {
        return Files.readString(repo.keys.resolve(name)).strip();
    }

    private List<Path> retired() throws Exception {
        Path dir = repo.keys.resolve(AgeIdentity.RETIRED_DIR);
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> s = Files.list(dir)) {
            return s.sorted().toList();
        }
    }

    @Test
    void rotateSwapsKeyAndRetiresOld() throws Exception {
        // promjena .env-a prije rotacije: povijest je i dalje vidljiva
        repo.git.fetchAndFastForward();
        RepoLock.run(() -> CommitPush.run(CommitSource.GUI, repo.git, repo.git.head(),
                Map.of("services/alfa/.env.age", repo.encrypt("A=2\nPASSWORD=alfa-tajna\n")), Set.of(),
                "alfa: A", "ivo"));
        String oldHead = repo.git.head();
        String oldKey = repo.cluster.identity();

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertEquals(List.of("novi ključ", "ponovno šifriranje", "zamjena ključa", "osvježavanje kopija na nodeovima"),
                job.snapshot().steps().stream().map(Job.StepView::name).toList());
        String newKey = keyFile(AgeIdentity.CURRENT);
        assertNotEquals(oldKey, newKey);
        assertEquals(newKey, repo.identity.current(), "identitet je ponovno učitan");
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        List<Path> retired = retired();
        assertEquals(1, retired.size(), retired.toString());
        assertEquals("20261111-102030.key", retired.getFirst().getFileName().toString());
        assertEquals(oldKey, Files.readString(retired.getFirst()).strip());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(retired.getFirst())));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(repo.keys.resolve(AgeIdentity.CURRENT))));

        JGitStore remote = repo.remote();
        assertEquals(oldHead, remote.log(2, null).get(1).id(), "jedan commit");
        assertEquals(List.of(
                new Entry("cluster", AgeIdentity.recipientOf(newKey), Kind.CLUSTER),
                new Entry("papir", repo.paper.recipient(), Kind.RECOVERY)), RecipientsFile.read(remote));
        for (var e : KeyTestRepo.PLAIN.entrySet()) {
            String plain = e.getKey().equals("services/alfa/.env.age") ? "A=2\nPASSWORD=alfa-tajna\n" : e.getValue();
            byte[] cipher = remote.read(e.getKey()).orElseThrow();
            assertEquals(plain, repo.text(repo.crypto.decrypt(cipher, newKey)), e.getKey());
            assertEquals(plain, repo.text(repo.crypto.decrypt(cipher, repo.paper.identity())), e.getKey());
            assertThrows(IllegalStateException.class, () -> repo.crypto.decrypt(cipher, oldKey), e.getKey());
            // stari commit čita umirovljeni ključ
            byte[] before = remote.readAt(oldHead, e.getKey()).orElseThrow();
            assertEquals(plain, repo.text(repo.crypto.decryptAny(before, repo.identity.all())), e.getKey());
        }
        EnvHistory history = new EnvHistory(remote, c -> repo.crypto.decryptAny(c, repo.identity.all()), 100);
        assertEquals("ivo", history.forService("alfa").get("A").author(), "promjena prije rotacije");
        assertEquals(1, refreshed.get(), "kopije env.age na nodeovima se osvježavaju");
        assertTrue(repo.audit.stream().anyMatch(a -> a.startsWith("ana|" + ClusterKeyRotation.AUDIT_ROTATED + "|")),
                repo.audit.toString());
        assertTrue(repo.audit.stream().noneMatch(a -> a.contains(newKey) || a.contains(oldKey)), "ključ nikad u auditu");
        assertFalse(job.snapshot().log().contains(newKey), "ključ nikad u logu posla");
    }

    @Test
    void runningJobIdOnlyWhileRotationRuns() throws Exception {
        ClusterKeyRotation rotation = rotation(repo.identity);
        assertTrue(rotation.runningJobId().isEmpty());
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        jobs.start("Nešto drugo", "ana", j -> awaitLatch(release));
        String id = jobs.start(ClusterKeyRotation.TITLE, "ana", j -> awaitLatch(release));
        assertEquals(java.util.Optional.of(id), rotation.runningJobId());
        release.countDown();
        for (int i = 0; i < 200 && rotation.runningJobId().isPresent(); i++) {
            Thread.sleep(10);
        }
        assertTrue(rotation.runningJobId().isEmpty());
    }

    private static void awaitLatch(java.util.concurrent.CountDownLatch l) {
        try {
            l.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    void confirmationAndSingleRotation() {
        ValidationException e = assertThrows(ValidationException.class,
                () -> rotation(repo.identity).start("krivo", "ana"));
        assertEquals("CONFIRM_MISMATCH", e.violations().getFirst().code());
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
    }

    @Test
    void pushRejectedKeepsOldKey() throws Exception {
        String head = repo.git.head();
        repo.git.rejectPush = true;

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        assertEquals(repo.cluster.identity(), repo.identity.current());
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)), "novi ključ se odbacuje");
        // nikad se ne briše: premješten u retired/discarded-*.key
        List<Path> retired = retired();
        assertEquals(1, retired.size(), retired.toString());
        assertTrue(retired.getFirst().getFileName().toString().startsWith("discarded-20261111-102030"));
        assertEquals(head, repo.git.head());
        assertEquals(head, repo.remote().head());
        assertEquals(repo.cluster.recipient(), RecipientsFile.read(repo.git).getFirst().recipient());
        assertEquals(0, refreshed.get());
    }

    @Test
    void pushLandedThenConnectionDroppedStillSwaps() throws Exception {
        // remote je primio push, a veza je pukla prije odgovora: CommitPush vraća lokalnu granu, provjera ga dohvaća
        repo.git.afterPush = new IllegalStateException("Push nije uspio: veza prekinuta");

        Job job = await(rotation(repo.identity).start("test", "ana"));

        String newKey = keyFile(AgeIdentity.CURRENT);
        assertNotEquals(repo.cluster.identity(), newKey, job.snapshot().log());
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        byte[] cipher = repo.remote().read("secrets/ldap.age").orElseThrow();
        assertEquals("BIND_PASSWORD=ldap-tajna\n", repo.text(repo.crypto.decrypt(cipher, repo.identity.current())));
    }

    @Test
    void unknownPushOutcomeKeepsNextUntilReconciled() throws Exception {
        // push pukne i remote se ne može ni dohvatiti: ishod nije poznat, pa se novi ključ ne briše
        repo.git.pushError = new IllegalStateException("Push nije uspio: mreža");
        repo.git.beforePush = () -> repo.git.fetchError = new IllegalStateException("Dohvat nije uspio: mreža");

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.FAILED, job.status());
        assertTrue(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)), job.snapshot().log());
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        ValidationException pending = assertThrows(ValidationException.class,
                () -> rotation(repo.identity).start("test", "ana"));
        assertEquals(ClusterKeyRotation.PENDING, pending.violations().getFirst().code());

        // mreža se vratila: pokretanje usklađuje (commit nije stigao na remote, ključ se odbacuje)
        repo.git.fetchError = null;
        repo.git.beforePush = null;
        repo.git.pushError = null;
        assertEquals(AgeIdentity.Recovery.DISCARDED, rotation(repo.identity).reconcile("sustav"));
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
    }

    /** Korak 1 i 2 bez koraka 3, kao da je kontroler pao nakon commita. */
    private AgeKeys.KeyPair commitWithoutSwap(boolean push) {
        AgeKeys.KeyPair next = AgeKeys.generate();
        repo.identity.writeNext(next.identity());
        List<Entry> entries = List.of(new Entry("cluster", next.recipient(), Kind.CLUSTER),
                new Entry("papir", repo.paper.recipient(), Kind.RECOVERY));
        if (push) {
            reencrypt.reencryptAll(entries, next.identity(), "tajne: rotacija ključa klastera", "ana",
                    CommitSource.JOB);
        } else {
            // commit bez pusha: lokalno ga ostavlja samo pad između commita i pusha
            RepoLock.run(() -> repo.git.commit(Map.of(Recipients.PATH, RecipientsFile.write(entries)), Set.of(),
                    "tajne: rotacija ključa klastera", "ana"));
        }
        return next;
    }

    @Test
    void crashAfterCommitBeforeSwapRecoversOnStartup() throws Exception {
        AgeKeys.KeyPair next = commitWithoutSwap(true);
        // restart: novi bean čita ključeve s diska
        AgeIdentity fresh = new AgeIdentity(repo.keys);

        assertEquals(AgeIdentity.Recovery.PROMOTED, rotation(fresh).reconcile("sustav"));

        assertEquals(next.identity(), keyFile(AgeIdentity.CURRENT));
        assertEquals(next.identity(), fresh.current());
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.identity(), Files.readString(retired().getFirst()).strip());
        byte[] cipher = repo.remote().read("services/beta/.env.age").orElseThrow();
        assertEquals("B=2\n", repo.text(repo.crypto.decrypt(cipher, fresh.current())));
        assertTrue(repo.audit.contains("sustav|" + ClusterKeyRotation.AUDIT_RECOVERED + "|" + next.recipient()),
                repo.audit.toString());
    }

    @Test
    void crashBetweenCommitAndPushPushesThenSwaps() throws Exception {
        AgeKeys.KeyPair next = commitWithoutSwap(false);
        String local = repo.git.head();
        assertNotEquals(local, repo.remote().head());

        assertEquals(AgeIdentity.Recovery.PROMOTED, rotation(new AgeIdentity(repo.keys)).reconcile("sustav"));

        assertEquals(local, repo.remote().head(), "commit rotacije je pushan prije zamjene");
        assertEquals(next.identity(), keyFile(AgeIdentity.CURRENT));
    }

    @Test
    void crashBetweenCommitAndPushWithDivergedRemoteDiscards() throws Exception {
        commitWithoutSwap(false);
        repo.remoteCommit(Map.of("services/gama/compose.yml", KeyTestRepo.bytes("services: {}\n")));

        assertEquals(AgeIdentity.Recovery.DISCARDED, rotation(new AgeIdentity(repo.keys)).reconcile("sustav"));

        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.recipient(), RecipientsFile.read(repo.git).getFirst().recipient());
        assertEquals(repo.remote().head(), repo.git.head());
    }

    @Test
    void crashBeforeCommitDiscardsNext() throws Exception {
        AgeKeys.KeyPair abandoned = AgeKeys.generate();
        repo.identity.writeNext(abandoned.identity());
        String head = repo.git.head();

        assertEquals(AgeIdentity.Recovery.DISCARDED, rotation(new AgeIdentity(repo.keys)).reconcile("sustav"));

        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        assertEquals(List.of("discarded-20261111-102030.key"),
                retired().stream().map(p -> p.getFileName().toString()).toList());
        assertEquals(head, repo.git.head());
        assertTrue(repo.audit.stream().anyMatch(a -> a.startsWith("sustav|" + ClusterKeyRotation.AUDIT_DISCARDED)),
                repo.audit.toString());
        assertEquals(AgeIdentity.Recovery.NONE, rotation(repo.identity).reconcile("sustav"));
        assertTrue(repo.identity.all().contains(abandoned.identity()), "odbačeni ključ i dalje čita povijest");
    }

    @Test
    void concurrentServiceSaveWaitsForRotation() throws Exception {
        // spremanje servisa (kao ChangeService: RepoLock, dohvat, primatelji iz repoa, šifriranje, commit) počne
        // dok rotacija drži RepoLock usred pusha
        AtomicReference<Thread> saver = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<String> saved = new AtomicReference<>();
        repo.git.beforePush = () -> {
            if (saver.get() != null) return;
            Thread t = Thread.ofVirtual().start(() -> {
                started.countDown();
                saved.set(RepoLock.run(() -> {
                    repo.git.fetchAndFastForward();
                    byte[] cipher = repo.crypto.encrypt(KeyTestRepo.bytes("A=3\n"), Recipients.read(repo.git));
                    return CommitPush.run(CommitSource.GUI, repo.git, repo.git.head(),
                            Map.of("services/alfa/.env.age", cipher), Set.of(), "alfa: A", "ivo");
                }));
            });
            saver.set(t);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                Thread.sleep(200);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            assertTrue(t.isAlive(), "spremanje čeka RepoLock");
        };

        Job job = await(rotation(repo.identity).start("test", "ana"));
        saver.get().join(Duration.ofSeconds(30));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        JGitStore remote = repo.remote();
        assertEquals(saved.get(), remote.head(), "spremanje je commitano nakon rotacije");
        byte[] cipher = remote.read("services/alfa/.env.age").orElseThrow();
        assertEquals("A=3\n", repo.text(repo.crypto.decrypt(cipher, repo.identity.current())),
                "šifrirano za novi ključ klastera");
        assertEquals(2, SecretsInventory.x25519Stanzas(cipher));
    }

    /** Vraća referencu praćenja radne kopije na {@code commit} (push je stigao, a lokalno se to ne zna). */
    private void moveTrackingRef(String commit) throws Exception {
        try (org.eclipse.jgit.api.Git g = org.eclipse.jgit.api.Git.open(tmp.resolve("work").toFile())) {
            var u = g.getRepository().updateRef("refs/remotes/origin/main");
            u.setNewObjectId(org.eclipse.jgit.lib.ObjectId.fromString(commit));
            u.setForceUpdate(true);
            u.forceUpdate();
        }
    }

    @Test
    void startupRemoteDownWithUnpushedRotationCommitKeepsNextPending() throws Exception {
        AgeKeys.KeyPair next = commitWithoutSwap(false);
        String remoteHead = repo.remote().head();
        repo.git.fetchError = new IllegalStateException("Dohvat nije uspio: mreža");

        assertEquals(AgeIdentity.Recovery.PENDING, rotation(new AgeIdentity(repo.keys)).reconcile("sustav"));

        assertEquals(remoteHead, repo.git.head(), "nepotvrđeni commit rotacije je lokalno vraćen");
        assertEquals(repo.cluster.recipient(), RecipientsFile.read(repo.git).getFirst().recipient());
        assertEquals(next.identity(), keyFile(AgeIdentity.NEXT), "novi ključ ostaje");
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT), "bez zamjene");
        assertEquals(1, rotation(repo.identity).attention().size());
    }

    @Test
    void pendingThenRemoteHasCommitPromotesOnNextSyncWithoutReaderFailures() throws Exception {
        // push stigne na remote, veza pukne, a referenca praćenja to ne zna; remote se zatim ne može dohvatiti
        String before = repo.git.head();
        repo.git.beforePush = () -> repo.git.fetchError = new IllegalStateException("Dohvat nije uspio: mreža");
        java.util.concurrent.atomic.AtomicBoolean pushed = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable reset = () -> {
            if (pushed.compareAndSet(false, true)) {
                try {
                    moveTrackingRef(before);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        RuntimeException drop = new IllegalStateException("Push nije uspio: veza prekinuta");
        KeyTestRepo.FlakyGit g = repo.git;
        g.afterPushHook = () -> {
            reset.run();
            throw drop;
        };

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        assertEquals(before, repo.git.head());

        // remote je opet dostupan: watcherov dohvat dovodi HEAD rotacije prije usklađivanja; čitači HEAD-a rade
        g.fetchError = null;
        g.afterPushHook = null;
        repo.git.fetchAndFastForward();
        assertNotEquals(before, repo.git.head());
        KeyringAgeCrypto keyring = new KeyringAgeCrypto(repo.identity);
        byte[] ldap = repo.git.read("secrets/ldap.age").orElseThrow();
        assertEquals("BIND_PASSWORD=ldap-tajna\n", repo.text(keyring.decrypt(ldap, repo.identity.current())));

        // sljedeći krug watchera usklađuje
        rotation(repo.identity).reconcileIfPending();
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals("BIND_PASSWORD=ldap-tajna\n",
                repo.text(repo.crypto.decrypt(ldap, repo.identity.current())), "zamjena dovršena");
        assertTrue(rotation(repo.identity).attention().isEmpty());
    }

    @Test
    void promoteFailureRetriedOnNextSync() throws Exception {
        // retired/ ne može nastati (datoteka na tom mjestu): commit je pushan, zamjena ne uspije
        Files.writeString(repo.keys.resolve(AgeIdentity.RETIRED_DIR), "zauzeto");

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertTrue(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        // HEAD je za novi ključ; čitači ga i dalje dešifriraju
        byte[] env = repo.git.read("services/beta/.env.age").orElseThrow();
        assertEquals("B=2\n", repo.text(new KeyringAgeCrypto(repo.identity).decrypt(env, repo.identity.current())));

        Files.delete(repo.keys.resolve(AgeIdentity.RETIRED_DIR));
        rotation(repo.identity).reconcileIfPending();

        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals("B=2\n", repo.text(repo.crypto.decrypt(env, repo.identity.current())));
        assertEquals(repo.cluster.identity(), Files.readString(retired().getFirst()).strip());
    }

    @Test
    void unreadableNextIsNeverDeleted() throws Exception {
        Files.writeString(repo.keys.resolve(AgeIdentity.NEXT), "pokvareno");

        assertEquals(AgeIdentity.Recovery.PENDING, rotation(repo.identity).reconcile("sustav"));
        assertEquals("pokvareno", Files.readString(repo.keys.resolve(AgeIdentity.NEXT)));
        assertEquals("error", rotation(repo.identity).attention().getFirst().severity());
        ValidationException e = assertThrows(ValidationException.class,
                () -> rotation(repo.identity).start("test", "ana"));
        assertEquals(ClusterKeyRotation.PENDING, e.violations().getFirst().code());

        // prazna datoteka: pad usred upisa, za nju ništa nije šifrirano
        Files.writeString(repo.keys.resolve(AgeIdentity.NEXT), "");
        assertEquals(AgeIdentity.Recovery.DISCARDED, rotation(repo.identity).reconcile("sustav"));
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        assertTrue(retired().getFirst().getFileName().toString().startsWith("discarded-"));
    }

    @Test
    void watcherSyncDuringRotationDoesNotDiscardNext() throws Exception {
        ClusterKeyRotation rot = rotation(repo.identity);
        AtomicReference<Boolean> returnedAtOnce = new AtomicReference<>();
        AtomicReference<Boolean> nextPresent = new AtomicReference<>();
        repo.git.beforePush = () -> {
            if (returnedAtOnce.get() != null) return;
            // krug watchera (druga nit) usred rotacije: ne čeka RepoLock i ne dira age.key.next
            Thread w = Thread.ofVirtual().start(rot::reconcileIfPending);
            try {
                returnedAtOnce.set(w.join(Duration.ofSeconds(5)));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            nextPresent.set(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        };

        Job job = await(rot.start("test", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertTrue(returnedAtOnce.get(), "usklađivanje se preskače dok rotacija radi");
        assertTrue(nextPresent.get());
        assertEquals(1, retired().size(), "ništa nije odbačeno: " + retired());
        byte[] cipher = repo.remote().read("secrets/ldap.age").orElseThrow();
        assertEquals("BIND_PASSWORD=ldap-tajna\n", repo.text(repo.crypto.decrypt(cipher, repo.identity.current())));
    }

    @Test
    void archivedNextDuringRotationIsRestored() throws Exception {
        // obrana: age.key.next je nekako odbačen u retired/ prije zamjene, a HEAD je već za njega
        repo.git.beforePush = () -> {
            if (Files.exists(repo.keys.resolve(AgeIdentity.NEXT))) repo.identity.archiveNext(NOW);
        };

        Job job = await(rotation(repo.identity).start("test", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertFalse(Files.exists(repo.keys.resolve(AgeIdentity.NEXT)));
        byte[] cipher = repo.remote().read("secrets/ldap.age").orElseThrow();
        assertEquals("BIND_PASSWORD=ldap-tajna\n", repo.text(repo.crypto.decrypt(cipher, repo.identity.current())));
        assertEquals(List.of("20261111-102030.key"), retired().stream().map(p -> p.getFileName().toString()).toList());
        assertTrue(rotation(repo.identity).attention().isEmpty());
    }

    @Test
    void auditFailureAfterSwapKeepsSuccess() throws Exception {
        net.slavus.spaas.auth.Audit failing = new net.slavus.spaas.auth.Audit() {
            @Override
            public void record(String user, String action, String object) {
                if (action.equals(ClusterKeyRotation.AUDIT_ROTATED)) throw new IllegalStateException("SQLITE_BUSY");
            }
        };
        ClusterKeyRotation rot = new ClusterKeyRotation(repo.git, repo.identity, reencrypt, jobs, failing, () -> {
            refreshed.incrementAndGet();
            return null;
        }, Clock.fixed(NOW, ZoneOffset.UTC));

        Job job = await(rot.start("test", "ana"));

        assertEquals(Job.OK, job.status(), job.snapshot().log());
        assertNotEquals(repo.cluster.identity(), keyFile(AgeIdentity.CURRENT));
        assertEquals(1, refreshed.get(), "osvježavanje nodeova i dalje ide");
    }

    @Test
    void swapErrorAttentionSurvivesRestartUntilSwapSucceeds() throws Exception {
        net.slavus.spaas.auth.AuthFlags flags = new net.slavus.spaas.auth.AuthFlags(
                net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("flags.db")));
        Path lost = tmp.resolve("izgubljeni.key");
        // novi ključ nestane i iz age.key.next i iz retired/ prije zamjene (npr. ručno premješten)
        repo.git.beforePush = () -> {
            try {
                if (Files.exists(repo.keys.resolve(AgeIdentity.NEXT))) {
                    Files.move(repo.keys.resolve(AgeIdentity.NEXT), lost);
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        };
        ClusterKeyRotation rot = rotation(repo.identity);
        rot.flags = flags;

        Job job = await(rot.start("test", "ana"));

        assertEquals(Job.FAILED, job.status(), job.snapshot().log());
        assertEquals("error", rot.attention().getFirst().severity());
        // restart: nova instanca čita grešku iz baze
        repo.git.beforePush = null;
        ClusterKeyRotation restarted = rotation(new AgeIdentity(repo.keys));
        restarted.flags = flags;
        assertEquals("error", restarted.attention().getFirst().severity());
        assertTrue(restarted.attention().getFirst().message().contains(AgeIdentity.NEXT));

        // ključ vraćen ručno: usklađivanje dovršava zamjenu i briše grešku
        Files.move(lost, repo.keys.resolve(AgeIdentity.NEXT));
        assertEquals(AgeIdentity.Recovery.PROMOTED, restarted.reconcile("sustav"));
        assertTrue(restarted.attention().isEmpty());
        ClusterKeyRotation again = rotation(new AgeIdentity(repo.keys));
        again.flags = flags;
        assertTrue(again.attention().isEmpty());
    }
}
