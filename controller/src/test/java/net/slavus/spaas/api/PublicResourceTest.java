package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/** {@code GET /api/public}: što stranica prijave smije znati prije prijave (bez ičega osjetljivog). */
@QuarkusTest
@WithTestResource(ApiTestResource.class)
class PublicResourceTest {

    /** Kontroler s repoom (nije u načinu postavljanja). */
    static final net.slavus.spaas.setup.SetupState CONFIGURED = new net.slavus.spaas.setup.SetupState(
            Optional.of("ssh://git@h/r.git"), "target/public-resource-test", Optional.empty(), "/services", 22, Optional.empty(),
            Optional.empty());

    @Test
    void defaultLanguageWithoutAuth() {
        // testni repo nema defaultLanguage: zadani hr; samo ta dva polja, ništa o klasteru
        Map<String, Object> body = given().when().get("/api/public").then().statusCode(200)
                .body("defaultLanguage", equalTo("hr")).body("setupRequired", equalTo(false))
                .extract().jsonPath().getMap("");
        assertEquals(Set.of("setupRequired", "defaultLanguage", "bootId"), body.keySet());

        GitStore git = Mockito.mock(GitStore.class);
        Mockito.when(git.read(RepoPaths.clusterYml())).thenReturn(Optional.of("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                edgeNode: edge
                defaultLanguage: de
                """.getBytes(StandardCharsets.UTF_8)));
        assertConfigured("de", new PublicResource(git, CONFIGURED).info());
    }

    @Test
    void brokenRepoGivesHr() {
        GitStore broken = Mockito.mock(GitStore.class);
        Mockito.when(broken.read(RepoPaths.clusterYml())).thenThrow(new IllegalStateException("repo ne radi"));
        assertConfigured("hr", new PublicResource(broken, CONFIGURED).info());

        GitStore garbage = Mockito.mock(GitStore.class);
        Mockito.when(garbage.read(RepoPaths.clusterYml()))
                .thenReturn(Optional.of("{{{ nije yaml".getBytes(StandardCharsets.UTF_8)));
        assertConfigured("hr", new PublicResource(garbage, CONFIGURED).info());

        GitStore empty = Mockito.mock(GitStore.class);
        Mockito.when(empty.read(RepoPaths.clusterYml())).thenReturn(Optional.empty());
        assertConfigured("hr", new PublicResource(empty, CONFIGURED).info());
    }

    private static void assertConfigured(String lang, PublicResource.PublicInfo info) {
        assertEquals(false, info.setupRequired());
        assertEquals(lang, info.defaultLanguage());
        assertEquals(36, info.bootId().length(), info.bootId());
    }
}
