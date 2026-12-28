package net.slavus.spaas.testsupport;

import java.time.Duration;
import java.util.List;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;

/**
 * Čekanje poslova u testu. Posao radi u svojoj niti i može commitati (npr. instalacija backupa generira restic lozinku
 * servisa), pa test koji uspoređuje HEAD mora pričekati poslove koje je pokrenuo (i one zaostale iz ranijih testova u
 * istoj Quarkus aplikaciji) prije nego što zapamti HEAD.
 */
public final class Jobs {

    public static final Duration TIMEOUT = Duration.ofSeconds(30);

    private Jobs() {}

    /** Čeka kraj posla {@code id}; vraća posao. */
    public static Job await(JobService jobs, String id) {
        Job job = jobs.get(id).orElseThrow(() -> new AssertionError("nema posla " + id));
        if (!job.await(TIMEOUT)) {
            throw new AssertionError("posao " + job.title() + " nije završio za " + TIMEOUT.toSeconds() + " s");
        }
        return job;
    }

    /** Čeka dok ne završe svi poslovi koji upravo rade. */
    public static void awaitIdle(JobService jobs) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        List<Job> running = jobs.runningJobs();
        while (!running.isEmpty()) {
            for (Job j : running) {
                long left = deadline - System.nanoTime();
                if (left <= 0 || !j.await(Duration.ofNanos(left))) {
                    throw new AssertionError("poslovi nisu završili za " + TIMEOUT.toSeconds() + " s: "
                            + jobs.runningJobs().stream().map(Job::title).toList());
                }
            }
            running = jobs.runningJobs();
        }
    }
}
