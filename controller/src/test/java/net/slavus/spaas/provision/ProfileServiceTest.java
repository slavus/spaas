package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.CommitInfo;
import net.slavus.spaas.repo.NodeConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProfileServiceTest {

    @TempDir Path tmp;
    NodesFixture f;
    ProfileService svc;

    @BeforeEach
    void setUp() throws Exception {
        f = new NodesFixture(tmp);
        f.commitScripts("n1", "n2");
        svc = new ProfileService(f.store, f.audit, () -> NodesFixture.KEY);
    }

    static byte[] yaml(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    String rendered(String node) {
        ClusterState state = ClusterState.load(f.store);
        NodeConfig n = state.nodes().get(node);
        return BootstrapRenderer.forNode(state, n, Distro.family(n), ClusterKeys.authorizedKeys(f.store,
                NodesFixture.KEY), true);
    }

    @Test
    void profileEditRegeneratesAffectedNodeScriptsInOneCommit() {
        String n2Before = f.repo("bootstrap/n2.sh");
        int before = f.commits();

        String commit = svc.putProfile("tools", yaml("description: Alati\npackages:\n  common: [jq]\n"), "admin");

        assertEquals(before + 1, f.commits());
        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(commit, head.id());
        assertEquals(List.of("bootstrap/n1.sh", "profiles/tools.yml"), head.paths().stream().sorted().toList());
        assertTrue(f.repo("bootstrap/n1.sh").contains("'jq'"), "novi paket nije u skripti n1");
        assertEquals(rendered("n1"), f.repo("bootstrap/n1.sh"));
        assertEquals(n2Before, f.repo("bootstrap/n2.sh"));
    }

    @Test
    void baseEditRegeneratesEveryNodeWithScript() {
        String base = new String(ProfileStore.builtinYaml("base"), StandardCharsets.UTF_8)
                .replace("journald:\n  SystemMaxUse: 500M", "journald:\n  SystemMaxUse: 400M");
        svc.putProfile("base", yaml(base), "admin");
        CommitInfo head = f.store.log(1, null).get(0);
        // edge nema skriptu u gitu (preuzeti server), pa se ne stvara
        assertEquals(List.of("bootstrap/n1.sh", "bootstrap/n2.sh", "profiles/base.yml"),
                head.paths().stream().sorted().toList());
    }

    @Test
    void invalidProfileRejectedWithViolations() {
        int before = f.commits();
        ValidationException e = assertThrows(ValidationException.class,
                () -> svc.putProfile("tools", yaml("packages:\n  common: [\"rm -rf\"]\nunknown: 1\n"), "admin"));
        assertEquals(2, e.violations().size(), e.violations().toString());
        assertTrue(e.violations().stream().anyMatch(v -> v.message().contains("packages.common[0]")));
        assertEquals(before, f.commits());
    }

    @Test
    void profileNameMustMatchAndBeValid() {
        assertThrows(IllegalArgumentException.class, () -> svc.putProfile("Bad_Name", yaml("{}"), "admin"));
        assertThrows(ValidationException.class, () -> svc.putProfile("tools", yaml("name: db\n"), "admin"));
    }

    @Test
    void baseMustKeepSshdHardeningAndDeny() {
        String weak = new String(ProfileStore.builtinYaml("base"), StandardCharsets.UTF_8)
                .replace("PasswordAuthentication: \"no\"", "PasswordAuthentication: \"yes\"");
        ValidationException e = assertThrows(ValidationException.class,
                () -> svc.putProfile("base", yaml(weak), "admin"));
        assertTrue(e.getMessage().contains("PasswordAuthentication"), e.getMessage());
        String open = new String(ProfileStore.builtinYaml("base"), StandardCharsets.UTF_8)
                .replace("policy: deny", "policy: allow");
        assertThrows(ValidationException.class, () -> svc.putProfile("base", yaml(open), "admin"));
    }

    @Test
    void baseCannotBeDeleted() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.deleteProfile("base", "admin"));
        assertTrue(e.getMessage().contains("base"), e.getMessage());
    }

    @Test
    void profileInUseCannotBeDeleted() {
        svc.putProfile("tools", yaml("packages:\n  common: [jq]\n"), "admin");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.deleteProfile("tools", "admin"));
        assertTrue(e.getMessage().contains("n1"), e.getMessage());
        svc.putProfile("custom", yaml("packages:\n  common: [jq]\n"), "admin");
        svc.deleteProfile("custom", "admin");
        assertEquals(null, f.repo("profiles/custom.yml"));
    }

    @Test
    void setNodeProfilesRegeneratesScript() {
        int before = f.commits();

        svc.setNodeProfiles("n2", new ProfileService.NodeProfiles(List.of("tools"), List.of("htop", "jq"), null),
                "admin");

        assertEquals(before + 1, f.commits());
        CommitInfo head = f.store.log(1, null).get(0);
        assertEquals(List.of("bootstrap/n2.sh", "nodes/n2.yml"), head.paths().stream().sorted().toList());
        NodeConfig n2 = ClusterState.load(f.store).nodes().get("n2");
        assertEquals(List.of("tools"), n2.profiles());
        assertEquals(List.of("htop", "jq"), n2.extraPackages());
        // ostala polja noda ostaju
        assertEquals("10.10.0.3", n2.wgIp());
        assertEquals("rhel", n2.os().family());
        assertTrue(f.repo("bootstrap/n2.sh").contains("'jq'"));
        assertEquals(rendered("n2"), f.repo("bootstrap/n2.sh"));
    }

    @Test
    void setNodeProfilesValidates() {
        int before = f.commits();
        assertThrows(IllegalArgumentException.class, () -> svc.setNodeProfiles("n2",
                new ProfileService.NodeProfiles(List.of("nema-ga"), null, null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> svc.setNodeProfiles("n2",
                new ProfileService.NodeProfiles(List.of(), List.of("a;b"), null), "admin"));
        assertThrows(IllegalArgumentException.class, () -> svc.setNodeProfiles("n2",
                new ProfileService.NodeProfiles(List.of(), List.of(), "/etc/passwd"), "admin"));
        assertEquals(before, f.commits());
    }

    @Test
    void adoptedNodeWithoutScriptGetsNoScript() {
        svc.setNodeProfiles("edge", new ProfileService.NodeProfiles(List.of("tools"), null, null), "admin");
        assertEquals(null, f.repo("bootstrap/edge.sh"));
        assertEquals(List.of("tools"), ClusterState.load(f.store).nodes().get("edge").profiles());
    }

    @Test
    void listShowsBuiltinsAndUsage() {
        svc.putProfile("custom", yaml("packages:\n  common: [jq]\n"), "admin");
        Map<String, ProfileService.ProfileInfo> byName = new java.util.HashMap<>();
        svc.list().forEach(p -> byName.put(p.name(), p));
        assertTrue(byName.get("base").builtin());
        assertFalse(byName.get("custom").builtin());
        assertEquals(List.of("edge", "n1", "n2"), byName.get("base").usedBy());
        assertEquals(List.of("n1"), byName.get("tools").usedBy());
        assertTrue(new String(svc.yaml("custom"), StandardCharsets.UTF_8).contains("jq"));
    }

    @Test
    void nodeWithScriptButNoFamilyIsReportedNotSkipped() {
        f.commit(Map.of("nodes/n1.yml", "name: n1\naddress: 203.0.113.2\nhostKey: SHA256:a\nwgIp: 10.10.0.2\n"
                + "origin: spaas\nprofiles: [tools]\n"));
        int before = f.commits();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> svc.putProfile("tools", yaml("packages:\n  common: [jq]\n"), "admin"));
        assertTrue(e.getMessage().contains("n1") && e.getMessage().contains("os.family"), e.getMessage());
        assertEquals(before, f.commits());
    }
}
