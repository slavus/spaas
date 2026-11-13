package net.slavus.spaas.system;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import net.slavus.spaas.change.Attention;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SelfUpgradeMarkerTest {

    @TempDir Path state;

    final List<String> audit = new ArrayList<>();
    final List<String> reverted = new ArrayList<>();
    final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-11-13T10:20:00Z"));
    boolean revertResult = true;
    boolean ready = true;

    SelfUpgradeMarker marker(String version) {
        return new SelfUpgradeMarker(state, new SpaasVersion(version, "ghcr.io/slavus/spaas-controller:" + version),
                (user, action, object) -> audit.add(user + "|" + action + "|" + object),
                head -> {
                    reverted.add(head);
                    return revertResult;
                }, () -> ready, now::get);
    }

    static SelfUpgradeMarker.Marker pending(String id) {
        return new SelfUpgradeMarker.Marker(id, "0.9.0", "0.9.1", "ghcr.io/slavus/spaas-controller:0.9.0",
                "ghcr.io/slavus/spaas-controller:0.9.1", "abc123", "upgrade/" + id, SelfUpgradeMarker.PENDING,
                "2026-11-13T10:15:00Z", "admin", null, null, null, null, null);
    }

    @BeforeEach
    void dirs() throws Exception {
        Files.createDirectories(state.resolve("upgrade"));
    }

    @Test
    void pendingBecomesDoneOnNewVersion() throws Exception {
        SelfUpgradeMarker m = marker("0.9.1");
        m.write(pending("20261113-101500-aaaaaa"));
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(state.resolve(SelfUpgradeMarker.FILE))));
        ready = false;
        m.handleStart();
        // dok kontroler nije spreman, zapis ostaje pending
        assertEquals(SelfUpgradeMarker.PENDING, m.read().orElseThrow().status());
        ready = true;
        m.completeWhenReady(java.time.Duration.ofSeconds(5));
        SelfUpgradeMarker.Marker done = m.read().orElseThrow();
        assertEquals(SelfUpgradeMarker.DONE, done.status());
        assertEquals("2026-11-13T10:20:00Z", done.finishedAt());
        assertTrue(audit.stream().anyMatch(a -> a.startsWith("admin|nadogradnja spaasa završena|0.9.0 → 0.9.1")),
                audit.toString());
        List<Attention> att = m.attention();
        assertEquals(1, att.size());
        assertEquals(SelfUpgradeMarker.KIND_DONE, att.getFirst().kind());
        assertEquals("info", att.getFirst().severity());
        // info nestaje nakon 24 h
        now.set(Instant.parse("2026-11-14T10:20:01Z"));
        assertEquals(List.of(), m.attention());
        assertEquals(List.of(), reverted);
    }

    @Test
    void pendingOnOldVersionIsNotDone() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        m.write(pending("20261113-101500-aaaaaa"));
        m.handleStart();
        m.completeWhenReady(java.time.Duration.ofMillis(100));
        assertEquals(SelfUpgradeMarker.PENDING, m.read().orElseThrow().status());
        assertTrue(audit.isEmpty());
    }

    @Test
    void rolledBackRaisesAttentionAndRevertsFormat() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        SelfUpgradeMarker.Marker p = pending("20261113-101500-aaaaaa");
        m.write(p.withStatus(SelfUpgradeMarker.ROLLED_BACK, "novi kontroler nije spreman u 300 s",
                "2026-11-13T10:21:00Z"));
        m.handleStart();
        assertEquals(List.of("abc123"), reverted);
        SelfUpgradeMarker.Marker after = m.read().orElseThrow();
        assertEquals(Boolean.TRUE, after.handled());
        assertEquals(Boolean.TRUE, after.formatReverted());
        assertTrue(audit.stream().anyMatch(a -> a.startsWith("admin|nadogradnja spaasa vraćena|0.9.0 → 0.9.1")),
                audit.toString());
        List<Attention> att = m.attention();
        assertEquals(1, att.size());
        assertEquals(SelfUpgradeMarker.KIND_ROLLED_BACK, att.getFirst().kind());
        assertEquals("error", att.getFirst().severity());
        assertTrue(att.getFirst().message().contains("novi kontroler nije spreman u 300 s"), att.toString());
        // drugo pokretanje ne vraća format ponovno
        m.handleStart();
        assertEquals(1, reverted.size());

        // povratak formata odbijen (kasniji commitovi diraju iste datoteke): pažnja kaže samo za čitanje i uputu
        revertResult = false;
        m.write(p.withStatus(SelfUpgradeMarker.ROLLED_BACK, "x", "2026-11-13T10:21:00Z"));
        m.handleStart();
        assertEquals(Boolean.FALSE, m.read().orElseThrow().formatReverted());
        String msg = m.attention().getFirst().message();
        assertTrue(msg.contains("samo za čitanje") && msg.contains("docs/guide/upgrade.md"), msg);
    }

    /**
     * Povratak formata koji nije uspio (odbijen push, mreža) se ponavlja na sljedećim pokretanjima i u pozadini, ali
     * samo dok je repo u novijem formatu; uspjeh se zapisuje i ne ponavlja.
     */
    @Test
    void failedFormatRevertRetriedWhileFormatNewer() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        boolean[] newer = {true};
        m.formatNewer = () -> newer[0];
        revertResult = false;
        m.write(pending("20261113-101500-aaaaaa").withStatus(SelfUpgradeMarker.ROLLED_BACK, "x",
                "2026-11-13T10:21:00Z"));
        m.handleStart();
        assertEquals(1, reverted.size(), "jednom pri obradi zapisa");
        assertEquals(Boolean.FALSE, m.read().orElseThrow().formatReverted());

        // pozadinski pokušaj, i dalje ne uspijeva
        m.retryFormatRevert();
        assertEquals(2, reverted.size());
        // repo više nije noviji (netko ga je ručno vratio): nema pokušaja
        newer[0] = false;
        m.retryFormatRevert();
        m.handleStart();
        assertEquals(2, reverted.size());

        // sljedeće pokretanje, format i dalje noviji: pokušaj uspijeva i zapisuje se
        newer[0] = true;
        revertResult = true;
        m.handleStart();
        assertEquals(3, reverted.size());
        assertEquals(Boolean.TRUE, m.read().orElseThrow().formatReverted());
        assertTrue(audit.stream().anyMatch(a -> a.startsWith("admin|format repoa vraćen nakon povratka spaasa")),
                audit.toString());
        m.retryFormatRevert();
        assertEquals(3, reverted.size());
    }

    @Test
    void keepsLastThreeBackups() throws Exception {
        List<String> ids = List.of("20261101-100000-aaaaaa", "20261102-100000-bbbbbb", "20261103-100000-cccccc",
                "20261104-100000-dddddd", "20261105-100000-eeeeee");
        for (String id : ids) {
            Path d = Files.createDirectories(state.resolve("upgrade").resolve(id).resolve("keys"));
            Files.writeString(d.resolve("age.key"), "k");
            Files.writeString(d.getParent().resolve("spaas.db"), "db");
        }
        Files.writeString(state.resolve("upgrade/README"), "nije direktorij");
        SelfUpgradeMarker m = marker("0.9.1");
        m.write(pending(ids.getLast()).withStatus(SelfUpgradeMarker.DONE, null, "2026-11-13T10:20:00Z"));
        m.handleStart();
        try (Stream<Path> s = Files.list(state.resolve("upgrade"))) {
            assertEquals(List.of("20261103-100000-cccccc", "20261104-100000-dddddd", "20261105-100000-eeeeee",
                    "README"), s.map(p -> p.getFileName().toString()).sorted().toList());
        }
    }

    @Test
    void noMarkerNoAttention() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        m.handleStart();
        assertTrue(m.read().isEmpty());
        assertEquals(List.of(), m.attention());
        // neispravan zapis ne ruši pokretanje
        Files.writeString(state.resolve(SelfUpgradeMarker.FILE), "{nije json");
        m.handleStart();
        assertTrue(m.read().isEmpty());
        assertNull(m.readOrNull());
        assertFalse(audit.stream().anyMatch(a -> a.contains("završena")));
    }

    /** I5: pending stariji od 15 min, a ova verzija nije {@code to}: pomoćni kontejner je prekinut. */
    @Test
    void stalePendingBecomesFailedWithAttention() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        m.write(pending("20261113-101500-aaaaaa"));
        // 5 min nakon početka: još se ne dira
        now.set(Instant.parse("2026-11-13T10:20:00Z"));
        m.handleStart();
        assertEquals(SelfUpgradeMarker.PENDING, m.read().orElseThrow().status());
        now.set(Instant.parse("2026-11-13T10:31:00Z"));
        m.handleStart();
        SelfUpgradeMarker.Marker f = m.read().orElseThrow();
        assertEquals(SelfUpgradeMarker.FAILED, f.status());
        assertTrue(f.reason().contains("prekinut"), f.reason());
        List<Attention> att = m.attention();
        assertEquals(1, att.size());
        assertEquals(SelfUpgradeMarker.KIND_FAILED, att.getFirst().kind());
        assertEquals("error", att.getFirst().severity());
        assertTrue(att.getFirst().message().contains("docs/guide/upgrade.md"), att.toString());
        assertTrue(audit.stream().anyMatch(a -> a.contains("nadogradnja spaasa prekinuta")), audit.toString());
        // nova verzija s istim zapisom: completeWhenReady ga dovršava, ne handleStart
        SelfUpgradeMarker n = marker("0.9.1");
        n.write(pending("20261113-101500-bbbbbb"));
        n.handleStart();
        assertEquals(SelfUpgradeMarker.PENDING, n.read().orElseThrow().status());
    }

    /** M1: polja koja pomoćni kontejner dopiše za vrijeme povratka formata (rollbackReady) se ne gube. */
    @Test
    void rolledBackKeepsHelperFields() throws Exception {
        SelfUpgradeMarker m = marker("0.9.0");
        SelfUpgradeMarker.Marker p = pending("20261113-101500-aaaaaa")
                .withStatus(SelfUpgradeMarker.ROLLED_BACK, "x", "2026-11-13T10:21:00Z");
        m.write(p);
        SelfUpgradeMarker slow = new SelfUpgradeMarker(state, new SpaasVersion("0.9.0", (String) null),
                (u, a, o) -> audit.add(a), head -> {
                    // pomoćni kontejner u međuvremenu upiše rollbackReady
                    m.write(new SelfUpgradeMarker.Marker(p.id(), p.from(), p.to(), p.fromImage(), p.toImage(),
                            p.headBefore(), p.backupDir(), p.status(), p.startedAt(), p.user(), p.reason(),
                            p.finishedAt(), true, null, null));
                    return true;
                }, () -> true, now::get);
        slow.handleStart();
        SelfUpgradeMarker.Marker after = m.read().orElseThrow();
        assertEquals(Boolean.TRUE, after.rollbackReady());
        assertEquals(Boolean.TRUE, after.formatReverted());
        assertEquals(Boolean.TRUE, after.handled());
    }
}
