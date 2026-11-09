package net.slavus.spaas.templates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.ws.rs.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TemplateStoreTest {

    static final ClusterConfig CLUSTER = new ClusterConfig("c", "example.com", "a@example.com", "cloudflare",
            null, ClusterConfig.Network.WIREGUARD, "edge1", null, false, null, null, 0);
    static final NodeConfig EDGE =
            new NodeConfig("edge1", "1.2.3.4", 22, "root", "SHA256:x", "10.10.0.1", null, null, null, null);

    @TempDir Path tmp;
    JGitStore git;
    TemplateStore store;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        git.commit(Map.of("cluster.yml", utf8("name: t\n")), Set.of(), "init", "test");
        store = new TemplateStore(git);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private void putRepo(String id, String templateYml, String composeYml) {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("templates/" + id + "/template.yml", utf8(templateYml));
        files.put("templates/" + id + "/compose.yml", utf8(composeYml));
        git.commit(files, Set.of(), "predložak", "test");
    }

    @Test
    void everyBuiltinTemplatePassesComposeValidator() {
        assertEquals(List.of("gitea", "n8n", "nextcloud", "wordpress", "uptime-kuma", "garage", "postgres"),
                TemplateStore.BUILTIN);
        for (String id : TemplateStore.BUILTIN) {
            Template t = store.get(id);
            String domain = t.expose() == null ? null : id + ".example.com";
            TemplateRenderer.Rendered r = TemplateRenderer.render(t, id, domain);

            ComposeFile compose = ComposeFile.parse(r.compose());
            List<Violation> violations = ComposeValidator.validate(compose, r.appSpec(), CLUSTER, EDGE);
            assertTrue(violations.isEmpty(), id + ": " + violations);

            if (t.expose() != null) {
                assertEquals(t.expose().container(), r.appSpec().expose().container(), id);
                assertEquals(domain, r.appSpec().domain(), id);
                assertTrue(compose.containers().contains(t.expose().container()), id);
            } else {
                assertNull(r.appSpec().expose(), id);
                assertNull(r.appSpec().domain(), id);
            }
            // Task 4 čeka healthy samo kontejnere baza: svaka baza mora imati healthcheck i vlasnika _data
            for (String c : compose.containers()) {
                String backup = compose.labels(c).get("spaas.backup");
                if (backup.equals("postgres") || backup.equals("mariadb") || backup.equals("redis")) {
                    assertNotNull(compose.definitions("services").get(c).get("healthcheck"), id + "/" + c + " nema healthcheck");
                }
                if (backup.equals("postgres") || backup.equals("mariadb")) {
                    assertEquals("999:999", compose.labels(c).get("spaas.owner"), id + "/" + c);
                }
            }
        }
    }

    @Test
    void nextcloudStopsAppWithMaintenanceModeHooks() {
        Template t = store.get("nextcloud");
        TemplateRenderer.Rendered r = TemplateRenderer.render(t, "cloud", "cloud.example.com");

        assertEquals("app-stop", r.appSpec().backup().mode());
        assertEquals(List.of("docker compose exec -T -u www-data app php occ maintenance:mode --on"),
                r.appSpec().backup().pre());
        assertEquals(List.of("docker compose exec -T -u www-data app php occ maintenance:mode --off"),
                r.appSpec().backup().post());
    }

    @Test
    void secretsGeneratedNeverInTemplateFiles() {
        for (String id : TemplateStore.BUILTIN) {
            Template t = store.get(id);
            // doslovne tajne nisu ni u compose.yml predloška ni u njegovom env bloku
            assertTrue(net.slavus.spaas.secrets.ComposeSecrets.literalSecretKeys(utf8(t.compose())).isEmpty(), id);
            t.env().forEach((k, v) -> {
                if (net.slavus.spaas.secrets.EnvFile.isSecretKey(k)) {
                    assertTrue(v.matches("\\$\\{secret:[A-Z0-9_]+}"), id + ": " + k + " mora biti referenca na tajnu");
                }
            });

            TemplateRenderer.Rendered a = TemplateRenderer.render(t, "svc", t.expose() == null ? null : "s.example.com");
            TemplateRenderer.Rendered b = TemplateRenderer.render(t, "svc", t.expose() == null ? null : "s.example.com");
            for (String key : t.secretKeys()) {
                String va = secret(t, a, key);
                String vb = secret(t, b, key);
                assertEquals(t.isHex(key) ? 64 : 32, va.length(), id + ": " + key);
                assertTrue(va.matches(t.isHex(key) ? "[0-9a-f]+" : "[A-Za-z0-9]+"), id + ": " + key);
                assertFalse(va.equals(vb), id + ": " + key + " se mora generirati iznova");
                assertFalse(new String(a.compose(), StandardCharsets.UTF_8).contains(va), id);
                assertFalse(a.appSpec().toString().contains(va), id);
            }
            assertFalse(new String(a.compose(), StandardCharsets.UTF_8).contains("${secret:"), id);
        }
    }

    /** Vrijednost tajne iz .env-a: ključ čija je vrijednost u predlošku referenca {@code ${secret:KEY}}. */
    private static String secret(Template t, TemplateRenderer.Rendered r, String key) {
        String envKey = t.env().entrySet().stream().filter(e -> e.getValue().equals("${secret:" + key + "}"))
                .map(Map.Entry::getKey).findFirst().orElseThrow(() -> new AssertionError("tajna se ne koristi: " + key));
        return value(r, envKey);
    }

    private static String value(TemplateRenderer.Rendered r, String key) {
        return r.env().entries().stream().filter(e -> e.key().equals(key)).findFirst()
                .orElseThrow(() -> new AssertionError("nema " + key)).value();
    }

    @Test
    void renderSubstitutesPlaceholdersAndKeepsComposeVariables() {
        Template t = store.get("gitea");
        TemplateRenderer.Rendered r = TemplateRenderer.render(t, "git", "git.example.com");

        assertEquals("git.example.com", value(r, "GITEA__server__DOMAIN"));
        assertEquals("https://git.example.com/", value(r, "GITEA__server__ROOT_URL"));
        assertEquals(value(r, "POSTGRES_PASSWORD"), value(r, "GITEA__database__PASSWD"));
        // $${VAR} u healthchecku je escape za compose i ostaje netaknut
        assertTrue(new String(r.compose(), StandardCharsets.UTF_8).contains("$${POSTGRES_USER}"));
        // garage: ${domain} u ugrađenoj konfiguraciji
        TemplateRenderer.Rendered g = TemplateRenderer.render(store.get("garage"), "s3", "s3.example.com");
        assertTrue(new String(g.compose(), StandardCharsets.UTF_8).contains("root_domain = \".s3.example.com\""));
    }

    @Test
    void renderRejectsBadNameAndMissingDomain() {
        Template t = store.get("gitea");
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "Bad Name", "a.example.com"));
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "git", "not a domain"));
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "git", null));
    }

    @Test
    void noLatestTags() {
        for (String id : TemplateStore.BUILTIN) {
            ComposeFile c = ComposeFile.parse(utf8(store.get(id).compose()));
            for (String name : c.containers()) {
                String image = c.image(name);
                assertNotNull(image, id + "/" + name);
                int colon = image.lastIndexOf(':');
                assertTrue(colon > image.lastIndexOf('/'), id + "/" + name + " nema tag: " + image);
                String tag = image.substring(colon + 1);
                assertTrue(tag.matches("v?[0-9]+(\\.[0-9]+){1,2}(-alpine)?"), id + "/" + name + ": " + image);
            }
        }
    }

    @Test
    void repoTemplateOverridesBuiltin() {
        String builtinDesc = store.get("gitea").description();
        putRepo("gitea", """
                name: Gitea (naš)
                description: Naš Gitea
                backup: {mode: online}
                minMemoryMb: 100
                """, "services:\n  g:\n    image: gitea/gitea:1.2.3\n");

        Template t = store.get("gitea");
        assertEquals("Naš Gitea", t.description());
        assertEquals(100, t.minMemoryMb());
        assertTrue(t.compose().contains("gitea/gitea:1.2.3"));
        assertFalse(builtinDesc.equals(t.description()));

        TemplateStore.Info info = store.list().stream().filter(i -> i.id().equals("gitea")).findFirst().orElseThrow();
        assertTrue(info.builtin());
        assertTrue(info.inRepo());
        assertEquals(List.of("g"), info.containers().stream().map(TemplateStore.Container::name).toList());
        // ostali ostaju ugrađeni
        assertFalse(store.list().stream().filter(i -> i.id().equals("n8n")).findFirst().orElseThrow().inRepo());
    }

    @Test
    void repoTemplateCanAddNewTemplate() {
        putRepo("moj-servis", "name: Moj\ndescription: Vlastiti\n", "services:\n  a:\n    image: x/y:1.0\n");

        assertEquals("Vlastiti", store.get("moj-servis").description());
        TemplateStore.Info info =
                store.list().stream().filter(i -> i.id().equals("moj-servis")).findFirst().orElseThrow();
        assertFalse(info.builtin());
        assertTrue(info.inRepo());
        assertEquals(8, store.list().size());
    }

    @Test
    void invalidRepoTemplateIsReportedNotHidden() {
        putRepo("gitea", "name: G\ndescription: d\nbogus: 1\n", "services: {}\n");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> store.get("gitea"));
        assertTrue(e.getMessage().contains("templates/gitea/template.yml"), e.getMessage());
        TemplateStore.Info info = store.list().stream().filter(i -> i.id().equals("gitea")).findFirst().orElseThrow();
        assertNotNull(info.error());
    }

    @Test
    void unknownTemplateIsNotFound() {
        assertThrows(NotFoundException.class, () -> store.get("nema-ga"));
        assertThrows(NotFoundException.class, () -> store.get("../etc"));
    }

    // ---- stroga provjera template.yml ----

    private static final String COMPOSE = "services:\n  a:\n    image: x/y:1.0\n";

    private static void rejects(String templateYml, String compose, String messagePart) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Template.parse("t1", utf8(templateYml), utf8(compose)));
        assertTrue(e.getMessage().contains(messagePart), e.getMessage());
    }

    @Test
    void unknownKeysRejected() {
        rejects("name: T\ndescription: d\nfoo: 1\n", COMPOSE, "foo");
        rejects("name: T\ndescription: d\nexpose: {container: a, port: 80, extra: 1}\n", COMPOSE, "extra");
        rejects("name: T\ndescription: d\nbackup: {mode: online, when: now}\n", COMPOSE, "when");
    }

    @Test
    void requiredFieldsAndValues() {
        rejects("description: d\n", COMPOSE, "name");
        rejects("name: T\n", COMPOSE, "description");
        rejects("name: T\ndescription: d\nbackup: {mode: sometimes}\n", COMPOSE, "mode");
        rejects("name: T\ndescription: d\nexpose: {container: nema, port: 80}\n", COMPOSE, "nema");
        rejects("name: T\ndescription: d\nexpose: {container: a, port: 0}\n", COMPOSE, "port");
        rejects("name: T\ndescription: d\nminMemoryMb: -5\n", COMPOSE, "minMemoryMb");
        rejects("name: T\ndescription: d\nsecrets: [lower]\n", COMPOSE, "lower");
        rejects("name: T\ndescription: d\nsecrets: [A, A]\nenv: {X: '${secret:A}'}\n", COMPOSE, "A");
        // generirana tajna koja se nigdje ne koristi bila bi izgubljena
        rejects("name: T\ndescription: d\nsecrets: [UNUSED]\n", COMPOSE, "UNUSED");
    }

    @Test
    void secretReferencesMustBeDeclaredAndLiteralsForbidden() {
        rejects("name: T\ndescription: d\nenv: {X: '${secret:NEMA}'}\n", COMPOSE, "NEMA");
        rejects("name: T\ndescription: d\nsecrets: [DB_PASSWORD]\nenv: {DB_PASSWORD: hunter2hunter2}\n", COMPOSE,
                "DB_PASSWORD");
        // compose.yml predloška ne smije imati reference na tajne: tajne idu samo kroz .env
        rejects("name: T\ndescription: d\nsecrets: [S]\n", COMPOSE + "    environment: {A: '${secret:S}'}\n", "compose.yml");
    }

    @Test
    void validMinimalTemplateParses() {
        Template t = Template.parse("t1", utf8("name: T\ndescription: d\n"), utf8(COMPOSE));
        assertEquals("t1", t.id());
        assertEquals(List.of(), t.secretKeys());
        assertNull(t.expose());
    }
}
