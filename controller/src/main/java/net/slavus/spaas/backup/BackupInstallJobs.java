package net.slavus.spaas.backup;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.stream.Collectors;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;

/**
 * Instalacija backupa na nodeove kao posao: {@code spaas-node} može tražiti build imagea {@code spaas/node} na nodeu
 * (minute), pa HTTP zahtjev (dodavanje noda, promjena osnovne putanje, vjerodajnice i cilj backupa) vraća id posla
 * umjesto da čeka (ostatak plana 3).
 */
@ApplicationScoped
public class BackupInstallJobs {

    private final JobService jobs;
    private final BackupInstaller installer;

    @Inject
    public BackupInstallJobs(JobService jobs, BackupInstaller installer) {
        this.jobs = jobs;
        this.installer = installer;
    }

    /** {@code spaas-node}, {@code node.env} i servisi noda; vraća id posla. */
    public String node(String node, String user) {
        return jobs.start("Instalacija backupa na node " + node, user,
                job -> installer.installNode(node, job.step("spaas-node i backup na " + node)));
    }

    /**
     * Kao {@link #node(String, String)}, ali posao radi kao vlasnik noda koji je pozivatelj već zauzeo
     * ({@code NodeOps.claim}), a {@code done} (otpuštanje noda) se zove na kraju posla, i kad ne uspije.
     */
    public String node(String node, String user, net.slavus.spaas.node.NodeOps ops, Runnable done) {
        return jobs.start("Instalacija backupa na node " + node, user, job -> {
            try {
                ops.asOwner(node, () -> installer.installNode(node, job.step("spaas-node i backup na " + node)));
            } finally {
                done.run();
            }
        });
    }

    /** Svi nodeovi (promjena cilja backupa); vraća id posla. */
    public String all(String user) {
        return jobs.start("Instalacija backupa na sve nodeove", user, job -> {
            JobStep step = job.step("spaas-node i backup na svim nodeovima");
            installer.installAll();
            Map<String, String> failed = installer.errors().entrySet().stream()
                    .filter(e -> e.getKey().startsWith(BackupInstaller.NODE_ERROR_PREFIX))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
            if (failed.isEmpty()) {
                step.ok("svi nodeovi");
            } else {
                step.fail(String.join("; ", failed.values()));
            }
        });
    }
}
