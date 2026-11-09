package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.provision.Profile.FileSpec;
import net.slavus.spaas.provision.Profile.Jail;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProfileStoreTest {

    @TempDir Path tmp;
    JGitStore git;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("cluster.yml", utf8("""
                name: test
                baseDomain: test.local
                acmeEmail: admin@test.local
                dnsProvider: hetzner
                edgeNode: edge
                """));
        files.put("nodes/edge.yml", utf8("""
                address: 10.0.0.1
                sshUser: root
                hostKey: SHA256:abc
                """));
        // stari format noda (bez extraPackages i hook) mora se i dalje čitati
        files.put("nodes/db1.yml", utf8("""
                address: 10.0.0.2
                sshUser: root
                hostKey: SHA256:def
                profiles: [db, small]
                """));
        files.put("nodes/w1.yml", utf8("""
                address: 10.0.0.3
                sshUser: root
                hostKey: SHA256:ghi
                profiles: [tools, base]
                extraPackages: [postgresql-client, htop]
                hook: profiles/hooks/w1.sh
                """));
        git.commit(files, Set.of(), "init", "test");
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private ClusterState state() {
        return ClusterState.load(git);
    }

    private Profile forNode(String node) {
        ClusterState s = state();
        return ProfileStore.forNode(s, s.nodes().get(node));
    }

    @Test
    void baseIsMandatoryAndFirst() {
        Profile p = forNode("w1");

        // base prvi i samo jednom, iako ga node navodi iza tools
        assertEquals("base+tools", p.name());
        List<String> common = p.packages().common();
        assertEquals("ca-certificates", common.get(0));
        assertTrue(common.indexOf("chrony") < common.indexOf("fish"), common.toString());
        // paketi noda dolaze na kraj, bez duplikata
        assertEquals(List.of("postgresql-client"), common.subList(common.size() - 1, common.size()));
        assertEquals(1, common.stream().filter("htop"::equals).count());
        assertEquals(List.of("profiles/hooks/w1.sh"), p.hooks());
        // node bez profila dobiva samo base
        ClusterState s = state();
        NodeConfig bare = new NodeConfig("x1", "10.0.0.9", 22, "root", "SHA256:x", null, null, null,
                NodeConfig.Mode.SSH, "/services", null, null);
        assertEquals("base", ProfileStore.forNode(s, bare).name());
    }

    @Test
    void edgeAddedForEdgeNode() {
        Profile p = forNode("edge");

        assertEquals("base+edge", p.name());
        assertEquals(List.of("22/tcp", "51820/udp", "80/tcp", "443/tcp", "443/udp"), p.firewall().allow());
        assertEquals("7500000", p.sysctl().get("net.core.rmem_max"));
        assertEquals("7500000", p.sysctl().get("net.core.wmem_max"));
        // ne-edge node ne dobiva edge
        assertFalse(forNode("w1").firewall().allow().contains("80/tcp"));
    }

    @Test
    void smallSetsZramAndJournald200M() {
        Profile p = forNode("db1");

        assertEquals("base+db+small", p.name());
        assertEquals(50, p.zram().percent());
        assertEquals("200M", p.journald().get("SystemMaxUse"));
        assertEquals(2, p.dockerDaemon().get("max-concurrent-downloads"));
        // ostatak daemon.json iz base ostaje
        assertEquals("local", p.dockerDaemon().get("log-driver"));
        assertEquals(true, p.dockerDaemon().get("live-restore"));
    }

    @Test
    void builtinBaseMatchesSpec() {
        Profile b = ProfileStore.builtin("base");

        assertEquals(List.of("ca-certificates", "curl", "wireguard-tools", "fail2ban", "chrony"),
                b.packages().common());
        assertEquals(List.of("dnf-automatic", "firewalld", "policycoreutils-python-utils"), b.packages().rhel());
        // python3-systemd: fail2ban backend systemd na Debianu
        assertEquals(List.of("unattended-upgrades", "nftables", "needrestart", "python3-systemd"),
                b.packages().debian());

        assertEquals("local", b.dockerDaemon().get("log-driver"));
        assertEquals(Map.of("max-size", "20m", "max-file", "3"), b.dockerDaemon().get("log-opts"));
        assertEquals(true, b.dockerDaemon().get("live-restore"));
        assertEquals(false, b.dockerDaemon().get("userland-proxy"));
        assertEquals(4, b.dockerDaemon().size(), b.dockerDaemon().toString());

        assertEquals(Map.of(
                "PasswordAuthentication", "no",
                "KbdInteractiveAuthentication", "no",
                "PermitRootLogin", "prohibit-password",
                "MaxAuthTries", "3"), b.sshd());

        assertEquals(new Jail(5, "10m", "1h", true, "1w"), b.fail2ban().sshd());
        assertTrue(b.fail2ban().recidive());
        assertEquals("systemd", b.fail2ban().backend());
        assertTrue(b.fail2ban().ignoreip().contains(Profile.WG_SUBNET), b.fail2ban().ignoreip().toString());
        assertTrue(b.fail2ban().ignoreip().contains("{{adminIps}}"), b.fail2ban().ignoreip().toString());

        assertEquals("deny", b.firewall().policy());
        assertEquals(List.of("22/tcp", "51820/udp"), b.firewall().allow());

        assertEquals("10", b.sysctl().get("vm.swappiness"));
        assertEquals("1", b.sysctl().get("vm.overcommit_memory"));
        assertTrue(b.sysctl().containsKey("fs.inotify.max_user_watches"), b.sysctl().toString());
        assertTrue(b.sysctl().containsKey("net.core.somaxconn"), b.sysctl().toString());

        assertEquals(Map.of("SystemMaxUse", "500M"), b.journald());
        assertEquals("UTC", b.timezone());
        assertEquals("chrony", b.timeSync());
        assertEquals("security", b.autoUpdates());
        assertEquals("enforcing", b.selinux());
        assertNull(b.zram());
        assertNull(b.rootShell());
    }

    @Test
    void builtinToolsDbSmallMatchSpec() {
        Profile tools = ProfileStore.builtin("tools");
        assertEquals("fish", tools.rootShell());
        for (String pkg : List.of("fish", "htop", "btop", "ncdu", "nmon", "tmux", "iotop", "sysstat", "tcpdump",
                "lsof", "strace", "ripgrep", "tree", "unzip", "git", "smartmontools", "fd-find")) {
            assertTrue(tools.packages().common().contains(pkg), pkg);
        }
        assertTrue(tools.packages().rhel().contains("bind-utils"));
        assertTrue(tools.packages().debian().contains("dnsutils"));
        assertTrue(tools.packages().forFamily(Distro.Family.RHEL).stream().anyMatch(s -> s.startsWith("vim")));
        assertTrue(tools.packages().forFamily(Distro.Family.DEBIAN).stream().anyMatch(s -> s.startsWith("mtr")));
        FileSpec fish = tools.files().stream().filter(f -> f.path().endsWith(".fish")).findFirst().orElseThrow();
        assertTrue(fish.content().contains("abbr -a dc 'docker compose'"), fish.content());
        assertTrue(fish.content().contains("abbr -a sv "), fish.content());
        assertTrue(tools.files().stream().anyMatch(f -> f.path().contains("motd")), tools.files().toString());

        Profile db = ProfileStore.builtin("db");
        assertEquals("never", db.transparentHugepages());
        assertTrue(db.sysctl().containsKey("vm.dirty_ratio"));
        assertTrue(db.sysctl().containsKey("vm.dirty_background_ratio"));
        assertEquals(List.of("noatime"), db.basePathMountOptions());

        Profile small = ProfileStore.builtin("small");
        assertEquals(50, small.zram().percent());
        assertEquals(Map.of("SystemMaxUse", "200M"), small.journald());
        assertEquals(Map.of("max-concurrent-downloads", 2), small.dockerDaemon());
        assertEquals(List.of("zram-generator"), small.packages().rhel());
        assertEquals(List.of("systemd-zram-generator"), small.packages().debian());

        for (String name : ProfileStore.BUILTIN) {
            assertEquals(List.of(), ProfileStore.validate(ProfileStore.builtinYaml(name)), name);
        }
    }

    @Test
    void repoProfileOverridesBuiltin() {
        git.commit(Map.of("profiles/small.yml", utf8("zram: {percent: 25}\n")), Set.of(), "small", "test");

        Profile p = forNode("db1");

        assertEquals(25, p.zram().percent());
        // repo inačica zamjenjuje ugrađenu cijelu: journald 200M više ne dolazi iz small
        assertEquals("500M", p.journald().get("SystemMaxUse"));
    }

    @Test
    void unknownProfileRejected() {
        git.commit(Map.of("nodes/w2.yml", utf8("address: 10.0.0.4\nprofiles: [nepostojeci]\n")), Set.of(), "w2",
                "test");

        var e = assertThrows(IllegalArgumentException.class, () -> forNode("w2"));
        assertTrue(e.getMessage().contains("nepostojeci"), e.getMessage());
    }

    @Test
    void invalidRepoProfileRejectedWhenUsed() {
        git.commit(Map.of("profiles/db.yml", utf8("firewall: {allow: [99999/tcp]}\n")), Set.of(), "db", "test");

        var e = assertThrows(IllegalStateException.class, () -> forNode("db1"));
        assertTrue(e.getMessage().contains("profiles/db.yml"), e.getMessage());
        assertTrue(e.getMessage().contains("99999/tcp"), e.getMessage());
    }

    @Test
    void invalidProfileYamlReported() {
        List<ProfileStore.Violation> v = ProfileStore.validate(utf8("""
                packages: {common: [curl], arch: [pacman]}
                firewall: {allow: [22/tcp, 70000/tcp, 80/sctp, http]}
                files:
                  - {path: /var/lib/x.conf, content: x}
                  - {path: /etc/../root/x, content: x}
                  - {path: relativno.conf, content: x}
                  - {path: /etc/ok.conf, content: x, owner: root}
                autoUpdates: sve
                nepoznato: 1
                """));

        List<String> paths = v.stream().map(ProfileStore.Violation::path).toList();
        assertTrue(paths.contains("packages.arch"), v.toString());
        assertTrue(paths.contains("firewall.allow[1]"), v.toString());
        assertTrue(paths.contains("firewall.allow[2]"), v.toString());
        assertTrue(paths.contains("firewall.allow[3]"), v.toString());
        assertFalse(paths.contains("firewall.allow[0]"), v.toString());
        assertTrue(paths.contains("files[0].path"), v.toString());
        assertTrue(paths.contains("files[1].path"), v.toString());
        assertTrue(paths.contains("files[2].path"), v.toString());
        assertTrue(paths.contains("files[3].owner"), v.toString());
        assertTrue(paths.contains("autoUpdates"), v.toString());
        assertTrue(paths.contains("nepoznato"), v.toString());
        assertTrue(v.stream().allMatch(x -> x.message() != null && !x.message().isBlank()), v.toString());

        assertFalse(ProfileStore.validate(utf8("packages: [\n")).isEmpty());
        assertFalse(ProfileStore.validate(utf8("zram: {percent: sto}\n")).isEmpty());
        assertFalse(ProfileStore.validate(utf8("sshd: {PermitRootLogin: \"yes\\nMatch all\"}\n")).isEmpty());
        assertFalse(ProfileStore.validate(utf8("packages: {common: [\"curl; rm -rf /\"]}\n")).isEmpty());
        assertFalse(ProfileStore.validate(utf8("hooks: [/etc/x.sh]\n")).isEmpty());
        assertFalse(ProfileStore.validate(utf8("files: [{path: /etc/x, content: \"{{tajna}}\"}]\n")).isEmpty());
    }

    @Test
    void invalidNodeExtraPackagesOrHookRejected() {
        git.commit(Map.of(
                "nodes/w3.yml", utf8("address: 10.0.0.5\nextraPackages: [\"curl; rm -rf /\"]\n"),
                "nodes/w4.yml", utf8("address: 10.0.0.6\nhook: /etc/x.sh\n"),
                "nodes/w5.yml", utf8("address: 10.0.0.7\nhook: profiles/hooks/../../x.sh\n")), Set.of(), "w", "test");

        for (String node : List.of("w3", "w4", "w5")) {
            var e = assertThrows(IllegalStateException.class, () -> forNode(node), node);
            assertTrue(e.getMessage().contains(node), e.getMessage());
        }
    }

    @Test
    void duplicateKeyRejected() {
        List<ProfileStore.Violation> v = ProfileStore.validate(utf8("""
                autoUpdates: security
                autoUpdates: "off"
                """));
        assertEquals(1, v.size(), v.toString());
        assertTrue(v.get(0).message().contains("autoUpdates"), v.toString());
    }

    @Test
    void dangerousOrCaseVariantSshdKeysRejected() {
        for (String key : List.of("Match", "match", "Include", "AuthorizedKeysCommand", "authorizedkeyscommanduser",
                "ForceCommand", "Port", "ListenAddress")) {
            List<ProfileStore.Violation> v = ProfileStore.validate(utf8("sshd: {" + key + ": x}\n"));
            assertEquals(List.of("sshd." + key), v.stream().map(ProfileStore.Violation::path).toList(), key);
        }
        List<ProfileStore.Violation> v = ProfileStore.validate(utf8(
                "sshd: {PermitRootLogin: prohibit-password, permitrootlogin: \"yes\"}\n"));
        assertEquals(List.of("sshd.permitrootlogin"), v.stream().map(ProfileStore.Violation::path).toList());
        assertEquals(List.of(), ProfileStore.validate(utf8("sshd: {maxauthtries: \"3\"}\n")));
    }

    @Test
    void descriptionMustBeSingleLine() {
        assertEquals(List.of("description"), ProfileStore.validate(utf8("description: \"a\\nb\"\n")).stream()
                .map(ProfileStore.Violation::path).toList());
        assertEquals(List.of("description"), ProfileStore.validate(utf8("description: \"a\\tb\"\n")).stream()
                .map(ProfileStore.Violation::path).toList());
        assertEquals(List.of(), ProfileStore.validate(utf8("description: Mali node, 16 G\n")));
    }

    @Test
    void ignoreipParsedStrictly() {
        List<ProfileStore.Violation> v = ProfileStore.validate(utf8("""
                fail2ban:
                  ignoreip:
                    - 192.0.2.10
                    - 10.0.0.0/8
                    - 2001:db8::/32
                    - "::1"
                    - "::ffff:192.0.2.1"
                    - "{{wgSubnet}}"
                    - "{{adminIps}}"
                    - 999.1.1.1
                    - 10.0.0.0/33
                    - fe80::1/129
                    - 1:2:3:4:5:6:7:8:9
                    - 1::2::3
                    - 01.2.3.4
                    - example.com
                    - "{{node}}"
                """));
        assertEquals(List.of("fail2ban.ignoreip[7]", "fail2ban.ignoreip[8]", "fail2ban.ignoreip[9]",
                "fail2ban.ignoreip[10]", "fail2ban.ignoreip[11]", "fail2ban.ignoreip[12]", "fail2ban.ignoreip[13]",
                "fail2ban.ignoreip[14]"), v.stream().map(ProfileStore.Violation::path).toList());
        // {{adminIps}} je samo za ignoreip
        assertEquals(List.of("files[0].content"), ProfileStore.validate(utf8(
                "files: [{path: /etc/x, content: \"{{adminIps}}\"}]\n")).stream()
                .map(ProfileStore.Violation::path).toList());
    }

    @Test
    void allowedKeysListedInSortedOrder() {
        String msg = ProfileStore.validate(utf8("fail2ban: {x: 1}\n")).get(0).message();
        assertTrue(msg.contains("dopušteni: backend, ignoreip, recidive, sshd)"), msg);
    }

    @Test
    void builtinFilesForInit() {
        Map<String, byte[]> files = ProfileStore.builtinRepoFiles();

        assertEquals(Set.of("profiles/base.yml", "profiles/tools.yml", "profiles/edge.yml", "profiles/db.yml",
                "profiles/small.yml"), files.keySet());
        assertTrue(new String(files.get("profiles/base.yml"), StandardCharsets.UTF_8).contains("PermitRootLogin"));
    }
}
