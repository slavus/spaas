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
        assertEquals(List.of("bootstrap/n1.sh", "bootstrap/n2.sh", "cluster/ssh-keys/alice.pub"),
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
        keys.put("ed", TestKeys.PUBLIC, "admin");
        keys.put("ec", ecdsa(), "admin");
        keys.put("rs", rsa(3072), "admin");
        assertEquals(List.of("alice", "ec", "ed", "rs", "spaas-control"),
                keys.list().stream().map(ClusterKeys.Key::name).sorted().toList());
        assertEquals(3072, keys.list().stream().filter(k -> k.name().equals("rs")).findFirst().orElseThrow().bits());
    }

    @Test
    void removingUnknownKeyIs404() {
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> keys.remove("nema", "admin"));
    }

    @Test
    void foreignLinesNeverRemovedEvenIfInsideOldBlock() {
        // redak koji nije bio ključ klastera, a netko ga je stavio u blok, premješta se izvan bloka
        RecordingExecutor n1 = f.node("n1");
        seedKeys("n1", file("# >>> spaas", NodesFixture.KEY, ALICE, FOREIGN, "# <<< spaas"));
        NodesFixture.await(f.jobs, keys.remove("alice", "admin").jobId());
        String after = keysOn("n1");
        assertTrue(after.contains(FOREIGN), after);
        assertTrue(after.indexOf(FOREIGN) < after.indexOf("# >>> spaas"), after);
        assertFalse(n1.writes().isEmpty());
    }
}
