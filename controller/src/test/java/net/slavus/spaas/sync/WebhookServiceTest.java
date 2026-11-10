package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.secrets.AgeCrypto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class WebhookServiceTest {

    static final byte[] BODY = "{}".getBytes(StandardCharsets.UTF_8);

    /** Šifrat „C:<tajna>“ dešifrira se u tajnu; „BAD…“ se ne može dešifrirati. */
    static final class FakeCrypto implements AgeCrypto {
        final AtomicInteger decrypts = new AtomicInteger();

        @Override
        public byte[] encrypt(byte[] plain, List<String> recipients) {
            throw new UnsupportedOperationException();
        }

        @Override
        public byte[] decrypt(byte[] cipher, String identity) {
            decrypts.incrementAndGet();
            String s = new String(cipher, StandardCharsets.UTF_8);
            if (!s.startsWith("C:")) {
                throw new IllegalStateException("no identity matched any of the recipients /tajni/put/age.key");
            }
            return s.substring(2).getBytes(StandardCharsets.UTF_8);
        }
    }

    GitStore git;
    RepoWatcher watcher;
    FakeCrypto crypto;
    AtomicLong now;
    WebhookService service;
    Runnable afterRound;

    @BeforeEach
    void setUp() {
        git = mock(GitStore.class);
        watcher = mock(RepoWatcher.class);
        crypto = new FakeCrypto();
        now = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        service = service(true);
    }

    private WebhookService service(boolean remote) {
        WebhookService s = new WebhookService(git, mock(Audit.class), crypto, () -> "identity", watcher, now::get,
                remote);
        s.start();
        ArgumentCaptor<Runnable> listener = ArgumentCaptor.forClass(Runnable.class);
        if (remote) {
            verify(watcher, org.mockito.Mockito.atLeastOnce()).onSynced(listener.capture());
            afterRound = listener.getValue();
        }
        return s;
    }

    private void stored(String cipher) {
        when(git.read(RepoPaths.webhookSecret()))
                .thenReturn(Optional.ofNullable(cipher).map(c -> c.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sig(String secret) {
        return "sha256=" + WebhookVerifierTest.hmacHex(secret, BODY);
    }

    private WebhookService.Outcome call(String secret) {
        return service.handle(BODY, sig(secret), null, null);
    }

    private void tick() {
        now.addAndGet(TimeUnit.SECONDS.toNanos(2));
    }

    @Test
    void httpPathUsesSnapshotAndNeverTouchesGit() {
        stored("C:prva");
        afterRound.run();
        clearInvocations(git);

        assertEquals(WebhookService.Outcome.ACCEPTED, call("prva"));
        tick();
        assertEquals(WebhookService.Outcome.REJECTED, call("druga"));
        service.status();
        verifyNoInteractions(git);
    }

    @Test
    void snapshotRefreshedAfterEachSyncRound() {
        stored("C:prva");
        afterRound.run();
        stored("C:druga"); // ručni push nove tajne: vrijedi tek nakon kruga
        assertEquals(WebhookService.Outcome.ACCEPTED, call("prva"));
        afterRound.run();
        tick();
        assertEquals(WebhookService.Outcome.REJECTED, call("prva"));
        tick();
        assertEquals(WebhookService.Outcome.ACCEPTED, call("druga"));

        stored(null); // tajna obrisana pushom
        afterRound.run();
        assertEquals(WebhookService.Outcome.DISABLED, call("druga"));
        assertFalse(service.status().enabled());
    }

    @Test
    void undecryptableSecretIsUnavailableAndDecryptedOncePerCiphertext() {
        stored("BAD-1");
        afterRound.run();
        for (int i = 0; i < 5; i++) {
            assertEquals(WebhookService.Outcome.UNAVAILABLE, call("bilo-sto"));
            afterRound.run();
        }
        assertEquals(1, crypto.decrypts.get(), "neuspjeh se pamti po šifratu");
        verify(watcher, never()).syncNow();

        WebhookService.Status st = service.status();
        assertTrue(st.enabled(), "tajna postoji: GUI nudi zamjenu i isključivanje");
        assertEquals(WebhookService.UNDECRYPTABLE, st.error());
        assertFalse(st.error().contains("age.key"));

        stored("C:nova");
        afterRound.run();
        assertEquals(2, crypto.decrypts.get());
        assertEquals(WebhookService.Outcome.ACCEPTED, call("nova"));
        assertNull(service.status().error());
    }

    @Test
    void secretNotYetLoadedIsUnavailable() {
        when(git.read(any())).thenThrow(new IllegalStateException("remote nedostupan"));
        WebhookService s = service(true);
        assertEquals(WebhookService.Outcome.UNAVAILABLE, s.handle(BODY, sig("x"), null, null));
        assertNotNull(s.status().error());
    }

    @Test
    void rateLimitedValidDeliveryIsCoalescedNotDropped() {
        stored("C:t");
        afterRound.run();
        assertEquals(WebhookService.Outcome.ACCEPTED, call("t"));
        assertEquals(WebhookService.Outcome.RATE_LIMITED, call("t"));
        assertEquals(WebhookService.Outcome.RATE_LIMITED, call("t"));
        verify(watcher, times(1)).syncNow();
        verify(watcher, times(2)).syncSoon();
        assertEquals("coalesced", service.status().lastAccepted().result());

        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(999));
        assertEquals(WebhookService.Outcome.RATE_LIMITED, call("t"));
        now.addAndGet(TimeUnit.MILLISECONDS.toNanos(1));
        assertEquals(WebhookService.Outcome.ACCEPTED, call("t"));
        verify(watcher, times(2)).syncNow();
    }

    @Test
    void acceptedAndRejectedDeliveriesTrackedSeparately() {
        stored("C:t");
        afterRound.run();
        assertNull(service.status().lastAccepted());
        assertNull(service.status().lastRejected());

        assertEquals(WebhookService.Outcome.ACCEPTED, call("t"));
        assertEquals(WebhookService.Outcome.REJECTED, call("kriva"));
        WebhookService.Status st = service.status();
        assertEquals("accepted", st.lastAccepted().result());
        assertEquals("rejected", st.lastRejected().result());
        assertNotNull(st.lastAccepted().at());
        assertNotNull(st.lastRejected().at());
    }

    @Test
    void noRemoteMeansDisabled() {
        stored("C:t");
        watcher = mock(RepoWatcher.class);
        WebhookService s = service(false);
        assertEquals(WebhookService.Outcome.DISABLED, s.handle(BODY, sig("t"), null, null));
        assertFalse(s.status().enabled());
        verifyNoInteractions(watcher);
    }
}
