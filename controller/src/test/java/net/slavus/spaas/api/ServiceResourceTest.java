package net.slavus.spaas.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.test.common.WithTestResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.InjectMock;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

@QuarkusTest
@WithTestResource(ApiTestResource.class)
class ServiceResourceTest {

    static final String COMPOSE = """
            services:
              web:
                image: n8nio/n8n:1.0
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                volumes: ["./_data/web:/home/node/.n8n"]
                labels:
                  spaas.backup: files
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
              db:
                image: postgres:16
                restart: unless-stopped
                env_file: [.env]
                networks: [internal]
                volumes: ["./_data/db:/var/lib/postgresql/data"]
                labels:
                  spaas.backup: postgres
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 512M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    static final String PASSWORD = "SuperTajna-9871";

    @InjectMock
    NodeExecutors executors;

    @Inject
    ObjectMapper json;

    @Inject
    GitStore git;

    @ConfigProperty(name = "spaas.keys-dir")
    String keysDir;

    @Inject
    net.slavus.spaas.sync.RepoWatcher watcher;

    @Inject
    net.slavus.spaas.system.SpaasVersion version;

    String token;

    @BeforeEach
    void login() {
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor().spaasCaddy("/services/caddy"));
        token = given().contentType(ContentType.JSON)
                .body("{\"username\":\"admin\",\"password\":\"test-lozinka-123\"}")
                .post("/api/auth/login").then().statusCode(204)
                .extract().cookie("spaas_session");
    }

    private RequestSpecification api() {
        return given().cookie("spaas_session", token);
    }

    private String head() {
        return api().get("/api/head").then().statusCode(200).extract().path("head");
    }

    private String body(String name, String domain, String expectedHead) throws Exception {
        Map<String, Object> req = Map.of(
                "spec", Map.of("name", name, "node", "edge", "domain", domain,
                        "expose", Map.of("container", "web", "port", 5678)),
                "compose", COMPOSE,
                "env", List.of(
                        Map.of("key", "N8N_HOST", "value", domain, "secret", false),
                        Map.of("key", "POSTGRES_PASSWORD", "value", PASSWORD, "secret", true)),
                "message", name + ": test",
                "apply", false,
                "expectedHead", expectedHead);
        return json.writeValueAsString(req);
    }

    @Test
    void putThenGetRoundTrip() throws Exception {
        // PUT samo mijenja postojeći servis: stvara se kao u čarobnjaku, zatim se sprema druga domena
        TestServices.create(body("rt-app", "rt0.test.local", head()));
        String before = head();
        String commit = api().contentType(ContentType.JSON).body(body("rt-app", "rt.test.local", before))
                .put("/api/services/rt-app")
                .then().statusCode(200)
                .body("commit", notNullValue())
                .body("applied", equalTo(false))
                .body("applyError", nullValue())
                .extract().path("commit");

        assertEquals(commit, head());
        api().get("/api/services/rt-app").then().statusCode(200)
                .body("head", equalTo(commit))
                .body("spec.name", equalTo("rt-app"))
                .body("spec.domain", equalTo("rt.test.local"))
                .body("spec.expose.container", equalTo("web"))
                .body("compose", equalTo(COMPOSE))
                .body("env.key", hasItem("N8N_HOST"))
                .body("env.find { it.key == 'N8N_HOST' }.value", equalTo("rt.test.local"))
                // spremljeno bez primjene („Samo commitaj“): commitano, nije primijenjeno
                .body("unappliedCommit", equalTo(commit));

        api().get("/api/services").then().statusCode(200)
                .body("find { it.name == 'rt-app' }.node", equalTo("edge"))
                .body("find { it.name == 'rt-app' }.domain", equalTo("rt.test.local"))
                .body("find { it.name == 'rt-app' }.state", equalTo("not-applied"))
                .body("find { it.name == 'rt-app' }.containers.name", hasItem("db"))
                .body("find { it.name == 'rt-app' }.containers.find { it.name == 'db' }.backup",
                        equalTo("postgres"))
                .body("find { it.name == 'rt-app' }.containers.find { it.name == 'db' }.detected",
                        equalTo("postgres"))
                // popis ne radi SSH: stanje kontejnera dolazi iz predmemorije (još nije osvježena), backup iz stanja
                .body("find { it.name == 'rt-app' }.running", nullValue())
                .body("find { it.name == 'rt-app' }.backupState", equalTo("none"))
                .body("find { it.name == 'rt-app' }.backupProgress", nullValue())
                .body("find { it.name == 'rt-app' }.backupMode", nullValue());

        api().get("/api/history?limit=5&service=rt-app").then().statusCode(200)
                .body("commits[0].id", equalTo(commit))
                .body("commits[0].message", equalTo("rt-app: test"))
                .body("commits[0].author", equalTo("admin"))
                .body("commits[0].paths", hasItem("services/rt-app/app.yml"));
        api().get("/api/history/" + commit).then().statusCode(200).body("diff", containsString("app.yml"));
    }

    @Test
    void detailContainsCaddySnippetAndDiskTree() throws Exception {
        TestServices.create(body("sn-app", "sn-app.test.local", head()));
        TestServices.create(body("sn-own", "sn.example.org", head()));

        Response wild = api().get("/api/services/sn-app");
        wild.then().statusCode(200)
                .body("appYml", containsString("name: sn-app"))
                .body("diskTree", hasItem("compose.yml"))
                .body("diskTree", hasItem("app.yml"))
                .body("diskTree", hasItem(".env"))
                .body("diskTree", hasItem("_data/web"))
                .body("diskTree", hasItem("_data/db"))
                .body("drift", nullValue())
                .body("lastBackup", nullValue());
        String wildSnippet = wild.path("caddySnippet");
        assertTrue(wildSnippet.contains("@sn-app host sn-app.test.local"), wildSnippet);
        assertTrue(wildSnippet.contains("reverse_proxy"), wildSnippet);
        assertFalse(wildSnippet.contains("sn-own"), wildSnippet);

        String ownSnippet = api().get("/api/services/sn-own").path("caddySnippet");
        assertTrue(ownSnippet.startsWith("sn.example.org {"), ownSnippet);
        assertTrue(ownSnippet.contains("reverse_proxy"), ownSnippet);
        // nijedna vrijednost iz .env-a ne ulazi u novi dio odgovora
        assertFalse(wild.asString().contains(PASSWORD), wild.asString());
    }

    @Test
    void detailWithoutDomainHasNoCaddySnippet() throws Exception {
        Map<String, Object> req = Map.of(
                "spec", Map.of("name", "sn-nodom", "node", "edge"),
                "compose", COMPOSE.replace("networks: [internal, edge]", "networks: [internal]")
                        .replace("  edge:\n    external: true\n", ""),
                "env", List.of(Map.of("key", "POSTGRES_PASSWORD", "value", PASSWORD, "secret", true)),
                "message", "sn: bez domene", "apply", false, "expectedHead", head());
        TestServices.create(req);
        api().get("/api/services/sn-nodom").then().statusCode(200)
                .body("caddySnippet", nullValue())
                .body("diskTree", hasItem("_data/db"));
    }

    /** Pregled čarobnjaka ne commita i ne vraća tajne; stvaranje iz predloška vraća lozinku admina jednom. */
    @Test
    void wizardPreviewDoesNotCommitAndCreateReturnsCredentialsOnce() throws Exception {
        // openldap nije ugrađen predložak (samo za razvoj i testove): ovdje je predložak iz repoa
        if (git.read("templates/openldap/template.yml").isEmpty()) {
            net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.run(git, git.head(),
                    net.slavus.spaas.testsupport.DevTemplates.repoFiles(), java.util.Set.of(), "test: openldap",
                    "test"));
        }
        String before = head();
        Map<String, Object> req = new java.util.HashMap<>(Map.of("template", "openldap", "name", "ldap-wz",
                "node", "edge"));
        Response preview = api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .post("/api/services/preview");
        preview.then().statusCode(200)
                .body("envKeys.key", hasItem("LDAP_INIT_ROOT_USER_PW"))
                .body("envKeys.find { it.key == 'LDAP_INIT_ROOT_USER_PW' }.secret", equalTo(true))
                .body("installSteps", not(empty()))
                .body("caddyDiff", equalTo(""));
        assertFalse(preview.asString().contains("\"value\""), preview.asString());
        assertEquals(before, head());

        req.put("message", "ldap-wz: novi servis");
        req.put("apply", false);
        req.put("expectedHead", before);
        Response created = api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .post("/api/services");
        created.then().statusCode(200)
                .body("commit", notNullValue())
                .body("credentials[0].key", equalTo("LDAP_INIT_ROOT_USER_PW"));
        String pw = created.path("credentials[0].value");
        assertEquals(32, pw.length());
        created.then().body("jobId", nullValue());
        // poslije se lozinka više ne vraća
        assertFalse(api().get("/api/services/ldap-wz").asString().contains(pw));
        // izgubljen odgovor: lozinke se mogu preuzeti još jednom, pa više ne
        api().get("/api/services/ldap-wz/initial-credentials").then().statusCode(200)
                .body("credentials[0].key", equalTo("LDAP_INIT_ROOT_USER_PW"))
                .body("credentials[0].value", equalTo(pw));
        api().get("/api/services/ldap-wz/initial-credentials").then().statusCode(404);
        // isto ime ponovno: 422
        req.put("expectedHead", head());
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req)).post("/api/services")
                .then().statusCode(422).body("violations[0].code", equalTo("SERVICE_EXISTS"));
    }

    @Test
    void unmanagedServiceWithoutComposeIsListedAndReadable() throws Exception {
        git.commit(Map.of("services/preuzet/app.yml", """
                name: preuzet
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/preuzet, project: preuzet, composeFiles: [compose.yml]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "services/preuzet/source/compose.yml",
                "services:\n  web:\n    image: nginx\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                java.util.Set.of(), "preuzet", "test");
        git.push();

