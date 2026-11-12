package net.slavus.spaas.jobs;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import net.slavus.spaas.auth.Audit;
import org.junit.jupiter.api.Test;

class JobServiceTest {

    final List<String> audits = new CopyOnWriteArrayList<>();
    final JobService jobs = new JobService(new Audit() {
        @Override
        public void record(String user, String action, String object) {
            audits.add(user + "|" + action + "|" + object);
        }
    });

    private Job finished(String id) {
        Job job = jobs.get(id).orElseThrow();
        assertTrue(job.await(Duration.ofSeconds(10)), "posao nije završio");
        return job;
    }

    @Test
    void failedStartAuditLeavesNoRunningJob() {
        JobService failing = new JobService(new Audit() {
            @Override
            public void record(String user, String action, String object) {
                throw new IllegalStateException("Zapis u audit nije uspio");
            }
        });
        assertThrows(IllegalStateException.class, () -> failing.start("Ključevi", "spaas", job -> {}));
        assertEquals(List.of(), failing.runningJobs(), "posao bez niti ne smije ostati „running“");
    }

    @Test
    void stepsAndStatusRecorded() {
        AtomicBoolean virtual = new AtomicBoolean();
        String id = jobs.start("Uvoz demo", "ana", job -> {
            virtual.set(Thread.currentThread().isVirtual());
            job.step("kopiranje").ok("3 datoteke");
            job.log("sve kopirano");
            job.step("commit").ok("abc123");
        });

        Job.Snapshot s = finished(id).snapshot();

        assertTrue(virtual.get(), "posao se izvodi u virtualnoj niti");
        assertEquals(id, s.id());
        assertEquals("Uvoz demo", s.title());
        assertEquals("ok", s.status());
        assertEquals(List.of(new Job.StepView("kopiranje", "ok", "3 datoteke"),
                new Job.StepView("commit", "ok", "abc123")), s.steps());
        assertTrue(s.log().contains("sve kopirano"), s.log());
        assertTrue(s.log().contains("kopiranje"), s.log());
        assertTrue(s.log().contains("abc123"), s.log());
        assertNotNull(s.startedAt());
        assertNotNull(s.finishedAt());
        // radnja je stalna (filtar audita), naslov je u objektu
        assertEquals(List.of("ana|posao pokrenut|" + id + " Uvoz demo", "ana|posao završen|" + id + " Uvoz demo (ok)"),
                audits);
    }

    @Test
    void failingWorkMarksFailed() {
        String id = jobs.start("Usklađivanje", "ana", job -> {
            job.step("kopija").ok("");
            job.step("zaustavljanje");
            throw new IllegalStateException("docker nije dostupan");
        });

        Job.Snapshot s = finished(id).snapshot();

        assertEquals("failed", s.status());
        assertEquals("ok", s.steps().get(0).status());
        assertEquals(new Job.StepView("zaustavljanje", "failed", "docker nije dostupan"), s.steps().get(1));
        assertTrue(s.log().contains("docker nije dostupan"), s.log());
        assertEquals("ana|posao završen|" + id + " Usklađivanje (failed)", audits.get(1));
    }

    @Test
    void explicitlyFailedStepMarksJobFailed() {
        String id = jobs.start("Posao", "ana", job -> job.step("a").fail("ne valja"));

        Job.Snapshot s = finished(id).snapshot();

        assertEquals("failed", s.status());
        assertEquals(new Job.StepView("a", "failed", "ne valja"), s.steps().get(0));
    }

    @Test
    void rolledBackJobKeepsRolledBackStatus() {
        String id = jobs.start("Usklađivanje", "ana", job -> {
            job.step("seljenje").fail("disk pun");
            job.step("povratak").ok("izvorni projekt pokrenut");
            job.rolledBack();
        });

        assertEquals("rolled-back", finished(id).snapshot().status());
        assertEquals("ana|posao završen|" + id + " Usklađivanje (rolled-back)", audits.get(1));
    }

    @Test
    void keepsOnlyLast100Jobs() {
        String first = jobs.start("posao 0", "ana", job -> {});
        finished(first);
        String last = null;
        for (int i = 1; i <= 100; i++) {
            last = jobs.start("posao " + i, "ana", job -> {});
        }

        assertTrue(jobs.get(first).isEmpty());
        assertTrue(jobs.get(last).isPresent());
        assertTrue(jobs.get("nepostojeci").isEmpty());
    }
}
