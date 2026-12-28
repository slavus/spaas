package net.slavus.spaas.testsupport;

import io.quarkus.arc.Arc;
import io.quarkus.arc.InstanceHandle;
import io.quarkus.test.junit.callback.QuarkusTestBeforeEachCallback;
import io.quarkus.test.junit.callback.QuarkusTestMethodContext;
import net.slavus.spaas.jobs.JobService;

/**
 * Prije svakog {@code @QuarkusTest} testa čeka da završe poslovi koje su pokrenuli raniji testovi: svi testovi dijele
 * jednu aplikaciju (i git repo), a zaostali posao može commitati usred testa koji uspoređuje HEAD. Testovi koji sami
 * pokreću posao i potom uspoređuju HEAD čekaju taj posao ({@link Jobs#await}).
 */
public class AwaitJobsBeforeEach implements QuarkusTestBeforeEachCallback {

    @Override
    public void beforeEach(QuarkusTestMethodContext context) {
        if (Arc.container() == null) {
            return;
        }
        try (InstanceHandle<JobService> jobs = Arc.container().instance(JobService.class)) {
            if (jobs.isAvailable()) {
                Jobs.awaitIdle(jobs.get());
            }
        }
    }
}
