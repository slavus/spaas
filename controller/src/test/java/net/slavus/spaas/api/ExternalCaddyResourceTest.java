package net.slavus.spaas.api;

import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.InjectMock;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.rbac.RbacFixture;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.FakeUserCaddy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** {@code /api/caddy/external}: prava, view-as, odbijene radnje spaasova Caddyja i odgovori bez korisnikove konfiguracije. */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class ExternalCaddyResourceTest {

    private static final Map<String, String> BODY = Map.of("container", FakeUserCaddy.NAME);

    @InjectMock NodeExecutors executors;
    @Inject GitStore git;
    @Inject UserStore users;
    FakeUserCaddy user;

    @BeforeEach
    void setUp() {
        user = new FakeUserCaddy().enabled();
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(user.ex);
    }

    private static String admin() {
        return RbacFixture.login("admin", RbacFixture.ADMIN_PASSWORD);
    }

    @Test
    void requiresClusterSettings() {
        RbacFixture.ensure(users, git);
        try {
            for (String name : new String[] {"viewer", "operator"}) {
                String t = RbacFixture.login(name);
                RbacFixture.as(t).get("/api/caddy/external").then().statusCode(403);
                for (String op : new String[] {"check", "enable", "disable"}) {
                    RbacFixture.as(t).body(BODY).post("/api/caddy/external/" + op).then().statusCode(403);
                }
            }
            assertEquals(java.util.List.of(), user.ex.commands());
        } finally {
            RbacFixture.resetRbac(git);
        }
    }

    @Test
    void viewAsCannotEnable() {
        RbacFixture.ensure(users, git);
        try {
            String t = admin();
            RbacFixture.as(t).body(Map.of("username", "viewer")).post("/api/auth/view-as").then().statusCode(204);
            for (String op : new String[] {"check", "enable", "disable"}) {
                RbacFixture.as(t).body(BODY).post("/api/caddy/external/" + op).then().statusCode(403)
                        .body("code", equalTo("VIEW_AS_READ_ONLY"));
            }
            RbacFixture.as(t).delete("/api/auth/view-as").then().statusCode(204);
        } finally {
            RbacFixture.resetRbac(git);
        }
    }

    @Test
    void responsesHaveNoUserConfig() {
        String t = admin();
        user.extra = ",\"tajna\":\"" + FakeUserCaddy.SECRET + "\"";
        String ok = RbacFixture.as(t).body(BODY).post("/api/caddy/external/check").then().statusCode(200)
                .body("conditions.id", hasItems("running", "conf-directory", "network", "admin", "import-sites"))
                .extract().asString();
        user.userError = "/etc/caddy/Caddyfile:7";
        String bad = RbacFixture.as(t).body(BODY).post("/api/caddy/external/check").then().statusCode(200)
                .body("ready", equalTo(false)).extract().asString();
        String refused = RbacFixture.as(t).body(BODY).post("/api/caddy/external/enable").then().statusCode(422)
                .body("violations[0].code", equalTo("CADDY_NOT_READY")).extract().asString();
        for (String r : new String[] {ok, bad, refused}) {
            assertFalse(r.contains(FakeUserCaddy.SECRET) || r.contains("moja.example.hr") || r.contains("\"apps\""), r);
        }
        RbacFixture.as(t).body(Map.of("container", "a;id")).post("/api/caddy/external/check").then().statusCode(422)
                .body("violations[0].code", equalTo("CADDY_CONTAINER_INVALID"));
        RbacFixture.as(t).body("{}").post("/api/caddy/external/enable").then().statusCode(422);
    }

    @Test
    void managedOnlyEndpointsReturn409() {
        String t = admin();
        String before = new String(git.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8);
        commit(before + "caddy:\n  takenOver: false\n  mode: external\n  container: " + FakeUserCaddy.NAME + "\n");
        try {
            String head = git.head();
            RbacFixture.as(t).get("/api/caddy/external").then().statusCode(200).body("enabled", equalTo(true))
                    .body("container", equalTo(FakeUserCaddy.NAME));
            RbacFixture.as(t).get("/api/routes").then().statusCode(200).body("externalCaddy", equalTo(true));
            Map<String, Object> manual = Map.of("text", "x.example.org {\n\trespond ok\n}\n", "expectedHead", head);
            RbacFixture.as(t).body(manual).put("/api/caddy/manual").then().statusCode(409)
                    .body("code", equalTo("CADDY_EXTERNAL"));
            RbacFixture.as(t).body(Map.of("path", "x.caddy", "text", "# x\n", "expectedHead", head))
                    .put("/api/caddy/conf").then().statusCode(409).body("code", equalTo("CADDY_EXTERNAL"));
            RbacFixture.as(t).body(Map.of("to", "route", "expectedHead", head, "expectedBlock", "x"))
                    .post("/api/caddy/manual/blocks/0/convert").then().statusCode(409)
                    .body("code", equalTo("CADDY_EXTERNAL"));
            RbacFixture.as(t).body(Map.of("expectedHead", head, "provider", "hetzner", "values",
                    Map.of("DNS_API_TOKEN", "abcdefabcdef"))).put("/api/cluster/settings/dns").then().statusCode(409)
                    .body("code", equalTo("CADDY_EXTERNAL"));
            RbacFixture.as(t).body("{}").post("/api/routes/caddy-image").then().statusCode(409)
                    .body("code", equalTo("CADDY_EXTERNAL"));
            RbacFixture.as(t).body(Map.of("to", "swarm", "expectedHead", head, "acceptRisks", java.util.List.of()))
                    .post("/api/cluster/network").then().statusCode(409).body("code", equalTo("CADDY_EXTERNAL"));
            assertEquals(head, git.head());
            assertTrue(user.ex.writes().isEmpty(), user.ex.writes().toString());
        } finally {
            commit(before);
            EdgeCaddyState.reset();
        }
    }

    private void commit(String clusterYml) {
        RepoLock.run(() -> CommitPush.run(git, git.head(), Map.of("cluster.yml",
                clusterYml.getBytes(StandardCharsets.UTF_8)), Set.of(), "test", "test"));
    }
}
