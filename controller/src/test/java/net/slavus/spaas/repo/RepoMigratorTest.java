package net.slavus.spaas.repo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.repo.migrations.M1To2;
import net.slavus.spaas.testsupport.BareRemote;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RepoMigratorTest {

    static final String CLUSTER = """
            # ručni komentar: ostaje nakon migracije
            name: test
            baseDomain: test.local
            acmeEmail: admin@test.local
            tlsMode: internal
            edgeNode: edge
            allowServicesOnEdge: true
            """;
    static final String EDGE = """
            name: edge
            address: 127.0.0.1
            hostKey: SHA256:x
            """;
    static final String AGENT = """
            name: n1
            address: 10.0.0.2
            hostKey: SHA256:y
            mode: agent
            """;

    @TempDir Path tmp;
    BareRemote remote;
    JGitStore git;
    String seed;

    @BeforeEach
    void setUp() throws Exception {
        remote = new BareRemote(tmp);
        seed = remote.push(Map.of("cluster.yml", utf8(CLUSTER), "nodes/edge.yml", utf8(EDGE), "nodes/n1.yml",
                utf8(AGENT), "services/alfa/app.yml", utf8("name: alfa\nnode: edge\n")), "seed");
        git = new JGitStore(tmp.resolve("work"), remote.url(), null);
    }

    static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    String text(String path) {
        return new String(git.read(path).orElseThrow(), StandardCharsets.UTF_8);
    }

    RepoMigrator production() {
        return new RepoMigrator(git, List.of(new M1To2()), RepoFormat.CURRENT);
    }

    @Test
    void migratesInOneCommitWithTrailer() throws Exception {
        RepoMigrator m = production();
        assertFalse(m.done());

        RepoMigrator.MigrationResult r = m.migrate();

        assertTrue(r.migrated(), r.toString());
        assertEquals(1, r.from());
        assertEquals(2, r.to());
        assertEquals(git.head(), r.commit());
        assertEquals(remote.head(), r.commit(), "migracija je pushana");
        List<CommitInfo> log = git.log(5, null);
        assertEquals(2, log.size(), "jedan commit iznad početnog");
        assertEquals(seed, log.get(1).id());
        assertEquals("spaas: format repoa 1 → 2", log.get(0).message());
        assertEquals(CommitSource.JOB, log.get(0).source());
        assertEquals("1->2", git.trailers(r.commit()).get(RepoMigrator.TRAILER));
        assertEquals(Set.of("cluster.yml", "nodes/edge.yml"), Set.copyOf(git.changedPaths(r.commit())));

        String cluster = text("cluster.yml");
        assertTrue(cluster.startsWith(CLUSTER), "postojeći sadržaj i komentar ostaju: " + cluster);
        assertEquals(2, RepoFormat.of(RepoYaml.read(git.read("cluster.yml").orElseThrow(), ClusterConfig.class)));
        assertEquals(NodeConfig.Mode.SSH,
                RepoYaml.read(git.read("nodes/edge.yml").orElseThrow(), NodeConfig.class).mode());
        assertTrue(text("nodes/edge.yml").startsWith(EDGE));
        assertEquals(AGENT, text("nodes/n1.yml"), "node s načinom se ne dira");
        assertTrue(m.done());
        assertEquals(List.of(), m.attention());
    }

    @Test
    void startupMigratesOnTopOfRemote() throws Exception {
        // remote se pomaknuo dok kontroler nije radio: migracija ide na vrh remotea, ne na zastarjeli HEAD
        String other = remote.push(Map.of("services/beta/app.yml", utf8("name: beta\nnode: edge\n")), "izvana");
        RepoMigrator m = production();

        m.migrateOnStart();

        assertEquals(git.head(), remote.head());
        assertEquals(other, git.log(2, null).get(1).id());
        assertEquals("1->2", git.trailers(git.head()).get(RepoMigrator.TRAILER));
        assertTrue(m.done());
        // repo u trenutnom formatu: pri pokretanju se ništa ne dohvaća ni ne commita
        String head = git.head();
        m.migrateOnStart();
        assertEquals(head, git.head());
    }

    @Test
    void idempotent() {
        RepoMigrator m = production();
        String first = m.migrate().commit();

        RepoMigrator.MigrationResult again = m.migrate();

        assertFalse(again.migrated());
        assertFalse(again.failed());
        assertEquals(2, again.from());
        assertEquals(first, git.head());
        assertEquals(2, git.log(10, null).size());
    }

    /** Sintetska migracija: dopisuje svoj broj u {@code order.txt} i podiže {@code formatVersion}. */
    record Step(int from) implements RepoMigration {
        @Override
        public String title() {
            return "korak " + from;
        }

        @Override
        public void apply(MigrationContext ctx) {
            String before = ctx.read("order.txt").map(b -> new String(b, StandardCharsets.UTF_8)).orElse("");
            ctx.write("order.txt", utf8(before + from + "\n"));
            String cluster = new String(ctx.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8)
                    .replaceAll("(?m)^formatVersion:.*\\n", "");
            ctx.write("cluster.yml", utf8(cluster + "formatVersion: " + (from + 1) + "\n"));
        }
    }

    @Test
    void chainAppliesInOrder() {
        // namjerno obrnutim redom: migrator ih slaže po from()
        RepoMigrator m = new RepoMigrator(git, List.of(new Step(2), new Step(1)), 3);

        RepoMigrator.MigrationResult r = m.migrate();

        assertTrue(r.migrated(), r.toString());
        assertEquals(3, r.to());
        assertEquals("1\n2\n", text("order.txt"), "drugi korak vidi zapis prvoga, redom 1 pa 2");
        assertEquals(3, RepoFormat.read(git.read("cluster.yml").orElseThrow()));
        assertEquals(2, git.log(10, null).size(), "cijeli lanac je jedan commit");
        assertEquals("1->3", git.trailers(git.head()).get(RepoMigrator.TRAILER));
        assertEquals("spaas: format repoa 1 → 3", git.log(1, null).get(0).message());
    }

    @Test
    void failureLeavesRepoUntouched() throws Exception {
        RepoMigration broken = new RepoMigration() {
            @Override
            public int from() {
                return 1;
            }

            @Override
            public String title() {
                return "pokvarena";
            }

            @Override
            public void apply(MigrationContext ctx) {
                ctx.write("cluster.yml", utf8("formatVersion: 2\n"));
                ctx.delete("nodes/edge.yml");
                throw new IllegalStateException("namjerna greška");
            }
        };
        RepoMigrator m = new RepoMigrator(git, List.of(broken), 2);
        String head = git.head();

        RepoMigrator.MigrationResult r = m.migrate();

        assertTrue(r.failed());
        assertNull(r.commit());
        assertTrue(r.error().contains("namjerna greška"), r.error());
        assertEquals(head, git.head());
        assertEquals(head, remote.head());
        assertEquals(CLUSTER, text("cluster.yml"));
        assertEquals(EDGE, text("nodes/edge.yml"));
        assertFalse(m.done());
        List<Attention> att = m.attention();
        assertEquals(1, att.size(), att.toString());
        assertEquals(RepoMigrator.KIND_FAILED, att.get(0).kind());
        assertEquals("error", att.get(0).severity());

        // migracija bez pokvarenog koraka nakon toga prolazi i briše pažnju
        RepoMigrator ok = production();
        assertTrue(ok.migrate().migrated());
        assertEquals(List.of(), ok.attention());
    }

    /**
     * Neuspjela migracija se ne ponavlja svaki krug watchera (svaki pokušaj je lokalni commit, push i reset): ponovno
     * tek kad se HEAD promijeni ili nakon odgode koja raste.
     */
    @Test
    void failedMigrationRetriedOnlyOnNewHeadOrAfterBackoff() throws Exception {
        int[] calls = {0};
        RepoMigration broken = new RepoMigration() {
            @Override
            public int from() {
                return 1;
            }

            @Override
            public String title() {
                return "pokvarena";
            }

            @Override
            public void apply(MigrationContext ctx) {
                calls[0]++;
                throw new IllegalStateException("namjerna greška");
            }
        };
        RepoMigrator m = new RepoMigrator(git, List.of(broken), 2);
        java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
                new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.parse("2026-11-13T10:00:00Z"));
        m.clock = now::get;

        assertTrue(m.migrate().failed());
        assertEquals(1, calls[0]);
        // isti HEAD, odmah: ne ponavlja se, ali i dalje javlja grešku (pažnja ostaje)
        RepoMigrator.MigrationResult again = m.migrate();
        assertTrue(again.failed());
        assertTrue(again.error().contains("namjerna greška"), again.error());
        assertEquals(1, calls[0]);
        assertEquals(1, m.attention().size());

        // nakon odgode: ponovni pokušaj; sljedeća odgoda je dulja
        now.set(now.get().plus(RepoMigrator.RETRY_MIN));
        assertTrue(m.migrate().failed());
        assertEquals(2, calls[0]);
        now.set(now.get().plus(RepoMigrator.RETRY_MIN));
        m.migrate();
        assertEquals(2, calls[0], "druga odgoda je dvostruka");

        // novi HEAD: odmah ponovni pokušaj
        remote.push(Map.of("a.txt", utf8("a")), "netko je gurnuo");
        git.fetchAndFastForward();
        m.migrate();
        assertEquals(3, calls[0]);
    }

    @Test
    void rejectedPushLeavesRepoUntouched() throws Exception {
        RepoMigrator m = production();
        String head = git.head();
        // netko je u međuvremenu pushao: push migracije se odbija, lokalni commit se poništava
        String other = remote.push(Map.of("services/beta/app.yml", utf8("name: beta\nnode: edge\n")), "izvana");

        RepoMigrator.MigrationResult r = m.migrate();

        assertTrue(r.failed(), r.toString());
        assertEquals(other, remote.head(), "remote nema migracijski commit");
        // lokalni commit je poništen; CommitPush nakon odbijenog pusha dohvaća remote (bez migracije)
        assertTrue(git.head().equals(head) || git.head().equals(other), git.head());
        assertTrue(git.trailers(git.head()).isEmpty());
        assertEquals(CLUSTER, text("cluster.yml"));
        assertEquals(RepoMigrator.KIND_FAILED, m.attention().get(0).kind());
    }

    @Test
    void revertAfterRollbackOnlyMigrationCommits() throws Exception {
        String headBefore = git.head();
        // lanac do formata 3 (noviji od CURRENT): kao repo nakon migracije novijeg kontrolera
        RepoMigrator newer = new RepoMigrator(git, List.of(new M1To2(), new Step(2)), 3);
        assertTrue(newer.migrate().migrated());
        // kasniji commit koji ne dira iste datoteke ostaje
        git.commit(Map.of("services/alfa/compose.yml", utf8("services: {}\n")), Set.of(), "alfa: compose", "ana");
        git.push();
        String later = git.head();

        RepoMigrator old = production();
        assertTrue(old.revertAfterRollback(headBefore));

        assertEquals(CLUSTER, text("cluster.yml"));
        assertEquals(EDGE, text("nodes/edge.yml"));
        assertTrue(git.read("order.txt").isEmpty(), "datoteka koju je dodala migracija je obrisana");
        assertEquals("services: {}\n", text("services/alfa/compose.yml"));
        List<CommitInfo> log = git.log(1, null);
        assertEquals("spaas: vraćen format repoa nakon neuspjele nadogradnje", log.get(0).message());
        assertEquals(git.head(), remote.head());
        assertEquals(later, git.log(2, null).get(1).id(), "jedan commit povratka");
        assertEquals(1, RepoFormat.read(git.read("cluster.yml").orElseThrow()));
        // povratak bez migracijskih commitova nema što vratiti
        assertTrue(old.revertAfterRollback(git.head()));
        assertEquals(4, git.log(10, null).size(), "seed, migracija, compose, povratak");
    }

    /** Povratak prvo dohvaća remote: tuđi kasniji commit na remoteu ne smije dati odbijen push i trajno „samo čita“. */
    @Test
    void revertFetchesRemoteFirst() throws Exception {
        String headBefore = git.head();
        RepoMigrator newer = new RepoMigrator(git, List.of(new M1To2(), new Step(2)), 3);
        assertTrue(newer.migrate().migrated());
        // netko je u međuvremenu gurnuo na remote (lokalna kopija ga još nema)
        String foreign = remote.push(Map.of("services/alfa/compose.yml", utf8("services: {}\n")), "alfa: compose");

        assertTrue(production().revertAfterRollback(headBefore));

        assertEquals(git.head(), remote.head());
        assertEquals(foreign, git.log(2, null).get(1).id());
        assertEquals(1, RepoFormat.read(git.read("cluster.yml").orElseThrow()));
        assertEquals("services: {}\n", text("services/alfa/compose.yml"));
    }

    @Test
    void revertRefusedWhenLaterCommitsTouchSameFiles() throws Exception {
        String headBefore = git.head();
        RepoMigrator m = production();
        assertTrue(m.migrate().migrated());
        git.commit(Map.of("nodes/edge.yml", utf8(EDGE + "mode: ssh\nlabels: {zona: a}\n")), Set.of(),
                "edge: labela", "ana");
        git.push();
        String head = git.head();

        assertFalse(m.revertAfterRollback(headBefore));

        assertEquals(head, git.head());
        assertEquals(head, remote.head());
        assertTrue(text("nodes/edge.yml").contains("zona: a"));
        // nepoznat početni commit: ništa se ne vraća
        assertFalse(m.revertAfterRollback("0000000000000000000000000000000000000000"));
        assertEquals(head, git.head());
    }

    @Test
    void migrationCommitPassesFrozenCheckOnlyWhenNotFrozen() {
        // commit migracije ide kroz CommitPush: zamrznut repo (restart s novim remoteom) ga odbija bez promjene
        CommitPush.freeze("test");
        try {
            RepoMigrator m = production();
            String head = git.head();
            assertTrue(m.migrate().failed());
            assertEquals(head, git.head());
        } finally {
            CommitPush.unfreeze();
        }
        assertNotNull(production().migrate().commit());
    }

    @Test
    void textEditKeepsBytesOutsideNewKey() {
        byte[] in = utf8("a: 1 # komentar\nb:\n  - x\n");
        byte[] out = net.slavus.spaas.repo.migrations.TopLevelYaml.set(in, "formatVersion", 2);
        assertArrayEquals(utf8("a: 1 # komentar\nb:\n  - x\nformatVersion: 2\n"), out);
        byte[] replaced = net.slavus.spaas.repo.migrations.TopLevelYaml.set(utf8("formatVersion: 1\nx: y"),
                "formatVersion", 2);
        assertArrayEquals(utf8("formatVersion: 2\nx: y"), replaced);
    }
}
