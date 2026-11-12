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
}
