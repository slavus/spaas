package net.slavus.spaas.drift;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.change.ServiceBusyException;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.EnvFile;
import org.junit.jupiter.api.Test;

/** Vrste drifta, prihvaćanje po datoteci i provjera bez RepoLocka za vrijeme SSH-a ({@link DriftService}). */
class DriftServiceTest extends DriftTestBase {

    final ServiceBusy busy = new ServiceBusy();
    final NodeOps nodeOps = new NodeOps();

    private DriftService locked(net.slavus.spaas.change.NodeExecutors executors) {
        return new DriftService(store, executors, recordingAudit(), ds, crypto, age::identity, fastDeployer(), busy,
                nodeOps);
    }

    private DriftService locked() {
        return locked(n -> node);
    }

    private EnvFile envOf(JGitStore repo) {
        return EnvFile.parse(crypto.decrypt(repo.read("services/n8n/.env.age").orElseThrow(), age.identity()));
    }

    @Test
    void driftHasKindSubjectAndFiles() {
        driftNode();

        Drift d = locked().check().getFirst();

        assertEquals(Drift.SERVICE, d.kind());
        assertEquals("n8n", d.subject());
        assertEquals("n8n", d.service());
        assertEquals(List.of("compose.yml", ".env"), d.files());
        assertNull(d.acceptBlocked());
        assertEquals(List.of(d), locked().list());
    }

    @Test
    void acceptOnlyEnvKeepsComposeFromGit() {
        driftNode();
        DriftService svc = locked();
        svc.check();

        svc.accept(Drift.SERVICE, "n8n", Set.of(".env"), false, "ana");

        JGitStore remote = remote();
        var last = remote.log(1, null).getFirst();
        assertEquals("n8n: prihvaćena ručna izmjena s edge (.env)", last.message());
        assertEquals(List.of("services/n8n/.env.age"), last.paths());
        assertArrayEquals(composeBytes, remote.read("services/n8n/compose.yml").orElseThrow());
        assertEquals("nova-tajna-123", envOf(remote).entries().stream()
                .filter(e -> e.key().equals("PHP_SECRET")).findFirst().orElseThrow().value());
        // compose i dalje odstupa: red ostaje samo s compose.yml
        Drift left = svc.list().getFirst();
        assertEquals(List.of("compose.yml"), left.files());
        assertFalse(left.diff().contains("=== .env ==="), left.diff());
        assertEquals(List.of("ana|drift prihvaćen|n8n"), audits);
    }

