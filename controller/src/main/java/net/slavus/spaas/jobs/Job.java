package net.slavus.spaas.jobs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Dugotrajni posao (uvoz, usklađivanje...) s koracima i logom. Status je {@code running}, {@code ok},
 * {@code failed} ili {@code rolled-back}; postavlja ga {@link JobService} kad posao završi.
 */
public final class Job {

    public static final String RUNNING = "running";
    public static final String OK = "ok";
    public static final String FAILED = "failed";
    public static final String ROLLED_BACK = "rolled-back";

    /** Stanje posla za API. */
    /** {@code code}: strojni ishod posla za GUI (npr. {@code LDAP_SYNC_THRESHOLD}) ili null. */
    public record Snapshot(String id, String title, String status, List<StepView> steps, String log,
            Instant startedAt, Instant finishedAt, String code) {}

    public record StepView(String name, String status, String detail) {}

    private final String id;
    private final String title;
    private final String user;
    private final String service;
    private final Instant startedAt = Instant.now();
    private final List<JobStep> steps = new ArrayList<>();
    private final StringBuilder log = new StringBuilder();
    private final CountDownLatch done = new CountDownLatch(1);
    private volatile String status = RUNNING;
    private volatile boolean rolledBack;
    private volatile Instant finishedAt;
    private volatile String code;

    Job(String id, String title, String user, String service) {
        this.id = id;
        this.title = title;
        this.user = user;
        this.service = service;
    }

    public String id() {
        return id;
    }

    public String title() {
        return title;
    }

    public String user() {
        return user;
    }

    /** Servis nad kojim posao radi (za vidljivost posla); null za posao klastera ili noda. */
    public String service() {
        return service;
    }

    public String status() {
        return status;
    }

    /** Novi korak u stanju {@code running}. */
    public JobStep step(String name) {
        JobStep s = new JobStep(this, name);
        synchronized (this) {
            steps.add(s);
        }
        log("→ " + name);
        return s;
    }

    public synchronized void log(String line) {
        log.append(line);
        if (!line.endsWith("\n")) {
            log.append('\n');
        }
    }

    /** Posao je nakon neuspjeha vratio prethodno stanje; završava kao {@code rolled-back}. */
    public void rolledBack() {
        rolledBack = true;
    }

    /** Čeka kraj posla; false ako je isteklo vrijeme. */
    public boolean await(Duration timeout) {
        try {
            return done.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Strojni ishod posla (GUI ga čita umjesto teksta koraka). */
    public void code(String c) {
        this.code = c;
    }

    public synchronized Snapshot snapshot() {
        List<StepView> views = steps.stream().map(s -> new StepView(s.name(), s.status(), s.detail())).toList();
        return new Snapshot(id, title, status, views, log.toString(), startedAt, finishedAt, code);
    }

    /** Završetak bez iznimke: neuspio korak znači {@code failed}. */
    void complete() {
        boolean anyFailed;
        synchronized (this) {
            anyFailed = steps.stream().anyMatch(s -> s.status().equals(JobStep.FAILED));
        }
        finish(rolledBack ? ROLLED_BACK : anyFailed ? FAILED : OK);
    }

    /** Završetak s iznimkom: koraci koji su još u tijeku postaju neuspjeli s porukom greške. */
    void completeExceptionally(Throwable error) {
        String msg = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        List<JobStep> running;
        synchronized (this) {
            running = steps.stream().filter(s -> s.status().equals(JobStep.RUNNING)).toList();
        }
        if (running.isEmpty()) {
            log("✗ " + msg);
        }
        running.forEach(s -> s.fail(msg));
        finish(rolledBack ? ROLLED_BACK : FAILED);
    }

    private void finish(String finalStatus) {
        finishedAt = Instant.now();
        status = finalStatus;
        log("status: " + finalStatus);
    }

    void markDone() {
        done.countDown();
    }
}
