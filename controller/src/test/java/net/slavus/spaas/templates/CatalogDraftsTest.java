package net.slavus.spaas.templates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import org.junit.jupiter.api.Test;

/** {@code catalog/} u korijenu repoa je početak vanjskog kataloga; nacrti nisu ugrađeni u kontroler. */
class CatalogDraftsTest {

    static final Path CATALOG = Path.of("..", "catalog");
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    private static JsonNode index() {
        try {
            return YAML.readTree(Files.readAllBytes(CATALOG.resolve("index.yml")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Svi predlošci iz kataloga (parsirani strogo, kao ugrađeni). */
    static List<Template> drafts() {
        List<Template> out = new ArrayList<>();
        for (JsonNode e : index().get("entries")) {
            out.add(load(e));
        }
        return out;
    }

    private static Template load(JsonNode entry) {
        Path dir = CATALOG.resolve(entry.get("path").asText());
        try {
            return Template.parse(entry.get("id").asText(), Files.readAllBytes(dir.resolve("template.yml")),
                    Files.readAllBytes(dir.resolve("compose.yml")));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Template draft(String id) {
        return drafts().stream().filter(t -> t.id().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void indexListsDraftEntriesThatAreNotBuiltin() throws IOException {
        JsonNode idx = index();
        assertEquals("spaas-catalog", idx.get("name").asText());
        assertNotNull(idx.get("version"));
        List<String> ids = new ArrayList<>();
        for (JsonNode e : idx.get("entries")) {
            ids.add(e.get("id").asText());
            assertTrue(List.of("stable", "draft").contains(e.get("status").asText()), e.toString());
            assertNotNull(e.get("version"), e.toString());
            assertTrue(Files.isRegularFile(CATALOG.resolve(e.get("path").asText()).resolve("template.yml")), e.toString());
            assertTrue(Files.isRegularFile(CATALOG.resolve(e.get("path").asText()).resolve("compose.yml")), e.toString());
            assertFalse(TemplateStore.BUILTIN.contains(e.get("id").asText()), "u katalogu, ne ugrađen");
        }
        // svaki direktorij predloška ima unos u indexu, i obrnuto
        assertEquals(templateDirs(), ids.stream().sorted().toList());
    }

    /** Sjeme kataloga prolazi istu provjeru indexa kao dohvaćeni katalog, uključujući sha256 svake datoteke. */
    @Test
    void seedIndexParsesStrictlyWithMatchingChecksums() throws IOException {
        CatalogIndex idx = CatalogIndex.parse(Files.readAllBytes(CATALOG.resolve("index.yml")), 200);
        assertEquals(templateDirs().size(), idx.entries().size());
        for (CatalogIndex.Entry e : idx.entries()) {
            assertEquals(List.of(), e.problems(), e.id());
            for (String f : CatalogIndex.FILES) {
                assertEquals(e.sha256().get(f),
                        CatalogService.sha256(Files.readAllBytes(CATALOG.resolve(e.path()).resolve(f))),
                        e.id() + "/" + f);
            }
        }
    }

    private static final String SHA = "a".repeat(64);

    private static String entry(String extra) {
        return """
                name: t
                version: 1
                entries:
                  - id: app
                    version: 1.0.0
                    status: draft
                    path: templates/app
                %s    sha256: {template.yml: %s, compose.yml: %s}
                """.formatted(extra, SHA, SHA);
    }

    /** Licenca, izvor (repo) i početna stranica aplikacije: opcionalni ključevi unosa. */
    @Test
    void indexAcceptsLicenseSourceHomepage() {
        CatalogIndex idx = CatalogIndex.parse(entry("""
                    license: AGPL-3.0-or-later
                    source: https://github.com/nextcloud/server
                    homepage: https://nextcloud.com
                """).getBytes(StandardCharsets.UTF_8), 10);
        CatalogIndex.Entry e = idx.entries().get(0);
        assertEquals(List.of(), e.problems());
        assertEquals("AGPL-3.0-or-later", e.license());
        assertEquals("https://github.com/nextcloud/server", e.source());
        assertEquals("https://nextcloud.com", e.homepage());

        CatalogIndex.Entry bare = CatalogIndex.parse(entry("").getBytes(StandardCharsets.UTF_8), 10).entries().get(0);
        assertEquals(List.of(), bare.problems());
        assertNull(bare.license());

        CatalogIndex.Entry bad = CatalogIndex.parse(entry("""
                    source: http://example.com/repo
                    homepage: javascript:alert(1)
                """).getBytes(StandardCharsets.UTF_8), 10).entries().get(0);
        assertEquals(2, bad.problems().size(), bad.problems().toString());
    }

    @Test
    void unknownKeyStillRejected() {
        CatalogIndex.Entry e = CatalogIndex.parse(entry("""
                    licence: MIT
                """).getBytes(StandardCharsets.UTF_8), 10).entries().get(0);
        assertEquals(List.of("nepoznat ključ licence"), e.problems());
    }

    @Test
    void draftsPassComposeValidatorAndUsePinnedTags() {
        for (Template t : drafts()) {
            TemplateRenderer.Rendered r = TemplateRenderer.render(t, "svc", "svc.example.com", "example.com");
            ComposeFile compose = ComposeFile.parse(r.compose());
            List<Violation> v = ComposeValidator.validate(compose, r.appSpec(), TemplateStoreTest.CLUSTER,
                    TemplateStoreTest.EDGE);
            assertTrue(v.isEmpty(), t.id() + ": " + v);
            // klaster postavljen prije plana 13 (mreža edge): ServiceCreation preimenuje mrežu gatewaya
            ClusterConfig legacy = TemplateStoreTest.CLUSTER.withGatewayNetwork(null);
            List<Violation> old = ComposeValidator.validate(ComposeFile.parse(net.slavus.spaas.compose.GatewayNetwork
                    .rename(r.compose(), legacy.gatewayNetworkName())), r.appSpec(), legacy, TemplateStoreTest.EDGE);
            assertTrue(old.isEmpty(), t.id() + " (edge): " + old);
            for (String c : compose.containers()) {
                String image = compose.image(c);
                assertTrue(TemplateStoreTest.pinned(image.substring(image.lastIndexOf(':') + 1)), t.id() + ": " + image);
            }
            // bez doslovnih tajni u predlošku
            assertTrue(net.slavus.spaas.secrets.ComposeSecrets.literalSecretKeys(
                    t.compose().getBytes(StandardCharsets.UTF_8)).isEmpty(), t.id());
        }
    }

    /**
     * Sjeme kataloga i ugrađeni predlošci prolaze pravila za predloške iz kataloga (bez pristupa hostu, hookovi samo
     * {@code docker compose exec -T}).
     */
    @Test
    void draftsAndBuiltinsPassCatalogPolicy() {
        List<Template> all = new ArrayList<>(drafts());
        TemplateStore.BUILTIN.forEach(id -> all.add(TemplateStore.builtin(id)));
        for (Template t : all) {
            TemplateRenderer.Rendered r = TemplateRenderer.render(t, "svc", "svc.example.com",
                    "example.com");
            assertEquals(List.of(), CatalogPolicy.problems(t, ComposeFile.parse(r.compose())), t.id());
        }
    }

    /**
     * Tajna kao argument naredbe postInstall (npr. {@code gitea admin user create --password}) vidljiva je u popisu
     * procesa noda dok naredba radi: takav predložak ostaje nacrt dok ne prijeđe na čitanje iz env-a/datoteke.
     */
    @Test
    void templateWithSecretOnPostInstallArgvIsNeverStable() {
        for (JsonNode e : index().get("entries")) {
            Template t = load(e);
            boolean secretOnArgv = t.postInstall().stream()
                    .anyMatch(p -> p.command().stream().anyMatch(a -> a.contains("${secret:")));
            if (secretOnArgv) {
                assertEquals("draft", e.get("status").asText(), t.id() + ": tajna na argv postInstalla");
            }
        }
        assertTrue(draft("gitea").postInstall().get(0).command().contains("${secret:ADMIN_PASSWORD}"),
                "gitea je primjer: kad prestane, ovaj test treba novi primjer");
    }

    @Test
    void noPubliclyClaimableInstallers() {
        Template gitea = draft("gitea");
        assertEquals("true", gitea.env().get("GITEA__security__INSTALL_LOCK"));
        assertEquals(1, gitea.postInstall().size());
        Template.PostInstall pi = gitea.postInstall().get(0);
        assertEquals("gitea", pi.container());
        assertEquals("git", pi.user());
        assertTrue(pi.command().containsAll(List.of("gitea", "admin", "user", "create", "--admin")));
        TemplateRenderer.Rendered r = TemplateRenderer.render(gitea, "git", "git.example.com");
        String pw = r.env().entries().stream().filter(e -> e.key().equals("GITEA_ADMIN_PASSWORD")).findFirst()
                .orElseThrow().value();
        assertEquals(32, pw.length());
        assertTrue(r.postInstall().get(0).command().contains(pw));
        assertTrue(r.postInstall().get(0).command().contains("admin@git.example.com"));
        assertFalse(new String(r.compose(), StandardCharsets.UTF_8).contains(pw));

        Template nc = draft("nextcloud");
        assertEquals("admin", nc.env().get("NEXTCLOUD_ADMIN_USER"));
        assertEquals("${secret:ADMIN_PASSWORD}", nc.env().get("NEXTCLOUD_ADMIN_PASSWORD"));
        assertEquals("${domain}", nc.env().get("NEXTCLOUD_TRUSTED_DOMAINS"));
        assertEquals("https", nc.env().get("OVERWRITEPROTOCOL"));
        assertEquals("app-stop", nc.backup().mode());
        assertEquals(List.of("docker compose exec -T -u www-data app php occ maintenance:mode --on"), nc.backup().pre());
        assertEquals(List.of("docker compose exec -T -u www-data app php occ maintenance:mode --off"),
                nc.backup().post());

        Template oc = draft("opencloud");
        assertEquals("${secret:ADMIN_PASSWORD}", oc.env().get("IDM_ADMIN_PASSWORD"));
    }

    @Test
    void databasesInDraftsHaveHealthchecksAndOwners() {
        for (Template t : drafts()) {
            ComposeFile c = ComposeFile.parse(t.compose().getBytes(StandardCharsets.UTF_8));
            for (String name : c.containers()) {
                String backup = c.labels(name).get("spaas.backup");
                if (backup.equals("postgres") || backup.equals("mariadb") || backup.equals("redis")) {
                    assertNotNull(c.definitions("services").get(name).get("healthcheck"), t.id() + "/" + name);
                }
                if (backup.equals("postgres")) {
                    assertEquals("999:999", c.labels(name).get("spaas.owner"), t.id());
                }
            }
        }
    }

    private static List<String> templateDirs() throws IOException {
        try (var dirs = Files.list(CATALOG.resolve("templates"))) {
            return dirs.filter(Files::isDirectory).map(d -> d.getFileName().toString()).sorted().toList();
        }
    }
}
