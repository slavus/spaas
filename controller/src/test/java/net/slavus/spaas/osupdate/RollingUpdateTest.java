package net.slavus.spaas.osupdate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.osupdate.NodeUpdateJob.RollingRequest;
import net.slavus.spaas.osupdate.RollingUpdate.NodeOutcome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RollingUpdateTest {

    @TempDir
    Path tmp;

    @Test
    void rollingOrderEdgeLast() {
        assertEquals(List.of(List.of("a"), List.of("c"), List.of("b"), List.of("z"), List.of("edge")),
                RollingUpdate.plan(List.of("edge", "z", "b", "c", "a"), Set.of("b", "z", "edge"), "edge", 1));
        assertEquals(List.of(List.of("a"), List.of("b")),
                RollingUpdate.plan(List.of("b", "a"), Set.of("b"), "edge", 1), "edge nije na popisu");
        assertThrows(IllegalArgumentException.class, () -> RollingUpdate.plan(List.of("a"), Set.of(), "edge", 3));
    }

    @Test
    void parallelTwoKeepsEdgeLastAndAlone() throws Exception {
        List<List<String>> plan = RollingUpdate.plan(List.of("edge", "n1", "n2", "n3", "n4", "n5"),
                Set.of("n2", "n3", "edge"), "edge", 2);
        // bez servisa (n1, n4, n5), pa sa servisima (n2, n3), edge sam
        assertEquals(List.of(List.of("n1", "n4"), List.of("n5"), List.of("n2", "n3"), List.of("edge")), plan);
        assertEquals(List.of(List.of("n1", "n4", "n5"), List.of("n2", "n3"), List.of("edge")),
                RollingUpdate.plan(List.of("edge", "n1", "n2", "n3", "n4", "n5"), Set.of("n2", "n3", "edge"),
                        "edge", 4));

        // nodeovi serije rade istodobno, a edge tek kad je serija prije njega gotova
        OsUpdateFixture f = new OsUpdateFixture(tmp);
        Job job = f.jobs.get(f.jobs.start("test", "admin", j -> { })).orElseThrow();
        CountDownLatch bothRunning = new CountDownLatch(2);
        List<String> concurrentWithEdge = new java.util.concurrent.CopyOnWriteArrayList<>();
        Set<String> running = ConcurrentHashMap.newKeySet();
        List<NodeOutcome> out = RollingUpdate.run(job, List.of(List.of("n1", "n4"), List.of("edge")), n -> {
            running.add(n);
            if (!n.equals("edge")) {
                bothRunning.countDown();
                try {
                    assertTrue(bothRunning.await(5, TimeUnit.SECONDS), "n1 i n4 nisu radili istodobno");
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            } else {
                running.stream().filter(r -> !r.equals("edge")).forEach(concurrentWithEdge::add);
            }
            running.remove(n);
            return NodeOutcome.ok(n);
        });
        assertEquals(3, out.size());
        assertTrue(out.stream().allMatch(NodeOutcome::ok));
        assertEquals(List.of(), concurrentWithEdge);
    }

    @Test
    void rollingStopsOnFailedHealthCheck() throws Exception {
        OsUpdateFixture f = new OsUpdateFixture(tmp);
        // n3 (servis shop) se nakon restarta ne digne
        f.node("n3").rebootRequiredAfterUpgrade = true;
        f.node("n3").afterReboot.put("shop", List.of());
        f.node("n2").rebootRequiredAfterUpgrade = true;
        NodeUpdateJob svc = f.job();
        Job.Snapshot s = f.await(svc.startRolling(new RollingRequest(List.of("edge", "n1", "n2", "n3", "n4"), false,
                "if-needed", 1, null), "admin"));

        assertEquals(Job.FAILED, s.status(), s.log());
        // n1, n4 (bez servisa), pa n2 i n3; n3 pada, edge se ne dira
        assertEquals(List.of("n1", "n4", "n2", "n3"), f.upgradeOrder);
        assertTrue(f.node("edge").commands().isEmpty(), f.node("edge").commands().toString());
        Job.StepView summary = s.steps().stream().filter(v -> v.name().equals("Postupno ažuriranje")).findFirst()
                .orElseThrow();
        assertEquals("failed", summary.status());
        assertTrue(summary.detail().contains("node n3, servis shop"), summary.detail());
        assertTrue(summary.detail().contains("Nisu dirani: edge"), summary.detail());
        assertTrue(s.steps().stream().anyMatch(v -> v.name().equals("n3: Health check: shop")
                && v.status().equals("failed")));
        for (String n : List.of("edge", "n1", "n2", "n3", "n4")) assertTrue(f.ops.busy(n).isEmpty(), n);
    }

    @Test
    void rollingStopsInParallelBatchButLetsRunningMembersFinish() throws Exception {
        OsUpdateFixture f = new OsUpdateFixture(tmp);
        f.node("n2").rebootRequiredAfterUpgrade = true;
        f.node("n2").afterReboot.put("app", List.of("db"));
        NodeUpdateJob svc = f.job();
        Job.Snapshot s = f.await(svc.startRolling(new RollingRequest(List.of("edge", "n2", "n3"), false, "if-needed", 2,
                null), "admin"));
        assertEquals(Job.FAILED, s.status());
        // n2 i n3 u istoj seriji: n3 završava, edge se ne pokreće
        assertTrue(f.upgradeOrder.containsAll(List.of("n2", "n3")), f.upgradeOrder.toString());
        assertFalse(f.upgradeOrder.contains("edge"));
        assertTrue(s.steps().stream().anyMatch(v -> v.name().equals("n3: Novo stanje ažuriranja")));
        assertTrue(s.steps().stream().anyMatch(v -> v.detail().contains("node n2, servis app")), s.steps().toString());
    }

    @Test
    void rollingValidatesBeforeStart() throws Exception {
        OsUpdateFixture f = new OsUpdateFixture(tmp);
        NodeUpdateJob svc = f.job();
        assertThrows(IllegalArgumentException.class, () -> svc.startRolling(new RollingRequest(List.of(), null, null,
                null, null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> svc.startRolling(new RollingRequest(List.of("n1"), null,
                null, 3, null), "admin"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> svc.startRolling(new RollingRequest(
                List.of("n1", "nema"), null, null, null, null), "admin"));
        // n2 nema prozor ažuriranja
        assertThrows(IllegalArgumentException.class, () -> svc.startRolling(new RollingRequest(List.of("n2", "n3"),
                null, "window", null, null), "admin"));
        // različiti prozori
        f.commit(java.util.Map.of("nodes/n4.yml", "name: n4\naddress: 203.0.113.5\nhostKey: SHA256:d\n"
                + "origin: spaas\nupdates: {window: \"Sat 03:00-05:00\"}\n"
                + "os: {id: ubuntu, version: \"24.04\", family: debian}\n"));
        IllegalArgumentException w = assertThrows(IllegalArgumentException.class, () -> svc.startRolling(
                new RollingRequest(List.of("n3", "n4"), null, "window", null, null), "admin"));
        assertTrue(w.getMessage().contains("isti prozor"), w.getMessage());
        f.ops.claim("n4", "restart noda");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> svc.startRolling(
                new RollingRequest(List.of("n1", "n4"), null, null, null, null), "admin"));
        assertTrue(e.getMessage().contains("n4"));
        assertTrue(f.upgradeOrder.isEmpty());
    }

    /**
     * Postupno ažuriranje s politikom window: nadogradnja svih odmah, a restarti su jedan plan na početku prozora, istim
     * redoslijedom i sa stajanjem na prvom neuspjehu.
     */
    @Test
    void rollingWithWindowRebootsInOrderAtWindowStartAndStops() throws Exception {
        OsUpdateFixture f = new OsUpdateFixture(tmp);
        for (String n : List.of("n1", "n3", "n4")) f.node(n).rebootRequiredAfterUpgrade = true;
        // n1 se nakon restarta ne vrati: n4 i n3 se ne restartaju
        f.node("n1").downAfterReboot.set(Integer.MAX_VALUE);
        NodeUpdateJob svc = f.job();
        Job.Snapshot s = f.await(svc.startRolling(new RollingRequest(List.of("n3", "n4", "n1"), false, "window", 1,
                null), "admin"));
        assertEquals(Job.OK, s.status(), s.log());
        assertEquals(List.of("n1", "n4", "n3"), f.upgradeOrder);
        for (String n : List.of("n1", "n3", "n4")) {
            assertFalse(f.node(n).commands().contains(NodeUpdateJob.REBOOT), n);
            assertTrue(f.ops.busy(n).isEmpty(), n);
        }
        assertTrue(s.steps().stream().anyMatch(v -> v.name().equals("Restart u prozoru")
                && v.detail().contains("n1, n4, n3")), s.steps().toString());

        f.now.set(Instant.parse("2026-11-08T03:00:00Z"));
        int before = f.jobIds.size();
        svc.tick();
        List<Job> started = f.startedJobs(before);
        assertEquals(1, started.size());
        Job.Snapshot r = f.await(started.get(0).id());
        assertEquals(Job.FAILED, r.status());
        assertTrue(f.node("n1").commands().contains(NodeUpdateJob.REBOOT));
        assertFalse(f.node("n4").commands().contains(NodeUpdateJob.REBOOT));
        assertFalse(f.node("n3").commands().contains(NodeUpdateJob.REBOOT));
        Job.StepView summary = r.steps().stream().filter(v -> v.name().equals("Restart u prozoru")).findFirst()
                .orElseThrow();
        assertTrue(summary.detail().contains("node n1") && summary.detail().contains("Nisu dirani: n4, n3"),
                summary.detail());
        assertEquals("failed", f.status().status("n4").plannedReboot().state());
    }
}
