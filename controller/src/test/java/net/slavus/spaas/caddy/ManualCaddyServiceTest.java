package net.slavus.spaas.caddy;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ConflictException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.routes.ExternalRouteService;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManualCaddyServiceTest {

    static final String CADDY_ROOT = "/services/caddy";

    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                restart: unless-stopped
                env_file: [.env]
                networks: [internal, edge]
                labels:
                  spaas.backup: none
                deploy:
                  resources:
                    limits: {cpus: "1", memory: 256M}
            networks:
              internal: {}
              edge:
                external: true
            """;

    /** Ručni dio: komentar, jednostavna stranica, složena stranica, stranica koja ide na servis beta, import. */
    static final String MANUAL = """
            # stari proxy
            stari.example.org {
            	encode gzip
            	reverse_proxy 192.168.1.5:80
            }

            php.example.org {
            	root * /srv/php
            	php_fastcgi php:9000
            }

            beta.example.org {
            	reverse_proxy beta-web-1:8080
            }

            import sites/*.caddy
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    final List<String> audits = new ArrayList<>();
    final AtomicInteger clones = new AtomicInteger();
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    ManualCaddyService manual;
    ExternalRouteService routes;

    @BeforeEach
    void setUp() throws Exception {
        ExternalRouteService.forgetEdgeFacts();
        EdgeCaddyState.reset();
        applyState = new ApplyState(net.slavus.spaas.testsupport.TestDb.create(tmp.resolve("t.db")));
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        remoteUrl = bare.toUri().toString();
        age = AgeKeys.generate();
        remoteCommit(Map.of(
                "cluster.yml", """
                        name: test
                        baseDomain: test.local
                        acmeEmail: admin@test.local
                        tlsMode: internal
                        edgeNode: edge
                        allowServicesOnEdge: true
                        wgSubnet: 10.10.0.0/24
                        """,
                "nodes/edge.yml", "name: edge\naddress: 203.0.113.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "cluster/recipients.txt", "# primatelji\n\n" + age.recipient() + "\n",
                "services/alfa/app.yml", """
                        name: alfa
                        node: edge
                        domain: alfa.test.local
                        expose: {container: web, port: 80}
                        """,
                "services/alfa/compose.yml", COMPOSE,
                "services/beta/app.yml", """
                        name: beta
                        node: edge
                        expose: {container: web, port: 8080}
                        """,
                "services/beta/compose.yml", COMPOSE,
                "caddy/conf/sites/extra.caddy", "extra.example.org {\n\trespond \"extra\"\n}\n",
                "caddy/Caddyfile", "# spaas: generirano\n" + CaddyfileRenderer.MARKER + "\n" + MANUAL));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor().spaasCaddy(CADDY_ROOT)
                .when(c -> c.contains("ps --format json"),
                        () -> new ExecResult(0, "{\"Service\":\"web\",\"State\":\"running\",\"Health\":\"\"}\n", ""))
                .when(c -> c.contains("docker network inspect"),
                        () -> new ExecResult(0, "172.17.0.0/16 \n172.18.0.0/16 \n", ""))
                .when(c -> c.equals("ip -4 route show"), () -> new ExecResult(0,
                        "default via 203.0.113.254 dev eth0\n203.0.113.0/24 dev eth0 proto kernel scope link\n", ""))
                .when(c -> c.equals("ip -4 -o addr show"), () -> new ExecResult(0,
                        "2: eth0    inet 203.0.113.1/24 brd 203.0.113.255 scope global eth0\n", ""));
        manual = service();
    }

    private ManualCaddyService service() {
        return service(new NodeOps());
    }

    private ManualCaddyService service(NodeOps ops) {
        Audit audit = new Audit() {
            @Override
            public void record(String user, String action, String object) {
                audits.add(user + "|" + action + "|" + object);
            }
        };
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        ChangeService changes = new ChangeService(store, n -> edge, audit, crypto, age::identity, deployer,
                new CaddyApplier(), applyState, null, new net.slavus.spaas.change.ServiceBusy(), ops);
        WireguardService wg = new WireguardService(store, n -> edge, audit);
        routes = new ExternalRouteService(store, n -> edge, audit, applyState, new CaddyApplier(), ops, wg);
        return new ManualCaddyService(store, n -> edge, audit, applyState, new CaddyApplier(), ops, changes, routes,
                () -> "ssh-ed25519 AAAA test");
    }

    private String remoteCommit(Map<String, String> files) throws Exception {
        Path dir = tmp.resolve("other-" + clones.incrementAndGet());
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(remoteUrl)).call();
            g.fetch().setRemote("origin").call();
            if (g.getRepository().resolve("refs/remotes/origin/main") != null) {
                g.reset().setMode(org.eclipse.jgit.api.ResetCommand.ResetType.HARD).setRef("origin/main").call();
            }
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("remote").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
            return g.getRepository().resolve("HEAD").name();
        }
    }

    private String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    /** sha256 bloka {@code index} iz trenutnog pregleda. */
    private String blockSha(int index) {
        return manual.view().blocks().get(index).sha256();
    }

    private String manualPart() {
        return CaddyfileBlocks.manualPart(store.read(RepoPaths.caddyfile()).orElseThrow());
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    private List<String> validateCommands() {
        return edge.commands().stream().filter(c -> c.contains("caddy validate") && c.contains(".spaas-validate"))
                .toList();
    }

    @Test
    void manualSiteOnL4RoutePortRefusedInsteadOfDroppingTheRoute() {
        var mqtt = routes.save("mqtt", new ExternalRouteService.RouteRequest(null, "192.168.1.20:7000", false, "direct",
                null, null, null, true, store.head(), "tcp", 7000, null, null), "ana");
        assertNotNull(mqtt.commit(), mqtt.applyError());
        assertTrue(repo("caddy/Caddyfile").contains("tcp/:7000"), repo("caddy/Caddyfile"));
        String head = store.head();

        // nova ručna stranica :7000 bi blokirala port L4 rute (Caddy ne može oboje): odbija se, ništa se ne commita
        ValidationException e = assertThrows(ValidationException.class, () -> manual.saveManual(manualPart()
                + "\n:7000 {\n\trespond \"ok\"\n}\n", head, "ana"));
        assertEquals(List.of(L4ListenerGuard.CODE), codes(e));
        assertTrue(e.getMessage().contains("7000/tcp L4 rute mqtt") && e.getMessage().contains("ručni dio"),
                e.getMessage());
        assertEquals(head, store.head());
        assertTrue(validateCommands().isEmpty(), "odbijeno prije edgea");
        // ista stranica kroz višelinijski popis adresa također
        ValidationException multi = assertThrows(ValidationException.class, () -> manual.saveManual(manualPart()
                + "\na.example.org,\n\t:7000 {\n\trespond \"ok\"\n}\n", head, "ana"));
        assertEquals(List.of(L4ListenerGuard.CODE), codes(multi));
        // drugi port je u redu
        var ok = manual.saveManual(manualPart() + "\n:7001 {\n\trespond \"ok\"\n}\n", head, "ana");
        assertNotNull(ok.commit());
        assertTrue(repo("caddy/Caddyfile").contains("tcp/:7000"), repo("caddy/Caddyfile"));
    }

    @Test
    void blocksParsedAndUneditedTextByteIdentical() {
        ManualCaddyService.View v = manual.view();
        assertEquals(store.head(), v.head());
        assertEquals(MANUAL, v.text());
        assertEquals(List.of("COMMENT", "SITE", "SITE", "SITE", "IMPORT"),
                v.blocks().stream().map(ManualCaddyService.BlockView::kind).toList());
        assertTrue(v.generatedPreview().startsWith("# spaas: generirano"), v.generatedPreview());
        assertEquals(List.of("sites/extra.caddy"), v.confFiles());

        ManualCaddyService.BlockView php = v.blocks().get(2);
        ExternalRouteService.Saved s = manual.saveBlock(php.index(),
                "php.example.org {\n\trespond \"uskoro\"\n}\n", php.sha256(), v.head(), "ana");

        assertTrue(s.applied(), String.valueOf(s.applyError()));
        assertEquals(MANUAL.replace("\troot * /srv/php\n\tphp_fastcgi php:9000\n", "\trespond \"uskoro\"\n"),
                manualPart());
        // provjera prije commita: puni Caddyfile i conf datoteke u privremenom direktoriju kontejnera, poslije obrisan
        List<String> validate = validateCommands();
        assertEquals(1, validate.size(), edge.commands().toString());
        String tmpDir = validate.get(0).replaceAll(".*--config /etc/caddy/(\\.spaas-validate-[0-9a-f]+)/Caddyfile.*",
                "$1");
        assertTrue(edge.writes().stream().anyMatch(w -> w.path().equals(CADDY_ROOT + "/conf/" + tmpDir
                + "/sites/extra.caddy")), edge.writes().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.equals("rm -rf " + CADDY_ROOT + "/conf/" + tmpDir)),
                edge.commands().toString());
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
        CommitInfo last = store.log(1, null).get(0);
        assertEquals(CommitSource.GUI, last.source());
        assertEquals(List.of(RepoPaths.caddyfile()), last.paths());
        assertTrue(audits.stream().anyMatch(a -> a.startsWith("ana|" + ManualCaddyService.AUDIT_MANUAL)), audits.toString());
    }

    @Test
    void invalidManualPartRejectedWithCaddyMessage() {
        String head = store.head();
        edge.when(c -> c.contains("caddy validate") && c.contains(".spaas-validate"), () -> {
            String c = edge.commands().get(edge.commands().size() - 1);
            String dir = c.replaceAll(".*--config (/etc/caddy/\\.spaas-validate-[0-9a-f]+)/Caddyfile.*", "$1");
            // linija u punom Caddyfileu koji je zapisan za provjeru
            byte[] written = edge.writes().stream().filter(w -> w.path().endsWith(dir.substring("/etc/caddy/".length())
                    + "/Caddyfile")).reduce((a, b) -> b).orElseThrow().content();
            int offset = CaddyfileBlocks.manualOffset(written);
            // Caddy se pokrenuo (oznaka u prvom retku) i odbio konfiguraciju
            return new ExecResult(1, CaddyApplier.VALIDATE_RAN + "\n", "Error: adapting config using caddyfile: "
                    + dir + "/Caddyfile:" + (offset + 3) + ": unrecognized directive: bogus");
        });

        ValidationException e = assertThrows(ValidationException.class, () -> manual.saveManual(
                "a.example.org {\n\trespond ok\n\tbogus\n}\n", head, "ana"));

        assertEquals(List.of("CADDYFILE_INVALID"), codes(e));
        String msg = e.violations().get(0).message();
        assertTrue(msg.contains("unrecognized directive: bogus"), msg);
        assertTrue(msg.contains("ručni dio, linija 3"), msg);
        assertFalse(msg.contains(".spaas-validate"), msg);
        assertFalse(msg.contains("/etc/caddy"), msg);
        assertEquals(head, store.head(), "ništa nije commitano");
        assertTrue(edge.commands().stream().anyMatch(c -> c.startsWith("rm -rf " + CADDY_ROOT + "/conf/.spaas-validate-")),
                edge.commands().toString());
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
    }

    @Test
    void caddyDownIsUnavailableNotInvalid() {
        String head = store.head();
        // docker compose exec bez pokrenutog kontejnera: isti izlaz 1, ali bez oznake da je Caddy pokrenut
        edge.when(c -> c.contains("caddy validate") && c.contains(".spaas-validate"),
                () -> new ExecResult(1, "", "service \"caddy\" is not running"));

        CaddyValidateUnavailableException e = assertThrows(CaddyValidateUnavailableException.class,
                () -> manual.saveManual("a.example.org {\n\trespond ok\n}\n", head, "ana"));

        assertTrue(e.getMessage().contains("is not running"), e.getMessage());
        assertFalse(e.getMessage().contains("odbija"), e.getMessage());
        assertEquals(head, store.head(), "ništa nije commitano");
        assertFalse(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")), edge.commands().toString());
    }

    @Test
    void tempDirFailureIsUnavailable() {
        String head = store.head();
        edge.when(c -> c.startsWith("mkdir -p " + CADDY_ROOT + "/conf/.spaas-validate-"),
                () -> new ExecResult(1, "", "mkdir: No space left on device"));

        CaddyValidateUnavailableException e = assertThrows(CaddyValidateUnavailableException.class,
                () -> manual.saveBlock(2, "php.example.org {\n\trespond x\n}\n", blockSha(2), head,
                        "ana"));

        assertTrue(e.getMessage().contains("No space left"), e.getMessage());
        assertEquals(head, store.head(), "ništa nije commitano");
        assertTrue(validateCommands().isEmpty(), edge.commands().toString());
    }

    @Test
    void staleValidateDirsSweptBeforeValidate() {
        manual.saveManual(MANUAL + "\nnovi.example.org {\n\trespond ok\n}\n", store.head(), "ana");

        List<String> cmds = edge.commands();
        int sweep = cmds.indexOf(CaddyApplier.sweepStale(CADDY_ROOT + "/conf"));
        assertTrue(sweep >= 0, cmds.toString());
        assertTrue(cmds.get(sweep).contains("-name '.spaas-validate-*'") && cmds.get(sweep).contains("-mmin +"),
                cmds.get(sweep));
        assertTrue(sweep < cmds.indexOf(validateCommands().get(0)), cmds.toString());
    }

    @Test
    void busyEdgeRefusesManualSaveWith409() {
        NodeOps ops = new NodeOps();
        ops.requestWait = Duration.ofMillis(50);
        ManualCaddyService busy = service(ops);
        ops.tryClaim("edge", "nadogradnja noda");
        String head = store.head();

        net.slavus.spaas.node.NodeBusyException e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                () -> busy.saveManual(MANUAL + "\nx.example.org {\n\trespond ok\n}\n", head, "ana"));

        assertEquals("edge", e.node());
        assertEquals(head, store.head());
        assertTrue(validateCommands().isEmpty(), edge.commands().toString());
    }

    @Test
    void servicePushedWithManualSiteDomainIsLeftOutOfGeneratedPart() throws Exception {
        // app.yml gurnut u git mimo kontrolera s domenom koju već ima ručna stranica
        remoteCommit(Map.of("services/beta/app.yml", """
                name: beta
                node: edge
                domain: beta.example.org
                expose: {container: web, port: 8080}
                """));
        store.fetchAndFastForward();
        net.slavus.spaas.change.ClusterState state = net.slavus.spaas.change.ClusterState.load(store);
        Map<String, String> excluded = new java.util.HashMap<>();
        List<net.slavus.spaas.repo.ServiceSpec> routable = net.slavus.spaas.change.ChangeChecks.renderable(state,
                state.services(), state::compose, new net.slavus.spaas.change.ChangeChecks.DomainOwnership(Map.of(),
                        java.util.Set.of()), excluded, store.read(RepoPaths.caddyfile()).orElseThrow());
        assertEquals(List.of("alfa"), routable.stream().map(net.slavus.spaas.repo.ServiceSpec::name).toList());
        assertTrue(excluded.get("beta").contains("ručni blok"), excluded.toString());

        // svaka primjena Caddyja i dalje prolazi: generirani dio nema drugu stranicu za istu domenu
        ExternalRouteService.Saved s = manual.saveManual(MANUAL + "\nnovi.example.org {\n\trespond ok\n}\n",
                store.head(), "ana");
        assertTrue(s.applied(), String.valueOf(s.applyError()));
        String generated = CaddyfileBlocks.generatedPart(store.read(RepoPaths.caddyfile()).orElseThrow());
        assertFalse(generated.contains("beta.example.org"), generated);
        assertTrue(manualPart().contains("beta.example.org {"), manualPart());
    }

    @Test
    void crlfManualPartKeepsLineEndings() throws Exception {
        String crlf = MANUAL.replace("\n", "\r\n");
        remoteCommit(Map.of("caddy/Caddyfile", "# spaas: generirano\n" + CaddyfileRenderer.MARKER + "\n" + crlf));
        store.fetchAndFastForward();
        String head = store.head();

        // GUI šalje \n: isti tekst nije promjena
        assertNull(manual.saveManual(MANUAL, head, "ana").commit());
        assertEquals(head, store.head());

        ExternalRouteService.Saved s = manual.saveBlock(2, "php.example.org {\n\trespond \"uskoro\"\n}\n",
                blockSha(2), head, "ana");
        assertTrue(s.applied(), String.valueOf(s.applyError()));
        String expected = MANUAL.replace("\troot * /srv/php\n\tphp_fastcgi php:9000\n", "\trespond \"uskoro\"\n")
                .replace("\n", "\r\n");
        assertEquals(expected, manualPart());
    }

    @Test
    void manualGlobalBlockSecretsAndTakenDomainsRejectedBeforeEdge() {
        String head = store.head();
        ValidationException global = assertThrows(ValidationException.class,
                () -> manual.saveManual("{\n\tdebug\n}\n" + MANUAL, head, "ana"));
        assertEquals(List.of("CADDYFILE_MANUAL_GLOBAL"), codes(global));
        ValidationException taken = assertThrows(ValidationException.class,
                () -> manual.saveManual(MANUAL + "\nALFA.test.local {\n\trespond x\n}\n", head, "ana"));
        assertEquals(List.of("MANUAL_DOMAIN_TAKEN"), codes(taken));
        assertTrue(taken.getMessage().contains("alfa"), taken.getMessage());
        ValidationException secret = assertThrows(ValidationException.class, () -> manual.saveManual(
                MANUAL + "\nx.example.org {\n\ttls {\n\t\tdns cloudflare abcdefghijkl\n\t}\n}\n", head, "ana"));
        assertEquals(List.of("SECRET_IN_CADDYFILE"), codes(secret));
        assertFalse(secret.getMessage().contains("abcdefghijkl"), secret.getMessage());
        ValidationException unparsable = assertThrows(ValidationException.class,
                () -> manual.saveManual("a.example.org {\n", head, "ana"));
        assertEquals(List.of("CADDYFILE_MANUAL_INVALID"), codes(unparsable));
        assertThrows(ConflictException.class, () -> manual.saveManual(MANUAL, "0".repeat(40), "ana"));
        assertEquals(head, store.head());
        assertTrue(validateCommands().isEmpty(), edge.commands().toString());
    }

    @Test
    void simpleReverseProxyConvertsToRoute() {
        ManualCaddyService.View v = manual.view();
        ManualCaddyService.Conversion c = v.blocks().get(1).conversion();
        assertTrue(c.ok(), c.reason());
        assertEquals("stari.example.org", c.domain());
        assertEquals("192.168.1.5:80", c.upstream());
        assertEquals(List.of("encode gzip"), c.dropped());

        // linije koje nestaju (encode) traže izričitu potvrdu
        ValidationException unconfirmed = assertThrows(ValidationException.class, () -> manual.convert(1,
                new ManualCaddyService.ConvertRequest("route", "stari", null, "direct", null, true, v.head(), false, v.blocks().get(1).sha256()),
                "ana"));
        assertEquals(List.of("CADDY_DROPPED_NOT_ACCEPTED"), codes(unconfirmed));
        assertTrue(unconfirmed.getMessage().contains("encode gzip"), unconfirmed.getMessage());
        assertEquals(v.head(), store.head());

        ExternalRouteService.Saved s = manual.convert(1, new ManualCaddyService.ConvertRequest("route", "stari", null,
                "direct", null, true, v.head(), true, v.blocks().get(1).sha256()), "ana");

        assertTrue(s.applied(), String.valueOf(s.applyError()));
        String yml = repo(RepoPaths.route("stari"));
        assertTrue(yml.contains("domain: stari.example.org"), yml);
        assertTrue(yml.contains("upstream: http://192.168.1.5:80"), yml);
        assertTrue(yml.contains("allowPrivate: true"), yml);
        assertFalse(manualPart().contains("stari.example.org"), manualPart());
        String generated = CaddyfileBlocks.generatedPart(store.read(RepoPaths.caddyfile()).orElseThrow());
        assertTrue(generated.contains("stari.example.org {"), generated);
        assertTrue(s.warnings().stream().anyMatch(w -> w.contains("encode gzip")), s.warnings().toString());
        assertEquals("route:stari", applyState.domainOwners().get("stari.example.org"));
    }

    /**
     * Blok na indeksu nije više onaj koji je korisnik otvorio (npr. nakon 409 i ponovnog učitavanja je drugi blok na
     * tom mjestu): spremanje i pretvaranje se odbijaju s BLOCK_CHANGED, ništa se ne commita.
     */
    @Test
    void blockSaveAndConvertRefuseADifferentBlockAtTheSameIndex() {
        ManualCaddyService.View v = manual.view();
        String stari = v.blocks().get(1).sha256();
        String php = v.blocks().get(2).sha256();
        assertEquals(ManualCaddyService.blockSha256(v.blocks().get(1).text()), stari);
        String head = store.head();

        BlockChangedException e = assertThrows(BlockChangedException.class, () -> manual.saveBlock(2,
                "php.example.org {\n\trespond x\n}\n", stari, head, "ana"));
        assertTrue(e.getMessage().contains("3"), e.getMessage());
        assertThrows(BlockChangedException.class, () -> manual.convert(1, new ManualCaddyService.ConvertRequest(
                "route", "stari", null, "direct", null, true, head, true, php), "ana"));
        assertThrows(BlockChangedException.class, () -> manual.convert(1, new ManualCaddyService.ConvertRequest(
                "route", "stari", null, "direct", null, true, head, true, null), "ana"));
        assertThrows(IllegalArgumentException.class, () -> manual.saveBlock(2, "x {\n}\n", null, head, "ana"));
        assertEquals(head, store.head());
        assertEquals(MANUAL, manualPart());
    }

    @Test
    void complexBlockRefusesConversionWithReason() {
        ManualCaddyService.View v = manual.view();
        ManualCaddyService.Conversion c = v.blocks().get(2).conversion();
        assertFalse(c.ok());
        assertTrue(c.reason().contains("php_fastcgi"), c.reason());
        assertFalse(v.blocks().get(0).conversion().ok());
        assertFalse(v.blocks().get(4).conversion().ok());

        ValidationException e = assertThrows(ValidationException.class, () -> manual.convert(2,
                new ManualCaddyService.ConvertRequest("route", "php", null, "direct", null, false, v.head(), true,
                        v.blocks().get(2).sha256()), "ana"));
        assertEquals(List.of("CADDY_BLOCK_COMPLEX"), codes(e));
        assertTrue(e.getMessage().contains("php_fastcgi"), e.getMessage());
        assertEquals(v.head(), store.head());
    }

    @Test
    void proxyWithSubBlockIsComplexAndAbsoluteImportsAreValidatedAgainstNewFiles() {
        String head = store.head();
        String text = MANUAL + "\nsub.example.org {\n\treverse_proxy app:80 {\n\t\theader_up X-A b\n\t}\n}\n"
                + "\nimport /etc/caddy/sites/extra.caddy\n";
        ExternalRouteService.Saved s = manual.saveManual(text, head, "ana");
        assertTrue(s.applied(), String.valueOf(s.applyError()));

        ManualCaddyService.Conversion c = manual.view().blocks().get(5).conversion();
        assertFalse(c.ok());
        assertTrue(c.reason().contains("reverse_proxy { … }"), c.reason());
        assertFalse(c.reason().contains("header_up"), c.reason());
        // provjera ide na kopije u privremenom direktoriju, ne na aktivne datoteke
        String validated = edge.writes().stream().filter(w -> w.path().matches(".*/\\.spaas-validate-[0-9a-f]+/Caddyfile"))
                .map(w -> new String(w.content(), StandardCharsets.UTF_8)).findFirst().orElseThrow();
        assertTrue(validated.matches("(?s).*\nimport /etc/caddy/\\.spaas-validate-[0-9a-f]+/sites/extra\\.caddy\n.*"),
                validated);
        assertTrue(repo(RepoPaths.caddyfile()).contains("\nimport /etc/caddy/sites/extra.caddy\n"), "commit bez izmjene");
    }

    @Test
    void convertMovesBlockInOneCommit() {
        ManualCaddyService.View v = manual.view();
        ManualCaddyService.Conversion c = v.blocks().get(3).conversion();
        assertTrue(c.ok(), c.reason());
        assertEquals(List.of("beta"), c.services());

        ExternalRouteService.Saved s = manual.convert(3, new ManualCaddyService.ConvertRequest("service", null, "beta",
                null, null, false, v.head(), false, v.blocks().get(3).sha256()), "ana");

        assertTrue(s.applied(), String.valueOf(s.applyError()));
        List<CommitInfo> log = store.log(2, null);
        assertEquals(s.commit(), log.get(0).id());
        assertEquals(v.head(), log.get(1).id(), "jedan commit");
        assertTrue(log.get(0).paths().containsAll(List.of(RepoPaths.caddyfile(), RepoPaths.appYml("beta"))),
                log.get(0).paths().toString());
        assertTrue(repo(RepoPaths.appYml("beta")).contains("domain: beta.example.org"), repo(RepoPaths.appYml("beta")));
        String m = manualPart();
        assertFalse(m.contains("beta.example.org"), m);
        assertEquals(MANUAL.replace("beta.example.org {\n\treverse_proxy beta-web-1:8080\n}\n\n", ""), m);
        String generated = CaddyfileBlocks.generatedPart(store.read(RepoPaths.caddyfile()).orElseThrow());
        assertTrue(generated.contains("beta.example.org {"), generated);
        assertTrue(generated.contains("reverse_proxy beta-web-1:8080"), generated);
        assertEquals("beta", applyState.domainOwners().get("beta.example.org"));
    }

    @Test
    void bindingRequiresUpstreamOfTheService() {
        ManualCaddyService.View v = manual.view();
        // stari.example.org ide na 192.168.1.5:80, a beta izlaže beta-web-1:8080
        ValidationException e = assertThrows(ValidationException.class, () -> manual.convert(1,
                new ManualCaddyService.ConvertRequest("service", null, "beta", null, null, false, v.head(), true,
                        v.blocks().get(1).sha256()), "ana"));
        assertEquals(List.of("CADDY_UPSTREAM_MISMATCH"), codes(e));
        assertTrue(e.getMessage().contains("beta-web-1:8080"), e.getMessage());
        // servis koji već ima drugu domenu
        ValidationException other = assertThrows(ValidationException.class, () -> manual.convert(3,
                new ManualCaddyService.ConvertRequest("service", null, "alfa", null, null, false, v.head(), false,
                        v.blocks().get(3).sha256()), "ana"));
        assertEquals(List.of("CADDY_SERVICE_HAS_DOMAIN"), codes(other));
        assertEquals(v.head(), store.head());
    }

    @Test
    void confFileEditedWithSameValidationOnlyExistingPaths() {
        String head = store.head();
        assertEquals("extra.example.org {\n\trespond \"extra\"\n}\n", manual.conf("sites/extra.caddy").text());
        for (String bad : List.of("../cluster.yml", "sites/../../cluster.yml", "/etc/passwd", "nema.caddy",
                "Caddyfile")) {
            assertThrows(IllegalArgumentException.class, () -> manual.saveConf(bad, "x {\n}\n", head, "ana"), bad);
        }

        ExternalRouteService.Saved s = manual.saveConf("sites/extra.caddy",
                "extra.example.org {\n\trespond \"novo\"\n}\n", head, "ana");

        assertTrue(s.applied(), String.valueOf(s.applyError()));
        assertEquals("extra.example.org {\n\trespond \"novo\"\n}\n", repo(RepoPaths.caddyConfDir() + "/sites/extra.caddy"));
        assertEquals(1, validateCommands().size(), edge.commands().toString());
        assertTrue(store.log(1, null).get(0).paths().contains(RepoPaths.caddyConfDir() + "/sites/extra.caddy"),
                store.log(1, null).get(0).paths().toString());
        assertTrue(edge.writes().stream().anyMatch(w -> w.path().equals(CADDY_ROOT + "/conf/sites/extra.caddy")
                && new String(w.content(), StandardCharsets.UTF_8).contains("novo")), "primijenjeno na edgeu");
        ValidationException secret = assertThrows(ValidationException.class, () -> manual.saveConf(
                "sites/extra.caddy", "x.example.org {\n\tbasic_auth {\n\t\tpassword hunter2hunter2\n\t}\n}\n",
                store.head(), "ana"));
        assertEquals(List.of("SECRET_IN_CADDYFILE"), codes(secret));
    }

    @Test
    void unchangedTextCommitsNothingAndStaleHeadConflicts() {
        String head = store.head();
        ExternalRouteService.Saved same = manual.saveManual(MANUAL, head, "ana");
        assertNull(same.commit(), "bez promjene nema commita");
        assertEquals(head, store.head());
        assertThrows(ConflictException.class, () -> manual.convert(1,
                new ManualCaddyService.ConvertRequest("route", "stari", null, "direct", null, true, "0".repeat(40), true,
                        blockSha(1)),
                "ana"));
        assertThrows(ConflictException.class, () -> manual.saveConf("sites/extra.caddy", "x {\n}\n", "0".repeat(40),
                "ana"));
        assertEquals(head, store.head());
    }
}
