package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.node.NodeOps;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** Ponovna instalacija spaas-node: posao drži node do kraja, a ponovljeni klik dobiva isti posao. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class NodeInstallJobTest {

    @InjectMock
    BackupInstaller installer;

    @Inject
    NodeOps nodeOps;

    @Test
    void jobHoldsNodeAndDuplicateClickGetsSameJob() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.when(installer.installNode(Mockito.eq("edge"), Mockito.any())).thenAnswer(i -> {
            started.countDown();
            // posao radi kao vlasnik noda
            assertTrue(nodeOps.owns("edge"));
            release.await(10, TimeUnit.SECONDS);
            return true;
        });
        String token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
        String first = given().cookie("spaas_session", token).post("/api/nodes/edge/install").then().statusCode(200)
                .extract().path("jobId");
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertEquals("ponovna instalacija spaas-node", nodeOps.busy("edge").orElse(null),
                    "node je zauzet dok posao radi");
            String second = given().cookie("spaas_session", token).post("/api/nodes/edge/install").then()
                    .statusCode(200).extract().path("jobId");
            assertEquals(first, second, "dvostruki klik ne pokreće drugu instalaciju");
        } finally {
            release.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (nodeOps.busy("edge").isPresent() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(nodeOps.busy("edge").isEmpty(), "node je otpušten na kraju posla");
        Mockito.verify(installer, Mockito.times(1)).installNode(Mockito.eq("edge"), Mockito.any());
    }

    @Inject
    net.slavus.spaas.jobs.JobService jobs;

    private String login() {
        return given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204).extract().cookie("spaas_session");
    }

    private net.slavus.spaas.jobs.Job.Snapshot finished(String id) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            var s = jobs.get(id).orElseThrow().snapshot();
            if (!"running".equals(s.status())) return s;
            Thread.sleep(20);
        }
        throw new AssertionError("posao " + id + " nije završio");
    }

    @Test
    void installAllInstallsEachNodeHoldingItAndDedupes() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Mockito.when(installer.installNode(Mockito.eq("edge"), Mockito.any())).thenAnswer(i -> {
            started.countDown();
            assertTrue(nodeOps.owns("edge"));
            release.await(10, TimeUnit.SECONDS);
            i.<net.slavus.spaas.jobs.JobStep>getArgument(1).ok("spaas-node radi");
            return true;
        });
        String token = login();
        String first = given().cookie("spaas_session", token).post("/api/nodes/install-all").then().statusCode(200)
                .extract().path("jobId");
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            assertEquals("ponovna instalacija spaas-node", nodeOps.busy("edge").orElse(null));
            // dvostruki klik: isti posao; instalacija jednog noda dok ga posao drži: 409
            assertEquals(first, given().cookie("spaas_session", token).post("/api/nodes/install-all").then()
                    .statusCode(200).extract().path("jobId"));
        } finally {
            release.countDown();
        }
        var s = finished(first);
        assertEquals("ok", s.status(), s.toString());
        assertTrue(nodeOps.busy("edge").isEmpty(), "node je otpušten");
        Mockito.verify(installer, Mockito.times(1)).installNode(Mockito.eq("edge"), Mockito.any());

        // zauzet node (druga operacija) se preskače, posao javlja zašto
        nodeOps.claim("edge", "ažuriranje OS-a");
        try {
            String second = given().cookie("spaas_session", token).post("/api/nodes/install-all").then()
                    .statusCode(200).extract().path("jobId");
            assertTrue(!second.equals(first), "novi posao nakon završetka prethodnog");
            var skipped = finished(second);
            assertEquals("failed", skipped.status());
            assertTrue(skipped.steps().get(0).detail().contains("ažuriranje OS-a"), skipped.toString());
            Mockito.verify(installer, Mockito.times(1)).installNode(Mockito.eq("edge"), Mockito.any());
        } finally {
            nodeOps.release("edge");
        }
    }
}
