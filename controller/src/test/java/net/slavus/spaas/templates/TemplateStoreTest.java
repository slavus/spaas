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
        assertEquals(List.of("garage", "openldap"),
                TemplateStore.BUILTIN);
        for (String id : TemplateStore.BUILTIN) {
            Template t = store.get(id);
            String domain = t.expose() == null || t.internal() ? null : id + ".example.com";
            TemplateRenderer.Rendered r = TemplateRenderer.render(t, id, domain, "example.com");

            ComposeFile compose = ComposeFile.parse(r.compose());
            if (t.internal()) {
                // interni servis na edgeu ulazi u mrežu edge pri spremanju (ChangeService.placeOnNode)
                compose = compose.withEdgeNetwork(List.of(t.expose().container()));
            }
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

            TemplateRenderer.Rendered a = TemplateRenderer.render(t, "svc", t.expose() == null || t.internal() ? null : "s.example.com", "example.com");
            TemplateRenderer.Rendered b = TemplateRenderer.render(t, "svc", t.expose() == null || t.internal() ? null : "s.example.com", "example.com");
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
    void renderSubstitutesBaseDnNameAndDomain() {
        TemplateRenderer.Rendered r = TemplateRenderer.render(store.get("openldap"), "imenik", null, "apps.example.hr");

        assertEquals("dc=apps,dc=example,dc=hr", value(r, "LDAP_INIT_ORG_DN"));
        assertEquals("uid=admin,dc=apps,dc=example,dc=hr", value(r, "LDAP_INIT_ROOT_USER_DN"));
        assertEquals("imenik", value(r, "LDAP_INIT_ORG_NAME"));
        assertEquals(32, value(r, "LDAP_INIT_ROOT_USER_PW").length());
        // bez bazne domene ${baseDn} se ne može iscrtati
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(store.get("openldap"), "imenik", null));
        // garage: ${domain} u ugrađenoj konfiguraciji
        TemplateRenderer.Rendered g = TemplateRenderer.render(store.get("garage"), "s3", "s3.example.com");
        assertTrue(new String(g.compose(), StandardCharsets.UTF_8).contains("root_domain = \".s3.example.com\""));
    }

    @Test
    void openldapIsInternalOnlyWithHealthcheck() {
        ComposeFile c = ComposeFile.parse(utf8(store.get("openldap").compose()));
        assertEquals(List.of("ldap"), c.containers());
        assertEquals(List.of("internal"), c.networks("ldap"));
        assertTrue(c.ports("ldap").isEmpty());
        assertEquals("files", c.labels("ldap").get("spaas.backup"));
        assertNotNull(c.definitions("services").get("ldap").get("healthcheck"));
        assertEquals("app-stop", store.get("openldap").backup().mode());
        // interni servis: kontroler ga doseže (prijava LDAP-om), ali bez domene i javnog porta
        Template t = store.get("openldap");
        assertEquals(new Template.Expose("ldap", 389), t.expose());
        assertTrue(t.internal());
        TemplateRenderer.Rendered r = TemplateRenderer.render(t, "ldap", null, "example.com");
        assertTrue(r.appSpec().internalOnly());
        assertNull(r.appSpec().domain());
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "ldap", "l.example.com",
                "example.com"));
    }

    @Test
    void renderRejectsBadNameAndMissingDomain() {
        Template t = store.get("garage");
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "Bad Name", "a.example.com"));
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "s3", "not a domain"));
        assertThrows(IllegalArgumentException.class, () -> TemplateRenderer.render(t, "s3", null));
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
                assertTrue(pinned(tag), id + "/" + name + ": " + image);
            }
        }
    }

    @Test
    void repoTemplateOverridesBuiltin() {
        String builtinDesc = store.get("garage").description();
        putRepo("garage", """
                name: Garage (naš)
                description: Naš Garage
                backup: {mode: online}
                minMemoryMb: 100
                """, "services:\n  g:\n    image: dxflrs/garage:v1.2.3\n");

        Template t = store.get("garage");
        assertEquals("Naš Garage", t.description());
        assertEquals(100, t.minMemoryMb());
        assertTrue(t.compose().contains("dxflrs/garage:v1.2.3"));
        assertFalse(builtinDesc.equals(t.description()));

        TemplateStore.Info info = store.list().stream().filter(i -> i.id().equals("garage")).findFirst().orElseThrow();
        assertTrue(info.builtin());
        assertTrue(info.inRepo());
        assertEquals(List.of("g"), info.containers().stream().map(TemplateStore.Container::name).toList());
        // ostali ostaju ugrađeni
        assertFalse(store.list().stream().filter(i -> i.id().equals("openldap")).findFirst().orElseThrow().inRepo());
    }

    @Test
    void repoTemplateCanAddNewTemplate() {
        putRepo("moj-servis", "name: Moj\ndescription: Vlastiti\n", "services:\n  a:\n    image: x/y:1.0\n");

        assertEquals("Vlastiti", store.get("moj-servis").description());
        TemplateStore.Info info =
                store.list().stream().filter(i -> i.id().equals("moj-servis")).findFirst().orElseThrow();
        assertFalse(info.builtin());
        assertTrue(info.inRepo());
        assertEquals(3, store.list().size());
    }

    /** Neispravan {@code .source.yml}: podrijetlo se ne može provjeriti, pa je predložak nacrt (zatvoreno) i iz kataloga. */
    @Test
    void unparsableSourceYmlCountsAsDraftFromCatalog() {
        putRepo("moj-servis", "name: Moj\ndescription: Vlastiti\n", "services:\n  a:\n    image: x/y:1.0\n");
        assertFalse(store.isDraft("moj-servis"));
        assertFalse(store.fromCatalog("moj-servis"));

        git.commit(Map.of("templates/moj-servis/.source.yml", utf8("ovo: [nije pin")), Set.of(), "pin", "test");

        assertTrue(store.isDraft("moj-servis"));
        assertTrue(store.fromCatalog("moj-servis"));
        assertFalse(store.isDraft("garage"));
        assertFalse(store.fromCatalog("garage"));
    }

    @Test
    void invalidRepoTemplateIsReportedNotHidden() {
        putRepo("garage", "name: G\ndescription: d\nbogus: 1\n", "services: {}\n");

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> store.get("garage"));
        assertTrue(e.getMessage().contains("templates/garage/template.yml"), e.getMessage());
        TemplateStore.Info info = store.list().stream().filter(i -> i.id().equals("garage")).findFirst().orElseThrow();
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
        // ključ koji nosi tajnu mora izgledati kao tajna, inače bi ga GUI prikazao (.env kartica, API)
        rejects("name: T\ndescription: d\nsecrets: [S]\nenv: {PLAIN_VALUE: 'a-${secret:S}'}\n", COMPOSE, "PLAIN_VALUE");
        // compose.yml predloška ne smije imati reference na tajne: tajne idu samo kroz .env
        rejects("name: T\ndescription: d\nsecrets: [S]\n", COMPOSE + "    environment: {A: '${secret:S}'}\n", "compose.yml");
    }

    /** Lozinke koje čarobnjak prikaže jednom navodi predložak izričito, kao env ključeve s generiranom tajnom. */
    @Test
    void credentialsAreExplicitSecretEnvKeys() {
        Template t = Template.parse("t1", utf8("""
                name: T
                description: d
                secrets: [ROOT_PW, ADMIN_TOKEN]
                env: {APP_ROOT_PW: '${secret:ROOT_PW}', APP_ADMIN_TOKEN: '${secret:ADMIN_TOKEN}'}
                credentials: [APP_ROOT_PW]
                """), utf8(COMPOSE));
        assertEquals(List.of("APP_ROOT_PW"), t.credentials());
        assertEquals(List.of(), Template.parse("t2", utf8("name: T\ndescription: d\n"), utf8(COMPOSE)).credentials());
        rejects("name: T\ndescription: d\ncredentials: [NEMA]\n", COMPOSE, "NEMA");
        rejects("name: T\ndescription: d\nenv: {URL: x}\ncredentials: [URL]\n", COMPOSE, "URL");

        assertEquals(List.of("GARAGE_ADMIN_TOKEN"), store.get("garage").credentials());
        assertEquals(List.of("LDAP_INIT_ROOT_USER_PW"), store.get("openldap").credentials());
    }

    /** {@code ${domain}} u env, composeu ili naredbama: predložak se ne može stvoriti bez domene (bez „Izloži“). */
    @Test
    void requiresDomainIsDerivedFromDomainPlaceholder() {
        assertFalse(Template.parse("t1", utf8("name: T\ndescription: d\n"), utf8(COMPOSE)).requiresDomain());
        assertTrue(Template.parse("t2", utf8("name: T\ndescription: d\nenv: {URL: 'https://${domain}/'}\n"),
                utf8(COMPOSE)).requiresDomain());
        assertTrue(Template.parse("t3", utf8("name: T\ndescription: d\n"),
                utf8(COMPOSE + "    environment: {HOST: '${domain}'}\n")).requiresDomain());
        assertTrue(store.get("garage").requiresDomain());
        assertFalse(store.get("openldap").requiresDomain());
        assertTrue(store.list().stream().filter(i -> i.id().equals("garage")).findFirst().orElseThrow()
                .requiresDomain());
    }

    @Test
    void validMinimalTemplateParses() {
        Template t = Template.parse("t1", utf8("name: T\ndescription: d\n"), utf8(COMPOSE));
        assertEquals("t1", t.id());
        assertEquals(List.of(), t.secretKeys());
        assertNull(t.expose());
    }

    /** Najmanje major.minor: plutajući {@code 17} ili {@code latest} nisu dopušteni. */
    static boolean pinned(String tag) {
        return tag.matches("v?[0-9]+\\.[0-9]+(\\.[0-9]+)?(-alpine)?");
    }

    @Test
    void floatingTagsAreNotPinned() {
        assertFalse(pinned("17"));
        assertFalse(pinned("latest"));
        assertFalse(pinned("17-alpine"));
        assertTrue(pinned("17.11"));
        assertTrue(pinned("v2.5.0"));
        assertTrue(pinned("7.4.12-alpine"));
    }

    @Test
    void firstRunWarningAndNotesAreOptionalFlags() {
        Template t = Template.parse("t1", utf8("name: T\ndescription: d\nfirstRunWarning: true\nnotes: bilješka\n"),
                utf8(COMPOSE));
        assertTrue(t.firstRunWarning());
        assertEquals("bilješka", t.notes());
        assertFalse(Template.parse("t2", utf8("name: T\ndescription: d\n"), utf8(COMPOSE)).firstRunWarning());
        assertFalse(store.get("garage").notes().isBlank());
        assertTrue(store.get("garage").notes().contains("layout"));
    }

    @Test
    void postInstallIsRenderedWithSecrets() {
        Template t = Template.parse("t1", utf8("""
                name: T
                description: d
                secrets: [ADMIN_PASSWORD]
                env: {ADMIN_PASSWORD_COPY: '${secret:ADMIN_PASSWORD}'}
                postInstall:
                  - {container: a, user: git, command: [tool, --password, '${secret:ADMIN_PASSWORD}', 'x@${name}']}
                """), utf8(COMPOSE));
        TemplateRenderer.Rendered r = TemplateRenderer.render(t, "svc", null);
        String pw = value(r, "ADMIN_PASSWORD_COPY");
        assertEquals(List.of("tool", "--password", pw, "x@svc"), r.postInstall().get(0).command());
        assertEquals("git", r.postInstall().get(0).user());
    }

    private static void rejectsPost(String postInstall, String messagePart) {
        rejects("name: T\ndescription: d\nsecrets: [S]\nenv: {X: '${secret:S}'}\npostInstall: " + postInstall + "\n",
                COMPOSE, messagePart);
    }

    @Test
    void postInstallIsStrictArgvList() {
        rejectsPost("[{container: nema, command: [a]}]", "nema");
        rejectsPost("[{container: a, command: []}]", "command");
        rejectsPost("[{container: a, command: [sh, -c, ls]}]", "sh");
        rejectsPost("[{container: a, command: ['/bin/bash', -c, ls]}]", "bash");
        rejectsPost("[{container: a, command: [\"a\\nb\"]}]", "znak");
        rejectsPost("[{container: a, command: [a], user: 'root; id'}]", "user");
        rejectsPost("[{container: a, command: [a], shell: true}]", "shell");
        rejectsPost("[{container: a, command: ['${secret:NEMA}']}]", "NEMA");
        // tajna u postInstallu mora biti dostupna kao zaseban env ključ: skripta je čita iz okoline kontejnera
        rejects("name: T\ndescription: d\nsecrets: [S]\nenv: {X: 'a-${secret:S}'}\n"
                + "postInstall: [{container: a, command: [tool, '${secret:S}']}]\n", COMPOSE, "zaseban env ključ");
    }

    @Test
    void everyBuiltinAndDraftComposePassesDockerComposeConfig() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(composeAtLeast(2, 23), "docker compose >= 2.23 nije dostupan");
        List<Template> all = new java.util.ArrayList<>();
        for (String id : TemplateStore.BUILTIN) all.add(store.get(id));
        all.addAll(CatalogDraftsTest.drafts());
        for (Template t : all) {
            String id = t.id();
            TemplateRenderer.Rendered r =
                    TemplateRenderer.render(t, "svc", t.expose() == null || t.internal() ? null : "svc.example.com",
                            "example.com");
            Path dir = java.nio.file.Files.createDirectory(tmp.resolve("cfg-" + id));
            java.nio.file.Files.write(dir.resolve("compose.yml"), r.compose());
            java.nio.file.Files.write(dir.resolve(".env"), r.env().serialize());
            Process p = new ProcessBuilder("docker", "compose", "-f", dir.resolve("compose.yml").toString(),
                    "--project-directory", dir.toString(), "config", "-q").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, p.waitFor(), id + ": " + out);
        }
    }

    private static boolean composeAtLeast(int major, int minor) {
        try {
            Process p = new ProcessBuilder("docker", "compose", "version", "--short").redirectErrorStream(true).start();
            String v = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (p.waitFor() != 0) return false;
            String[] parts = v.replaceFirst("^v", "").split("[.-]");
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a > major || a == major && b >= minor;
        } catch (Exception e) {
            return false;
        }
    }
}
