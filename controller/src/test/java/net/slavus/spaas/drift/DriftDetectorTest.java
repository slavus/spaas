package net.slavus.spaas.drift;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.deploy.ServiceDeployer;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class DriftDetectorTest extends DriftTestBase {

    @Test
    void noDriftWhenHashesMatch() {
        assertEquals(List.of(), detect());

        assertEquals(1, node.commands().size(), node.commands().toString());
        assertTrue(node.commands().get(0).startsWith("sha256sum /services/n8n/compose.yml"), node.commands().get(0));
    }

    @Test
    void driftShowsUnifiedDiffAndEnvKeysOnly() {
        driftNode();

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        Drift d = drifts.get(0);
        assertEquals("n8n", d.service());
        assertEquals("edge", d.node());
        assertTrue(d.diff().lines().anyMatch(l -> l.startsWith("+") && l.contains("memory: 6144M")), d.diff());
        assertTrue(d.diff().lines().anyMatch(l -> l.startsWith("-") && l.contains("memory: 512M")), d.diff());
        assertTrue(d.diff().lines().anyMatch(l -> l.equals("~ PHP_SECRET (tajna)")), d.diff());
        assertEquals(List.of("compose.yml", ".env"), d.files());
        assertFalse(d.diff().contains("nova-tajna-123"), d.diff());
        assertFalse(d.diff().contains("stara-tajna"), d.diff());
        assertFalse(d.diff().contains("N8N_HOST"), d.diff());
    }

    @Test
    void nodeEnvWithExportAndApostropheDoesNotHideComposeDiff() {
        String changed = COMPOSE.replace("memory: 512M", "memory: 6144M");
        byte[] env = "export A=1\nPHP_SECRET=\"it's\"\n".getBytes(StandardCharsets.UTF_8);
        node = nodeWith(utf8(changed), appBytes, env);

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        String diff = drifts.get(0).diff();
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("+") && l.contains("memory: 6144M")), diff);
        assertTrue(diff.contains("=== .env ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("! ") && l.contains("PHP_SECRET")), diff);
        assertFalse(diff.contains("it's"), diff);
    }

    /** Isti ključevi i vrijednosti u drugom redoslijedu, s navodnicima i CRLF: samo oblik zapisa, nije drift. */
    @Test
    void envFormatOnlyIsNotDrift() {
        byte[] env = "PHP_SECRET=\"stara-tajna\"\r\nN8N_HOST='n8n.test.local'\r\n".getBytes(StandardCharsets.UTF_8);
        node = nodeWith(composeBytes, appBytes, env);

        assertEquals(List.of(), detect());
    }

    /**
     * Ista vrijednost, a navodnici mijenjaju tumačenje za docker compose ($ se interpolira bez navodnika i u
     * dvostrukima, \ se obrađuje samo u dvostrukima): drift bez vrijednosti. Bez $ i \ navodnici su samo oblik.
     */
    @Test
    void quotingThatChangesMeaningIsDrift() throws Exception {
        EnvFile git = new EnvFile(List.of()).with("A", "${X}").with("B", "c:\\d").with("C", "obicno");
        remoteCommit(Map.of("services/n8n/.env.age", crypto.encrypt(git.serialize(), List.of(age.recipient()))));
        store.fetchAndFastForward();

        node = nodeWith(composeBytes, appBytes, utf8("A='${X}'\nB='c:\\d'\nC=\"obicno\"\n"));
        assertEquals(List.of(), detect(), "isti navodnici kao u gitu ili vrijednost bez $ i \\");

        node = nodeWith(composeBytes, appBytes, utf8("A=\"${X}\"\nB=\"c:\\d\"\nC=obicno\n"));
        Drift d = detect().getFirst();
        assertEquals("=== .env ===\n~ A" + DriftDetector.QUOTING_CHANGES_MEANING + "\n~ B"
                + DriftDetector.QUOTING_CHANGES_MEANING + "\n", d.diff());
        assertFalse(d.diff().contains("${X}"), d.diff());

        node = nodeWith(composeBytes, appBytes, utf8("A=${X}\nB=c:\\d\nC=obicno\n"));
        assertEquals("=== .env ===\n~ A" + DriftDetector.QUOTING_CHANGES_MEANING + "\n", detect().getFirst().diff(),
                "bez navodnika se $ interpolira, a \\ ne obrađuje");
    }

    /** Diff .env-a nosi samo oznake i ključeve; tajni ključevi (iz imena ili oznake u .env.age) imaju „(tajna)“. */
    @Test
    void envDiffMarksSecretsNeverValues() throws Exception {
        EnvFile git = new EnvFile(List.of(new net.slavus.spaas.secrets.EnvEntry("N8N_HOST", "n8n.test.local", false),
                new net.slavus.spaas.secrets.EnvEntry("PHP_SECRET", "stara-tajna", true),
                new net.slavus.spaas.secrets.EnvEntry("MODE", "tajni-mod", true),
                new net.slavus.spaas.secrets.EnvEntry("GONE", "staro", false)));
        remoteCommit(Map.of("services/n8n/.env.age", crypto.encrypt(git.serialize(), List.of(age.recipient()))));
        store.fetchAndFastForward();
        byte[] env = ("N8N_HOST=drugi.test.local\nPHP_SECRET=nova-tajna\nMODE=novi-mod\nAPI_TOKEN=tok-123\n"
                + "PLAIN=vidljivo\n").getBytes(StandardCharsets.UTF_8);
        node = nodeWith(composeBytes, appBytes, env);

        Drift d = detect().getFirst();

        assertEquals(List.of(".env"), d.files());
        assertEquals("""
                === .env ===
                + API_TOKEN (tajna)
                - GONE
                ~ MODE (tajna)
                ~ N8N_HOST
                ~ PHP_SECRET (tajna)
                + PLAIN
                """, d.diff());
        for (String value : List.of("drugi.test.local", "nova-tajna", "novi-mod", "tok-123", "vidljivo", "staro",
                "tajni-mod", "stara-tajna")) {
            assertFalse(d.diff().contains(value), value + " u " + d.diff());
        }
    }

    /** Razlika samo u CRLF ili zadnjem prijelomu retka ima tijelo (unified diff bi bio prazan). */
    @Test
    void crlfOnlyDiffHasBody() {
        node = nodeWith(utf8(COMPOSE.replace("\n", "\r\n")), appBytes, repoEnv.serialize());

        Drift d = detect().getFirst();

        assertEquals(List.of("compose.yml"), d.files());
        assertEquals("=== compose.yml ===\n~ (samo prijelomi redaka)\n", d.diff());

        node = nodeWith(utf8(COMPOSE.stripTrailing()), appBytes, repoEnv.serialize());
        assertEquals("=== compose.yml ===\n~ (samo prijelomi redaka)\n", detect().getFirst().diff());
    }

    @Test
    void missingFileOnNodeIsDrift() {
        node = nodeWith(composeBytes, null, repoEnv.serialize());

        List<Drift> drifts = detect();

        assertEquals(1, drifts.size());
        assertTrue(drifts.get(0).diff().contains("datoteka nedostaje na nodeu"), drifts.get(0).diff());
    }

    @Test
    void acceptCreatesCommit() {
        driftNode();
        DriftService svc = service();
        assertEquals(1, svc.check().size());
        assertEquals(1, svc.list().size());

        svc.accept("n8n", "ana");

        JGitStore remote = remote();
        assertEquals("n8n: prihvaćena ručna izmjena s edge", remote.log(1, null).get(0).message());
        assertEquals("ana", remote.log(1, null).get(0).author());
        assertArrayEquals(utf8(COMPOSE.replace("memory: 512M", "memory: 6144M")),
                remote.read("services/n8n/compose.yml").orElseThrow());
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/n8n/.env.age").orElseThrow(),
                age.identity()));
        assertEquals("nova-tajna-123", env.entries().stream()
                .filter(e -> e.key().equals("PHP_SECRET")).findFirst().orElseThrow().value());
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift prihvaćen|n8n"), audits);
        assertEquals(List.of(), detect());
    }

    /**
     * „Samo commitaj“: razlika noda je commit koji još nije primijenjen. Prihvaćanje stanja noda bi ga tiho poništilo,
     * pa traži izričitu potvrdu; „Pregazi“ (primijeni) briše oznaku.
     */
    @Test
    void acceptOfCommitOnlyServiceNeedsExplicitRevertAndOverwriteClearsMarker() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();
        String head = store.head();

        var e = assertThrows(net.slavus.spaas.change.ValidationException.class, () -> svc.accept("n8n", "ana"));
        assertEquals("COMMIT_NOT_APPLIED", e.violations().get(0).code());
        assertEquals(head, store.head());

        svc.overwrite("n8n", "ana");
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    @Test
    void acceptWithExplicitRevertClearsCommitOnlyMarker() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        svc.accept("n8n", "ana", true);

        assertTrue(applyState.commitOnly("n8n").isEmpty());
        assertEquals("n8n: prihvaćena ručna izmjena s edge", remote().log(1, null).get(0).message());
    }

    @Test
    void overwriteRedeploys() {
        driftNode();
        DriftService svc = service();
        svc.check();
        String head = store.head();

        svc.overwrite("n8n", "ana");

        assertEquals(head, store.head());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("up -d")), node.commands().toString());
        assertArrayEquals(composeBytes, node.read(DIR + "compose.yml").orElseThrow());
        assertArrayEquals(repoEnv.serialize(), node.read(DIR + ".env").orElseThrow());
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift pregažen|n8n"), audits);
    }

    /** „Pregazi“ dok servis vraća backup (ili ga briše): compose up bi se preklopio s poslom koji drži servis. */
    @Test
    void overwriteRefusedWhileServiceIsBusy() {
        driftNode();
        net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
        DriftService svc = new DriftService(store, n -> node, new Audit() { @Override public void record(String u, String a, String o) {} }, ds, crypto, age::identity,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)), busy,
                new net.slavus.spaas.node.NodeOps());
        svc.check();
        busy.claim("n8n", "vraćanje backupa");

        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> svc.overwrite("n8n", "ana"));

        assertTrue(node.commands().stream().noneMatch(c -> c.contains("up -d")), node.commands().toString());
        assertEquals(1, svc.list().size());
    }

    /** Pregazivanje drži node servisa (NodeOps) za vrijeme compose upa; zauzet node odbija s NODE_BUSY. */
    @Test
    void overwriteHoldsServiceNodeAndRefusesBusyNode() {
        driftNode();
        net.slavus.spaas.node.NodeOps ops = new net.slavus.spaas.node.NodeOps();
        ops.requestWait = Duration.ofMillis(20);
        List<String> heldDuringUp = new ArrayList<>();
        node.when(c -> c.contains("up -d"), () -> {
            heldDuringUp.add(ops.busy("edge").orElse("-"));
            return new ExecResult(0, "", "");
        });
        DriftService svc = new DriftService(store, n -> node, new Audit() { @Override public void record(String u, String a, String o) {} }, ds, crypto, age::identity,
                new ServiceDeployer(d -> {}, Duration.ofMillis(1), Duration.ofMillis(5)),
                new net.slavus.spaas.change.ServiceBusy(), ops);
        svc.check();

        ops.claim("edge", "restart noda");
        assertThrows(net.slavus.spaas.node.NodeBusyException.class, () -> svc.overwrite("n8n", "ana"));
        assertTrue(heldDuringUp.isEmpty(), heldDuringUp.toString());
        ops.release("edge");

        assertNull(svc.overwrite("n8n", "ana"));
        assertEquals(List.of("pregazivanje drifta servisa n8n"), heldDuringUp);
        assertTrue(ops.busy("edge").isEmpty());
    }

    /**
     * „Primijeni“ samo commitanog servisa primjenjuje i Caddyfile iz gita odmah (ne čeka watcher, kojeg bez
     * spaas.repo-url nema), a Caddy ne ostaje na čekanju.
     */
    @Test
    void overwriteOfCommitOnlyServiceAppliesCaddyfileImmediately() {
        driftNode();
        node.spaasCaddy("/services/caddy");
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        assertNull(svc.overwrite("n8n", "ana"));

        assertTrue(node.writes().stream().anyMatch(w -> w.path().equals("/services/caddy/conf/Caddyfile.new")),
                node.writes().toString());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("caddy reload")), node.commands().toString());
        assertFalse(applyState.caddyPending());
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    /** Caddy koji se ne može primijeniti: servis je primijenjen, greška se vraća, a Caddy ostaje watcheru. */
    @Test
    void overwriteOfCommitOnlyServiceReportsCaddyFailureAndLeavesItPending() {
        driftNode();
        net.slavus.spaas.change.ApplyState applyState = new net.slavus.spaas.change.ApplyState(ds);
        applyState.markCommitOnly("n8n", store.head());
        DriftService svc = service();
        svc.check();

        String err = svc.overwrite("n8n", "ana");

        assertNotNull(err);
        assertTrue(applyState.caddyPending());
        assertTrue(node.commands().stream().anyMatch(c -> c.contains("up -d")), node.commands().toString());
        assertTrue(applyState.commitOnly("n8n").isEmpty());
    }

    @Test
    void unreachableNodeKeepsOldRowsAndRecordsError() {
        driftNode();
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        DriftService broken = service(n -> {
            throw new IllegalStateException("veza odbijena");
        });
        List<Drift> after = broken.check();

        assertEquals(1, after.size());
        assertEquals(1, broken.list().size());
        assertTrue(broken.lastError().contains("veza odbijena"), broken.lastError());
        assertTrue(broken.lastError().contains("n8n"), broken.lastError());

        assertEquals(1, svc.check().size());
        assertNull(svc.lastError());
    }

    static final String SRC = "/opt/demo/";
    static final String DEMO_BASE = """
            services:
              app:
                image: demo:1
                restart: always
                ports: ["8080:80"]
            """;
    static final String DEMO_PROD = """
            services:
              app:
                environment: [MODE=prod]
            """;
    static final byte[] DEMO_ENV_GIT = "A=1\nSECRET_KEY=stara-vrijednost\n".getBytes(StandardCharsets.UTF_8);
    static final byte[] DEMO_ENV_NODE = "# komentar\nexport A=1\nSECRET_KEY=\"stara-vrijednost\"\n"
            .getBytes(StandardCharsets.UTF_8);

    /** Preuzeti servis demo (pravila ne vrijede, restart: always je dopušten) s dvije compose datoteke i .env. */
    private void commitAdoptedDemo(boolean withEnv) throws Exception {
        Map<String, byte[]> files = new java.util.HashMap<>(Map.of(
                "services/demo/app.yml", RepoYaml.write(new ServiceSpec("demo", "edge", null, null, null, null,
                        null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/demo",
                                "demo", List.of("docker-compose.yml", "prod/override.yml"), List.of()))),
                "services/demo/source/docker-compose.yml", utf8(DEMO_BASE),
                "services/demo/source/prod/override.yml", utf8(DEMO_PROD)));
        if (withEnv) {
            files.put("services/demo/source/.env.age", crypto.encrypt(DEMO_ENV_GIT, List.of(age.recipient())));
        }
        remoteCommit(files);
        store.fetchAndFastForward();
    }

    /**
     * Node s neizmijenjenim datotekama servisa n8n i izvornim datotekama demo (null = nema datoteke);
     * sha256sum radi za bilo koje putanje kao pravi alat.
     */
    private void adoptedNode(String base, String prod, byte[] env) {
        RecordingExecutor ex = new RecordingExecutor();
        ex.write(DIR + "compose.yml", composeBytes, "644");
        ex.write(DIR + "app.yml", appBytes, "644");
        ex.write(DIR + ".env", repoEnv.serialize(), "600");
        if (base != null) ex.write(SRC + "docker-compose.yml", utf8(base), "644");
        if (prod != null) ex.write(SRC + "prod/override.yml", utf8(prod), "644");
        if (env != null) ex.write(SRC + ".env", env, "600");
        ex.events().clear();
        String[] last = new String[1];
        ex.when(c -> {
            last[0] = c;
            return c.startsWith("sha256sum ");
        }, () -> {
            StringBuilder out = new StringBuilder();
            for (String p : last[0].substring("sha256sum ".length()).split(" ")) {
                var b = ex.read(p);
                try {
                    if (b.isPresent()) out.append(sha(b.get())).append("  ").append(p).append('\n');
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return new ExecResult(0, out.toString(), "");
        });
        node = ex;
    }

    private List<Drift> demoDrifts() {
        return detect().stream().filter(d -> d.service().equals("demo")).toList();
    }

    @Test
    void adoptedServiceComparesSourceFiles() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(DEMO_BASE, DEMO_PROD, DEMO_ENV_NODE);

        assertEquals(List.of(), detect(), "isti sadržaj, .env samo drugačijeg oblika: nema drifta");
        assertTrue(node.commands().stream().anyMatch(c -> c.startsWith("sha256sum ")
                && c.contains("/opt/demo/docker-compose.yml") && c.contains("/opt/demo/prod/override.yml")),
                node.commands().toString());

        adoptedNode(DEMO_BASE, DEMO_PROD.replace("MODE=prod", "MODE=dev"),
                "A=1\nSECRET_KEY=nova-vrijednost\nNEW=1\n".getBytes(StandardCharsets.UTF_8));
        List<Drift> drifts = demoDrifts();

        assertEquals(1, drifts.size(), detect().toString());
        String diff = drifts.get(0).diff();
        assertEquals("edge", drifts.get(0).node());
        assertTrue(diff.contains("=== prod/override.yml ==="), diff);
        assertFalse(diff.contains("=== docker-compose.yml ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("+") && l.contains("MODE=dev")), diff);
        assertTrue(diff.lines().anyMatch(l -> l.startsWith("-") && l.contains("MODE=prod")), diff);
        assertTrue(diff.contains("=== .env ==="), diff);
        assertTrue(diff.lines().anyMatch(l -> l.equals("~ SECRET_KEY (tajna)")), diff);
        assertTrue(diff.lines().anyMatch(l -> l.equals("+ NEW")), diff);
        assertFalse(diff.contains("vrijednost"), diff);
        assertFalse(diff.lines().anyMatch(l -> l.equals("~ A") || l.equals("+ A") || l.equals("- A")), diff);
    }

    @Test
    void adoptedServiceWithoutEnvOnBothSidesHasNoDrift() throws Exception {
        commitAdoptedDemo(false);
        adoptedNode(DEMO_BASE, DEMO_PROD, null);

        assertEquals(List.of(), demoDrifts());
    }

    @Test
    void adoptedMissingSourceFileIsDrift() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(null, DEMO_PROD, null);

        String diff = demoDrifts().get(0).diff();

        assertTrue(diff.contains("=== docker-compose.yml ==="), diff);
        assertTrue(diff.contains("=== .env ===\n" + DriftDetector.MISSING), diff);
    }

    @Test
    void adoptedOverwriteRestoresSourceFilesAndRunsOriginalUp() throws Exception {
        commitAdoptedDemo(true);
        adoptedNode(DEMO_BASE, DEMO_PROD.replace("MODE=prod", "MODE=dev"), "A=2\n".getBytes(StandardCharsets.UTF_8));
        DriftService svc = service();
        svc.check();
        node.events().clear();
        String head = store.head();

        svc.overwrite("demo", "ana");

        assertEquals(head, store.head());
        assertArrayEquals(utf8(DEMO_PROD), node.read(SRC + "prod/override.yml").orElseThrow());
        assertArrayEquals(utf8(DEMO_BASE), node.read(SRC + "docker-compose.yml").orElseThrow());
        var envWrite = node.writes().stream().filter(w -> w.path().equals(SRC + ".env")).findFirst().orElseThrow();
        assertEquals("0600", envWrite.mode());
        assertEquals(EnvFile.parse(DEMO_ENV_GIT), EnvFile.parse(envWrite.content()));
        assertTrue(node.writes().stream().filter(w -> w.path().endsWith(".yml")).allMatch(w -> w.mode().equals("0644")));
        assertTrue(node.writes().stream().noneMatch(w -> w.path().startsWith("/services/demo")), node.writes()::toString);
        assertEquals(List.of("docker compose --project-directory /opt/demo -p demo -f /opt/demo/docker-compose.yml"
                + " -f /opt/demo/prod/override.yml up -d"), node.commands());
        assertTrue(svc.list().stream().noneMatch(d -> d.service().equals("demo")));
        assertEquals(List.of("ana|drift pregažen|demo"), audits);
    }

    @Test
    void adoptedAcceptCommitsNodeFilesWithoutRuleValidation() throws Exception {
        commitAdoptedDemo(true);
        String changed = DEMO_BASE.replace("demo:1", "demo:2");
        adoptedNode(changed, DEMO_PROD, "export A=3\nSECRET_KEY=\"nova\"\n".getBytes(StandardCharsets.UTF_8));
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        svc.accept("demo", "ana");

        JGitStore remote = remote();
        assertEquals("demo: prihvaćena ručna izmjena s edge", remote.log(1, null).get(0).message());
        assertArrayEquals(utf8(changed), remote.read("services/demo/source/docker-compose.yml").orElseThrow());
        assertArrayEquals(utf8(DEMO_PROD), remote.read("services/demo/source/prod/override.yml").orElseThrow());
        assertTrue(remote.read("services/demo/compose.yml").isEmpty());
        EnvFile env = EnvFile.parse(crypto.decrypt(remote.read("services/demo/source/.env.age").orElseThrow(),
                age.identity()));
        assertEquals(new EnvFile(List.of()).with("A", "3").with("SECRET_KEY", "nova"), env);
        assertEquals(List.of(), svc.list());
        assertEquals(List.of("ana|drift prihvaćen|demo"), audits);
        assertEquals(List.of(), demoDrifts());
    }

    static final String DEMO_SECRET = DEMO_BASE.replace("restart: always",
            "restart: always\n    environment: [DB_PASSWORD=hunter22]");

    /** Kao {@link #commitAdoptedDemo}, ali docker-compose.yml ima doslovnu tajnu i u gitu je šifriran. */
    private void commitEncryptedDemo() throws Exception {
        remoteCommit(Map.of(
                "services/demo/app.yml", RepoYaml.write(new ServiceSpec("demo", "edge", null, null, null, null,
                        null, null, new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, "/opt/demo",
                                "demo", List.of("docker-compose.yml", "prod/override.yml"), List.of()))),
                "services/demo/source/docker-compose.yml.age",
                crypto.encrypt(utf8(DEMO_SECRET), List.of(age.recipient())),
                "services/demo/source/prod/override.yml", utf8(DEMO_PROD)));
        store.fetchAndFastForward();
    }

    @Test
    void encryptedSourceIsComparedDecryptedAndDiffHidesContent() throws Exception {
        commitEncryptedDemo();
        adoptedNode(DEMO_SECRET, DEMO_PROD, null);

        assertEquals(List.of(), demoDrifts(), "isti dešifrirani sadržaj: nema drifta");

        adoptedNode(DEMO_SECRET.replace("demo:1", "demo:2"), DEMO_PROD, null);
        String diff = demoDrifts().get(0).diff();

        assertTrue(diff.contains("=== docker-compose.yml ==="), diff);
        assertFalse(diff.contains("hunter22") || diff.contains("demo:2"), "sadržaj s tajnama se ne prikazuje: " + diff);
    }

    @Test
    void encryptedSourceOverwriteWritesDecryptedFile() throws Exception {
        commitEncryptedDemo();
        adoptedNode(DEMO_BASE, DEMO_PROD, null);

        service().overwrite("demo", "ana");

        assertArrayEquals(utf8(DEMO_SECRET), node.read(SRC + "docker-compose.yml").orElseThrow());
    }

    @Test
    void acceptEncryptsSourceWithSecretAndDropsPlainCopy() throws Exception {
        commitAdoptedDemo(false);
        adoptedNode(DEMO_SECRET, DEMO_PROD, null);
        DriftService svc = service();
        assertEquals(1, svc.check().size());

        svc.accept("demo", "ana");

        JGitStore remote = remote();
        assertTrue(remote.read("services/demo/source/docker-compose.yml").isEmpty());
        assertArrayEquals(utf8(DEMO_SECRET), crypto.decrypt(
                remote.read("services/demo/source/docker-compose.yml.age").orElseThrow(), age.identity()));
        assertArrayEquals(utf8(DEMO_PROD), remote.read("services/demo/source/prod/override.yml").orElseThrow());
        assertEquals(List.of(), demoDrifts());

        // tajna uklonjena na nodeu: datoteka se vraća kao tekst, šifrirana kopija nestaje
        adoptedNode(DEMO_BASE, DEMO_PROD, null);
        svc.check();
        svc.accept("demo", "ana");
        remote = remote();
        assertArrayEquals(utf8(DEMO_BASE), remote.read("services/demo/source/docker-compose.yml").orElseThrow());
        assertTrue(remote.read("services/demo/source/docker-compose.yml.age").isEmpty());
    }

    @Test
    void acceptRejectsNodeFilesThatViolateRulesAndCommitsNothing() {
        String bad = COMPOSE.replace("restart: unless-stopped", "restart: always");
        node = nodeWith(utf8(bad), appBytes, repoEnv.serialize());
        DriftService svc = service();
        assertEquals(1, svc.check().size());
        String head = store.head();

        var e = assertThrows(net.slavus.spaas.change.ValidationException.class, () -> svc.accept("n8n", "ana"));

        assertTrue(e.violations().stream().anyMatch(v -> v.code().equals("RESTART_POLICY")), e.violations()::toString);
        assertEquals(head, store.head());
        assertEquals(head, remote().head());
        assertEquals(1, svc.list().size());
        assertEquals(List.of(), audits);
    }
}
