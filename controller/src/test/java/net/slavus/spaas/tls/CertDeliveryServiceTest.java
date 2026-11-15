package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import net.slavus.spaas.api.ApplyStatus;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CertDeliveryServiceTest {

    static final String BASE = "/srv";
    static final String NAME = "ldap.example.com";

    @TempDir
    Path tmp;

    /** Naredbe po nodeu; provjera brava pri svakoj. */
    final Map<String, List<String>> cmds = new LinkedHashMap<>();
    final Set<String> running = new java.util.HashSet<>(Set.of("ldap"));
    final List<String> lockViolations = new CopyOnWriteArrayList<>();
    final Map<String, Duration> timeouts = new HashMap<>();
    final NodeOps nodeOps = new NodeOps();
    boolean checkOwnership;

    /** Caddy: ime → par (prazno: nema). */
    final Map<String, CertPair> caddy = new HashMap<>();
    /** Datoteke na nodeu: node|direktorij → sažetak. */
    final Map<String, String> onNode = new HashMap<>();
    int deliveries;

    MutableClock clock = new MutableClock(Instant.parse("2026-11-15T10:00:00Z"));
    List<Runnable> jobs = new ArrayList<>();
    int sleeps;

    CertDeliveryStore store;
    ApplyStatus applyStatus;
    CertDeliveryService svc;
    final Map<String, CertDeliveryService.Target> targets = new LinkedHashMap<>();
    final CertDeliveryService.Edge edge = new CertDeliveryService.Edge("edge1", "/srv/caddy/_data/data/caddy/certificates",
            false);

    javax.sql.DataSource ds;

    @BeforeEach
    void setUp() {
        ds = TestDb.create(tmp.resolve("db.sqlite"));
        newService();
    }

    /** Novi servis nad istom bazom (kao restart kontrolera). */
    void newService() {
        store = new CertDeliveryStore(ds);
        applyStatus = new ApplyStatus(ds);
        CertDeliveryService.Loader loader = new CertDeliveryService.Loader() {
            @Override
            public CertDeliveryService.Snapshot load() {
                assertTrue(RepoLock.heldByCurrentThread(), "repo se čita pod RepoLockom");
                return new CertDeliveryService.Snapshot(edge, new LinkedHashMap<>(targets));
            }

            @Override
            public CertDeliveryService.Edge edge() {
                return edge;
            }
        };
        CertDeliveryService.Source source = (ex, e, name) -> {
            ex.exec("read " + name, CaddyCertSource.TIMEOUT);
            if (sourceOverride != null) return sourceOverride.read(ex, e, name);
            return Optional.ofNullable(caddy.get(name));
        };
        CertDelivery delivery = new CertDelivery() {
            @Override
            public String deliver(NodeExecutor node, Path serviceDir, TlsRequest r, CertPair c,
                    Optional<char[]> p12) {
                node.exec("deliver " + CertDelivery.certDir(serviceDir, r), Duration.ofSeconds(1));
                onNode.put(((Fake) node).name + "|" + CertDelivery.certDir(serviceDir, r), c.sha256());
                deliveries++;
                return c.sha256();
            }

            @Override
            public Optional<String> deliveredHash(NodeExecutor node, Path serviceDir, TlsRequest r) {
                return Optional.ofNullable(onNode.get(((Fake) node).name + "|" + CertDelivery.certDir(serviceDir, r)));
            }
        };
        svc = new CertDeliveryService(store, this::executor, nodeOps, applyStatus, loader, source, delivery,
                d -> {
                    sleeps++;
                    clock.now = clock.now.plus(d);
                }, clock);
        svc.async = (service, work) -> jobs.add(work::get);
    }

    /** Kašnjenje otvaranja sesije prema edgeu (ms) i greška otvaranja noda (I3). */
    long edgeOpenDelayMs;
    RuntimeException nodeOpenError;

    NodeExecutor executor(String node) {
        if (node.equals("edge1") && edgeOpenDelayMs > 0) {
            try {
                Thread.sleep(edgeOpenDelayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!node.equals("edge1") && nodeOpenError != null) throw nodeOpenError;
        return new Fake(node);
    }

    final class Fake implements NodeExecutor {
        final String name;

        Fake(String name) {
            this.name = name;
        }

        @Override
        public ExecResult exec(String command, Duration timeout) {
            if (RepoLock.heldByCurrentThread()) lockViolations.add("pod RepoLockom: " + command);
            if (checkOwnership && !name.equals("edge1") && !nodeOps.owns(name)) {
                lockViolations.add("bez NodeOps " + name + ": " + command);
            }
            cmds.computeIfAbsent(name, k -> new ArrayList<>()).add(command);
            timeouts.put(name + "|" + command, timeout);
            if (command.endsWith(" ps --format json")) {
                StringBuilder sb = new StringBuilder();
                running.forEach(c -> sb.append("{\"Service\":\"").append(c).append("\",\"State\":\"running\"}\n"));
                return new ExecResult(0, sb.toString(), "");
            }
            if (failRestart && command.contains(" restart ")) return new ExecResult(1, "", "no such container");
            return new ExecResult(0, "", "");
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            return exec(command, timeout);
        }

        @Override
        public void write(String path, byte[] content, String mode) {}

        @Override
        public Optional<byte[]> read(String path) {
            return Optional.empty();
        }

        @Override
        public void close() {}
    }

    static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    static byte[] compose(String name, String reload) {
        return ("""
                services:
                  ldap:
                    image: x:1
                    volumes: ["./_data/certs/%s:/certs:ro"]
                    labels:
                      spaas.tls.name: "%s"
                      spaas.tls.dir: /certs
                %s""".formatted(name, name, reload == null ? "" : "      spaas.tls.reload: '" + reload + "'\n"))
                .getBytes(StandardCharsets.UTF_8);
    }

    static ServiceSpec spec(String service, String node) {
        return new ServiceSpec(service, node, Map.of(), "example.com", null, null, null, List.of());
    }

    static CertPair pair(String sha, int days) {
        return new CertPair(new byte[0], new byte[0], Instant.parse("2026-11-15T10:00:00Z").plus(Duration.ofDays(days)),
                "acme", sha);
    }

    CertDeliveryService.Target target(String service, String node, byte[] compose) {
        CertDeliveryService.Target t = new CertDeliveryService.Target(service, node, BASE, compose, null);
        targets.put(service, t);
        return t;
    }

    List<String> cmds(String node) {
        return cmds.getOrDefault(node, List.of());
    }

    boolean ran(String node, String part) {
        return cmds(node).stream().anyMatch(c -> c.contains(part));
    }

    /** Prvi start s certifikatom (kao deploy). */
    Set<String> start(String service, String node, byte[] compose) {
        target(service, node, compose);
        try (NodeExecutor ex = new Fake(node)) {
            return svc.beforeStart(ex, BASE, spec(service, node), compose, null, new StringBuilder());
        }
    }

    @Test
    void firstDeployWaitsForCert() {
        Set<String> deferred = start("ldap", "node1", compose(NAME, null));
        assertEquals(Set.of("ldap"), deferred, "bez certifikata se kontejner ne pokreće");
        assertEquals(1, jobs.size(), "pokrenut posao čekanja");
        assertFalse(ran("node1", " up -d"));

        // certifikat stiže nakon dva čekanja
        clock.now = clock.now.plusSeconds(1);
        jobs.set(0, wrap(jobs.get(0)));
        jobs.get(0).run();
        assertEquals(2, sleeps);
        assertEquals(1, deliveries);
        assertTrue(ran("node1", "up -d ldap"), cmds("node1").toString());
        assertFalse(ran("node1", " restart "), "prvi start nije restart");
        assertEquals("h1", store.get("ldap", NAME).orElseThrow().hash());
        assertFalse(applyStatus.failed("ldap"));
    }

    /** Posao čekanja u kojem certifikat stiže tek pri trećem čitanju (nakon dva čekanja). */
    private Runnable wrap(Runnable job) {
        int[] reads = {0};
        sourceOverride = (ex, e, name) -> ++reads[0] >= 3 ? Optional.of(pair("h1", 90)) : Optional.empty();
        return job;
    }

    CertDeliveryService.Source sourceOverride;

    @Test
    void firstDeployFailsAfterTimeoutWithReason() {
        start("ldap", "node1", compose(NAME, null));
        jobs.get(0).run();
        assertTrue(sleeps >= 39 && sleeps <= 41, "oko 10 min po 15 s: " + sleeps);
        assertFalse(ran("node1", " up -d"), "servis se ne pokreće bez certifikata");
        assertTrue(applyStatus.failed("ldap"));
        List<Attention> a = svc.issues("ldap");
        assertEquals(1, a.size(), a.toString());
        assertEquals(CertDeliveryService.KIND_DELIVERY_FAILED, a.get(0).kind());
        assertTrue(a.get(0).message().contains("10 min") && a.get(0).message().contains("DNS"), a.get(0).message());
        assertEquals(Set.of(), nodeOps.all().keySet(), "node pušten");
    }

    @Test
    void renewalDeliversAndReloads() {
        caddy.put(NAME, pair("h1", 30));
        assertEquals(Set.of(), start("ldap", "node1", compose(NAME, "[\"kill\",\"-HUP\",\"1\"]")));
        assertTrue(jobs.isEmpty());
        caddy.put(NAME, pair("h2", 90));
        svc.check();
        assertEquals(2, deliveries);
        assertTrue(ran("node1", "exec -T ldap kill -HUP 1"), cmds("node1").toString());
        assertFalse(ran("node1", " restart "));
        assertEquals("h2", store.get("ldap", NAME).orElseThrow().hash());
    }

    @Test
    void renewalWithoutReloadRestartsContainer() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        caddy.put(NAME, pair("h2", 90));
        svc.check();
        assertTrue(ran("node1", " restart ldap"), cmds("node1").toString());
        svc.check();
        assertEquals(1, cmds("node1").stream().filter(c -> c.contains(" restart ")).count(), "samo jednom");
    }

    @Test
    void noReloadWhenUnchangedAfterControllerRestart() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        newService(); // restart kontrolera: ista baza, prazna memorija
        svc.check();
        assertEquals(1, deliveries, "datoteke na nodeu odgovaraju Caddyju");
        assertFalse(ran("node1", " restart ") || ran("node1", " exec -T "), cmds("node1").toString());
    }

    @Test
    void nodeFileDriftRedeliversWithoutRestartWhenSameContent() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        onNode.clear(); // datoteke na nodeu izgubljene ili promijenjene izvana
        svc.check();
        assertEquals(2, deliveries, "ponovna isporuka");
        assertFalse(ran("node1", " restart ") || ran("node1", " exec -T "), "isti sadržaj: bez restarta");
    }

    @Test
    void moveAndRestoreDeliverBeforeStart() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        // premještanje: deploy na node2 isporučuje prije starta, bez čekanja i bez restarta
        assertEquals(Set.of(), start("ldap", "node2", compose(NAME, null)));
        assertTrue(ran("node2", "deliver /srv/ldap/_data/certs/" + NAME), cmds("node2").toString());
        assertEquals("node2", store.get("ldap", NAME).orElseThrow().node());
        // restore istog servisa (certs nije u backupu): direktorij prazan → isporuka prije starta
        onNode.remove("node2|/srv/ldap/_data/certs/" + NAME);
        assertEquals(Set.of(), start("ldap", "node2", compose(NAME, null)));
        assertEquals(3, deliveries);
        assertFalse(ran("node2", " restart "));
        assertTrue(jobs.isEmpty());
    }

    @Test
    void sharedNameSecondServiceStillServed() {
        caddy.put("mail.example.com", pair("h1", 30));
        start("smtp", "node1", compose("mail.example.com", null));
        start("imap", "node1", compose("mail.example.com", null));
        targets.remove("smtp");
        svc.onRemoved("smtp", "node1", BASE);
        caddy.put("mail.example.com", pair("h2", 90));
        svc.check();
        assertTrue(ran("node1", "deliver /srv/imap/_data/certs/mail.example.com"));
        assertEquals("h2", store.get("imap", "mail.example.com").orElseThrow().hash());
        assertTrue(store.forService("smtp").isEmpty());
    }

    @Test
    void removeDeletesFilesKeepsSharedName() {
        caddy.put("mail.example.com", pair("h1", 30));
        start("smtp", "node1", compose("mail.example.com", null));
        start("imap", "node1", compose("mail.example.com", null));
        svc.onRemoved("smtp", "node1", BASE);
        assertTrue(ran("node1", "rm -rf -- /srv/smtp/_data/certs"), cmds("node1").toString());
        assertFalse(ran("node1", "/srv/imap/_data/certs "));
        assertTrue(store.get("imap", "mail.example.com").isPresent());

        // labela promijenjena na drugo ime: stari direktorij se briše
        targets.put("imap", new CertDeliveryService.Target("imap", "node1", BASE, compose("imap.example.com", null),
                null));
        caddy.put("imap.example.com", pair("h3", 30));
        svc.check();
        assertTrue(ran("node1", "rm -rf -- /srv/imap/_data/certs/mail.example.com"), cmds("node1").toString());
        assertTrue(store.get("imap", "mail.example.com").isEmpty());
    }

    @Test
    void attentionExpiringUnder14Days() {
        caddy.put(NAME, pair("h1", 10));
        start("ldap", "node1", compose(NAME, null));
        List<Attention> a = svc.issues("ldap");
        assertEquals(1, a.size());
        assertEquals(CertDeliveryService.KIND_EXPIRING, a.get(0).kind());
        assertEquals("warn", a.get(0).severity());
        caddy.put(NAME, pair("h2", 60));
        svc.check();
        assertTrue(svc.issues("ldap").isEmpty());
    }

    @Test
    void reloadFailureIsAttentionAndRetried() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        caddy.put(NAME, pair("h2", 90));
        failRestart = true;
        svc.check();
        assertEquals(CertDeliveryService.KIND_RELOAD_FAILED, svc.issues("ldap").get(0).kind());
        failRestart = false;
        svc.check();
        assertTrue(svc.issues("ldap").isEmpty());
        assertEquals(2, cmds("node1").stream().filter(c -> c.contains(" restart ")).count());
    }

    boolean failRestart;

    @Test
    void deliverNowReportsAndFailsWhenNothingDelivered() {
        target("ldap", "node1", compose(NAME, null));
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> svc.deliverNow("ldap"));
        assertTrue(e.getMessage().contains(NAME) && e.getMessage().contains("Caddy nema"), e.getMessage());
        caddy.put(NAME, pair("h1", 30));
        List<String> report = svc.deliverNow("ldap");
        assertEquals(1, report.size());
        assertTrue(report.get(0).startsWith(NAME + ": isporučen na node1"), report.toString());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> svc.deliverNow("x"));
        assertTrue(nodeOps.all().isEmpty());
    }

    @Test
    void lockOrderNodeOpsThenRepoLockNoNetworkUnderRepoLock() {
        caddy.put(NAME, pair("h1", 30));
        start("ldap", "node1", compose(NAME, null));
        caddy.put(NAME, pair("h2", 90));
        checkOwnership = true;
        svc.check();
        assertTrue(lockViolations.isEmpty(), lockViolations.toString());
        assertTrue(ran("node1", " restart "));

        // node zauzet drugom operacijom: provjera ga preskače
        caddy.put(NAME, pair("h3", 90));
        nodeOps.claim("node1", "drugo");
        int before = cmds("node1").size();
        svc.check();
        assertEquals(before, cmds("node1").size());
        nodeOps.release("node1");
    }

    @Test
    void pendingWaitSurvivesControllerRestart() {
        assertEquals(Set.of("ldap"), start("ldap", "node1", compose(NAME, null)));
        assertEquals(1, jobs.size());
        // restart kontrolera prije nego što je posao čekanja završio: posao iz memorije je izgubljen
        jobs.clear();
        clock.now = clock.now.plus(Duration.ofMinutes(3));
        newService();
        svc.resumePending();
        assertEquals(1, jobs.size(), "čekanje nastavljeno iz baze");
        caddy.put(NAME, pair("h1", 90));
        jobs.get(0).run();
        assertTrue(ran("node1", "up -d ldap"), cmds("node1").toString());
        assertFalse(applyStatus.failed("ldap"));

        // završeno čekanje se ne nastavlja ponovno
        jobs.clear();
        newService();
        svc.resumePending();
        assertTrue(jobs.isEmpty());
    }

    @Test
    void resumedWaitKeepsOriginalDeadline() {
        start("ldap", "node1", compose(NAME, null));
        jobs.clear();
        clock.now = clock.now.plus(Duration.ofMinutes(9));
        newService();
        svc.resumePending();
        jobs.get(0).run();
        assertTrue(sleeps <= 5, "preostala minuta, ne novih 10 min: " + sleeps);
        assertTrue(applyStatus.failed("ldap"));
        assertFalse(ran("node1", " up -d"));
    }

    @Test
    void resumeDropsWaitOfRemovedService() {
        start("ldap", "node1", compose(NAME, null));
        jobs.clear();
        targets.clear(); // servis obrisan dok kontroler nije radio
        newService();
        svc.resumePending();
        assertTrue(jobs.isEmpty());
        newService();
        svc.resumePending();
        assertTrue(jobs.isEmpty());
    }

    @Test
    void dependentsOfDeferredContainerAreDeferredToo() {
        byte[] compose = ("""
                services:
                  ldap:
                    image: x:1
                    volumes: ["./_data/certs/%s:/certs:ro"]
                    labels:
                      spaas.tls.name: "%s"
                      spaas.tls.dir: /certs
                  app:
                    image: y:1
                    depends_on: [ldap]
                  web:
                    image: z:1
                    depends_on:
                      app: {condition: service_started}
                  other:
                    image: o:1
                """.formatted(NAME, NAME)).getBytes(StandardCharsets.UTF_8);
        assertEquals(Set.of("ldap", "app", "web"), start("ldap", "node1", compose),
                "compose bi ovisnost podigao bez certifikata");
        caddy.put(NAME, pair("h1", 90));
        jobs.get(0).run();
        assertTrue(ran("node1", "up -d ldap app web"), cmds("node1").toString());
    }

    @Test
    void deployHookBoundsEdgeReadUnderRepoLock() {
        caddy.put(NAME, pair("h1", 30));
        target("ldap", "node1", compose(NAME, null));
        Set<String> deferred = RepoLock.run(() -> {
            try (NodeExecutor ex = new Fake("node1")) {
                return svc.beforeStart(ex, BASE, spec("ldap", "node1"), compose(NAME, null), null,
                        new StringBuilder());
            }
        });
        assertEquals(Set.of(), deferred);
        Duration t = timeouts.get("edge1|read " + NAME);
        assertTrue(t != null && t.compareTo(CertDeliveryService.HOOK_EDGE_TIMEOUT) <= 0
                && CertDeliveryService.HOOK_EDGE_TIMEOUT.toSeconds() <= 10, "čitanje edgea pod RepoLockom: " + t);
    }

    // ---------------------------------------------------------------- završni pregled plana 12

    @Test
    void edgeSessionOpenIsBoundedUnderRepoLock() {
        caddy.put(NAME, pair("h1", 30));
        target("ldap", "node1", compose(NAME, null));
        svc.hookEdgeTimeout = Duration.ofMillis(200);
        edgeOpenDelayMs = 3000;
        long t0 = System.nanoTime();
        Set<String> deferred = RepoLock.run(() -> {
            try (NodeExecutor ex = new Fake("node1")) {
                return svc.beforeStart(ex, BASE, spec("ldap", "node1"), compose(NAME, null), null,
                        new StringBuilder());
            }
        });
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 1500, "otvaranje sesije prema edgeu pod RepoLockom traje " + ms + " ms");
        assertEquals(Set.of("ldap"), deferred, "spor edge: odgoda, posao čekanja čita izvan RepoLocka");
    }

    @Test
    void edgeFileReadsInHookGoThroughBoundedExec() {
        target("ldap", "node1", compose(NAME, null));
        sourceOverride = (ex, e, name) -> {
            ex.read("/srv/caddy/" + name + ".crt");
            return Optional.of(pair("h1", 30));
        };
        try (NodeExecutor ex = new Fake("node1")) {
            svc.beforeStart(ex, BASE, spec("ldap", "node1"), compose(NAME, null), null, new StringBuilder());
        }
        String cat = cmds("edge1").stream().filter(c -> c.contains("cat -- ")).findFirst()
                .orElseThrow(() -> new AssertionError("čitanje mimo roka: " + cmds("edge1")));
        Duration t = timeouts.get("edge1|" + cat);
        assertTrue(t.compareTo(CertDeliveryService.HOOK_EDGE_TIMEOUT) <= 0, t.toString());
    }

    static byte[] withApp(String name) {
        return (new String(compose(name, null), StandardCharsets.UTF_8) + """
                  app:
                    image: y:1
                    depends_on: [ldap]
                """).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void redeployDuringWaitUpdatesPendingTargetAndContainers() {
        start("ldap", "node1", compose(NAME, null));
        assertEquals(Set.of("ldap", "app"), start("ldap", "node1", withApp(NAME)));
        assertEquals(1, jobs.size(), "isti posao čekanja");
        assertEquals(List.of("ldap", "app"), store.waits().get(0).containers(), "red cert_wait dopunjen");
        caddy.put(NAME, pair("h1", 90));
        jobs.get(0).run();
        assertTrue(ran("node1", "up -d ldap app"), cmds("node1").toString());
        assertTrue(store.waits().isEmpty());
    }

    @Test
    void unexpectedErrorInWaitFailsApplyAndCleansUp() {
        start("ldap", "node1", compose(NAME, null));
        nodeOpenError = new java.io.UncheckedIOException(new java.io.IOException("veza pukla"));
        jobs.get(0).run();
        assertTrue(applyStatus.failed("ldap"));
        assertTrue(store.waits().isEmpty());
        assertTrue(svc.issues("ldap").stream().anyMatch(a -> a.message().contains("veza pukla")),
                svc.issues("ldap").toString());
    }

    @Test
    void checkResumesWaitThatHasNoJob() {
        start("ldap", "node1", compose(NAME, null));
        jobs.clear();
        newService(); // posao nestao, red ostao; provjera ga nastavlja (ne samo start)
        svc.check();
        assertEquals(1, jobs.size());
        svc.check();
        assertEquals(1, jobs.size(), "aktivno čekanje se ne pokreće dvaput");
    }

    @Test
    void deployFailureCancelsWait() {
        start("ldap", "node1", compose(NAME, null));
        svc.deployFailed("ldap");
        caddy.put(NAME, pair("h1", 90));
        jobs.get(0).run();
        assertFalse(ran("node1", " up -d"), cmds("node1").toString());
        assertTrue(store.waits().isEmpty());
    }

    @Test
    void validDeliveredCertIsNotDeferredWhenEdgeIsDown() {
        caddy.put(NAME, pair("h1", 30));
        assertEquals(Set.of(), start("ldap", "node1", compose(NAME, null)));
        sourceOverride = (ex, e, name) -> {
            throw new IllegalStateException("edge nedostupan");
        };
        assertEquals(Set.of(), start("ldap", "node1", compose(NAME, null)), "važeći par je već na nodeu");
        assertTrue(jobs.isEmpty());
    }

    @Test
    void pkcs12WithoutPasswordFailsDeployAtOnce() {
        byte[] c = new String(compose(NAME, null), StandardCharsets.UTF_8)
                .replace("      spaas.tls.dir: /certs\n", "      spaas.tls.dir: /certs\n      spaas.tls.format: pkcs12\n")
                .getBytes(StandardCharsets.UTF_8);
        assertTrue(new String(c, StandardCharsets.UTF_8).contains("pkcs12"));
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> start("ldap", "node1", c));
        assertTrue(e.getMessage().contains("TLS_P12_PASSWORD"), e.getMessage());
        assertTrue(jobs.isEmpty());
    }
}
