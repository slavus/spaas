package net.slavus.spaas.jobs;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.slavus.spaas.auth.Audit;
import org.jboss.logging.Logger;

/**
 * Pokreće poslove u virtualnim nitima i čuva zadnjih {@value #KEEP} u memoriji; početak i kraj idu u audit. Dok
 * kontroler čeka restart ({@link net.slavus.spaas.change.ControllerRestart}) novi posao se ne pokreće (409).
 */
@ApplicationScoped
public class JobService {

    static final int KEEP = 100;
    private static final Logger LOG = Logger.getLogger(JobService.class);

    private final Audit audit;
    private final Map<String, Job> jobs = new LinkedHashMap<>();

    private final net.slavus.spaas.change.ControllerRestart restart;

    public JobService(Audit audit) {
        this(audit, null);
    }

    @Inject
    public JobService(Audit audit, net.slavus.spaas.change.ControllerRestart restart) {
        this.audit = audit;
        this.restart = restart;
    }

    /** Posao klastera ili noda (bez servisa); vraća id posla odmah, {@code work} se izvodi u novoj virtualnoj niti. */
    public String start(String title, String user, Consumer<Job> work) {
        return start(title, user, null, work);
    }

    /**
     * Posao nad servisom {@code service} (vidi ga tko vidi servis); vraća id posla odmah, {@code work} se izvodi u
     * novoj virtualnoj niti.
     */
    public String start(String title, String user, String service, Consumer<Job> work) {
        if (restart != null) {
            var r = restart.reason();
            if (r.isPresent()) {
                throw new net.slavus.spaas.change.RestartPendingException("Kontroler se ponovno pokreće (" + r.get()
                        + "), posao „" + title + "“ nije pokrenut");
            }
        }
        Job job = new Job(UUID.randomUUID().toString(), title, user, service);
        // audit prije upisa u popis: ako ne uspije, ne ostaje posao „running“ bez niti
        audit.record(user, "posao pokrenut", job.id() + " " + title);
        synchronized (jobs) {
            jobs.put(job.id(), job);
            while (jobs.size() > KEEP) {
                jobs.remove(jobs.keySet().iterator().next());
            }
        }
        Thread.ofVirtual().name("job-" + job.id()).start(() -> run(job, work));
        return job.id();
    }

    public Optional<Job> get(String id) {
        synchronized (jobs) {
            return Optional.ofNullable(jobs.get(id));
        }
    }

    /** Poslovi koji još traju, od najstarijeg. */
    public List<Job.Snapshot> running() {
        return runningJobs().stream().map(Job::snapshot).toList();
    }

    /** Poslovi koji još traju, od najstarijeg (s pokretačem i servisom, za filtriranje po pravima). */
    public List<Job> runningJobs() {
        synchronized (jobs) {
            return jobs.values().stream()
                    .filter(j -> Job.RUNNING.equals(j.status()))
                    .toList();
        }
    }

    private void run(Job job, Consumer<Job> work) {
        try {
            try {
                work.accept(job);
                job.complete();
            } catch (RuntimeException | Error e) {
                LOG.warn("Posao " + job.title() + " nije uspio", e);
                job.completeExceptionally(e);
            }
            audit.record(job.user(), "posao završen", job.id() + " " + job.title() + " (" + job.status() + ")");
        } catch (RuntimeException e) {
            LOG.error("Zapis kraja posla " + job.title() + " u audit nije uspio", e);
        } finally {
            job.markDone();
        }
    }
}
