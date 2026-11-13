package net.slavus.spaas.drift;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileBlocks;
import net.slavus.spaas.caddy.ConfSecrets;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeCaddyState;
import net.slavus.spaas.caddy.ManualCaddyService;
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ChangeService;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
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
import net.slavus.spaas.testsupport.TestDb;
import net.slavus.spaas.wg.WireguardService;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Drift Caddyfilea na edgeu: osnovica primijenjenih bajtova, prihvaćanje ručnog dijela i conf datoteka, pregazivanje. */
class CaddyDriftTest {

    static final String ROOT = "/services/caddy";
    static final String CADDYFILE = ROOT + "/conf/Caddyfile";
    static final String EXTRA = ROOT + "/conf/sites/extra.caddy";
    static final String MANUAL = """
            # stari proxy
            stari.example.org {
            	reverse_proxy 192.168.1.5:80
            }

            import sites/*.caddy
            """;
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
    /** spaas Caddy s L4 modulom (za promjenu L4 portova). */
    static final String L4_COMPOSE = """
            name: caddy
            services:
              caddy:
                image: spaas/caddy:0.5.0
                ports:
                  - "80:80"
                  - "443:443"
            """;
    static final String MQTT = """
            name: mqtt
            upstream: 192.168.1.20:7000
            via: direct
            allowPrivate: true
            kind: tcp
            listen: 7000
            """;

    @TempDir Path tmp;
    String remoteUrl;
    JGitStore store;
    RecordingExecutor edge;
    DataSource ds;
    ApplyState applyState;
    AgeKeys.KeyPair age;
    final AtomicInteger clones = new AtomicInteger();
    final JaggedAgeCrypto crypto = new JaggedAgeCrypto();
    final List<String> audits = new ArrayList<>();
    final NodeOps ops = new NodeOps();
    DriftService drift;

