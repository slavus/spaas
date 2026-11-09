package net.slavus.spaas.templates;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.StoredConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Katalog predložaka: izvor je lokalni git repo preko testne kuke ({@code file:} URL-ovi samo u testu), bez mreže.
 */
class CatalogServiceTest {

    static final String DEMO_TPL = """
            name: Demo
            description: Demo web servis
            expose:
              container: web
              port: 80
            backup:
              mode: online
            """;

    static String demoCompose(String tag) {
        return """
                services:
                  web:
                    image: nginx:%s
                    env_file: .env
                    restart: unless-stopped
                    networks: [internal, edge]
                    labels:
                      spaas.backup: none
                    deploy:
                      resources:
                        limits: {cpus: "0.5", memory: 128M}
                networks:
                  internal: {}
                  edge:
                    external: true
                """.formatted(tag);
    }

    @TempDir Path tmp;
    JGitStore git;
    CatalogRepo catalog;
    CatalogService service;
    TemplateStore store;
    final List<String> audit = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("cluster.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        git.commit(Map.of("cluster.yml", utf8("name: t\nbaseDomain: example.com\nedgeNode: edge1\n")), Set.of(),
                "init", "test");
        git.push();
        catalog = new CatalogRepo(tmp.resolve("catalog"));
        service = new CatalogService(git, recordingAudit(), tmp.resolve("state"), CatalogService.Limits.DEFAULT,
                true);
        store = new TemplateStore(git);
    }

    @AfterEach
    void tearDown() {
        catalog.close();
    }

    private Audit recordingAudit() {
        return new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audit.add(user + "|" + action + "|" + object);
            }
        };
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(utf8(s)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Lokalni git repo kataloga (index.yml + templates/), commitovi i tagovi. */
    static final class CatalogRepo implements AutoCloseable {
        final Path dir;
        final Git g;
        final Map<String, String> entries = new LinkedHashMap<>();

        CatalogRepo(Path dir) throws Exception {
            this.dir = dir;
            g = Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call();
            StoredConfig cfg = g.getRepository().getConfig();
            cfg.setBoolean("uploadpack", null, "allowReachableSHA1InWant", true);
            cfg.setBoolean("uploadpack", null, "allowAnySHA1InWant", true);
            cfg.save();
        }

        String url() {
            return dir.toUri().toString();
        }

        void write(String path, String content) throws IOException {
            Path p = dir.resolve(path);
            Files.createDirectories(p.getParent());
            Files.writeString(p, content);
        }

        /** Predložak i unos u indexu s ispravnim sha256 (osim ako {@code shaOverride} nije zadan). */
        void template(String id, String version, String status, String tpl, String compose, String shaOverride)
                throws IOException {
            write("templates/" + id + "/template.yml", tpl);
            write("templates/" + id + "/compose.yml", compose);
            entries.put(id, """
                      - id: %s
                        version: %s
                        status: %s
                        path: templates/%s
                        sha256:
                          template.yml: %s
                          compose.yml: %s
                    """.formatted(id, version, status, id, sha256(tpl),
                    shaOverride != null ? shaOverride : sha256(compose)));
        }

        void rawEntry(String id, String yaml) {
            entries.put(id, yaml);
        }

        void writeIndex(int formatVersion) throws IOException {
            write("index.yml", "name: test-katalog\nversion: " + formatVersion + "\nentries:\n"
                    + String.join("", entries.values()));
        }

        String commit(String tag) throws Exception {
            writeIndexIfMissing();
            g.add().addFilepattern(".").call();
            String id = g.commit().setMessage("katalog " + tag).setAuthor("t", "t@example.com")
                    .setCommitter("t", "t@example.com").setSign(false).call().getName();
            if (tag != null) {
                g.tag().setName(tag).setAnnotated(true).setMessage(tag).setSigned(false).call();
            }
            return id;
        }

        private void writeIndexIfMissing() throws IOException {
            if (!Files.exists(dir.resolve("index.yml"))) {
                writeIndex(1);
            }
        }

        @Override
        public void close() {
            g.close();
        }
    }

    private CatalogService.SourceView source(String name) {
        return service.list().stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow();
    }

    private CatalogService.EntryView entry(String name, String id) {
        return source(name).entries().stream().filter(e -> e.id().equals(id)).findFirst().orElseThrow();
    }

    private String violationCode(ValidationException e) {
        return e.violations().getFirst().code();
    }

    // --- sigurnost izvora ---

    @Test
    void onlyHttpsSources() throws Exception {
        for (String bad : List.of("http://example.com/katalog.git", "ssh://git@example.com/katalog.git",
                "git@example.com:org/katalog.git", "git://example.com/katalog.git", "file:///srv/katalog",
                "https://korisnik:lozinka@example.com/katalog.git", "https://token@example.com/katalog.git",
                "https://example.com/katalog.git?x=1", "https:///katalog.git", "HTTPS://example.com/a b",
                "https://example.com/katalog.git\nx", "")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> CatalogSource.validate(new CatalogSource("glavni", bad, "v1"), false), bad);
            assertEquals("CATALOG_SOURCE_INVALID", violationCode(e), bad);
        }
        CatalogSource ok = CatalogSource.validate(
                new CatalogSource("glavni", " https://github.com/slavus/spaas-catalog.git ", "v1.0.0"), false);
        assertEquals("https://github.com/slavus/spaas-catalog.git", ok.url());

        // ref: tag ili puni commit, nikad grana ili kratki sha
        for (String badRef : List.of("refs/heads/main", "HEAD", "main~1", "abc123", "v1..2", "a/b", "", "-x",
                "v1.lock")) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> CatalogSource.validate(new CatalogSource("glavni", "https://example.com/k.git", badRef),
                            false), badRef);
            assertEquals("CATALOG_SOURCE_INVALID", violationCode(e), badRef);
        }
        assertEquals("0123456789abcdef0123456789abcdef01234567", CatalogSource.validate(new CatalogSource("glavni",
                "https://example.com/k.git", "0123456789abcdef0123456789abcdef01234567"), false).ref());
        assertThrows(ValidationException.class,
                () -> CatalogSource.validate(new CatalogSource("Ne Valja", "https://example.com/k.git", "v1"), false));

        // file: samo kroz testnu kuku; servis iz CDI-ja je nema
        CatalogService production = new CatalogService(git, recordingAudit(), tmp.resolve("prod"),
                CatalogService.Limits.DEFAULT, false);
        ValidationException file = assertThrows(ValidationException.class,
                () -> production.putSource(new CatalogSource("lokalni", catalog.url(), "v1"), "admin"));
        assertEquals("CATALOG_SOURCE_INVALID", violationCode(file));
        assertEquals(1, git.log(10, null).size(), "ništa nije commitano");

        // grana kao ref se odbija i pri dohvatu, iako izgleda kao ime taga
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "main"), "admin");
        CatalogService.SourceView v = service.refresh("glavni");
        assertNotNull(v.error());
        assertTrue(v.error().contains("grana"), v.error());
        assertNull(v.commit());
        assertTrue(v.entries().isEmpty());

        // izvor u cluster.yml koji je netko ručno pokvario ne dohvaća se, nego se prikazuje greška
        git.commit(Map.of("cluster.yml", utf8("name: t\nbaseDomain: example.com\nedgeNode: edge1\ncatalogs:\n"
                + "  - {name: los, url: 'http://example.com/k.git', ref: v1}\n")), Set.of(), "ručno", "test");
        CatalogService.SourceView los = service.refresh("los");
        assertTrue(los.error().contains("https"), los.error());
    }

    @Test
    void sourcesAreCommittedWithAudit() throws Exception {
        String commit = service.putSource(new CatalogSource("glavni", "https://example.com/k.git", "v1"), "admin");
        CommitInfo last = git.log(1, null).getFirst();
        assertEquals(commit, last.id());
        assertTrue(last.message().startsWith("katalog: izvor glavni"), last.message());
        ClusterConfig c = RepoYaml.read(git.read("cluster.yml").orElseThrow(), ClusterConfig.class);
        assertEquals(List.of(new CatalogSource("glavni", "https://example.com/k.git", "v1")), c.catalogs());
        assertEquals("example.com", c.baseDomain(), "ostatak cluster.yml ostaje");

        service.putSource(new CatalogSource("glavni", "https://example.com/k.git", "v2"), "admin");
        assertEquals("v2", RepoYaml.read(git.read("cluster.yml").orElseThrow(), ClusterConfig.class).catalogs()
                .getFirst().ref());
        assertThrows(ValidationException.class,
                () -> service.putSource(new CatalogSource("drugi", "https://example.com/k.git", "v1"), "admin"),
                "isti URL dvaput");

        service.removeSource("glavni", "admin");
        assertTrue(RepoYaml.read(git.read("cluster.yml").orElseThrow(), ClusterConfig.class).catalogs().isEmpty());
        assertEquals(List.of(
                "admin|katalog izvor promijenjen|glavni https://example.com/k.git@v1",
                "admin|katalog izvor promijenjen|glavni https://example.com/k.git@v2",
                "admin|katalog izvor uklonjen|glavni"), audit);
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> service.removeSource("glavni", "admin"));
    }

    // --- index ---

    @Test
    void indexChecksumMismatchRejected() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.template("krivi", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), "0".repeat(64));
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        CatalogService.SourceView v = service.refresh("glavni");
        assertNull(v.error(), v.error());

        CatalogService.EntryView bad = entry("glavni", "krivi");
        assertNotNull(bad.error());
        assertTrue(bad.error().contains("sha256") && bad.error().contains("compose.yml"), bad.error());
        assertNull(entry("glavni", "demo").error());

        String head = git.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.vendor("glavni", "krivi", false, head, "admin"));
        assertEquals("CATALOG_ENTRY_INVALID", violationCode(e));
        assertEquals(head, git.head());

        // nepodržana verzija formata: cijeli katalog se odbija, prethodni ostaje
        catalog.writeIndex(2);
        catalog.commit("v2");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v2"), "admin");
        CatalogService.SourceView v2 = service.refresh("glavni");
        assertTrue(v2.error().contains("verzija formata"), v2.error());
    }

    @Test
    void invalidCatalogTemplateReportedNotSkipped() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.template("nepoznat-kljuc", "1.0.0", "stable", DEMO_TPL + "root: true\n", demoCompose("1.27.0"),
                null);
        catalog.template("privilegiran", "1.0.0", "stable", DEMO_TPL,
                demoCompose("1.27.0").replace("restart: unless-stopped", "restart: unless-stopped\n    container_name: web"),
                null);
        catalog.rawEntry("izlaz", """
                  - id: izlaz
                    version: 1.0.0
                    status: stable
                    path: ../izvan
                    sha256: {template.yml: %s, compose.yml: %s}
                """.formatted("a".repeat(64), "b".repeat(64)));
        catalog.rawEntry("dodatno", """
                  - id: dodatno
                    version: 1.0.0
                    status: gotovo
                    path: templates/demo
                    skripta: install.sh
                    sha256: {template.yml: %s, compose.yml: %s}
                """.formatted("a".repeat(64), "b".repeat(64)));
        catalog.rawEntry("demo2", """
                  - id: demo
                    version: 1.0.1
                    status: stable
                    path: templates/demo
                    sha256: {template.yml: %s, compose.yml: %s}
                """.formatted(sha256(DEMO_TPL), sha256(demoCompose("1.27.0"))));
        catalog.writeIndex(1);
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        service.refresh("glavni");

        List<CatalogService.EntryView> entries = source("glavni").entries();
        assertEquals(List.of("demo", "nepoznat-kljuc", "privilegiran", "izlaz", "dodatno", "demo"),
                entries.stream().map(CatalogService.EntryView::id).toList(), "nijedan unos nije tiho preskočen");
        assertNull(entries.get(0).error());
        assertTrue(entries.get(1).error().contains("root"), entries.get(1).error());
        assertTrue(entries.get(2).error().contains("container_name"), entries.get(2).error());
        assertTrue(entries.get(3).error().contains("path"), entries.get(3).error());
        assertTrue(entries.get(4).error().contains("skripta"), entries.get(4).error());
        assertTrue(entries.get(5).error().contains("dvaput"), entries.get(5).error());
        for (String id : List.of("nepoznat-kljuc", "privilegiran")) {
            assertThrows(ValidationException.class, () -> service.vendor("glavni", id, false, git.head(), "admin"));
        }
    }

    @Test
    void sizeLimitsAndSymlinksEnforced() throws Exception {
        CatalogService small = new CatalogService(git, recordingAudit(), tmp.resolve("state-small"),
                new CatalogService.Limits(1024 * 1024, 2048, 2), true);
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        String big = DEMO_TPL + "notes: " + "x".repeat(4000) + "\n";
        catalog.template("velik", "1.0.0", "stable", big, demoCompose("1.27.0"), null);
        catalog.commit("v1");
        small.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        small.refresh("glavni");
        CatalogService.EntryView velik = small.list().getFirst().entries().get(1);
        assertTrue(velik.error().contains("prevelik"), velik.error());

        // previše unosa: cijeli index se odbija
        catalog.template("treci", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.writeIndex(1);
        catalog.commit("v2");
        small.putSource(new CatalogSource("glavni", catalog.url(), "v2"), "admin");
        String err = small.refresh("glavni").error();
        assertTrue(err.contains("unosa"), err);

        // ukupna veličina repoa
        CatalogService tiny = new CatalogService(git, recordingAudit(), tmp.resolve("state-tiny"),
                new CatalogService.Limits(200, 2048, 10), true);
        tiny.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        assertTrue(tiny.refresh("glavni").error().contains("prevelik"));
        assertTrue(tiny.list().getFirst().entries().isEmpty());

        // symlink umjesto datoteke predloška
        Files.delete(catalog.dir.resolve("templates/demo/compose.yml"));
        Files.createSymbolicLink(catalog.dir.resolve("templates/demo/compose.yml"), Path.of("/etc/passwd"));
        catalog.g.rm().addFilepattern("templates/demo/compose.yml").setCached(true).call();
        catalog.commit("v3");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v3"), "admin");
        service.refresh("glavni");
        assertTrue(entry("glavni", "demo").error().contains("obična datoteka"), entry("glavni", "demo").error());
    }

    // --- vendoring ---

    @Test
    void vendoredTemplateIsCommittedAndPinned() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        String catalogCommit = catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        CatalogService.SourceView v = service.refresh("glavni");
        assertEquals(catalogCommit, v.commit());
        assertTrue(Files.isDirectory(tmp.resolve("state").resolve("catalogs").resolve("glavni")));

        // katalog sam po sebi ne daje predložak: samo vendoriran u repo klastera
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> store.get("demo"));
        CatalogService.EntryView before = entry("glavni", "demo");
        assertNull(before.installedVersion());

        String commit = service.vendor("glavni", "demo", false, git.head(), "admin");
        CommitInfo last = git.log(1, null).getFirst();
        assertEquals(commit, last.id());
        assertEquals("katalog glavni@v1: demo 1.0.0", last.message());
        assertEquals(DEMO_TPL, new String(git.read("templates/demo/template.yml").orElseThrow(), StandardCharsets.UTF_8));
        assertEquals(demoCompose("1.27.0"),
                new String(git.read("templates/demo/compose.yml").orElseThrow(), StandardCharsets.UTF_8));
        CatalogIndex.Pin pin = CatalogIndex.Pin.parse(git.read("templates/demo/.source.yml").orElseThrow());
        assertEquals("glavni", pin.catalog());
        assertEquals(catalog.url(), pin.url());
        assertEquals("v1", pin.ref());
        assertEquals(catalogCommit, pin.commit());
        assertEquals("1.0.0", pin.version());
        assertEquals("stable", pin.status());
        assertEquals(Map.of("template.yml", sha256(DEMO_TPL), "compose.yml", sha256(demoCompose("1.27.0"))),
                pin.sha256());
        assertTrue(audit.contains("admin|predložak iz kataloga|demo 1.0.0 (glavni@v1)"), audit.toString());

        CatalogService.EntryView after = entry("glavni", "demo");
        assertEquals("1.0.0", after.installedVersion());
        assertFalse(after.updateAvailable());
        assertFalse(after.modified());

        // servis ne ovisi o katalogu: bez izvora i bez lokalne kopije predložak je i dalje u repou
        service.removeSource("glavni", "admin");
        assertFalse(Files.exists(tmp.resolve("state").resolve("catalogs").resolve("glavni")));
        Template t = store.get("demo");
        assertEquals("Demo", t.name());
        TemplateStore.Info info = store.list().stream().filter(i -> i.id().equals("demo")).findFirst().orElseThrow();
        assertEquals("glavni", info.catalog());
        assertEquals("1.0.0", info.version());
        assertEquals("stable", info.status());
        assertNull(info.error());
    }

    @Test
    void commitRefFetchesExactCommitAndMovedTagIsReported() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        String first = catalog.commit("v1");
        catalog.template("demo", "1.0.1", "stable", DEMO_TPL, demoCompose("1.27.1"), null);
        catalog.writeIndex(1);
        catalog.commit(null);

        service.putSource(new CatalogSource("glavni", catalog.url(), first), "admin");
        CatalogService.SourceView byCommit = service.refresh("glavni");
        assertEquals(first, byCommit.commit(), byCommit.error());
        assertEquals("1.0.0", entry("glavni", "demo").version());

        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        assertNull(service.refresh("glavni").warning());
        // netko je pomaknuo tag v1 na noviji commit
        catalog.g.tag().setName("v1").setAnnotated(true).setMessage("v1").setSigned(false).setForceUpdate(true).call();
        CatalogService.SourceView moved = service.refresh("glavni");
        assertNotNull(moved.warning());
        assertTrue(moved.warning().contains("v1"), moved.warning());
        assertEquals("1.0.1", entry("glavni", "demo").version());

        // tag koji ne postoji
        service.putSource(new CatalogSource("glavni", catalog.url(), "v9"), "admin");
        assertTrue(service.refresh("glavni").error().contains("v9"));
    }

    @Test
    void draftNotInstallableWithoutExplicitFlag() throws Exception {
        catalog.template("nacrt", "0.1.0", "draft", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        service.refresh("glavni");
        assertEquals("draft", entry("glavni", "nacrt").status());

        String head = git.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.vendor("glavni", "nacrt", false, head, "admin"));
        assertEquals("CATALOG_DRAFT", violationCode(e));
        assertEquals(head, git.head());
        assertTrue(git.read("templates/nacrt/template.yml").isEmpty());

        service.vendor("glavni", "nacrt", true, head, "admin");
        assertEquals("draft", CatalogIndex.Pin.parse(git.read("templates/nacrt/.source.yml").orElseThrow()).status());
        assertEquals("draft",
                store.list().stream().filter(i -> i.id().equals("nacrt")).findFirst().orElseThrow().status());
    }

    @Test
    void updateShowsDiffAndRequiresConfirm() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        service.refresh("glavni");
        service.vendor("glavni", "demo", false, git.head(), "admin");

        catalog.template("demo", "1.1.0", "stable", DEMO_TPL, demoCompose("1.27.1"), null);
        catalog.writeIndex(1);
        catalog.commit("v2");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v2"), "admin");
        service.refresh("glavni");

        CatalogService.EntryView e = entry("glavni", "demo");
        assertEquals("1.1.0", e.version());
        assertEquals("1.0.0", e.installedVersion());
        assertTrue(e.updateAvailable());

        CatalogService.Diff d = service.diff("glavni", "demo");
        assertEquals("1.0.0", d.installedVersion());
        assertEquals("1.1.0", d.version());
        assertEquals(git.head(), d.head());
        assertTrue(d.diff().contains("--- a/templates/demo/compose.yml"), d.diff());
        assertTrue(d.diff().contains("+++ b/templates/demo/compose.yml"), d.diff());
        assertTrue(d.diff().contains("-    image: nginx:1.27.0"), d.diff());
        assertTrue(d.diff().contains("+    image: nginx:1.27.1"), d.diff());
        assertFalse(d.diff().contains("template.yml"), "template.yml nije promijenjen: " + d.diff());

        // primjena bez potvrde (ili sa zastarjelim HEAD-om) ne mijenja ništa
        String head = git.head();
        assertThrows(ConflictException.class, () -> service.vendor("glavni", "demo", false, null, "admin"));
        assertThrows(ConflictException.class,
                () -> service.vendor("glavni", "demo", false, "0".repeat(40), "admin"));
        assertEquals(head, git.head());

        service.vendor("glavni", "demo", false, d.head(), "admin");
        assertEquals("katalog glavni@v2: demo 1.1.0", git.log(1, null).getFirst().message());
        assertEquals("1.1.0", CatalogIndex.Pin.parse(git.read("templates/demo/.source.yml").orElseThrow()).version());
        assertFalse(entry("glavni", "demo").updateAvailable());
    }

    @Test
    void localTemplateIsNotOverwrittenAndLocalEditsAreShown() throws Exception {
        catalog.template("demo", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.template("vlastiti", "1.0.0", "stable", DEMO_TPL, demoCompose("1.27.0"), null);
        catalog.commit("v1");
        service.putSource(new CatalogSource("glavni", catalog.url(), "v1"), "admin");
        service.refresh("glavni");
        git.commit(Map.of("templates/vlastiti/template.yml", utf8(DEMO_TPL), "templates/vlastiti/compose.yml",
                utf8(demoCompose("1.25.0"))), Set.of(), "vlastiti predložak", "test");
        git.push();

        assertTrue(entry("glavni", "vlastiti").localTemplate());
        ValidationException e = assertThrows(ValidationException.class,
                () -> service.vendor("glavni", "vlastiti", false, git.head(), "admin"));
        assertEquals("CATALOG_LOCAL_TEMPLATE", violationCode(e));

        service.vendor("glavni", "demo", false, git.head(), "admin");
        git.commit(Map.of("templates/demo/compose.yml", utf8(demoCompose("1.27.9"))), Set.of(), "ručno", "test");
        git.push();
        CatalogService.EntryView demo = entry("glavni", "demo");
        assertTrue(demo.modified());
        assertTrue(demo.updateAvailable(), "lokalno promijenjen predložak razlikuje se od kataloga");
        assertTrue(service.diff("glavni", "demo").diff().contains("-    image: nginx:1.27.9"));
    }
}
