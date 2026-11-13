package net.slavus.spaas.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * Javni webhook ne čita tijelo (do 1 MiB) dok ne zna da je uključen, a istovremeno čita najviše
 * {@link WebhookResource#MAX_READERS} tijela (security L3).
 */
class WebhookResourceBodyTest {

    /** Tijelo koje bilježi je li ga itko čitao. */
    static final class Tracked extends ByteArrayInputStream {
        final AtomicBoolean read = new AtomicBoolean();

        Tracked() {
            super(new byte[] {'{', '}'});
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            read.set(true);
            return super.read(b, off, len);
        }

        @Override
        public synchronized int read() {
            read.set(true);
            return super.read();
        }
    }

    WebhookResource resource(WebhookService.Outcome precheck) {
        WebhookResource r = new WebhookResource();
        r.webhook = Mockito.mock(WebhookService.class);
        Mockito.when(r.webhook.precheck()).thenReturn(precheck);
        Mockito.when(r.webhook.handle(Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenReturn(WebhookService.Outcome.REJECTED);
        return r;
    }

    @Test
    void disabledWebhookDoesNotReadBody() throws Exception {
        for (var outcome : List.of(WebhookService.Outcome.DISABLED, WebhookService.Outcome.UNAVAILABLE)) {
            Tracked body = new Tracked();
            var res = resource(outcome).receive(body, null, "sha256=x", null, null);
            assertEquals(outcome == WebhookService.Outcome.DISABLED ? 404 : 503, res.getStatus());
            assertFalse(body.read.get(), "tijelo se ne čita");
        }
        Tracked body = new Tracked();
        assertEquals(401, resource(null).receive(body, null, "sha256=x", null, null).getStatus());
        assertTrue(body.read.get());
    }

    @Test
    void concurrentReadersCapped() throws Exception {
        WebhookResource r = resource(null);
        CountDownLatch reading = new CountDownLatch(WebhookResource.MAX_READERS);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < WebhookResource.MAX_READERS; i++) {
            InputStream slow = new InputStream() {
                boolean first = true;

                @Override
                public int read() {
                    if (first) {
                        first = false;
                        reading.countDown();
                        try {
                            release.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return -1;
                }
            };
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    r.receive(slow, null, "sha256=x", null, null);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }));
        }
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        Tracked extra = new Tracked();
        var res = r.receive(extra, null, "sha256=x", null, null);
        assertEquals(429, res.getStatus());
        assertFalse(extra.read.get(), "preko ograničenja se tijelo ne čita");
        release.countDown();
        for (Thread t : threads) t.join(10_000);
        // mjesta se oslobađaju
        assertEquals(401, r.receive(new Tracked(), null, "sha256=x", null, null).getStatus());
    }
}
