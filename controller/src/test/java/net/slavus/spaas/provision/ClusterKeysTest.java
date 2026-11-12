package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.testsupport.RecordingExecutor;
import net.slavus.spaas.testsupport.TestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClusterKeysTest {

    static final String ALICE = TestKeys.PUBLIC + " alice";
    static final String FOREIGN = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFORE1GNk3yN0tFr0mSpaasXXXXXXXXXXXXXXXXXXXXX laptop";
    static final String AK = "/root/.ssh/authorized_keys";

    @TempDir Path tmp;
    NodesFixture f;
    ClusterKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        f.commit(Map.of("cluster/ssh-keys/alice.pub", ALICE + "\n"));
        f.commitScripts("n1", "n2");
        keys = new ClusterKeys(f.store, f.executors, f.jobs, f.audit, f.ops, () -> NodesFixture.KEY);
    }

    /** Čeka posao promjene (posao čita repo, pa mora završiti prije brisanja privremene mape). */
    ClusterKeys.Change done(ClusterKeys.Change c) {
        if (c.jobId() != null) NodesFixture.await(f.jobs, c.jobId());
        return c;
    }

    static String file(String... lines) {
        return String.join("\n", lines) + "\n";
    }

    void seedKeys(String node, String content) {
        f.node(node).seed(AK, content.getBytes(StandardCharsets.UTF_8));
    }

    String keysOn(String node) {
        return f.node(node).read(AK).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    static String rsa(int bits) throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(bits);
        RSAPublicKey k = (RSAPublicKey) g.generateKeyPair().getPublic();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        string(d, "ssh-rsa".getBytes(StandardCharsets.US_ASCII));
        string(d, k.getPublicExponent().toByteArray());
        string(d, k.getModulus().toByteArray());
        return "ssh-rsa " + Base64.getEncoder().encodeToString(b.toByteArray()) + " rsa@test";
    }

    static String ecdsa() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"));
        ECPublicKey k = (ECPublicKey) g.generateKeyPair().getPublic();
        byte[] q = new byte[65];
        q[0] = 4;
        copy(k.getW().getAffineX(), q, 1);
        copy(k.getW().getAffineY(), q, 33);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        string(d, "ecdsa-sha2-nistp256".getBytes(StandardCharsets.US_ASCII));
        string(d, "nistp256".getBytes(StandardCharsets.US_ASCII));
        string(d, q);
        return "ecdsa-sha2-nistp256 " + Base64.getEncoder().encodeToString(b.toByteArray());
    }

    private static void copy(BigInteger v, byte[] out, int at) {
        byte[] raw = v.toByteArray();
        int len = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - len, out, at + 32 - len, len);
    }

    private static void string(DataOutputStream d, byte[] s) throws IOException {
        d.writeInt(s.length);
        d.write(s);
    }

    @Test
    void removingClusterKeyKeepsForeignAndControlKeys() {
        String before = file(FOREIGN, "# >>> spaas", "# Ključevi klastera", NodesFixture.KEY, ALICE, "# <<< spaas",
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIAfterBlockAfterBlockAfterBlockAfterBlock00 after");
        seedKeys("n1", before);
        seedKeys("edge", before);

        ClusterKeys.Change c = keys.remove("alice", "admin");

        // jedan commit: ključ obrisan, skripte nodeova sa skriptom u gitu bez njega
        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(c.commit(), head.id());
        assertEquals(List.of("bootstrap/n1.sh", "bootstrap/n2.sh", "cluster/ssh-keys-revoked",
                "cluster/ssh-keys/alice.pub"),
                head.paths().stream().sorted().toList());
        assertNull(f.repo("cluster/ssh-keys/alice.pub"));
        String b64 = TestKeys.PUBLIC.split(" ")[1];
        assertTrue(f.repo("bootstrap/n1.sh").contains(Base64.getEncoder().encodeToString(
                BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY)).getBytes(StandardCharsets.UTF_8))));

        Job job = NodesFixture.await(f.jobs, c.jobId());
        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        for (String node : List.of("n1", "edge")) {
            String after = keysOn(node);
            assertTrue(after.startsWith(FOREIGN + "\n"), after);
            assertTrue(after.contains(NodesFixture.KEY), after);
            assertFalse(after.contains(b64), "uklonjeni ključ je ostao na " + node + ": " + after);
            assertTrue(after.contains("AfterBlockAfterBlock"), after);
            assertTrue(after.contains("# >>> spaas\n") && after.contains("# <<< spaas\n"), after);
        }
        // n2 nema bloka spaas: ništa se ne mijenja
        assertNull(keysOn("n2"));
        assertTrue(f.node("n2").writes().isEmpty());
        assertTrue(f.ops.busy("n1").isEmpty());
    }

    @Test
    void controlKeyCannotBeRemoved() {
        int before = f.commits();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> keys.remove(ClusterKeys.CONTROL, "admin"));
        assertTrue(e.getMessage().contains("spaas-control"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> keys.put(ClusterKeys.CONTROL, ALICE, "admin"));
        assertEquals(before, f.commits());
        assertTrue(keys.list().stream().anyMatch(k -> k.name().equals(ClusterKeys.CONTROL) && k.control()));
    }

    @Test
    void addingKeyRegeneratesScriptsAndDeploysToNodes() throws Exception {
        seedKeys("n1", file(FOREIGN, "# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));
        String bob = rsa(3072);

        ClusterKeys.Change c = keys.put("bob", bob, "admin");

        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(List.of("bootstrap/n1.sh", "bootstrap/n2.sh", "cluster/ssh-keys/bob.pub"),
                head.paths().stream().sorted().toList());
        // komentar ključa je ime iz repoa
        String stored = f.repo("cluster/ssh-keys/bob.pub").strip();
        assertTrue(stored.endsWith(" bob"), stored);
        assertEquals(List.of(NodesFixture.KEY, ALICE, stored), ClusterKeys.authorizedKeys(f.store, NodesFixture.KEY));
        Job job = NodesFixture.await(f.jobs, c.jobId());
        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        String after = keysOn("n1");
        assertTrue(after.startsWith(FOREIGN + "\n"));
        assertTrue(after.contains(stored + "\n# <<< spaas"), after);
        // nova SSH sesija nakon promjene
        assertTrue(f.node("n1").commands().contains("true"));
    }

    @Test
    void replacingKeyDropsOldValue() throws Exception {
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));
        String alice2 = ecdsa();
        NodesFixture.await(f.jobs, keys.put("alice", alice2, "admin").jobId());
        String after = keysOn("n1");
        assertFalse(after.contains(TestKeys.PUBLIC.split(" ")[1]), after);
        assertTrue(after.contains(alice2.split(" ")[1]), after);
    }

    @Test
    void failedNewSessionRestoresAuthorizedKeys() {
        String before = file(FOREIGN, "# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas");
        seedKeys("n1", before);
        f.node("n1").when(c -> c.equals("true"), () -> new ExecResult(255, "", "Permission denied"));

        Job job = NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());

        assertEquals(Job.FAILED, job.status());
        assertEquals(before, keysOn("n1"));
    }

    @Test
    void busyNodeSkippedInKeysJob() {
        keys.claimWait = java.time.Duration.ofMillis(50);
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));
        f.ops.claim("n1", "ažuriranje OS-a");
        Job job = NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());
        assertEquals(Job.FAILED, job.status());
        assertTrue(f.node("n1").writes().isEmpty());
        assertTrue(job.snapshot().steps().stream().anyMatch(s -> s.detail() != null
                && s.detail().contains("ažuriranje OS-a")), job.snapshot().toString());
        assertEquals("ažuriranje OS-a", f.ops.busy("n1").orElseThrow());
    }

    @Test
    void invalidKeysAndNamesRejected() throws Exception {
        int before = f.commits();
        for (String bad : List.of("", "ssh-ed25519", "ssh-dss AAAAB3NzaC1kc3MAAACBAP", "ssh-ed25519 !!!notbase64",
                "ssh-ed25519 " + Base64.getEncoder().encodeToString("garbage".getBytes(StandardCharsets.UTF_8)),
                // tip u bloku ne odgovara deklariranom
                "ssh-rsa " + TestKeys.PUBLIC.split(" ")[1],
                TestKeys.PUBLIC + " x\nssh-ed25519 AAAA injected",
                rsa(2048))) {
            assertThrows(IllegalArgumentException.class, () -> keys.put("bob", bad, "admin"), bad);
        }
        for (String name : List.of("Bob", "../x", "a b", "")) {
            assertThrows(IllegalArgumentException.class, () -> keys.put(name, ALICE, "admin"), name);
        }
        assertEquals(before, f.commits());
        // ispravni tipovi
        done(keys.put("ed", TestKeys.PUBLIC, "admin"));
        done(keys.put("ec", ecdsa(), "admin"));
        done(keys.put("rs", rsa(3072), "admin"));
        assertEquals(List.of("alice", "ec", "ed", "rs", "spaas-control"),
                keys.list().stream().map(ClusterKeys.Key::name).sorted().toList());
        assertEquals(3072, keys.list().stream().filter(k -> k.name().equals("rs")).findFirst().orElseThrow().bits());
    }

    @Test
    void removingUnknownKeyIs404() {
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> keys.remove("nema", "admin"));
    }

    @Test
    void blockIsSpaasOwnedLinesOutsideStay() {
        // blok spaas je spaasov (kao ak_merge skripte): retci u njemu koji nisu ključevi klastera se brišu,
        // a retci izvan bloka se nikad ne diraju
        RecordingExecutor n1 = f.node("n1");
        seedKeys("n1", file(FOREIGN, "# >>> spaas", NodesFixture.KEY, ALICE,
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIStrayStrayStrayStrayStrayStrayStrayStray00 stray", "# <<< spaas"));
        NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());
        assertEquals(file(FOREIGN) + BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY)), keysOn("n1"));
        assertFalse(n1.writes().isEmpty());
    }

    @Test
    void removedKeyGoneEvenWhenNodeWasBusyDuringRemoval() throws Exception {
        keys.claimWait = java.time.Duration.ofMillis(50);
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));
        f.ops.claim("n1", "ažuriranje OS-a");
        Job removal = NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());
        assertEquals(Job.FAILED, removal.status());
        f.ops.release("n1");
        // uklonjeni ključ je opozvan u repou (otisak)
        assertTrue(f.repo(ClusterKeys.REVOKED).contains(ClusterKeys.fingerprint(ALICE)), f.repo(ClusterKeys.REVOKED));

        String bob = rsa(3072);
        Job add = NodesFixture.await(f.jobs, keys.put("bob", bob, "admin").jobId());

        assertEquals(Job.OK, add.status(), add.snapshot().toString());
        String after = keysOn("n1");
        assertFalse(after.contains(TestKeys.PUBLIC.split(" ")[1]), "opozvani ključ je ostao: " + after);
        assertTrue(after.contains(bob.split(" ")[1]), after);
    }

    @Test
    void racingJobsLeaveOnlyCurrentKeys() throws Exception {
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));
        String bob = rsa(3072);
        String first = keys.remove("alice", "admin").jobId();
        String second = keys.put("bob", bob, "admin").jobId();
        assertEquals(Job.OK, NodesFixture.await(f.jobs, first).status());
        assertEquals(Job.OK, NodesFixture.await(f.jobs, second).status());
        String stored = f.repo("cluster/ssh-keys/bob.pub").strip();
        assertEquals(BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, stored)), keysOn("n1"));
    }

    @Test
    void readdingRevokedKeyUnrevokesIt() {
        done(keys.remove("alice", "admin"));
        assertTrue(f.repo(ClusterKeys.REVOKED).contains(ClusterKeys.fingerprint(ALICE)));
        done(keys.put("alice", ALICE, "admin"));
        assertFalse(f.repo(ClusterKeys.REVOKED).contains(ClusterKeys.fingerprint(ALICE)));
        assertTrue(ClusterKeys.authorizedKeys(f.store, NodesFixture.KEY).contains(ALICE));
    }

    @Test
    void revokedKeyNeverInBlockEvenIfStillInRepo() {
        // ključ vraćen u repo mimo API-ja (npr. revert commita) ostaje opozvan
        done(keys.remove("alice", "admin"));
        f.commit(Map.of("cluster/ssh-keys/alice.pub", ALICE + "\n"));
        assertEquals(List.of(NodesFixture.KEY), ClusterKeys.authorizedKeys(f.store, NodesFixture.KEY));
    }

    @Test
    void keyChangeNotBlockedByUnrenderableNode() throws Exception {
        f.commit(Map.of("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nprofiles: [nema-ga]\nos: {id: rocky, version: \"9.4\", family: rhel}\n"));
        ClusterKeys.Change c = done(keys.put("bob", rsa(3072), "admin"));
        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(List.of("bootstrap/n1.sh", "cluster/ssh-keys/bob.pub", "nodes/n2.yml"),
                head.paths().stream().sorted().toList());
        assertTrue(c.warnings().stream().anyMatch(w -> w.contains("n2")), c.warnings().toString());
    }

    @Test
    void unrenderableNodeMarkedStaleInSameCommitAndReRenderClearsIt() {
        f.commit(Map.of("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nprofiles: [nema-ga]\nos: {id: rocky, version: \"9.4\", family: rhel}\n"));

        ClusterKeys.Change c = done(keys.remove("alice", "admin"));

        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(c.commit(), head.id());
        assertTrue(head.paths().contains("nodes/n2.yml"), head.paths().toString());
        String yml = f.repo("nodes/n2.yml");
        assertTrue(yml.contains("scriptStale:"), yml);
        assertTrue(yml.contains("nema-ga"), "razlog (iz renderera) je u oznaci: " + yml);
        // ostala polja noda ostaju
        assertTrue(yml.contains("wgIp: 10.10.0.3"), yml);
        // stara skripta u gitu i dalje ima opozvani ključ, ali je označena
        assertTrue(StaleScript.revokedKeys(f.repo("bootstrap/n2.sh").getBytes(StandardCharsets.UTF_8),
                ClusterKeys.revoked(f.store)).size() == 1);
        assertFalse(f.repo("nodes/n1.yml").contains("scriptStale"));

        // popravak profila noda iscrtava skriptu iznova i miče oznaku
        ProfileService profiles = new ProfileService(f.store, f.audit, () -> NodesFixture.KEY);
        profiles.setNodeProfiles("n2", new ProfileService.NodeProfiles(List.of("db"), List.of(), null), "admin");
        String after = f.repo("nodes/n2.yml");
        assertFalse(after.contains("scriptStale"), after);
        assertTrue(after.contains("db"), after);
        assertTrue(StaleScript.revokedKeys(f.repo("bootstrap/n2.sh").getBytes(StandardCharsets.UTF_8),
                ClusterKeys.revoked(f.store)).isEmpty());
    }

    /** Ključevi korisnika koje daje {@code eligible} (null: ne mogu se izračunati) i zadnji javljeni ishod. */
    static final class StubUserKeys implements ClusterKeys.UserKeys {
        volatile Map<String, String> users = Map.of();
        volatile Map<String, String> unknown = Map.of();
        volatile Map<String, String> deployed;
        volatile Map<String, String> failures;

        @Override
        public ClusterKeys.Eligible eligible() {
            if (users == null) throw new IllegalStateException("git se ne može pročitati");
            return new ClusterKeys.Eligible(users, unknown);
        }

        @Override
        public void deployed(ClusterKeys.Outcome o, String user) {
            deployed = o.users();
            failures = o.failures();
        }
    }

    @Test
    void userKeysFollowClusterKeysAndStayOutOfScripts() throws Exception {
        StubUserKeys stub = new StubUserKeys();
        keys.userKeys(stub);
        String op = ClusterKeys.userLine(rsa(3072), "op");
        assertTrue(op.endsWith(" spaas-user:op"), op);
        stub.users = Map.of("op", op);
        seedKeys("n1", file(FOREIGN, "# >>> spaas", NodesFixture.KEY, ALICE, "# <<< spaas"));

        Job job = NodesFixture.await(f.jobs, keys.put("bob", TestKeys.PUBLIC.replace("ILm9", "ILm8"), "admin")
                .jobId());

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        String bob = f.repo("cluster/ssh-keys/bob.pub").strip();
        assertEquals(file(FOREIGN) + BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, ALICE, bob, op)),
                keysOn("n1"));
        assertFalse(BootstrapRendererTest.b64var(f.repo("bootstrap/n1.sh"), "AUTHORIZED_KEYS_B64")
                .contains("spaas-user"));
        assertEquals(Map.of("op", op), stub.deployed);
        assertEquals(Map.of(), stub.failures);
    }

    @Test
    void userKeysKeptWhenTheyCannotBeComputed() throws Exception {
        StubUserKeys stub = new StubUserKeys();
        keys.userKeys(stub);
        String op = ClusterKeys.userLine(ecdsa(), "op");
        // redak s opcijama nije redak koji upisuje spaas: ne prenosi se
        String forged = "command=\"/bin/sh\" " + TestKeys.PUBLIC + " spaas-user:x";
        // ključ korisnika jednak ključu alice (koji se ovdje opoziva) se ne prenosi ni kad prava nisu poznata
        String revokedUser = ClusterKeys.userLine(ALICE, "rev");
        seedKeys("n1", file(FOREIGN, "# >>> spaas", NodesFixture.KEY, ALICE, op, forged, revokedUser, "# <<< spaas"));
        stub.users = null;

        Job job = NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());

        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        assertEquals(file(FOREIGN) + BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, op)),
                keysOn("n1"));
        assertNull(stub.deployed, "nepoznat skup se ne javlja kao upisan");
        assertTrue(job.snapshot().log().contains("ne mogu izračunati"), job.snapshot().log());
    }

    @Test
    void unknownUserLineKeptOnlyIfMatchingGitAndNeverAdded() throws Exception {
        StubUserKeys stub = new StubUserKeys();
        keys.userKeys(stub);
        String a = ClusterKeys.userLine(ecdsa(), "ana");
        String b = ClusterKeys.userLine(ecdsa(), "ben");
        String bNew = ClusterKeys.userLine(ecdsa(), "ben");
        String c = ClusterKeys.userLine(ecdsa(), "cid");
        // ana: bez odluke, isti ključ → ostaje; ben: bez odluke, u gitu drugi ključ → uklanja se; cid: nije u
        // unknown ni granted (odbijen) → uklanja se; dan: bez odluke, nije na nodeu → ne dodaje se
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, a, b, c, "# <<< spaas"));
        stub.users = Map.of();
        stub.unknown = Map.of("ana", a, "ben", bNew, "dan", ClusterKeys.userLine(ecdsa(), "dan"));

        NodesFixture.await(f.jobs, keys.redeploy("test", "admin"));

        assertEquals(BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, ALICE, a)), keysOn("n1"));
    }

    @Test
    void revokedOrDuplicateUserKeyNotWritten() throws Exception {
        StubUserKeys stub = new StubUserKeys();
        keys.userKeys(stub);
        done(keys.remove("alice", "admin"));
        String dup = ClusterKeys.userLine(NodesFixture.KEY, "dup");
        String revoked = ClusterKeys.userLine(ALICE, "rev");
        String ok = ClusterKeys.userLine(ecdsa(), "ok");
        stub.users = Map.of("dup", dup, "rev", revoked, "ok", ok);
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, "# <<< spaas"));

        NodesFixture.await(f.jobs, keys.redeploy("test", "admin"));

        assertEquals(BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, ok)), keysOn("n1"));
        assertEquals(Map.of("ok", ok), stub.deployed);
    }

    @Test
    void userLineRejectsOptionsAndBadNames() {
        assertThrows(IllegalArgumentException.class, () -> ClusterKeys.userLine("from=\"*\" " + TestKeys.PUBLIC, "op"));
        assertThrows(IllegalArgumentException.class, () -> ClusterKeys.userLine(TestKeys.PUBLIC, "a b"));
        assertThrows(IllegalArgumentException.class, () -> ClusterKeys.userLine(TestKeys.PUBLIC, "x\nssh-rsa"));
        assertEquals(TestKeys.PUBLIC + " spaas-user:op", ClusterKeys.userLine(TestKeys.PUBLIC + " moj komentar", "op"));
    }

    @Test
    void laterKeyChangeClearsStaleMarkWhenNodeRendersAgain() throws Exception {
        f.commit(Map.of("nodes/n2.yml", "name: n2\naddress: 203.0.113.3\nhostKey: SHA256:b\nwgIp: 10.10.0.3\n"
                + "origin: spaas\nprofiles: [nema-ga]\nos: {id: rocky, version: \"9.4\", family: rhel}\n"));
        done(keys.remove("alice", "admin"));
        assertTrue(f.repo("nodes/n2.yml").contains("scriptStale"));
        // profil se pojavi mimo API-ja; sljedeća promjena ključeva iscrta skriptu i makne oznaku
        f.commit(Map.of("profiles/nema-ga.yml", "description: sad postoji\n"));

        done(keys.put("bob", rsa(3072), "admin"));

        assertFalse(f.repo("nodes/n2.yml").contains("scriptStale"), f.repo("nodes/n2.yml"));
    }
}
