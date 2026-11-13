package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.ldap.LdapClient;
import net.slavus.spaas.ldap.LdapUsers;
import net.slavus.spaas.ldap.UserAccessChanged;
import net.slavus.spaas.rbac.Grants;
import net.slavus.spaas.rbac.Rbac;
import net.slavus.spaas.rbac.RbacChanged;
import net.slavus.spaas.rbac.RbacConfig;
import net.slavus.spaas.rbac.RbacInvalidException;
import net.slavus.spaas.rbac.RbacYaml;
import net.slavus.spaas.testsupport.TestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class UserSshKeysTest {

    static final String AK = "/root/.ssh/authorized_keys";
    static final String FOREIGN = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIFORE1GNk3yN0tFr0mSpaasXXXXXXXXXXXXXXXXXXXXX laptop";
    static final String OPS = "cn=ops,ou=groups,dc=example,dc=hr";
    static final String RBAC = """
            roles:
            - {id: nodeops, name: Nodeovi na servisu, perms: [svc.view, node.manage]}
            assignments:
            - {user: admin, role: admin, scope: cluster}
            - {user: op, role: operator, scope: cluster}
            - {user: op2, role: operator, scope: cluster}
            - {user: op3, role: operator, scope: cluster}
            - {user: vi, role: viewer, scope: cluster}
            - {user: svcop, role: nodeops, scope: "service:web"}
            ldap:
              enabled: true
              url: ldaps://ldap.example.hr:636
              syncMinutes: 60
              groups:
              - {group: "cn=ops,ou=groups,dc=example,dc=hr", role: operator, scope: cluster}
            """;
    static final String RBAC_WITHOUT_OP = RBAC.replace("- {user: op, role: operator, scope: cluster}\n", "");

    @TempDir Path tmp;
    NodesFixture f;
    ClusterKeys clusterKeys;
    UserStore users;
    LdapUsers ldap;
    UserSshKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        f.commit(Map.of("cluster/rbac.yml", RBAC));
        f.commitScripts("n1", "n2");
        clusterKeys = new ClusterKeys(f.store, f.executors, f.jobs, f.audit, f.ops, () -> NodesFixture.KEY);
        clusterKeys.claimWait = Duration.ofMillis(50);
        users = new UserStore(f.ds);
        ldap = new LdapUsers(f.ds);
        keys = new UserSshKeys(f.store, f.ds, users, ldap, new UserSshKeys.Rights() {
            @Override
            public Grants grants(String user, String source, Set<String> groups) {
                return Rbac.grants(user, groups, rbac(), Map.of());
            }

            @Override
            public boolean ldapKeysAllowed() {
                return rbac().ldap().enabled() && rbac().ldap().syncMinutes() > 0;
            }
        }, clusterKeys, f.audit);
        clusterKeys.userKeys(keys);
        for (String u : List.of("op", "op2", "op3", "vi", "svcop")) {
            users.create(u, null, "lozinka-12345".toCharArray());
        }
        seed("n1", block());
        seed("edge", block());
    }

    RbacConfig rbac() {
        byte[] raw = f.store.read("cluster/rbac.yml").orElseThrow();
        try {
            return RbacYaml.parse(raw);
        } catch (RuntimeException e) {
            throw new RbacInvalidException(e.getMessage());
        }
    }

    static String block(String... extra) {
        List<String> keys = new ArrayList<>(List.of(NodesFixture.KEY));
        keys.addAll(List.of(extra));
        return FOREIGN + "\n" + BootstrapRenderer.authorizedKeysBlock(keys);
    }

    void seed(String node, String content) {
        f.node(node).seed(AK, content.getBytes(StandardCharsets.UTF_8));
    }

    String keysOn(String node) {
        return f.node(node).read(AK).map(b -> new String(b, StandardCharsets.UTF_8)).orElse(null);
    }

    static String ed25519() throws Exception {
        byte[] pub = new byte[32];
        new SecureRandom().nextBytes(pub);
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        DataOutputStream d = new DataOutputStream(b);
        byte[] type = "ssh-ed25519".getBytes(StandardCharsets.US_ASCII);
        d.writeInt(type.length);
        d.write(type);
        d.writeInt(pub.length);
        d.write(pub);
        return "ssh-ed25519 " + Base64.getEncoder().encodeToString(b.toByteArray());
    }

    static String blob(String key) {
        return key.split(" ")[1];
    }

    Job await(String jobId) {
        assertNotNull(jobId, "nije pokrenut posao upisa ključeva");
        return NodesFixture.await(f.jobs, jobId);
    }

    /** Čeka sve poslove koji rade (posao pokrenut iz događaja). */
    void settle() {
        for (Job j : f.jobs.runningJobs()) {
            if (!j.await(Duration.ofSeconds(30))) {
                StringBuilder dump = new StringBuilder("posao " + j.title() + " nije završio:\n");
                Thread.getAllStackTraces().forEach((t, st) -> {
                    dump.append(t).append('\n');
                    for (StackTraceElement e : st) dump.append("    ").append(e).append('\n');
                });
                System.out.println(dump);
                throw new AssertionError("posao nije završio: " + j.snapshot());
            }
        }
    }

    List<String> audit(String action) throws Exception {
        List<String> out = new ArrayList<>();
        try (Connection c = f.ds.getConnection(); Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT action, object, detail FROM audit ORDER BY id")) {
            while (rs.next()) {
                if (rs.getString(1).equals(action)) out.add(rs.getString(2) + "|" + rs.getString(3));
            }
        }
        return out;
    }

    /** Operater s ključem, upisan na nodeove. */
    String deployOp() throws Exception {
        String k = ed25519();
        assertEquals(Job.OK, await(keys.put("op", k + " moj laptop", "op").jobId()).status());
        assertTrue(keysOn("n1").contains(k + " spaas-user:op\n# <<< spaas"), keysOn("n1"));
        return k;
    }

    @Test
    void operatorKeyDeployedToAllNodes() throws Exception {
        String k = ed25519();
        int before = f.commits();

        UserSshKeys.Change c = keys.put("op", k + " moj laptop", "op");

        // ključ je u gitu (javni ključ), komentar je ime korisnika; skripte nodeova se ne diraju
        assertEquals(before + 1, f.commits());
        assertEquals(List.of("cluster/user-keys/op.pub"), f.store.log(1, null).get(0).paths());
        assertEquals(k + " spaas-user:op\n", f.repo("cluster/user-keys/op.pub"));
        Job job = await(c.jobId());
        assertEquals(Job.OK, job.status(), job.snapshot().toString());
        for (String node : List.of("n1", "edge")) {
            String after = keysOn(node);
            assertEquals(block(k + " spaas-user:op"), after);
        }
        // admin klastera s ključem dobiva ga također
        users.create("admin", null, "lozinka-12345".toCharArray());
        String a = ed25519();
        await(keys.put("admin", a, "admin").jobId());
        assertEquals(block(a + " spaas-user:admin", k + " spaas-user:op"), keysOn("n1"));
        assertEquals(Map.of("admin", a + " spaas-user:admin", "op", k + " spaas-user:op"), keys.eligible().granted());
        // audit bez ključeva, s korisnicima i nodeovima
        assertEquals(List.of("op|" + ClusterKeys.fingerprint(k), "admin|" + ClusterKeys.fingerprint(a)),
                audit("SSH ključ korisnika postavljen"));
        List<String> deployed = audit("SSH ključevi korisnika raspoređeni");
        assertEquals(2, deployed.size(), deployed.toString());
        assertTrue(deployed.get(0).contains("korisnici: op") && deployed.get(0).contains("edge, n1, n2"),
                deployed.toString());
        assertFalse(deployed.toString().contains(blob(k)), deployed.toString());
        // ništa novo: nema posla
        assertTrue(keys.reconcile("provjera", "admin").isEmpty());
        assertTrue(keys.withKeys().containsAll(Set.of("op", "admin")));
    }

    @Test
    void viewerKeyNotDeployed() throws Exception {
        String k = ed25519();
        UserSshKeys.Change c = keys.put("vi", k, "vi");
        assertNotNull(c.commit());
        assertNull(c.jobId(), "čitač nema node.manage: nema upisa");
        assertEquals(Map.of(), keys.eligible().granted());
        assertEquals(block(), keysOn("n1"));
        assertTrue(f.node("n1").writes().isEmpty());
    }

    @Test
    void serviceScopedOperatorNotEligible() throws Exception {
        keys.put("svcop", ed25519(), "svcop");
        assertEquals(Map.of(), keys.eligible().granted());
        assertEquals(block(), keysOn("edge"));
    }

    @Test
    void roleLossRemovesKey() throws Exception {
        String k = deployOp();

        f.commit(Map.of("cluster/rbac.yml", RBAC_WITHOUT_OP));
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        settle();

        for (String node : List.of("n1", "edge")) {
            String after = keysOn(node);
            assertEquals(block(), after, node);
            assertFalse(after.contains(blob(k)));
        }
        // ključ ostaje u gitu (vrati se s ulogom)
        assertNotNull(f.repo("cluster/user-keys/op.pub"));
        List<String> deployed = audit("SSH ključevi korisnika raspoređeni");
        assertTrue(deployed.get(deployed.size() - 1).contains("korisnici: nijedan"), deployed.toString());
    }

    @Test
    void ldapGroupLossRemovesKey() throws Exception {
        LdapClient.LdapUser ivana = new LdapClient.LdapUser("uid=ivana,ou=people,dc=example,dc=hr", "ivana", "Ivana",
                null, Set.of(OPS));
        ldap.recordLogin(ivana, Instant.now());
        String k = ed25519();
        await(keys.put("ivana", k, "ivana").jobId());
        assertTrue(keysOn("n1").contains(k + " spaas-user:ivana"), keysOn("n1"));

        // sinkronizacija koja ne uspije (LDAP ne radi) ne mijenja ldap_user ni ključeve
        assertTrue(keys.reconcile("LDAP ne radi", "spaas").isEmpty());
        assertTrue(keysOn("n1").contains(k + " spaas-user:ivana"));

        // potvrđen gubitak grupe
        ldap.refresh(new LdapClient.LdapUser(ivana.dn(), "ivana", "Ivana", null, Set.of()), Instant.now());
        keys.onAccessChanged(new UserAccessChanged(Set.of("ivana")));
        settle();
        assertEquals(block(), keysOn("n1"));
        assertEquals(block(), keysOn("edge"));
    }

    @Test
    void disabledUserKeyRemoved() throws Exception {
        String k = deployOp();
        LdapClient.LdapUser petra = new LdapClient.LdapUser("uid=petra,dc=x", "petra", null, null, Set.of(OPS));
        ldap.recordLogin(petra, Instant.now());
        String p = ed25519();
        await(keys.put("petra", p, "petra").jobId());

        users.setDisabled("op", true);
        await(keys.reconcile("korisnik onemogućen", "admin").orElse(null));
        assertEquals(block(p + " spaas-user:petra"), keysOn("n1"));
        assertFalse(keysOn("edge").contains(blob(k)));

        // LDAP korisnik kojeg je sinkronizacija potvrđeno onemogućila
        ldap.disable("petra", Instant.now());
        await(keys.reconcile("LDAP korisnik onemogućen", "spaas").orElse(null));
        assertEquals(block(), keysOn("n1"));
    }

    @Test
    void nodeWithoutSpaasBlockUntouched() throws Exception {
        seed("n2", FOREIGN + "\n");
        deployOp();
        assertEquals(FOREIGN + "\n", keysOn("n2"));
        assertTrue(f.node("n2").writes().isEmpty());
        // ni pri uklanjanju
        f.commit(Map.of("cluster/rbac.yml", RBAC_WITHOUT_OP));
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        settle();
        assertEquals(FOREIGN + "\n", keysOn("n2"));
        assertTrue(f.node("n2").writes().isEmpty());
    }

    @Test
    void failedRemovalRaisesAttention() throws Exception {
        String k = deployOp();
        f.unreachable.add("n1");

        f.commit(Map.of("cluster/rbac.yml", RBAC_WITHOUT_OP));
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        settle();

        // edge je očišćen, n1 nije dostupan: pažnja, bez prekida posla za ostale nodeove
        assertEquals(block(), keysOn("edge"));
        assertTrue(keysOn("n1").contains(blob(k)));
        List<NodeAttention.Issue> issues = keys.attention("n1");
        assertEquals(1, issues.size(), issues.toString());
        assertEquals(UserSshKeys.PENDING, issues.get(0).kind());
        assertEquals("error", issues.get(0).severity());
        assertTrue(issues.get(0).message().contains("op"), issues.get(0).message());
        assertFalse(issues.get(0).message().contains(blob(k)));
        assertEquals(List.of(), keys.attention("edge"));
        assertTrue(audit("SSH ključevi korisnika raspoređeni").getLast().contains("nije uspjelo: n1"));

        // sljedeće usklađivanje (npr. svaki sat) ponovno pokušava i miče pažnju
        f.unreachable.remove("n1");
        assertEquals(Job.OK, await(keys.reconcile("ponovni pokušaj", "spaas").orElse(null)).status());
        assertEquals(block(), keysOn("n1"));
        assertEquals(List.of(), keys.attention("n1"));
        assertTrue(keys.reconcile("ponovni pokušaj", "spaas").isEmpty());

        // pažnja je i u popisu pažnje noda
        NodeAttention attention = new NodeAttention(f.store, new ProfileDriftService(f.store, f.executors, f.jobs,
                f.audit, f.ds, f.ops, () -> NodesFixture.KEY), new net.slavus.spaas.wg.WireguardService(f.store,
                f.executors, f.audit), List.of());
        attention.userKeys = n -> List.of(new NodeAttention.Issue(UserSshKeys.PENDING, "error", "x"));
        assertTrue(attention.issues("n2").stream().anyMatch(i -> i.kind().equals(UserSshKeys.PENDING)));
    }

    @Test
    void bootstrapScriptHasNoUserKeys() throws Exception {
        String scriptBefore = f.repo("bootstrap/n1.sh");
        String k = deployOp();
        assertEquals(scriptBefore, f.repo("bootstrap/n1.sh"));

        // promjena ključeva klastera iscrtava skripte bez ključa korisnika, a na nodeu ga ostavlja
        String bob = ed25519() + " bob";
        await(clusterKeys.put("bob", bob, "admin").jobId());
        String script = f.repo("bootstrap/n1.sh");
        List<String> cluster = ClusterKeys.authorizedKeys(f.store, NodesFixture.KEY);
        assertEquals(2, cluster.size());
        assertTrue(script.contains(Base64.getEncoder().encodeToString(
                BootstrapRenderer.authorizedKeysBlock(cluster).getBytes(StandardCharsets.UTF_8))));
        assertFalse(BootstrapRendererTest.b64var(script, "AUTHORIZED_KEYS_B64").contains("spaas-user"));
        assertEquals(FOREIGN + "\n" + BootstrapRenderer.authorizedKeysBlock(List.of(NodesFixture.KEY, cluster.get(1),
                k + " spaas-user:op")), keysOn("n1"));
    }

    @Test
    void revokedClusterKeyStillExcluded() throws Exception {
        String alice = TestKeys.PUBLIC + " alice";
        await(clusterKeys.put("alice", alice, "admin").jobId());
        await(clusterKeys.remove("alice", "admin").jobId());

        // opozvan ključ klastera se ne može postaviti kao ključ korisnika
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> keys.put("op", TestKeys.PUBLIC, "op"));
        assertTrue(e.getMessage().contains("opozvan"), e.getMessage());
        // ni ključ klastera ni tuđi ključ
        assertThrows(IllegalArgumentException.class, () -> keys.put("op", NodesFixture.KEY, "op"));

        // ni kad dođe u git mimo API-ja
        f.commit(Map.of("cluster/user-keys/op.pub", TestKeys.PUBLIC + " spaas-user:op\n"));
        assertEquals(Map.of(), keys.eligible().granted());
        keys.reconcile("git", "spaas").ifPresent(this::await);
        assertFalse(keysOn("n1").contains(blob(TestKeys.PUBLIC)), keysOn("n1"));
    }

    @Test
    void invalidRbacKeepsUserKeys() throws Exception {
        String k = deployOp();
        f.commit(Map.of("cluster/rbac.yml", "assignments: [nije: ispravno\n"));

        // prava se ne mogu izračunati: nema posla, a upis ključeva klastera čuva retke korisnika
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        assertTrue(keys.reconcile("rbac neispravan", "spaas").isEmpty());
        String bob = ed25519() + " bob";
        assertEquals(Job.OK, await(clusterKeys.put("bob", bob, "admin").jobId()).status());
        assertTrue(keysOn("n1").contains(bob.substring(0, bob.length() - 4)), keysOn("n1"));
        assertTrue(keysOn("n1").contains(k + " spaas-user:op"), keysOn("n1"));
        assertTrue(keysOn("edge").contains(k + " spaas-user:op"), keysOn("edge"));
    }

    @Test
    void invalidKeysRefused() throws Exception {
        int before = f.commits();
        for (String bad : List.of("", "command=\"/bin/sh\" " + TestKeys.PUBLIC, TestKeys.PUBLIC + "\n" + FOREIGN,
                "ssh-dss AAAAB3NzaC1kc3MAAACBAP", ClusterKeysTest.rsa(2048))) {
            assertThrows(IllegalArgumentException.class, () -> keys.put("op", bad, "op"), bad);
        }
        for (String user : List.of("breakglass", "spaas", "../x")) {
            assertThrows(IllegalArgumentException.class, () -> keys.put(user, TestKeys.PUBLIC, "admin"), user);
        }
        assertEquals(before, f.commits());
    }

    @Test
    void removedKeyLeavesNodes() throws Exception {
        String k = deployOp();
        UserSshKeys.Change c = keys.remove("op", "op");
        assertNull(f.repo("cluster/user-keys/op.pub"));
        await(c.jobId());
        assertEquals(block(), keysOn("n1"));
        assertEquals(List.of("op|null"), audit("SSH ključ korisnika uklonjen"));
        assertThrows(jakarta.ws.rs.NotFoundException.class, () -> keys.remove("op", "op"));
        assertFalse(keysOn("edge").contains(blob(k)));
    }

    @Test
    void scriptRunRemovedKeysRestoredHourly() throws Exception {
        String k = deployOp();
        // ručno pokrenuta skripta noda zamjenjuje blok bez ključeva korisnika
        seed("n1", block());
        keys.hourly();
        assertEquals(block(k + " spaas-user:op"), keysOn("n1"));
    }

    /** Repo u novijem formatu (kontroler samo čita): satni upis ključeva ne dira nodeove. */
    @Test
    void hourlySkippedWhileRepoFormatNewer() throws Exception {
        String k = deployOp();
        seed("n1", block());
        String cluster = new String(f.store.read("cluster.yml").orElseThrow(), StandardCharsets.UTF_8)
                .replaceAll("(?m)^formatVersion:.*\\n", "") + "formatVersion: 3\n";
        net.slavus.spaas.change.RepoLock.run(() -> net.slavus.spaas.change.CommitPush.runFormatChange(f.store,
                f.store.head(),
                Map.of("cluster.yml", cluster.getBytes(StandardCharsets.UTF_8)), java.util.Set.of(), "noviji", "test",
                Map.of()));
        keys.hourly();
        assertEquals(block(), keysOn("n1"));
        assertFalse(keysOn("n1").contains(blob(k)));
    }

    // ---- fix round 1 ----

    @Test
    void scriptRunRemovedKeysRestoredImmediately() throws Exception {
        String k = deployOp();
        // primjena profila / pregazi drift / korak keys: skripta je zamijenila blok bez ključeva korisnika
        seed("n1", block());
        assertTrue(keys.reconcile("bez promjene u bazi", "spaas").isEmpty(), "bez forget bi upis izostao");
        keys.scriptRan("n1");
        settle();
        assertEquals(block(k + " spaas-user:op"), keysOn("n1"));
    }

    @Test
    void scriptRanHooksCallUserKeys() throws Exception {
        List<String> ran = new ArrayList<>();
        ProfileDriftService drift = new ProfileDriftService(f.store, f.executors, f.jobs, f.audit, f.ds, f.ops,
                () -> NodesFixture.KEY);
        drift.scriptRan = ran::add;
        NodesFixture.await(f.jobs, drift.startApply("n1", "admin"));
        assertEquals(List.of("n1"), ran);
    }

    @Test
    void rbacInvalidStillRemovesDisabledAndDeletedKeys() throws Exception {
        String k1 = ed25519();
        String k2 = ed25519();
        String k3 = ed25519();
        keys.put("op", k1, "op");
        keys.put("op2", k2, "op2");
        await(keys.put("op3", k3, "op3").jobId());
        settle();
        assertEquals(block(k1 + " spaas-user:op", k2 + " spaas-user:op2", k3 + " spaas-user:op3"), keysOn("n1"));

        f.commit(Map.of("cluster/rbac.yml", "assignments: [nije: ispravno\n"));
        // potvrđeni gubitci: ključ obrisan, račun onemogućen; op3 je bez odluke (rbac.yml) i ostaje
        keys.remove("op", "op");
        users.setDisabled("op2", true);
        keys.reconcile("onemogućen", "admin").ifPresent(this::await);
        settle();

        for (String node : List.of("n1", "edge")) {
            assertEquals(block(k3 + " spaas-user:op3"), keysOn(node), node);
        }
        // bez odluke se ne dodaje: op3 nije na novom nodeu s blokom
        assertEquals(Map.of("op3", k3 + " spaas-user:op3"), keys.eligible().unknown());
        assertEquals(Map.of(), keys.eligible().granted());
    }

    @Test
    void ldapKeysOnlyWithPeriodicSync() throws Exception {
        ldap.recordLogin(new LdapClient.LdapUser("uid=ivana,dc=x", "ivana", "Ivana", null, Set.of(OPS)),
                Instant.now());
        String k = ed25519();
        await(keys.put("ivana", k, "ivana").jobId());
        assertTrue(keysOn("n1").contains(k + " spaas-user:ivana"));
        assertTrue(keys.clusterAttention().isEmpty());
        assertFalse(keys.ldapSyncOff("ivana"));

        // sinkronizacija isključena (samo pri prijavi): ključ se uklanja, novi se ne može postaviti, pažnja klastera
        f.commit(Map.of("cluster/rbac.yml", RBAC.replace("syncMinutes: 60", "syncMinutes: 0")));
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        settle();
        assertEquals(block(), keysOn("n1"));
        assertThrows(UserSshKeys.LdapSyncOffException.class, () -> keys.put("ivana", ed25519(), "ivana"));
        assertTrue(keys.ldapSyncOff("ivana"));
        List<net.slavus.spaas.change.Attention> att = keys.clusterAttention();
        assertEquals(1, att.size());
        assertEquals(UserSshKeys.LDAP_SYNC_OFF, att.get(0).kind());
        assertTrue(att.get(0).message().contains("ivana"), att.get(0).message());
        // lokalni korisnik nije pogođen
        String o = deployOp();
        assertTrue(keysOn("edge").contains(o + " spaas-user:op"));
    }

    @Test
    void retriedPutOfSameKeyStillReconciles() throws Exception {
        f.unreachable.add("n1");
        String k = ed25519();
        settleJob(keys.put("op", k, "op").jobId());
        assertFalse(keysOn("n1").contains(blob(k)));
        // novi node bez zapisa čiji prvi upis ne uspije: na njemu nema čega ukloniti, nema pažnje
        assertEquals(List.of(), keys.attention("n1"));
        f.unreachable.remove("n1");

        UserSshKeys.Change c = keys.put("op", k, "op");
        assertNotNull(c.jobId(), "isti ključ ponovno: commita nema, ali usklađivanje radi");
        await(c.jobId());
        assertEquals(block(k + " spaas-user:op"), keysOn("n1"));
    }

    void settleJob(String id) {
        if (id != null) NodesFixture.await(f.jobs, id);
    }

    @Test
    void nodeWithoutBlockGetsSkippedAttention() throws Exception {
        deployOp();
        List<NodeAttention.Issue> n2 = keys.attention("n2");
        assertEquals(1, n2.size(), n2.toString());
        assertEquals(UserSshKeys.SKIPPED, n2.get(0).kind());
        assertTrue(n2.get(0).message().contains("op"), n2.get(0).message());
        assertEquals(List.of(), keys.attention("n1"));
        assertTrue(audit("SSH ključevi korisnika raspoređeni").get(0).contains("bez bloka spaas: n2"));
    }

    @Test
    void auditListsAddedAndRemoved() throws Exception {
        deployOp();
        assertTrue(audit("SSH ključevi korisnika raspoređeni").get(0).contains("dodani: op; uklonjeni: nijedan"),
                audit("SSH ključevi korisnika raspoređeni").toString());
        f.commit(Map.of("cluster/rbac.yml", RBAC_WITHOUT_OP));
        keys.onRbacChanged(new RbacChanged(f.store.head()));
        settle();
        assertTrue(audit("SSH ključevi korisnika raspoređeni").getLast().contains("dodani: nijedan; uklonjeni: op"),
                audit("SSH ključevi korisnika raspoređeni").toString());
    }

    @Test
    void hourlyDoesNotWaitForBusyNode() throws Exception {
        String k = deployOp();
        seed("edge", block());
        clusterKeys.claimWait = Duration.ofSeconds(30);
        f.ops.claim("n1", "ažuriranje OS-a");
        long t0 = System.nanoTime();
        keys.hourly();
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toSeconds() < 5, "satni upis ne čeka zauzeti node");
        assertEquals(block(k + " spaas-user:op"), keysOn("edge"));
        f.ops.release("n1");
    }

    @Test
    void driftCheckReportsUnexpectedUserLines() throws Exception {
        String k = deployOp();
        String stray = ed25519() + " spaas-user:bivsi";
        String forged = "command=\"/bin/sh\" " + ed25519() + " spaas-user:op";
        seed("n1", block(k + " spaas-user:op", stray, forged));
        ProfileDriftService drift = new ProfileDriftService(f.store, f.executors, f.jobs, f.audit, f.ds, f.ops,
                () -> NodesFixture.KEY);
        drift.allowedUserLines = keys::allowedLines;

        List<ProfileDriftService.Item> items = drift.userKeyDrift(f.node("n1"));

        assertEquals(2, items.size(), items.toString());
        assertTrue(items.stream().allMatch(i -> i.step().equals("keys") && i.drift()));
        assertTrue(items.get(0).item().endsWith("spaas-user:bivsi"), items.toString());
        // bez poznatog skupa nema usporedbe
        drift.allowedUserLines = java.util.Optional::empty;
        assertEquals(List.of(), drift.userKeyDrift(f.node("n1")));
    }

    @Test
    void driftSuppressedWhileUserKeysRedeployPending() throws Exception {
        String k = deployOp();
        seed("n1", block(k + " spaas-user:op", ed25519() + " spaas-user:bivsi"));
        ProfileDriftService drift = new ProfileDriftService(f.store, f.executors, f.jobs, f.audit, f.ds, f.ops,
                () -> NodesFixture.KEY);
        drift.allowedUserLines = keys::allowedLines;
        drift.userKeysPending = clusterKeys::redeployPending;
        assertFalse(clusterKeys.redeployPending());
        assertEquals(1, drift.userKeyDrift(f.node("n1")).size());

        // upis ključeva čeka zauzeti node: dok traje, blok na nodeu još ne prati git
        clusterKeys.claimWait = Duration.ofSeconds(30);
        f.ops.claim("n1", "ažuriranje OS-a");
        String id = clusterKeys.redeploy("test", "ana");
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!clusterKeys.redeployPending() && System.nanoTime() < until) Thread.sleep(10);
        assertTrue(clusterKeys.redeployPending());
        assertEquals(List.of(), drift.userKeyDrift(f.node("n1")));

        f.ops.release("n1");
        assertTrue(f.jobs.get(id).orElseThrow().await(Duration.ofSeconds(30)));
        assertFalse(clusterKeys.redeployPending());
    }
}