        assertTrue(ClusterState.load(git).services().containsKey("preuzet"));
        api().get("/api/services").then().statusCode(200)
                .body("find { it.name == 'preuzet' }.node", equalTo("edge"))
                .body("find { it.name == 'preuzet' }.containers", empty());
        api().get("/api/services/preuzet").then().statusCode(200)
                .body("spec.adoption.state", equalTo("unmanaged"))
                .body("compose", equalTo(""))
                .body("sources.'compose.yml'", equalTo("services:\n  web:\n    image: nginx\n"));
    }

    @Test
    void actionOnConvertingServiceIs422WithoutNodeCommand() throws Exception {
        RecordingExecutor node = new RecordingExecutor().spaasCaddy("/services/caddy");
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(node);
        git.commit(Map.of("services/usklad/app.yml", """
                name: usklad
                node: edge
                adoption: {state: converting, sourceDir: /apps/usklad, project: usklad_src, composeFiles: [compose.yml]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(), "usklad", "test");
        git.push();

        api().post("/api/services/usklad/actions/start").then().statusCode(422)
                .body("violations[0].code", equalTo("SERVICE_CONVERTING"));
        assertEquals(List.of(), node.commands());
    }

    @Test
    void secretsNeverReturned() throws Exception {
        TestServices.create(body("sec-app", "sec.test.local", head()));

        Response detail = api().get("/api/services/sec-app");
        detail.then().statusCode(200)
                .body("env.find { it.key == 'POSTGRES_PASSWORD' }.secret", equalTo(true))
                .body("env.find { it.key == 'POSTGRES_PASSWORD' }.value", nullValue());
        assertFalse(detail.asString().contains(PASSWORD), detail.asString());
        assertFalse(api().get("/api/services").asString().contains(PASSWORD));
        String commit = head();
        assertFalse(api().get("/api/history/" + commit).asString().contains(PASSWORD));
    }

    @Test
    void nullSecretValueKeepsOldSecret() throws Exception {
        TestServices.create(body("keep-app", "keep.test.local", head()));
        Map<String, Object> req = Map.of(
                "spec", Map.of("name", "keep-app", "node", "edge", "domain", "keep.test.local",
                        "expose", Map.of("container", "web", "port", 5678)),
                "compose", COMPOSE,
                "env", List.of(Map.of("key", "POSTGRES_PASSWORD", "secret", true)),
                "apply", false,
                "expectedHead", head());
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .put("/api/services/keep-app").then().statusCode(200);

        ClusterState state = ClusterState.load(git);
        assertTrue(state.services().containsKey("keep-app"));
        List<EnvEntry> env = state.env("keep-app", new JaggedAgeCrypto(),
                AgeKeys.load(java.nio.file.Path.of(keysDir, "age.key"))).entries();
        assertEquals(List.of("POSTGRES_PASSWORD"), env.stream().map(EnvEntry::key).toList());
        assertEquals(PASSWORD, env.get(0).value());
    }

    private String envSave(String name, String domain, List<Map<String, Object>> env, String footer)
            throws Exception {
        Map<String, Object> req = new java.util.HashMap<>(Map.of(
                "spec", Map.of("name", name, "node", "edge", "domain", domain,
                        "expose", Map.of("container", "web", "port", 5678)),
                "compose", COMPOSE,
                "env", env,
                "message", name + ": env",
                "apply", false,
                "expectedHead", head()));
        if (footer != null) {
            req.put("envFooter", footer);
        }
        return json.writeValueAsString(req);
    }

    private static Map<String, Object> entry(String key, String value, boolean secret, String comment) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("key", key);
        m.put("value", value);
        m.put("secret", secret);
        m.put("comment", comment);
        return m;
    }

    @Test
    void envKeepsCommentsManualFlagsAndMasksCommentedSecrets() throws Exception {
        TestServices.create(body("cm-app", "cm.test.local", head()));
        List<Map<String, Object>> env = List.of(
                entry("N8N_HOST", "cm.test.local", false, "# domena\n#POSTGRES_PASSWORD=" + PASSWORD),
                entry("POSTGRES_PASSWORD", null, true, null),
                entry("KEYCLOAK_HOSTNAME", "auth.test.local", false, null),
                entry("SMTP_LOGIN", "ana-tajna-prijava", true, ""));
        api().contentType(ContentType.JSON).body(envSave("cm-app", "cm.test.local", env, "# kraj"))
                .put("/api/services/cm-app").then().statusCode(200);

        Response detail = api().get("/api/services/cm-app");
        detail.then().statusCode(200)
                .body("env.key", equalTo(List.of("N8N_HOST", "POSTGRES_PASSWORD", "KEYCLOAK_HOSTNAME", "SMTP_LOGIN")))
                .body("env[0].comment", equalTo("# domena\n#POSTGRES_PASSWORD=••••"))
                .body("env[2].secret", equalTo(false))
                .body("env[2].value", equalTo("auth.test.local"))
                .body("env[3].secret", equalTo(true))
                .body("env[3].value", nullValue())
                .body("env[3].comment", equalTo(""))
                .body("envFooter", equalTo("# kraj"));
        assertFalse(detail.asString().contains(PASSWORD), detail.asString());
        assertFalse(detail.asString().contains("ana-tajna-prijava"), detail.asString());

        // ponovno spremanje maskiranog komentara ne briše zakomentiranu tajnu u .env.age
        List<Map<String, Object>> again = List.of(
                entry("N8N_HOST", "cm.test.local", false, "# domena\n#POSTGRES_PASSWORD=••••"),
                entry("POSTGRES_PASSWORD", null, true, null),
                entry("KEYCLOAK_HOSTNAME", "auth.test.local", false, null),
                entry("SMTP_LOGIN", null, true, ""));
        api().contentType(ContentType.JSON).body(envSave("cm-app", "cm.test.local", again, "# kraj"))
                .put("/api/services/cm-app").then().statusCode(200);
        List<EnvEntry> stored = ClusterState.load(git).env("cm-app", new JaggedAgeCrypto(),
                AgeKeys.load(java.nio.file.Path.of(keysDir, "age.key"))).entries();
        assertEquals("# domena\n#POSTGRES_PASSWORD=" + PASSWORD, stored.get(0).comment());
        assertEquals("ana-tajna-prijava", stored.get(3).value());
        assertTrue(stored.get(3).secret());
    }

    @Test
    void secretTurnedPlainNeedsNewValueAndDuplicatesAreRejected() throws Exception {
        TestServices.create(body("dg-app", "dg.test.local", head()));

        // stara vrijednost tajne ne smije postati čitljiva samo skidanjem oznake
        api().contentType(ContentType.JSON)
                .body(envSave("dg-app", "dg.test.local", List.of(entry("POSTGRES_PASSWORD", null, false, null)), null))
                .put("/api/services/dg-app").then().statusCode(422)
                .body("violations[0].code", equalTo("ENV_SECRET_NEEDS_VALUE"));
        api().contentType(ContentType.JSON)
                .body(envSave("dg-app", "dg.test.local", List.of(
                        entry("A", "1", false, null), entry("A", "2", false, null)), null))
                .put("/api/services/dg-app").then().statusCode(422)
                .body("violations[0].code", equalTo("ENV_DUPLICATE_KEY"));
        api().contentType(ContentType.JSON)
                .body(envSave("dg-app", "dg.test.local", List.of(entry("POSTGRES_PASSWORD", "nova", false, null)), null))
                .put("/api/services/dg-app").then().statusCode(200);
        api().get("/api/services/dg-app").then().statusCode(200)
                .body("env[0].secret", equalTo(false))
                .body("env[0].value", equalTo("nova"));
    }

    @Test
    void envHistoryReturnsTimesNeverValues() throws Exception {
        TestServices.create(body("eh-app", "eh.test.local", head()));
        api().contentType(ContentType.JSON).body(envSave("eh-app", "eh.test.local", List.of(
                entry("N8N_HOST", "eh2.test.local", false, null),
                entry("POSTGRES_PASSWORD", null, true, null)), null))
                .put("/api/services/eh-app").then().statusCode(200);
        String second = head();

        Response h = api().get("/api/services/eh-app/env-history");
        h.then().statusCode(200)
                .body("N8N_HOST.author", equalTo("admin"))
                .body("N8N_HOST.time", notNullValue())
                .body("POSTGRES_PASSWORD.time", notNullValue());
        assertEquals(api().get("/api/history?limit=1&service=eh-app").then().extract().path("commits[0].time").toString(),
                h.then().extract().path("N8N_HOST.time").toString());
        assertEquals(second, head());
        assertFalse(h.asString().contains(PASSWORD), h.asString());
        assertFalse(h.asString().contains("eh2.test.local"), h.asString());
        api().get("/api/services/nema-ga/env-history").then().statusCode(404);
    }

    @Test
    void settingsPutChangesDomainAndListShowsLimits() throws Exception {
        // postavke se uvijek primjenjuju: deploy čeka da kontejneri rade
        Mockito.when(executors.forNode(Mockito.anyString())).thenReturn(new RecordingExecutor()
                .spaasCaddy("/services/caddy").when("ps --format json", new net.slavus.spaas.node.ExecResult(0, """
                        {"Service":"web","State":"running","Health":""}
                        {"Service":"db","State":"running","Health":""}
                        """, "")));
        TestServices.create(body("set-app", "set.test.local", head()));
        api().get("/api/services").then().statusCode(200)
                .body("find { it.name == 'set-app' }.containers.find { it.name == 'db' }.cpus", equalTo(1))
                .body("find { it.name == 'set-app' }.containers.find { it.name == 'db' }.memoryMb", equalTo(512));

        Map<String, Object> req = Map.of("domain", "set2.test.local",
                "expose", Map.of("container", "web", "port", 5678),
                "limits", Map.of("db", Map.of("cpus", 0.5, "memoryMb", 256)),
                "expectedHead", head());
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .put("/api/services/set-app/settings").then().statusCode(200)
                .body("commit", notNullValue())
                .body("warnings", empty());

        api().get("/api/services/set-app").then().statusCode(200)
                .body("spec.domain", equalTo("set2.test.local"))
                .body("compose", containsString("cpus: \"0.5\""));
        api().get("/api/history?limit=1&service=set-app").then().statusCode(200)
                .body("commits[0].message", equalTo("set-app: postavke (domena, limiti)"));
    }

    @Test
    void dnsCheckRejectsInvalidDomainAndAnswersForValidOne() {
        api().get("/api/dns/check?domain=*.drugi.hr").then().statusCode(422);
        // .invalid ne postoji (RFC 2606); odgovor je i tada 200 s razlogom, upozorenje nije greška
        api().get("/api/dns/check?domain=nepostoji.invalid").then().statusCode(200)
                .body("domain", equalTo("nepostoji.invalid"))
                .body("pointsToEdge", equalTo(false));
    }

    @Test
    void settingsWithEmptyPortIs422() throws Exception {
        TestServices.create(body("port-app", "port.test.local", head()));
        java.util.Map<String, Object> expose = new java.util.HashMap<>();
        expose.put("container", "web");
        expose.put("port", null);
        Map<String, Object> req = Map.of("expose", expose, "expectedHead", head());
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .put("/api/services/port-app/settings").then().statusCode(422)
                .body("violations.code", hasItem("EXPOSE_PORT_INVALID"));
    }

    @Test
    void settingsOfUnmanagedServiceIs422() throws Exception {
        git.commit(Map.of("services/preuzet-set/app.yml", """
                name: preuzet-set
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/x, project: x, composeFiles: [compose.yml]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(), "preuzet", "test");
        git.push();
        Map<String, Object> req = Map.of("domain", "x.test.local", "expose", Map.of("container", "web", "port", 80),
                "expectedHead", head());
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .put("/api/services/preuzet-set/settings").then().statusCode(422)
                .body("violations.code", hasItem("SERVICE_UNMANAGED"));
    }

    @Test
    void deleteNeedsExactNameAndRunsAsJob() throws Exception {
        TestServices.create(body("del-app", "del.test.local", head()));
        String before = head();

        api().contentType(ContentType.JSON).body("{\"confirmName\":\"Del-app\"}").delete("/api/services/del-app")
                .then().statusCode(422).body("violations.code", hasItem("CONFIRM_MISMATCH"));
        api().contentType(ContentType.JSON).body("{}").delete("/api/services/del-app")
                .then().statusCode(422).body("violations.code", hasItem("CONFIRM_MISMATCH"));
        assertEquals(before, head());

        // lažni node nema last.json, pa završni backup ne uspije i ništa se ne briše
        String jobId = api().contentType(ContentType.JSON).body("{\"confirmName\":\"del-app\"}")
                .delete("/api/services/del-app").then().statusCode(200).body("jobId", notNullValue())
                .extract().path("jobId");
        String status = "running";
        for (int i = 0; i < 200 && status.equals("running"); i++) {
            Thread.sleep(50);
            status = api().get("/api/jobs/" + jobId).then().statusCode(200).extract().path("status");
        }
        assertEquals("failed", status);
        assertEquals(before, head());
        api().get("/api/services/del-app").then().statusCode(200);
    }

    @Test
    void deletedServicesListAndPurgeOfUnknownIs404() {
        api().get("/api/backups/deleted").then().statusCode(200).body("service", not(hasItem("del-app")));
        api().contentType(ContentType.JSON).body("{\"confirmName\":\"nema-ga\"}")
                .post("/api/backups/deleted/nema-ga/purge").then().statusCode(404);
    }

    @Test
    void releaseRemovesUnmanagedServiceFromGit() throws Exception {
        git.commit(Map.of("services/preuzet-rel/app.yml", """
                name: preuzet-rel
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/x, project: x, composeFiles: [compose.yml]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(), "preuzet", "test");
        git.push();

        String commit = api().post("/api/services/preuzet-rel/release").then().statusCode(200)
                .body("commit", notNullValue()).extract().path("commit");

        assertEquals(commit, head());
        api().get("/api/services/preuzet-rel").then().statusCode(404);
        TestServices.create(body("rel-managed", "relm.test.local", head()));
        api().post("/api/services/rel-managed/release").then().statusCode(422)
                .body("violations.code", hasItem("SERVICE_MANAGED"));
    }

    @Test
    void staleHeadIs409() throws Exception {
        TestServices.create(body("stale-app", "stale.test.local", head()));
        String current = head();
        api().contentType(ContentType.JSON)
                .body(body("stale-app", "stale.test.local", "0000000000000000000000000000000000000000"))
                .put("/api/services/stale-app")
                .then().statusCode(409).body("currentHead", equalTo(current));
        assertEquals(current, head());
    }

    /** Stvaranje ide samo kroz POST /api/services (čarobnjak); PUT s create:true se odbija i ništa ne commita. */
    @Test
    void putWithCreateIs422PointingToPost() throws Exception {
        String before = head();
        Map<String, Object> req = new java.util.HashMap<>(json.readValue(body("dup-app", "dup.test.local", before),
                Map.class));
        req.put("create", true);
        api().contentType(ContentType.JSON).body(writeJson(req)).put("/api/services/dup-app")
                .then().statusCode(422)
                .body("violations[0].code", equalTo("USE_POST_SERVICES"))
                .body("violations[0].message", containsString("POST /api/services"));
        assertEquals(before, head());
    }

    @Test
    void createOfExistingServiceIs422AndNothingOverwritten() throws Exception {
        TestServices.create(body("dup-app2", "dup2.test.local", head()));
        String after = head();

        Map<String, Object> create = new java.util.HashMap<>(Map.of("name", "dup-app2", "node", "edge",
                "compose", COMPOSE.replace("n8nio/n8n:1.0", "n8nio/n8n:2.0"), "domain", "dup3.test.local",
                "expose", Map.of("container", "web", "port", 5678), "message", "dup", "apply", false,
                "expectedHead", after));
        api().contentType(ContentType.JSON).body(writeJson(create)).post("/api/services")
                .then().statusCode(422)
                .body("violations.code", hasItem("SERVICE_EXISTS"));
        assertEquals(after, head());
    }

    @Test
    void invalidEnvIs422ViolationNamingKey() throws Exception {
        TestServices.create(body("env-app", "env.test.local", head()));
        String before = head();
        Map<String, Object> req = new java.util.HashMap<>(json.readValue(body("env-app", "env.test.local", before),
                Map.class));
        req.put("env", List.of(Map.of("key", "N8N_HOST", "value", "a\nINJECT=1", "secret", false)));
        api().contentType(ContentType.JSON).body(writeJson(req)).put("/api/services/env-app")
                .then().statusCode(422)
                .body("violations.code", hasItem("ENV_INVALID"))
                .body("violations[0].message", containsString("N8N_HOST"));

        Map<String, Object> imp = Map.of("name", "env2-app", "compose", """
                services:
                  web:
                    image: nginx:1.27
                    environment:
                      MULTI: "a\\nb"
                """);
        api().contentType(ContentType.JSON).body(writeJson(imp)).post("/api/import")
                .then().statusCode(422)
                .body("violations.code", hasItem("ENV_INVALID"))
                .body("violations[0].message", containsString("MULTI"));
        assertEquals(before, head());
    }

    /** PUT ne stvara servis (stvaranje je POST /api/services) i ne premješta ga (node se mijenja kroz Premjesti). */
    @Test
    void putOnUnknownServiceOrOtherNodeIs422() throws Exception {
        String before = head();
        Map<String, Object> req = Map.of(
                "spec", Map.of("name", "bad-app", "node", "edge"),
                "compose", COMPOSE,
                "env", List.of(),
                "apply", false,
                "expectedHead", before);
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .put("/api/services/bad-app")
                .then().statusCode(422)
                .body("violations[0].code", equalTo("USE_POST_SERVICES"))
                .body("violations[0].message", containsString("POST /api/services"));
        assertEquals(before, head());

        TestServices.create(body("node-app", "node.test.local", head()));
        Map<String, Object> moved = new java.util.HashMap<>(json.readValue(body("node-app", "node.test.local",
                head()), Map.class));
        moved.put("spec", Map.of("name", "node-app", "node", "nepoznat", "domain", "node.test.local",
                "expose", Map.of("container", "web", "port", 5678)));
        String created = head();
        api().contentType(ContentType.JSON).body(writeJson(moved)).put("/api/services/node-app")
                .then().statusCode(422)
                .body("violations[0].code", equalTo("USE_MOVE"));
        assertEquals(created, head());
    }

    @Test
    void invalidNameIs422() throws Exception {
        String before = head();
        api().contentType(ContentType.JSON).body(body("Nextcloud", "nc.test.local", before))
                .put("/api/services/Nextcloud")
                .then().statusCode(422).body("error", containsString("Neispravno ime"));

        // Opaženo: ..%2Fx stiže do resursa dekodiran ("../x") i ServiceName ga odbija s 422; 404 dopušten ako ga router odbije.
        int status = api().contentType(ContentType.JSON).body(body("x", "x.test.local", before))
                .urlEncodingEnabled(false)
                .put("/api/services/..%2Fx").statusCode();
        assertTrue(status == 422 || status == 404, "status " + status);
        assertEquals(before, head());
    }

    @Test
    void importPreviewDoesNotCommit() throws Exception {
        String before = head();
        Map<String, Object> req = Map.of("name", "imp-app", "compose", """
                services:
                  web:
                    image: nginx:1.27
                    ports: ["8080:80"]
                    environment:
                      DB_PASSWORD: tajna
                """);
        api().contentType(ContentType.JSON).body(json.writeValueAsString(req))
                .post("/api/import")
                .then().statusCode(200)
                .body("compose", notNullValue())
                .body("exposedContainer", equalTo("web"))
                .body("exposedPort", equalTo(80))
                .body("notes", not(empty()))
                .body("env", notNullValue());
        assertEquals(before, head());
        api().get("/api/services/imp-app").then().statusCode(404);
    }

    @Test
    void driftAndStatusEndpoints() {
        api().get("/api/drift").then().statusCode(200).body("size()", equalTo(0));
        api().get("/api/status").then().statusCode(200)
                .body("head", equalTo(head()))
                .body("repoError", nullValue())
                .body("driftError", nullValue());
        api().post("/api/drift/nema-me/accept").then().statusCode(404)
                .body("error", containsString("Servis ne postoji u repou: nema-me"));
        api().post("/api/drift/nema-me/overwrite").then().statusCode(404)
                .body("error", containsString("nema-me"));
        given().get("/api/services").then().statusCode(401);
    }

    @Test
    void statusCarriesClusterForGuiHeader() {
        api().get("/api/status").then().statusCode(200)
                .body("cluster", equalTo("test"))
                .body("baseDomain", equalTo("test.local"))
                .body("nodes", hasItem("edge"));
    }

    /** Zaglavlje („sync prije …“) i podnožje topologije (mreža, runtime) te verzija kontrolera. */
    @Test
    void statusHasSyncedAtNetworkRuntimeVersion() {
        watcher.sync();
        String syncedAt = api().get("/api/status").then().statusCode(200)
                .body("network", equalTo("wireguard"))
                .body("runtime", equalTo("docker"))
                .body("version", equalTo(version.current()))
                .extract().path("syncedAt");
        assertTrue(syncedAt != null, "nakon uspješnog dohvata vrijeme sinkronizacije je poznato");
        java.time.Instant at = java.time.Instant.parse(syncedAt);
        assertFalse(at.isAfter(java.time.Instant.now()), syncedAt);
    }

    @Test
    void importPreviewReturnsPastedSecretValues() {
        String before = head();
        Map<String, Object> req = Map.of("name", "imp2-app", "compose", """
                services:
                  web:
                    image: nginx:1.27
                    environment:
                      DB_PASSWORD: tajna-uvoz-1
                """);
        api().contentType(ContentType.JSON).body(writeJson(req))
                .post("/api/import")
                .then().statusCode(200)
                .body("env.find { it.key == 'DB_PASSWORD' }.secret", equalTo(true))
                .body("env.find { it.key == 'DB_PASSWORD' }.value", equalTo("tajna-uvoz-1"));
        assertEquals(before, head());
    }

    @Test
    void routesWithoutSessionAre401() {
        given().contentType(ContentType.JSON).body("{}").post("/api/import").then().statusCode(401);
        given().get("/api/drift").then().statusCode(401);
        given().get("/api/history").then().statusCode(401);
        given().get("/api/status").then().statusCode(401);
        given().contentType(ContentType.JSON).body("{}").put("/api/services/x").then().statusCode(401);
    }

    /**
     * Opaženo (Quarkus REST, putanja poslana bajt po bajt preko java.net.http): sve varijante koje s
     * prijavom dolaze do resursa (200) bez prijave dobivaju 401; nijedna ne zaobilazi provjeru sesije.
     */
    @Test
    void pathVariantsCannotBypassSession() throws Exception {
        var http = java.net.http.HttpClient.newHttpClient();
        for (String p : List.of("//api/services", "/api/./services", "/api;x/services", "/%61pi/services",
                "/api//services", "/api/%73ervices", "/api/services/", "/api/x/../services")) {
            java.net.URI uri = java.net.URI.create("http://localhost:" + io.restassured.RestAssured.port + p);
            int anon = http.send(java.net.http.HttpRequest.newBuilder(uri).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            int authed = http.send(java.net.http.HttpRequest.newBuilder(uri)
                    .header("Cookie", net.slavus.spaas.auth.SessionFilter.COOKIE + "=" + token).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode();
            // varijanta stvarno dolazi do resursa, pa je 401 bez prijave dokaz da provjera vrijedi i za nju
            assertEquals(200, authed, p + " s prijavom");
            assertEquals(401, anon, p + " bez prijave");
        }
    }

    @Inject
    net.slavus.spaas.jobs.JobService jobs;

    @Inject
    javax.sql.DataSource ds;

    @Test
    void adoptedServiceActionsAndLogs() throws Exception {
        git.commit(Map.of("services/akcije/app.yml", """
                name: akcije
                node: edge
                adoption: {state: unmanaged, sourceDir: /apps/akcije, project: stari, composeFiles: [a.yml, b.yml]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)), java.util.Set.of(), "akcije", "test");
        git.push();
        RecordingExecutor node = new RecordingExecutor().spaasCaddy("/services/caddy")
                .when(" logs ", new net.slavus.spaas.node.ExecResult(0, "zapis iz loga\n", ""));
        Mockito.when(executors.forNode("edge")).thenReturn(node);
        String prefix = "docker compose --project-directory /apps/akcije -p stari -f /apps/akcije/a.yml"
                + " -f /apps/akcije/b.yml";

        api().post("/api/services/akcije/actions/restart").then().statusCode(200)
                .body("ok", equalTo(true)).body("output", equalTo(""));
        api().get("/api/services/akcije/logs?tail=5").then().statusCode(200).body("text", equalTo("zapis iz loga\n"));
        api().get("/api/services/akcije/logs").then().statusCode(200);
        api().post("/api/services/akcije/actions/obrisi").then().statusCode(404);

        assertEquals(List.of(prefix + " restart", prefix + " logs --no-color --tail 5",
                prefix + " logs --no-color --tail 200"), node.commands());
        try (var c = ds.getConnection(); var st = c.createStatement();
                var rs = st.executeQuery("SELECT username, action, object FROM audit ORDER BY rowid DESC LIMIT 1")) {
            assertTrue(rs.next());
            assertEquals("admin|restart|akcije", rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3));
        }
    }

    @Test
    void jobIsReadableAndUnknownJobIs404() {
        String id = jobs.start("Probni posao", "admin", job -> job.step("korak").ok("gotovo"));
        jobs.get(id).orElseThrow().await(java.time.Duration.ofSeconds(10));

        api().get("/api/jobs/" + id).then().statusCode(200)
                .body("id", equalTo(id))
                .body("title", equalTo("Probni posao"))
                .body("status", equalTo("ok"))
                .body("steps[0].name", equalTo("korak"))
                .body("steps[0].status", equalTo("ok"))
                .body("steps[0].detail", equalTo("gotovo"))
                .body("log", containsString("korak"))
                .body("startedAt", notNullValue())
                .body("finishedAt", notNullValue());
        api().get("/api/jobs/nepostojeci").then().statusCode(404);
    }

    private String writeJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
