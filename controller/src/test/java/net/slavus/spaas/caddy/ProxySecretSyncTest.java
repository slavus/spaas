package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.ProxySecret;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

/** Pri pokretanju: Caddyfile se ponovno primjenjuje (redovnim putem) samo kad tajne proxyja na edgeu nema ili je druga. */
class ProxySecretSyncTest {

    private static final String ROOT = "/srv/spaas/caddy";
    private static final String FILE = ROOT + "/" + ProxySecret.EDGE_FILE;
    private static final byte[] SECRET = "b".repeat(64).getBytes(StandardCharsets.US_ASCII);

    @Test
    void missingSecretMarksCaddyPending() {
        AtomicInteger pending = new AtomicInteger();
        var edge = new RecordingExecutor().spaasCaddy(ROOT);
        assertEquals(ProxySecretSync.Outcome.PENDING,
                ProxySecretSync.check(edge, ROOT, SECRET, pending::incrementAndGet));
        assertEquals(1, pending.get());
        assertTrue(edge.writes().isEmpty(), "provjera sama ništa ne piše; piše CaddyApplier pri primjeni");
    }

    @Test
    void differentSecretMarksCaddyPending() {
        AtomicInteger pending = new AtomicInteger();
        var edge = new RecordingExecutor().spaasCaddy(ROOT).seed(FILE, "stara".getBytes(StandardCharsets.US_ASCII));
        assertEquals(ProxySecretSync.Outcome.PENDING,
                ProxySecretSync.check(edge, ROOT, SECRET, pending::incrementAndGet));
        assertEquals(1, pending.get());
    }

    @Test
    void sameSecretDoesNothing() {
        AtomicInteger pending = new AtomicInteger();
        var edge = new RecordingExecutor().spaasCaddy(ROOT).seed(FILE, SECRET);
        assertEquals(ProxySecretSync.Outcome.UP_TO_DATE,
                ProxySecretSync.check(edge, ROOT, SECRET, pending::incrementAndGet));
        assertEquals(0, pending.get());
    }

    @Test
    void usersOwnCaddyNotTouched() {
        AtomicInteger pending = new AtomicInteger();
        var edge = new RecordingExecutor().seed(ROOT + "/compose.yml",
                "services:\n  caddy:\n    image: caddy:2\n".getBytes(StandardCharsets.UTF_8));
        assertEquals(ProxySecretSync.Outcome.NOT_SPAAS_CADDY,
                ProxySecretSync.check(edge, ROOT, SECRET, pending::incrementAndGet));
        assertEquals(0, pending.get());
    }

    @Test
    void unreadableEdgeStillQueuesApplyWithoutFailing() {
        AtomicInteger pending = new AtomicInteger();
        NodeExecutor edge = (NodeExecutor) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {NodeExecutor.class}, (p, m, a) -> {
                    throw new IllegalStateException("SSH nije dostupan");
                });
        assertEquals(ProxySecretSync.Outcome.PENDING,
                ProxySecretSync.check(edge, ROOT, SECRET, pending::incrementAndGet));
        assertEquals(1, pending.get());
    }

    /** Korisnikov Caddy ({@code caddy.mode: external}): tajna je u {@code spaas/} njegova direktorija. */
    @Test
    void changedProxySecretMarksPending() {
        var user = new net.slavus.spaas.testsupport.FakeUserCaddy().enabled();
        CaddyTarget target = new CaddyTarget("caddy", net.slavus.spaas.testsupport.FakeUserCaddy.NAME, "edge");
        String file = net.slavus.spaas.testsupport.FakeUserCaddy.CONF + "/spaas/proxy.secret";
        AtomicInteger pending = new AtomicInteger();
        assertEquals(ProxySecretSync.Outcome.PENDING,
                ProxySecretSync.checkExternal(user.ex, target, SECRET, pending::incrementAndGet));
        user.ex.seed(file, "stara".getBytes(StandardCharsets.US_ASCII));
        assertEquals(ProxySecretSync.Outcome.PENDING,
                ProxySecretSync.checkExternal(user.ex, target, SECRET, pending::incrementAndGet));
        assertEquals(2, pending.get());
        user.ex.seed(file, SECRET);
        assertEquals(ProxySecretSync.Outcome.UP_TO_DATE,
                ProxySecretSync.checkExternal(user.ex, target, SECRET, pending::incrementAndGet));
        assertEquals(2, pending.get());
        assertTrue(user.ex.writes().isEmpty());
    }
}
