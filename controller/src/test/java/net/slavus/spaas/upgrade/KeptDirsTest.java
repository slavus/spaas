package net.slavus.spaas.upgrade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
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

    @BeforeEach
    void setUp() throws Exception {
        UpgradeTestRepo repo = new UpgradeTestRepo(tmp, Map.of());
        node = new RecordingExecutor()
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
        assertTrue(attention.getFirst().contains(OLD) && attention.getFirst().contains(DUMP)
                && attention.getFirst().contains("Ne pregazi drift"), attention.getFirst());
        assertEquals(0, kept.purge());
        assertTrue(node.commands().isEmpty());

        // posao koji radi ne pušta odbacivanje
        busy.release("web");
        busy.claim("web", "nadogradnja u tijeku");
        kept.dismiss("web");
        assertEquals(KeptDirs.RUNNING, kept.find("edge", OLD).orElseThrow().reason());
        busy.release("web");

        assertTrue(kept.guard("web"));
        kept.dismiss("web");
        assertTrue(busy.reason("web").isEmpty());
        assertEquals(KeptDirs.INTERRUPTED, kept.find("edge", OLD).orElseThrow().reason());
        assertEquals("2049:77", kept.find("edge", OLD).orElseThrow().inode());
        assertTrue(kept.attention("web").isEmpty());
        assertFalse(kept.guard("web"));
        assertEquals(0, kept.purge());
    }

    @Test
    void dirInUseIsNotDeleted() {
        node.when(c -> c.contains("rm -rf") && c.contains(OLD), () -> new ExecResult(8, "", "kontejner montira"));
        kept.keep("web", "edge", OLD, "pg-major", EXPIRED);

        assertEquals(0, kept.purge());

        assertEquals(KeptDirs.IN_USE, kept.list("web").getFirst().problem());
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