    @BeforeEach
    void setUp() throws Exception {
        ExternalRouteService.forgetEdgeFacts();
        EdgeCaddyState.reset();
        net.slavus.spaas.caddy.MovePins.clear();
        ds = TestDb.create(tmp.resolve("t.db"));
        applyState = new ApplyState(ds);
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
                "caddy/conf/sites/extra.caddy", "extra.example.org {\n\trespond \"extra\"\n}\n",
                "caddy/Caddyfile", "# spaas: generirano\n" + CaddyfileRenderer.MARKER + "\n" + MANUAL));
        store = new JGitStore(tmp.resolve("work"), remoteUrl, null);
        store.fetchAndFastForward();
        edge = new RecordingExecutor().spaasCaddy(ROOT);
        edge.when(c -> c.startsWith("LC_ALL=C find "), this::sums)
                .when(c -> c.startsWith("mv "), this::move)
                .when(c -> c.startsWith("rm -f " + ROOT + "/conf/"), this::removeFile)
                .when(c -> c.contains("docker network inspect"),
                        () -> new ExecResult(0, "172.17.0.0/16 \n172.18.0.0/16 \n", ""))
                .when(c -> c.equals("ip -4 route show"), () -> new ExecResult(0,
                        "default via 203.0.113.254 dev eth0\n203.0.113.0/24 dev eth0 proto kernel scope link\n", ""))
                .when(c -> c.equals("ip -4 -o addr show"), () -> new ExecResult(0,
                        "2: eth0    inet 203.0.113.1/24 brd 203.0.113.255 scope global eth0\n", ""));
        drift = driftService();
    }

    final Audit audit = new Audit() {
        @Override
        public void record(String user, String action, String object) {
            audits.add(user + "|" + action + "|" + object);
        }
    };

    private DriftService driftService() {
        ServiceDeployer deployer = new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5));
        ServiceBusy busy = new ServiceBusy();
        ChangeService changes = new ChangeService(store, n -> edge, audit, crypto, age::identity, deployer,
                new CaddyApplier(), applyState, null, busy, ops);
        WireguardService wg = new WireguardService(store, n -> edge, audit);
        ExternalRouteService routes = new ExternalRouteService(store, n -> edge, audit, applyState, new CaddyApplier(),
                ops, wg);
        manual = new ManualCaddyService(store, n -> edge, audit, applyState, new CaddyApplier(ops),
                ops, changes, routes, () -> "ssh-ed25519 AAAA test");
        DriftService d = new DriftService(store, n -> edge, audit, ds, crypto, age::identity, deployer, busy, ops,
                new CaddyApplier(ops));
        d.useCaddyDrift(new CaddyDrift(store, n -> edge, audit, applyState, ops, new CaddyApplier(ops), manual));
        return d;
    }

    ManualCaddyService manual;

    /** Kuka u čitanje edgea (npr. primjena Caddyja za vrijeme provjere). */
    Runnable duringList = () -> {};

    /**
     * {@code find <root>/conf -type f … -exec sha256sum} nad datotekama lažnog edgea: sve ispod conf/ osim privremenih
     * provjera i Caddyfile.new.
     */
    private ExecResult sums() {
        assertEquals(CaddyDrift.listCommand(ROOT + "/conf"), last());
        duringList.run();
        StringBuilder out = new StringBuilder();
        edge.paths().stream().filter(p -> p.startsWith(ROOT + "/conf/") && !p.contains("/.spaas-validate-")
                && !p.endsWith("/Caddyfile.new")).sorted().forEach(p -> out.append(DriftDetector.sha256(
                        edge.read(p).orElseThrow())).append("  ").append(p).append('\n'));
        return new ExecResult(0, out.toString(), "");
    }

    /** {@code rm -f <conf datoteka>}: lažni edge briše datoteku. */
    private ExecResult removeFile() {
        edge.remove(last().substring("rm -f ".length()).replace("'", ""));
        return new ExecResult(0, "", "");
    }

    /** {@code mv <a> <b>}: lažni edge premješta datoteku (Caddyfile.new → Caddyfile). */
    private ExecResult move() {
        String[] p = last().split(" ");
        edge.seed(p[2].replace("'", ""), edge.read(p[1].replace("'", "")).orElseThrow());
        return new ExecResult(0, "", "");
    }

    private String last() {
        List<String> c = edge.commands();
        return c.get(c.size() - 1);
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

    /** Caddyfile iz gita na edge, kao watcher ili spremanje (zapisuje sažetak primijenjenog). */
    private void applyFromGit() {
        EdgeCaddyChange change = new EdgeCaddyChange(store, n -> edge, audit, applyState,
                new CaddyApplier(ops), () -> "");
        String err = RepoLock.run(() -> {
            ClusterState s = ClusterState.load(store);
            var r = change.render(s, store.read(RepoPaths.caddyfile()).orElse(null), new HashMap<>());
            return change.applyCaddy(s, r, s.caddyConfFiles(), new String[1]);
        });
        assertNull(err);
    }

    private Optional<Drift> detect() {
        return CaddyDrift.detect(ClusterState.load(store), store.read(RepoPaths.caddyfile()).orElse(null), edge,
                applyState);
    }

    private String edgeText(String path) {
        return edge.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    private String repo(String path) {
        return store.read(path).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    private Optional<Drift> caddyRow() {
        return drift.find(Drift.CADDY, "edge");
    }

    private static List<String> codes(ValidationException e) {
        return e.violations().stream().map(Violation::code).toList();
    }

    @Test
    void manualPartEditIsAcceptable() {
        applyFromGit();
        assertEquals(Optional.empty(), detect(), "upravo primijenjeno: nema drifta");
        // ručna izmjena ispod oznake na edgeu, CRLF i bez zadnjeg prijeloma (bajt po bajt u git)
        String edited = edgeText(CADDYFILE) + "novi.example.org {\r\n\trespond \"rucno\"\r\n}";
        edge.seed(CADDYFILE, edited.getBytes(StandardCharsets.UTF_8));

        Drift d = detect().orElseThrow();
        assertEquals(Drift.CADDY, d.kind());
        assertEquals("edge", d.subject());
        assertEquals(List.of("Caddyfile"), d.files());
        assertNull(d.acceptBlocked(), d.diff());
        assertTrue(d.diff().contains("+novi.example.org {"), d.diff());
        assertFalse(d.diff().contains(CaddyDrift.UNKNOWN_BASELINE), d.diff());

        drift.check();
        assertTrue(caddyRow().isPresent());
        String head = store.head();
        drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana");

        assertNotEquals(head, store.head());
        CommitInfo c = store.log(1, null).get(0);
        assertEquals(CommitSource.DRIFT, c.source());
        assertEquals(List.of(RepoPaths.caddyfile()), c.paths());
        assertEquals(CaddyfileBlocks.manualPart(edited.getBytes(StandardCharsets.UTF_8)),
                CaddyfileBlocks.manualPart(store.read(RepoPaths.caddyfile()).orElseThrow()));
        assertArrayEquals(edited.getBytes(StandardCharsets.UTF_8), store.read(RepoPaths.caddyfile()).orElseThrow(),
                "generirani dio isti, ručni s edgea");
        // ista provjera kao spremanje ručnog dijela: caddy validate na edgeu prije commita
        assertTrue(edge.commands().stream().anyMatch(x -> x.contains("caddy validate") && x.contains(".spaas-validate")),
                edge.commands().toString());
        assertTrue(caddyRow().isEmpty());
        assertEquals(Optional.empty(), detect(), "nakon prihvaćanja edge je isti kao git");
        drift.check();
        assertTrue(caddyRow().isEmpty());
    }

    @Test
    void generatedPartEditBlocksAccept() {
        applyFromGit();
        // redak iznad oznake: generirani dio (ručni ostaje isti)
        String edited = edgeText(CADDYFILE).replace("\n" + CaddyfileRenderer.MARKER + "\n",
                "\nrucno.example.org {\n\trespond x\n}\n" + CaddyfileRenderer.MARKER + "\n");
        assertNotEquals(edgeText(CADDYFILE), edited);
        edge.seed(CADDYFILE, edited.getBytes(StandardCharsets.UTF_8));

        Drift d = detect().orElseThrow();
        assertEquals(CaddyDrift.GENERATED, d.acceptBlocked());
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));
        assertEquals(List.of(CaddyDrift.GENERATED_CODE), codes(e));
        assertTrue(e.getMessage().contains("premjesti izmjenu u ručni dio ili pregazi"), e.getMessage());
        assertEquals(head, store.head());
        // ni samo conf datoteka (bez reda, kroz API): primjena iz gita bi poslije tiho pregazila generirani dio
        edge.seed(EXTRA, "extra.example.org {\n\trespond \"novo\"\n}\n".getBytes(StandardCharsets.UTF_8));
        ValidationException confOnly = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of("conf/sites/extra.caddy"), false, "ana"));
        assertEquals(List.of(CaddyDrift.GENERATED_CODE), codes(confOnly));
        assertEquals(head, store.head());
        // red s razlogom (nakon provjere): odbija se prije čitanja edgea, s istim razlogom
        drift.check();
        assertEquals(CaddyDrift.GENERATED, caddyRow().orElseThrow().acceptBlocked());
        ValidationException blocked = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));
        assertEquals(List.of(DriftService.NOT_ACCEPTABLE), codes(blocked));
        assertTrue(blocked.getMessage().contains(CaddyDrift.GENERATED), blocked.getMessage());
        assertEquals(head, store.head());
    }

    @Test
    void pendingCaddyIsNotDrift() throws Exception {
        applyFromGit();
        // novi commit stiže u git, a watcher ga tek primjenjuje: edge je na osnovici, to nije drift
        remoteCommit(Map.of("services/alfa/app.yml", """
                name: alfa
                node: edge
                domain: alfa2.test.local
                expose: {container: web, port: 80}
                """));
        store.fetchAndFastForward();
        applyState.setCaddyPending(true);
        assertEquals(Optional.empty(), detect());
        drift.check();
        assertTrue(caddyRow().isEmpty());
        // bez osnovice se dok git čeka ne zaključuje ništa (edge bi odstupao od novog gita)
        applyState.setCaddyAppliedSha(null);
        assertEquals(Optional.empty(), detect());
        // primjena novog gita vraća osnovicu (oznaka čekanja ostaje, kao do sljedećeg kruga watchera)
        applyFromGit();
        assertTrue(applyState.caddyPending());

        // ručna izmjena na edgeu dok git čeka: različito i od osnovice i od gita, pa se prijavljuje
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        assertTrue(detect().isPresent());
        drift.check();
        assertTrue(caddyRow().isPresent());
    }

    @Test
    void acceptWhilePendingNeedsExplicitRevert() {
        applyFromGit();
        String edited = edgeText(CADDYFILE) + "novi.example.org {\n\trespond x\n}\n";
        edge.seed(CADDYFILE, edited.getBytes(StandardCharsets.UTF_8));
        applyState.setCaddyPending(true);
        String head = store.head();

        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));
        assertEquals(List.of(CaddyDrift.NOT_APPLIED_CODE), codes(e));
        assertEquals(head, store.head());

        DriftService.AcceptOutcome o = drift.acceptWithOutcome(Drift.CADDY, "edge", Set.of(), true, false, "ana");
        assertNotEquals(head, store.head());
        assertEquals(store.head(), o.commit());
        assertNull(o.applyError());
        assertEquals(CaddyfileBlocks.manualPart(edited.getBytes(StandardCharsets.UTF_8)),
                CaddyfileBlocks.manualPart(store.read(RepoPaths.caddyfile()).orElseThrow()));
    }

    @Test
    void acceptWhileEdgeBusyIsRefused() {
        applyFromGit();
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        String head = store.head();
        ops.claimWaiting("edge", "restart noda");
        try {
            var e = assertThrows(net.slavus.spaas.node.NodeBusyException.class,
                    () -> drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));
            assertTrue(e.getMessage().contains("restart noda"), e.getMessage());
        } finally {
            ops.release("edge");
        }
        assertEquals(head, store.head());
    }

    @Test
    void applyDuringCheckKeepsOldRow() {
        applyFromGit();
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        drift.check();
        Drift old = caddyRow().orElseThrow();
        // druga izmjena, a za vrijeme čitanja edgea Caddy se primjenjuje (watcher): rezultat se ne upisuje
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "y.example.org {\n\trespond y\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        boolean[] once = {false};
        duringList = () -> {
            if (!once[0]) {
                once[0] = true;
                applyFromGit();
            }
        };
        drift.check();
        assertEquals(old, caddyRow().orElseThrow());
        duringList = () -> {};
        drift.check();
        assertTrue(caddyRow().isEmpty(), "primjena je vratila git");
    }

    @Test
    void extraEdgeConfFileIsDriftAndOverwriteRemovesIt() {
        applyFromGit();
        String extra = ROOT + "/conf/sites/rucno.caddy";
        edge.seed(extra, "rucno.example.org {\n\trespond x\n}\n".getBytes(StandardCharsets.UTF_8));

        Drift d = detect().orElseThrow();
        assertEquals(List.of("conf/sites/rucno.caddy"), d.files());
        assertTrue(d.diff().contains(CaddyDrift.EXTRA), d.diff());
        assertNull(d.acceptBlocked());
        drift.check();

        // Caddy odbija: datoteka se vraća, ništa ne nestaje s edgea
        edge.when(c -> c.contains("validate --config /etc/caddy/Caddyfile.new"),
                () -> new ExecResult(1, "", "Error: bogus"));
        assertThrows(ValidationException.class, () -> drift.overwrite(Drift.CADDY, "edge", "ana"));
        assertTrue(edge.read(extra).isPresent());
        assertTrue(caddyRow().isPresent());
    }

    @Test
    void extraEdgeConfFileRemovedBeforeValidation() {
        applyFromGit();
        String extra = ROOT + "/conf/sites/rucno.caddy";
        edge.seed(extra, "rucno.example.org {\n\trespond x\n}\n".getBytes(StandardCharsets.UTF_8));
        drift.check();
        int before = edge.commands().size();

        assertNull(drift.overwrite(Drift.CADDY, "edge", "ana"));

        List<String> after = edge.commands().subList(before, edge.commands().size());
        int rm = indexOf(after, c -> c.equals("rm -f " + extra));
        int validate = indexOf(after, c -> c.contains("validate --config /etc/caddy/Caddyfile.new"));
        assertTrue(rm >= 0 && rm < validate, after.toString());
        assertTrue(edge.read(extra).isEmpty());
        assertTrue(caddyRow().isEmpty());
        assertEquals(Optional.empty(), detect());
    }

    @Test
    void extraEdgeConfFileAcceptedIntoGit() {
        applyFromGit();
        String text = "rucno.example.org {\n\trespond x\n}\n";
        edge.seed(ROOT + "/conf/sites/rucno.caddy", text.getBytes(StandardCharsets.UTF_8));
        drift.check();

        DriftService.AcceptOutcome o = drift.acceptWithOutcome(Drift.CADDY, "edge", Set.of(), false, false, "ana");

        assertEquals(store.head(), o.commit());
        assertEquals(text, repo("caddy/conf/sites/rucno.caddy"));
        assertEquals(CommitSource.DRIFT, store.log(1, null).get(0).source());
        assertTrue(caddyRow().isEmpty());
        assertEquals(Optional.empty(), detect());
    }

    @Test
    void secretEdgeFilesNeverShownNorAccepted() {
        applyFromGit();
        String pem = "-----BEGIN EC PRIVATE KEY-----\nMHcCAQEEIKEYMATERIAL\n-----END EC PRIVATE KEY-----\n";
        edge.seed(ROOT + "/conf/tls/site.key", pem.getBytes(StandardCharsets.UTF_8));
        edge.seed(ROOT + "/conf/creds.txt", "admin:lozinka-123\n".getBytes(StandardCharsets.UTF_8));
        edge.seed(ROOT + "/conf/sites/key.caddy", pem.getBytes(StandardCharsets.UTF_8));
        String ok = "rucno.example.org {\n\trespond x\n}\n";
        edge.seed(ROOT + "/conf/sites/rucno.caddy", ok.getBytes(StandardCharsets.UTF_8));

        drift.check();

        Drift d = caddyRow().orElseThrow();
        assertFalse(d.diff().contains("KEYMATERIAL") || d.diff().contains("lozinka-123"), d.diff());
        assertEquals(CaddyDrift.SECRET_KEY, d.blocked().get("conf/tls/site.key"));
        assertEquals(CaddyDrift.SECRET_KEY, d.blocked().get("conf/sites/key.caddy"));
        assertEquals(CaddyDrift.NOT_CONFIG, d.blocked().get("conf/creds.txt"));
        assertNull(d.blocked().get("conf/sites/rucno.caddy"));
        assertNull(d.acceptBlocked());
        assertTrue(d.diff().contains("sha256 "), d.diff());

        // izričit odabir datoteke s ključem: 422, ništa nije commitano
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of("conf/tls/site.key"), false, "ana"));
        assertEquals(List.of(ConfSecrets.CODE), codes(e));
        assertFalse(e.getMessage().contains("KEYMATERIAL"), e.getMessage());
        assertEquals(head, store.head());

        // prazan odabir: samo Caddy konfiguracija bez ključa ide u git
        drift.acceptWithOutcome(Drift.CADDY, "edge", Set.of(), false, false, "ana");
        assertEquals(ok, repo("caddy/conf/sites/rucno.caddy"));
        assertNull(repo("caddy/conf/tls/site.key"));
        assertNull(repo("caddy/conf/creds.txt"));
        assertNull(repo("caddy/conf/sites/key.caddy"));
        Drift left = caddyRow().orElseThrow();
        assertEquals(Drift.ALL_ITEMS_BLOCKED, left.acceptBlocked());
    }

    @Test
    void confSaveWithPrivateKeyRefused() {
        applyFromGit();
        ValidationException e = assertThrows(ValidationException.class, () -> manual.saveConf("sites/extra.caddy",
                "-----BEGIN PRIVATE KEY-----\nabc\n-----END PRIVATE KEY-----\n", store.head(), "ana"));
        assertTrue(codes(e).contains(ConfSecrets.CODE), codes(e).toString());
        assertTrue(ConfSecrets.caddyLike("sites/a.caddy") && ConfSecrets.caddyLike("Caddyfile.extra")
                && ConfSecrets.caddyLike("x.conf") && !ConfSecrets.caddyLike("tls/site.key")
                && !ConfSecrets.caddyLike("creds.txt"));
    }

    @Test
    void pinnedMoveRouteIsNotDrift() throws Exception {
        remoteCommit(Map.of("nodes/n2.yml", "name: n2\naddress: 203.0.113.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n"));
        store.fetchAndFastForward();
        ClusterState s = ClusterState.load(store);
        var spec = s.services().get("alfa");
        var moved = new net.slavus.spaas.repo.ServiceSpec(spec.name(), "n2", spec.labels(), spec.domain(),
                spec.expose(), 18000, spec.backup(), spec.admins(), spec.adoption(), spec.l4());
        String upstream = net.slavus.spaas.caddy.Upstreams.text(moved, s.cluster(), s.nodes().get("n2"));
        net.slavus.spaas.caddy.MovePins.pin(new net.slavus.spaas.caddy.MovePins.Pin("alfa", spec.domain(), moved,
                upstream));
        try {
            // čuvani servis: ruta ostaje na izvoru (n2) dok git kaže edge; primjena i provjera iscrtavaju isto
            applyFromGit();
            assertTrue(edgeText(CADDYFILE).contains(upstream), edgeText(CADDYFILE));
            assertEquals(Optional.empty(), detect());
            applyState.setCaddyAppliedSha(null);
            assertEquals(Optional.empty(), detect(), "ni bez osnovice: iscrtavanje uz prikvačenu rutu");
        } finally {
            net.slavus.spaas.caddy.MovePins.clear();
        }
    }

    @Test
    void busyEdgeSkippedByCaddyCheck() {
        applyFromGit();
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        ops.claimWaiting("edge", "test");
        int before = edge.commands().size();
        drift.check();
        assertTrue(caddyRow().isEmpty());
        assertTrue(edge.commands().subList(before, edge.commands().size()).stream()
                .noneMatch(c -> c.startsWith("LC_ALL=C find ")), "edge se ne čita dok je zauzet");
        ops.release("edge");
        drift.check();
        assertTrue(caddyRow().isPresent());
    }

    @Test
    void unknownBaselineComparesWithGitRender() {
        applyFromGit();
        applyState.setCaddyAppliedSha(null);
        assertEquals(Optional.empty(), detect(), "isti kao iscrtavanje iz gita");
        edge.seed(CADDYFILE, (edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n")
                .getBytes(StandardCharsets.UTF_8));
        Drift d = detect().orElseThrow();
        assertTrue(d.diff().startsWith(CaddyDrift.UNKNOWN_BASELINE), d.diff());
        assertEquals(List.of("Caddyfile"), d.files());
    }

    @Test
    void l4StrippedCaddyfileIsNotDrift() throws Exception {
        remoteCommit(Map.of("routes/mqtt.yml", MQTT));
        store.fetchAndFastForward();
        String rendered = new String(EdgeCaddyChange.render(ClusterState.load(store),
                store.read(RepoPaths.caddyfile()).orElse(null), new HashMap<>(), Map.of()).caddyfile(),
                StandardCharsets.UTF_8);
        assertTrue(rendered.contains("layer4 {"), rendered);
        // edge pokreće spaas/caddy bez taga (bez L4 modula): primjena zapisuje Caddyfile bez layer4
        applyFromGit();
        assertFalse(edgeText(CADDYFILE).contains("layer4"), edgeText(CADDYFILE));
        assertEquals(Optional.empty(), detect());
        // ni bez osnovice: iscrtavanje bez layer4 je ono što bi primjena zapisala
        applyState.setCaddyAppliedSha(null);
        assertEquals(Optional.empty(), detect());
    }

    @Test
    void overwriteValidatesBeforeReload() {
        applyFromGit();
        String edited = edgeText(CADDYFILE) + "x.example.org {\n\trespond x\n}\n";
        edge.seed(CADDYFILE, edited.getBytes(StandardCharsets.UTF_8));
        drift.check();
        assertTrue(caddyRow().isPresent());
        // Caddy odbija Caddyfile iz gita (provjera Caddyfile.new prije zamjene)
        edge.when(c -> c.contains("validate --config /etc/caddy/Caddyfile.new"),
                () -> new ExecResult(1, "", "Error: adapting config: unrecognized directive: bogus"));
        int before = edge.commands().size();

        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.overwrite(Drift.CADDY, "edge", "ana"));

        assertEquals(List.of("CADDY_OVERWRITE_FAILED"), codes(e));
        assertTrue(e.getMessage().contains("unrecognized directive: bogus"), e.getMessage());
        assertTrue(e.getMessage().contains("radi dalje s dosadašnjom konfiguracijom"), e.getMessage());
        assertTrue(e.getMessage().contains("ponavlja automatski"), e.getMessage());
        // reload koji ne uspije nakon zamjene: poruka ne tvrdi da je stara konfiguracija netaknuta
        String reload = CaddyDrift.overwriteFailure("edge", "Caddy reload nije uspio: x");
        assertFalse(reload.contains("dosadašnjom"), reload);
        assertTrue(CaddyDrift.overwriteFailure("edge", CaddyApplier.BUSY + ": x").contains("ništa nije promijenjeno"));
        List<String> after = edge.commands().subList(before, edge.commands().size());
        assertTrue(after.stream().noneMatch(c -> c.contains("caddy reload")), after.toString());
        assertTrue(after.stream().noneMatch(c -> c.startsWith("mv ")), after.toString());
        assertEquals(edited, edgeText(CADDYFILE), "stari Caddyfile ostaje");
        assertTrue(caddyRow().isPresent(), "drift ostaje");
    }

    @Test
    void overwriteRestoresGitVersion() {
        applyFromGit();
        String applied = edgeText(CADDYFILE);
        edge.seed(CADDYFILE, (applied + "x.example.org {\n\trespond x\n}\n").getBytes(StandardCharsets.UTF_8));
        drift.check();
        assertTrue(caddyRow().isPresent());
        String head = store.head();

        assertNull(drift.overwrite(Drift.CADDY, "edge", "ana"));

        assertEquals(head, store.head(), "pregazivanje ne commita");
        assertEquals(applied, edgeText(CADDYFILE));
        assertTrue(edge.commands().stream().anyMatch(c -> c.contains("caddy reload")));
        assertTrue(caddyRow().isEmpty());
        assertEquals(Optional.empty(), detect());
        assertTrue(audits.stream().anyMatch(a -> a.startsWith("ana|" + CaddyDrift.AUDIT_OVERWRITE)), audits.toString());
    }

    @Test
    void confFileDriftAcceptedThroughSaveConf() {
        applyFromGit();
        assertNotNull(edgeText(EXTRA));
        String edited = "extra.example.org {\n\trespond \"s edgea\"\n}\n";
        edge.seed(EXTRA, edited.getBytes(StandardCharsets.UTF_8));

        Drift d = detect().orElseThrow();
        assertEquals(List.of("conf/sites/extra.caddy"), d.files());
        assertNull(d.acceptBlocked());
        drift.check();
        int before = edge.commands().size();
        drift.accept(Drift.CADDY, "edge", Set.of("conf/sites/extra.caddy"), false, "ana");

        assertEquals(edited, repo("caddy/conf/sites/extra.caddy"));
        CommitInfo c = store.log(1, null).get(0);
        assertEquals(CommitSource.DRIFT, c.source());
        // Caddyfile u gitu fixturea nije iscrtan, pa ga spremanje (kao saveConf) zapisuje iscrtanog
        assertTrue(c.paths().contains("caddy/conf/sites/extra.caddy"), c.paths().toString());
        assertEquals(MANUAL, CaddyfileBlocks.manualPart(store.read(RepoPaths.caddyfile()).orElseThrow()));
        List<String> after = edge.commands().subList(before, edge.commands().size());
        int validate = indexOf(after, x -> x.contains("caddy validate") && x.contains(".spaas-validate"));
        assertTrue(validate >= 0, after.toString());
        assertTrue(caddyRow().isEmpty());
        assertEquals(Optional.empty(), detect());
    }

    @Test
    void confWithLiteralSecretRefused() {
        applyFromGit();
        edge.seed(EXTRA, "extra.example.org {\n\tapi_token sk_live_abcdefghijklmnopqrstuvwx\n}\n"
                .getBytes(StandardCharsets.UTF_8));
        drift.check();
        // diff se sprema i prikazuje: tajna samo kao oznaka
        String diff = caddyRow().orElseThrow().diff();
        assertFalse(diff.contains("sk_live"), diff);
        assertTrue(diff.contains("+\tapi_token …" + CaddyDrift.SECRET), diff);
        String head = store.head();
        ValidationException e = assertThrows(ValidationException.class,
                () -> drift.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));
        assertEquals(List.of("SECRET_IN_CADDYFILE"), codes(e));
        assertFalse(e.getMessage().contains("sk_live"), e.getMessage());
        assertEquals(head, store.head());
        assertTrue(caddyRow().isPresent());
    }

    @Test
    void adminPortNeverPublished() throws Exception {
        edge.seed(ROOT + "/compose.yml", L4_COMPOSE.getBytes(StandardCharsets.UTF_8));
        applyFromGit();
        // L4 ruta stiže pushom; edge još ima stari Caddyfile (drift bez osnovice za novi skup portova)
        remoteCommit(Map.of("routes/mqtt.yml", MQTT));
        store.fetchAndFastForward();

        assertNull(drift.overwrite(Drift.CADDY, "edge", "ana"));

        String compose = edgeText(ROOT + "/compose.yml");
        assertTrue(compose.contains("7000:7000/tcp"), compose);
        assertFalse(compose.contains("2019"), compose);
        assertTrue(edgeText(CADDYFILE).contains("layer4 {"), edgeText(CADDYFILE));
        assertTrue(edgeText(CADDYFILE).contains("admin localhost:2019") || !edgeText(CADDYFILE).contains("2019"),
                edgeText(CADDYFILE));
        assertEquals(Optional.empty(), detect());
    }

    private static int indexOf(List<String> list, java.util.function.Predicate<String> p) {
        for (int i = 0; i < list.size(); i++) if (p.test(list.get(i))) return i;
        return -1;
    }
}
