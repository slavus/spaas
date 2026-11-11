package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestDb;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Upis i zakazano čišćenje starih direktorija ({@link KeptDirs}). */
class KeptDirsTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 10);
    static final LocalDate EXPIRED = TODAY.minusDays(1);
    static final String OLD = "/services/web/_old/pg.15-20261101-000000";
    static final String DUMP = "/backups/web/upgrade-20261101-000000";
    static final String LINK = "/services/web/_old/pg.14-20261001-000000";
    static final String FRESH = "/services/web/_old/pg.16-20261110-000000";

    @TempDir Path tmp;
    RecordingExecutor node;
    final NodeOps nodeOps = new NodeOps();
    final net.slavus.spaas.change.ServiceBusy busy = new net.slavus.spaas.change.ServiceBusy();
    KeptDirs kept;
    UpgradeTestRepo repo;
    volatile String verdict = "UNSAFE";

    @BeforeEach
    void setUp() throws Exception {
        repo = new UpgradeTestRepo(tmp, Map.of());
        node = new RecordingExecutor()
                .when(c -> c.contains("echo GONE"), () -> new ExecResult(0, verdict + "\n", ""))
                // simbolička veza na nodeu: skripta brisanja izlazi s 5 prije rm
                .when(c -> c.contains("rm -rf") && c.contains(LINK), () -> new ExecResult(5, "", "simbolička veza"));
        kept = new KeptDirs(TestDb.create(tmp.resolve("t.db")), repo.store, n -> node, nodeOps, busy,
                Clock.fixed(Instant.parse("2026-11-10T04:30:00Z"), ZoneOffset.UTC));
    }

    @Test
    void unfinishedPgMajorKeepsServiceBusyAfterRestartAndIsNeverPurged() {
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:77");
        kept.keep("web", "edge", DUMP, KeptDirs.RUNNING, KeptDirs.NEVER);

        // kontroler se ponovno pokreće: servis ostaje zauzet (pregazivanje drifta, primjena i spremanje se odbijaju)
        kept.onStart(null);
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));
        List<String> attention = kept.attention("web");
        assertEquals(1, attention.size());
        assertTrue(attention.getFirst().contains("stari podaci u /services/web/_data/pg ili " + OLD)
                && attention.getFirst().contains("dump u " + DUMP) && attention.getFirst().contains("Ne pregazi drift"),
                attention.getFirst());
        assertEquals(List.of(KeptDirs.PG_MAJOR_KIND), kept.issues("web").stream()
                .map(net.slavus.spaas.change.Attention::kind).toList());
        assertEquals(0, kept.purge());
        assertTrue(node.commands().isEmpty());

        // potvrda mora navesti ime servisa
        assertThrows(net.slavus.spaas.change.ValidationException.class, () -> kept.releasePgMajor("web", "drugi"));

        // posao koji radi (zauzeo je servis prije svojih upisa) ne pušta servis
        kept.forget("edge", OLD);
        kept.forget("edge", DUMP);
        busy.release("web");
        assertTrue(busy.claim("web", "nadogradnja u tijeku"));
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:77");
        kept.keep("web", "edge", DUMP, KeptDirs.RUNNING, KeptDirs.NEVER);
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> kept.releasePgMajor("web", "web"));
        assertEquals(KeptDirs.RUNNING, kept.find("edge", OLD).orElseThrow().reason());
        busy.release("web");
        // bez zauzeća u memoriji servis drži trajni čuvar (upisi RUNNING): nitko ga ne može zauzeti
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));
        assertFalse(busy.claim("web", "spremanje"));
        assertThrows(net.slavus.spaas.change.ServiceBusyException.class, () -> busy.checkFree("web"));
        assertTrue(kept.guard("web"));

        // na nodeu stari direktorij nije vraćen: 409, ništa se ne mijenja
        PgMajorUnresolvedException e = assertThrows(PgMajorUnresolvedException.class,
                () -> kept.releasePgMajor("web", "web"));
        assertEquals(List.of(OLD), e.paths());
        String check = node.commands().stream().filter(c -> c.contains("echo GONE")).findFirst().orElseThrow();
        assertTrue(check.contains("/services/web/_data/pg") && check.contains("2049:77)"), check);
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));
        assertEquals(KeptDirs.RUNNING, kept.find("edge", OLD).orElseThrow().reason());
        assertTrue(nodeOps.all().isEmpty());

        // upisani direktorij je opet u _data: servis se pušta, upisi ostaju bez roka s informativnom pažnjom
        verdict = "BACK";
        kept.releasePgMajor("web", "web");
        assertTrue(busy.reason("web").isEmpty());
        assertEquals(KeptDirs.INTERRUPTED, kept.find("edge", OLD).orElseThrow().reason());
        assertEquals(KeptDirs.INTERRUPTED, kept.find("edge", DUMP).orElseThrow().reason());
        assertEquals("2049:77", kept.find("edge", OLD).orElseThrow().inode());
        List<String> info = kept.attention("web");
        assertEquals(2, info.size(), info.toString());
        assertTrue(info.stream().allMatch(a -> a.contains("ne briše se automatski")), info.toString());
        assertFalse(kept.guard("web"));
        assertEquals(0, kept.purge());
    }

    @Test
    void releasedWhenOldDirGoneAndRoleDecidesCheckAndText() {
        String aside = "/services/web/_old/pg.16-rollback-20261110-120000";
        kept.keep("web", "edge", aside, KeptDirs.RUNNING, KeptDirs.NEVER, "1:10", KeptDirs.ROLE_CURRENT,
                List.of("1:10", "1:20"));
        assertTrue(kept.guard("web"));
        String text = kept.attention("web").getFirst();
        assertTrue(text.contains("trenutni podaci u /services/web/_data/pg ili " + aside), text);

        verdict = "GONE";
        kept.releasePgMajor("web", "web");

        String check = node.commands().stream().filter(c -> c.contains("echo GONE")).findFirst().orElseThrow();
        assertTrue(check.contains("1:10|1:20)"), check);
        assertTrue(kept.find("edge", aside).isEmpty());
        assertTrue(busy.reason("web").isEmpty());
    }

    /** Upisi bez čuvara (nitko ne drži servis) se ipak puštaju; stari direktorij povratka dobiva svoj rok natrag. */
    @Test
    void releaseWithoutGuardClaimsItAndKeepsOriginalDeadline() {
        String aside = "/services/web/_old/pg.16-rollback-20261110-120000";
        List<String> settled = List.of("1:10", "1:20");
        kept.keep("web", "edge", aside, KeptDirs.RUNNING, KeptDirs.NEVER, "1:10", KeptDirs.ROLE_CURRENT, settled);
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, TODAY.plusDays(5), "1:20", KeptDirs.ROLE_OLD, settled);
        // nitko ga nije zauzeo u memoriji (npr. greška baze pri pokretanju), ali trajni čuvar ga drži
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));

        verdict = "BACK";
        kept.releasePgMajor("web", "web");

        assertTrue(busy.reason("web").isEmpty());
        KeptDirs.Entry old = kept.find("edge", OLD).orElseThrow();
        assertEquals(PostgresMajorUpgrade.REASON, old.reason());
        assertEquals(TODAY.plusDays(5), old.until());
        assertEquals(KeptDirs.INTERRUPTED, kept.find("edge", aside).orElseThrow().reason());
    }

    /** Commit nadogradnje servisa web s oznakom posla {@code Spaas-UpgradeTs: ts} u lokalnom gitu. */
    private void commitUpgrade(String ts) throws Exception {
        net.slavus.spaas.repo.JGitStore other = repo.remote();
        other.commit(Map.of("services/web/app.yml", "name: web\nnode: edge\n".getBytes(),
                "services/web/compose.yml", ("services:\n  db:\n    image: postgres:16  # " + ts + "\n").getBytes()),
                java.util.Set.of(), "web: db 15 na 16\n\nSpaas-Upgrade: db 15 16 pg-major\nSpaas-UpgradeTs: " + ts,
                "ana");
        other.push();
    }

    @Test
    void committedPgMajorIsReconciledAtStartAndNotGuarded() throws Exception {
        String ts = "20261101-000000";
        String dump = "/backups/web/upgrade-" + ts;
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:77", KeptDirs.ROLE_OLD,
                List.of("2049:77"), KeptDirs.pgMajorOp(ts));
        kept.keep("web", "edge", dump, KeptDirs.RUNNING, KeptDirs.NEVER, null, KeptDirs.ROLE_DUMP, null,
                KeptDirs.pgMajorOp(ts));
        // drugi posao bez commita ostaje nedovršen
        String other = "/services/web/_old/pg.16-20261105-000000";
        kept.keep("web", "edge", other, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:78", KeptDirs.ROLE_OLD,
                List.of("2049:78"), KeptDirs.pgMajorOp("20261105-000000"));
        commitUpgrade(ts);

        kept.onStart(null);

        for (String p : List.of(OLD, dump)) {
            KeptDirs.Entry e = kept.find("edge", p).orElseThrow();
            assertEquals(PostgresMajorUpgrade.REASON, e.reason(), p);
            assertEquals(TODAY.plusDays(7), e.until(), p);
        }
        assertEquals(KeptDirs.RUNNING, kept.find("edge", other).orElseThrow().reason());
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));

        // i drugi posao je commitan: potvrda ga usklađuje bez provjere na nodeu, servis se pušta, backup opet radi
        commitUpgrade("20261105-000000");
        node.events().clear();
        kept.releasePgMajor("web", "web");
        assertEquals(PostgresMajorUpgrade.REASON, kept.find("edge", other).orElseThrow().reason());
        assertTrue(busy.reason("web").isEmpty());
        assertTrue(node.commands().stream().noneMatch(c -> c.contains("echo GONE")), node.commands().toString());
        assertTrue(node.commands().contains("rm -f -- /backups/web/" + KeptDirs.HOLD_MARKER), node.commands()
                .toString());
        assertEquals(List.of(), kept.guardedServices("edge"));
    }

    @Test
    void guardedServicesOfNode() {
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:77");
        kept.keep("web", "edge", DUMP, KeptDirs.RUNNING, KeptDirs.NEVER);
        assertEquals(List.of("web"), kept.guardedServices("edge"));
        assertEquals(List.of(), kept.guardedServices("drugi"));
    }

    @Test
    void handOverKeepsServiceBusyWithoutGap() {
        busy.claim("web", "nadogradnja u tijeku");
        kept.keep("web", "edge", OLD, KeptDirs.RUNNING, KeptDirs.NEVER, "2049:77");

        kept.handOver("web");
        assertTrue(busy.reason("web").orElse("").startsWith(KeptDirs.GUARD_REASON));

        kept.forget("edge", OLD);
        busy.release("web");
        busy.claim("web", "nadogradnja u tijeku");
        kept.handOver("web");
        assertTrue(busy.reason("web").isEmpty());
    }

    @Test
    void dirInUseIsNotDeleted() {
        node.when(c -> c.contains("rm -rf") && c.contains(OLD), () -> new ExecResult(8, "", "kontejner montira"));
        kept.keep("web", "edge", OLD, "pg-major", EXPIRED);

        assertEquals(0, kept.purge());

        assertEquals(KeptDirs.IN_USE, kept.list("web").getFirst().problem());
    }

    @Test
    void keptDirAttentionClearsOnlyWhenDirIsGone() {
        // prekinuta nova glavna verzija (ne briše se automatski), problem čišćenja i upis u tijeku
        kept.keep("web", "edge", OLD, KeptDirs.INTERRUPTED, KeptDirs.NEVER);
        kept.keep("web", "edge", LINK, "pg-major", EXPIRED);
        kept.purge(); // LINK dobiva problem (simbolička veza)
        kept.keep("web", "edge", FRESH, KeptDirs.RUNNING, KeptDirs.NEVER);
        assertEquals(2, kept.issues("web").stream().filter(a -> KeptDirs.KEPT_DIR_KIND.equals(a.kind())).count());
        java.util.Set<String> gone = java.util.concurrent.ConcurrentHashMap.newKeySet();
        node.when(c -> c.startsWith("test -e "), () -> new ExecResult(
                gone.stream().anyMatch(p -> node.commands().getLast().contains(p)) ? 1 : 0, "", ""));

        // još su na nodeu: ništa se ne briše
        KeptDirs.Dismissed d = kept.dismissGone("web");
        assertEquals(0, d.removed());
        assertEquals(2, d.present().size(), d.toString());

        // admin je ručno uklonio OLD: samo taj upis nestaje; RUNNING se nikad ne dira (ni ne provjerava)
        gone.add(OLD);
        gone.add(FRESH);
        d = kept.dismissGone("web");
        assertEquals(1, d.removed());
        assertEquals(List.of(LINK), d.present());
        assertTrue(kept.find("edge", OLD).isEmpty());
        assertTrue(kept.find("edge", FRESH).isPresent());
        assertTrue(node.commands().stream().noneMatch(c -> c.startsWith("test -e ") && c.contains(FRESH)));

        // dnevno čišćenje čini isto za sve servise
        gone.add(LINK);
        kept.purgeExpired();
        assertTrue(kept.find("edge", LINK).isEmpty());
        assertEquals(List.of(), kept.issues("web").stream().filter(a -> KeptDirs.KEPT_DIR_KIND.equals(a.kind()))
                .toList());
    }

    private List<String> removals() {
        return node.commands().stream().filter(c -> c.contains("rm -rf")).toList();
    }

    @Test
    void purgeOnlyDeletesRegisteredOldDirs() {
        kept.keep("web", "edge", "/services/web/_old/../../etc", "pg-major", EXPIRED);
        kept.keep("web", "edge", "/services/web/_data/pg", "pg-major", EXPIRED);
        kept.keep("web", "edge", LINK, "pg-major", EXPIRED);
        kept.keep("web", "edge", OLD, "pg-major", EXPIRED);
        kept.keep("web", "edge", DUMP, "pg-major", EXPIRED);
        kept.keep("web", "edge", FRESH, "pg-major", TODAY.plusDays(7));

        assertEquals(2, kept.purge());

        List<String> rm = removals();
        assertEquals(3, rm.size(), rm.toString());
        assertTrue(rm.stream().anyMatch(c -> c.contains("rm -rf --one-file-system -- " + OLD + ";")), rm.toString());
        assertTrue(rm.stream().anyMatch(c -> c.contains("rm -rf --one-file-system -- " + DUMP + ";")), rm.toString());
        // prije brisanja: ni putanja ni dio ispod korijena nije simbolička veza, i nije u upotrebi
        String old = rm.stream().filter(c -> c.contains(OLD)).findFirst().orElseThrow();
        assertTrue(old.startsWith("if [ -L " + OLD + " ]; then"), old);
        assertTrue(old.contains("readlink -f -- /services)") && old.contains("rp=\"$r\"/web/_old/pg.15-"), old);
        assertTrue(old.contains("for x in /services/web/_data/*;") && old.contains("docker inspect")
                && old.contains("/proc/self/mountinfo"), old);
        assertTrue(old.contains("test ! -L " + OLD + " || exit 5;"), old);
        assertTrue(rm.stream().noneMatch(c -> c.contains("/etc") || c.contains("-- /services/web/_data/pg")
                || c.contains(FRESH)), rm.toString());

        List<KeptDirs.Entry> left = kept.list("web");
        assertEquals(List.of("/services/web/_old/../../etc", "/services/web/_data/pg", LINK, FRESH),
                left.stream().map(KeptDirs.Entry::path).toList());
        assertEquals(KeptDirs.INVALID, left.get(0).problem());
        assertEquals(KeptDirs.INVALID, left.get(1).problem());
        assertEquals(KeptDirs.SYMLINK, left.get(2).problem());
        assertNull(left.get(3).problem());
        List<String> attention = kept.attention("web");
        assertEquals(3, attention.size(), attention.toString());
        assertTrue(attention.getFirst().contains("/services/web/_old/../../etc"), attention.getFirst());

        // odbijeni upisi se ne pokušavaju ponovno; neistekli ostaje
        node.events().clear();
        assertEquals(0, kept.purge());
        assertTrue(removals().isEmpty(), removals().toString());
        assertTrue(nodeOps.all().isEmpty());
    }

    /**
     * Izvor premještenog servisa: {@code .spaas-moved/<svc>-<ts>} i {@code /backups/<svc>} brišu se nakon roka; dok je
     * servis (opet) na tom nodeu, {@code /backups/<svc>} su njegove lokalne snimke i upis se samo zaboravlja.
     */
    @Test
    void movedServiceBackupsPurgedOnlyWhileServiceIsElsewhere() throws Exception {
        UpgradeTestRepo repo = new UpgradeTestRepo(tmp.resolve("r2"), Map.of(
                "nodes/alfa.yml", "name: alfa\naddress: 10.0.0.1\nhostKey: SHA256:a\n",
                "services/web/app.yml", "name: web\nnode: alfa\n",
                "services/web/compose.yml", "services:\n  web:\n    image: nginx:1.27\n"));
        kept = new KeptDirs(TestDb.create(tmp.resolve("t2.db")), repo.store, n -> node, nodeOps, busy,
                Clock.fixed(Instant.parse("2026-11-10T04:30:00Z"), ZoneOffset.UTC));
        String moved = "/services/.spaas-moved/web-20261001-000000";
        kept.keep("web", "edge", moved, "move", EXPIRED);
        kept.keep("web", "edge", KeptDirs.backupsOf("web"), "move", EXPIRED);
        kept.keep("web", "alfa", KeptDirs.backupsOf("web"), "move", EXPIRED);
        assertTrue(KeptDirs.allowed("/services", "web", "/backups/web"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/drugi"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/web/"));

        assertEquals(2, kept.purge());

        List<String> rm = removals();
        assertTrue(rm.stream().anyMatch(c -> c.contains("-- " + moved + ";")), rm.toString());
        assertTrue(rm.stream().anyMatch(c -> c.contains("-- /backups/web;")), rm.toString());
        assertEquals(2, rm.size(), "servis je na nodeu alfa: ondje se /backups/web ne briše " + rm);
        assertTrue(kept.list("web").isEmpty(), "upis na nodeu a je zaboravljen");
    }

    @Test
    void purgeSkipsBusyNode() {
        kept.keep("web", "edge", OLD, "pg-major", EXPIRED);
        nodeOps.claim("edge", "nadogradnja x (db)");

        assertEquals(0, kept.purge());
        assertTrue(node.commands().isEmpty());
        assertNull(kept.list("web").getFirst().problem());
        assertEquals("nadogradnja x (db)", nodeOps.busy("edge").orElseThrow());

        // sutra je node slobodan
        nodeOps.release("edge");
        assertEquals(1, kept.purge());
        assertTrue(kept.list("web").isEmpty());
        assertTrue(nodeOps.all().isEmpty());
    }

    @Test
    void keepExtendsExistingEntry() {
        kept.keep("web", "edge", OLD, "pg-major", EXPIRED);
        kept.keep("web", "edge", OLD, "pg-major", TODAY.plusDays(7));

        assertEquals(1, kept.list("web").size());
        assertEquals(TODAY.plusDays(7), kept.list("web").getFirst().until());
        assertEquals(0, kept.purge());
    }

    @Test
    void allowedOnlyStrictPatterns() {
        assertTrue(KeptDirs.allowed("/services", "web", OLD));
        assertTrue(KeptDirs.allowed("/services", "web", DUMP));
        assertTrue(KeptDirs.allowed("/srv/spaas", "web", "/srv/spaas/.spaas-moved/web-20261101-000000"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_old/../../etc"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_old/.."));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_old/a..b"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_old/"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_old/Pg"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/web/_data/pg"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/y/_old/pg"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/web/upgrade-x"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/web/upgrade-20261101-000000/dumpall.sql"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/web/upgrade-20261101T000000Z"));
        assertFalse(KeptDirs.allowed("/services", "web", "/backups/web/20261101-000000"));
        assertFalse(KeptDirs.allowed("/services", "web", "/services/.spaas-moved/y-20261101-000000"));
        assertFalse(KeptDirs.allowed("/services/../etc", "web", "/services/../etc/web/_old/pg"));
        assertFalse(KeptDirs.allowed("/", "web", "//web/_old/pg"));
        assertFalse(KeptDirs.allowed("/services", "../x", "/services/../web/_old/pg"));
    }
}