    @Test
    void acceptPartialValidatesCombination() {
        // app.yml s noda traži kontejner web, a compose iz gita ima samo n8n
        byte[] app = RepoYaml.write(new ServiceSpec("n8n", "edge", null, null,
                new ServiceSpec.Expose("web", 80), null, null, null));
        node = nodeWith(utf8(COMPOSE.replace("n8n:\n", "web:\n")), app, repoEnv.serialize());
        DriftService svc = locked();
        svc.check();
        String head = store.head();

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.SERVICE, "n8n", Set.of("app.yml"), false, "ana"));

        assertFalse(e.violations().isEmpty());
        assertEquals(head, store.head());
        assertEquals(head, remote().head());
        // oba zajedno su ispravna kombinacija
        svc.accept(Drift.SERVICE, "n8n", Set.of("app.yml", "compose.yml"), false, "ana");
        assertArrayEquals(app, remote().read("services/n8n/app.yml").orElseThrow());
        assertEquals(List.of(), svc.list());
    }

    @Test
    void acceptOfUnknownFileIsRefused() {
        driftNode();
        DriftService svc = locked();
        svc.check();

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.SERVICE, "n8n", Set.of("../x"), false, "ana"));

        assertEquals("DRIFT_FILE_UNKNOWN", e.violations().getFirst().code());
    }

    @Test
    void acceptRefusedWhileServiceIsBusy() {
        driftNode();
        DriftService svc = locked();
        svc.check();
        busy.claim("n8n", "nadogradnja u tijeku");
        String head = store.head();

        assertThrows(ServiceBusyException.class, () -> svc.accept(Drift.SERVICE, "n8n", Set.of(), false, "ana"));

        assertEquals(head, store.head());
    }

    @Test
    void acceptBlockedRowGivesDriftNotAcceptable() {
        DriftService svc = locked();
        svc.store(new Drift(Drift.CADDY, "edge", "edge", Instant.parse("2026-11-10T10:00:00Z"),
                "=== Caddyfile ===\n-a\n+b\n", List.of("Caddyfile"), "generirani dio"));

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.CADDY, "edge", Set.of(), false, "ana"));

        assertEquals("DRIFT_NOT_ACCEPTABLE", e.violations().getFirst().code());
        assertTrue(e.violations().getFirst().message().contains("generirani dio"), e.violations().toString());
        assertThrows(IllegalArgumentException.class, () -> svc.accept("nesto", "edge", Set.of(), false, "ana"));
    }

    /**
     * Provjera mijenja redove servisa i Caddyja; drift noda (Task 12) ostaje kakav je. Edge ovdje ne pokreće spaas
     * Caddy, pa red Caddyja nestaje (nema što uspoređivati).
     */
    @Test
    void checkKeepsOtherKinds() {
        DriftService svc = locked();
        Drift caddy = new Drift(Drift.CADDY, "edge", "edge", Instant.parse("2026-11-10T10:00:00Z"),
                "=== Caddyfile ===\n-a\n+b\n", List.of("Caddyfile"), null);
        Drift nodeRow = new Drift(Drift.NODE, "edge", "edge", Instant.parse("2026-11-10T10:00:00Z"),
                "=== sshd/PasswordAuthentication ===\n~ yes\n", List.of("sshd/PasswordAuthentication"),
                "sigurnosna postavka; samo pregazi");
        svc.store(caddy);
        svc.store(nodeRow);

        svc.check();

        assertEquals(Set.of(nodeRow), Set.copyOf(svc.list()));
    }

    @Test
    void busyServiceSkippedByDriftCheck() {
        driftNode();
        DriftService svc = locked();
        Drift old = svc.check().getFirst();

        // zauzet servis: novi diff (još jedna izmjena) se ne upisuje, stari red ostaje
        busy.claim("n8n", "nadogradnja u tijeku");
        node.write(DIR + "app.yml", utf8("name: n8n\nnode: edge\n# ručno\n"), "644");
        node.events().clear();
        assertEquals(List.of(old), svc.check());
        assertEquals(List.of(old), svc.list());
        assertTrue(node.commands().isEmpty(), node.commands().toString());
        busy.release("n8n");

        // bez reda i zauzet: novi red se ne stvara
        svc.accept(Drift.SERVICE, "n8n", Set.of(), false, "ana");
        node.write(DIR + "compose.yml", utf8(COMPOSE.replace("1.0", "1.1")), "644");
        busy.claim("n8n", "nadogradnja u tijeku");
        assertEquals(List.of(), svc.check());
        busy.release("n8n");

        // isto za node zauzet u NodeOps
        nodeOps.claim("edge", "nadogradnja n8n");
        node.events().clear();
        assertEquals(List.of(), svc.check());
        assertTrue(node.commands().isEmpty(), node.commands().toString());
        nodeOps.release("edge");

        assertEquals(1, svc.check().size());
    }

    @Test
    void checkDoesNotHoldRepoLockDuringSsh() {
        driftNode();
        List<Boolean> held = new ArrayList<>();
        DriftService svc = locked(n -> {
            held.add(RepoLock.heldByCurrentThread());
            return new LockSpy(node, held);
        });

        assertEquals(1, svc.check().size());

        assertTrue(held.size() >= 3, held.toString());
        assertFalse(held.contains(true), held.toString());
    }

    /** Pregazivanje dok provjera čita node: zastarjeli rezultat provjere ne vraća red koji je pregazivanje obrisalo. */
    @Test
    void overwriteDuringCheckIsNotUndone() {
        driftNode();
        AtomicBoolean checking = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<DriftService> self = new java.util.concurrent.atomic.AtomicReference<>();
        DriftService svc = locked(n -> {
            if (checking.compareAndSet(true, false)) {
                // provjera je pročitala staro stanje noda; usput netko pregazi drift
                NodeExecutor stale = nodeWith(utf8(COMPOSE.replace("memory: 512M", "memory: 6144M")), appBytes,
                        repoEnv.with("PHP_SECRET", "nova-tajna-123").serialize());
                self.get().overwrite("n8n", "ana");
                return stale;
            }
            return node;
        });
        self.set(svc);
        assertEquals(1, svc.check().size());

        checking.set(true);
        assertEquals(List.of(), svc.check());
        assertEquals(List.of(), svc.list());
        assertEquals(List.of(), svc.check(), "sljedeća provjera vidi pravo stanje");
    }

    /**
     * Novi commit dok provjera čita node: rezultat je usporedba sa starim gitom, pa se ne upisuje, nego se provjera
     * odmah ponavlja nad novim gitom.
     */
    @Test
    void headChangeDuringCheckRetriesOnce() {
        // stari red (drift composea); node ima compose koji upravo stiže u git: stari git kaže drift, novi ne
        byte[] changed = utf8(COMPOSE.replace("1.0", "1.1"));
        node = nodeWith(changed, appBytes, repoEnv.serialize());
        java.util.concurrent.atomic.AtomicInteger commits = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger moves = new java.util.concurrent.atomic.AtomicInteger();
        // pomak HEAD-a pri svakom otvaranju veze, koliko god veza provjera otvara (servisi, edge za Caddy, nodeovi)
        AtomicBoolean always = new AtomicBoolean();
        DriftService svc = locked(n -> {
            if (always.get() || commits.get() < moves.get()) {
                try {
                    commits.incrementAndGet();
                    remoteCommit(Map.of("services/n8n/compose.yml", changed, "readme-" + commits.get(),
                            utf8("x")));
                    store.fetchAndFastForward();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            return node;
        });
        Drift old = svc.check().getFirst();

        moves.set(1);
        assertEquals(List.of(), svc.check(), "druga provjera ide nad novim gitom");
        assertEquals(1, commits.get());
        assertNull(svc.lastError());

        // HEAD se miče i pri ponovljenoj provjeri: stari red ostaje, greška to kaže
        node = nodeWith(utf8(COMPOSE.replace("1.0", "1.2")), appBytes, repoEnv.serialize());
        svc.check();
        Drift again = svc.list().getFirst();
        always.set(true);
        assertEquals(List.of(again), svc.check());
        assertEquals(DriftService.HEAD_MOVED, svc.lastError());
        assertNotEquals(old, again);
    }

    /** Posao koji počne i završi dok provjera čita node (npr. vraćena nadogradnja): rezultat se ne upisuje. */
    @Test
    void jobStartedAndFinishedDuringCheckKeepsOldRow() {
        AtomicBoolean once = new AtomicBoolean();
        DriftService svc = locked(n -> {
            if (once.compareAndSet(false, true)) {
                // čitanje vidi compose usred posla, a posao je do upisa već gotov (busy i NodeOps pušteni)
                NodeExecutor mid = nodeWith(utf8(COMPOSE.replace("1.0", "1.1")), appBytes, repoEnv.serialize());
                busy.claim("n8n", "nadogradnja u tijeku");
                busy.release("n8n");
                return mid;
            }
            return node;
        });

        assertEquals(List.of(), svc.check());
        assertEquals(List.of(), svc.list());

        once.set(false);
        DriftService viaNode = locked(n -> {
            if (once.compareAndSet(false, true)) {
                NodeExecutor mid = nodeWith(utf8(COMPOSE.replace("1.0", "1.1")), appBytes, repoEnv.serialize());
                nodeOps.claim("edge", "nadogradnja");
                nodeOps.release("edge");
                return mid;
            }
            return node;
        });
        assertEquals(List.of(), viaNode.check());
        assertEquals(List.of(), viaNode.check(), "sljedeća provjera vidi pravo stanje");
    }

    /** .env s noda u git ide istim čitanjem kao provjera: dvostruki navodnici i export, pa drift nestaje. */
    @Test
    void acceptParsesEnvLikeDetection() {
        byte[] env = "export N8N_HOST=\"drugi.test.local\"\nPHP_SECRET=stara-tajna\n# bilješka\nNOVI=1\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        node = nodeWith(composeBytes, appBytes, env);
        DriftService svc = locked();
        assertEquals(1, svc.check().size());

        svc.accept(Drift.SERVICE, "n8n", Set.of(".env"), false, "ana");

        EnvFile git = envOf(remote());
        assertEquals("drugi.test.local", git.entries().stream().filter(e -> e.key().equals("N8N_HOST")).findFirst()
                .orElseThrow().value());
        assertEquals("# bilješka", git.entries().stream().filter(e -> e.key().equals("NOVI")).findFirst()
                .orElseThrow().comment());
        assertEquals(List.of(), svc.check(), "prihvaćeni .env više ne odstupa");
    }

    /** Ključ koji docker compose ne može prenijeti ili kojem bi jednostruki navodnici u gitu promijenili značenje. */
    @Test
    void acceptRefusesEnvThatWouldChangeMeaning() {
        node = nodeWith(composeBytes, appBytes, "N8N_HOST=\"${HOST}\"\nPHP_SECRET=stara-tajna\nLOS=\"it's\"\n"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        DriftService svc = locked();
        svc.check();
        String head = store.head();

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.SERVICE, "n8n", Set.of(), false, "ana"));

        assertEquals(Set.of("ENV_INVALID", "ENV_QUOTING"),
                Set.copyOf(e.violations().stream().map(v -> v.code()).toList()));
        assertTrue(e.violations().stream().noneMatch(v -> v.message().contains("${HOST}")
                || v.message().contains("it's")), e.violations().toString());
        assertEquals(head, store.head());
    }

    @Test
    void acceptMissingEnvNeedsExplicitFlag() {
        node = nodeWith(composeBytes, appBytes, null);
        DriftService svc = locked();
        assertEquals(List.of(".env"), svc.check().getFirst().files());
        String head = store.head();

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.SERVICE, "n8n", Set.of(), false, "ana"));
        assertEquals("ENV_MISSING_ON_NODE", e.violations().getFirst().code());
        assertEquals(head, store.head());

        svc.accept(Drift.SERVICE, "n8n", Set.of(), false, true, "ana");
        assertEquals(List.of(), envOf(remote()).entries());
    }

    /** Odabrana datoteka mora biti među onima koje odstupaju (inače bi se usput commitala stanje noda). */
    @Test
    void acceptOfFileNotInRowRefused() {
        node = nodeWith(utf8(COMPOSE.replace("1.0", "1.1")), appBytes, repoEnv.serialize());
        DriftService svc = locked();
        svc.check();

        var e = assertThrows(ValidationException.class,
                () -> svc.accept(Drift.SERVICE, "n8n", Set.of("app.yml"), false, "ana"));

        assertEquals("DRIFT_FILE_UNKNOWN", e.violations().getFirst().code());
    }

    /** Bilježi drži li dretva RepoLock pri svakom pozivu prema nodeu. */
    private record LockSpy(NodeExecutor delegate, List<Boolean> held) implements NodeExecutor {
        @Override
        public ExecResult exec(String command, java.time.Duration timeout) {
            held.add(RepoLock.heldByCurrentThread());
            return delegate.exec(command, timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, java.time.Duration timeout) {
            held.add(RepoLock.heldByCurrentThread());
            return delegate.exec(command, stdin, timeout);
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            held.add(RepoLock.heldByCurrentThread());
            delegate.write(path, content, mode);
        }

        @Override
        public java.util.Optional<byte[]> read(String path) {
            held.add(RepoLock.heldByCurrentThread());
            return delegate.read(path);
        }

        @Override
        public void close() {}
    }
}
