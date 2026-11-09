package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.provision.Profile.FileSpec;
import net.slavus.spaas.provision.Profile.Jail;
import org.junit.jupiter.api.Test;

class ProfileMergerTest {

    private static Profile p(String name, String yaml) {
        return ProfileStore.parse(name, yaml.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void laterProfileOverridesScalar() {
        Profile a = p("a", """
                autoUpdates: security
                journald: {SystemMaxUse: 500M}
                zram: {percent: 25}
                timezone: UTC
                selinux: enforcing
                """);
        Profile b = p("b", """
                autoUpdates: "off"
                journald: {SystemMaxUse: 200M}
                zram: {percent: 50}
                """);

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals("off", m.autoUpdates());
        assertEquals("200M", m.journald().get("SystemMaxUse"));
        assertEquals(50, m.zram().percent());
        // skalar koji kasniji profil ne navodi ostaje iz ranijeg
        assertEquals("UTC", m.timezone());
        assertEquals("enforcing", m.selinux());
        assertEquals("a+b", m.name());
    }

    @Test
    void packagesUnionWithoutDuplicates() {
        Profile a = p("a", """
                packages: {common: [curl, chrony], rhel: [firewalld], debian: [nftables]}
                """);
        Profile b = p("b", """
                packages: {common: [chrony, htop], rhel: [firewalld, bind-utils]}
                """);

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals(List.of("curl", "chrony", "htop"), m.packages().common());
        assertEquals(List.of("firewalld", "bind-utils"), m.packages().rhel());
        assertEquals(List.of("nftables"), m.packages().debian());
        assertEquals(List.of("curl", "chrony", "htop", "firewalld", "bind-utils"),
                m.packages().forFamily(Distro.Family.RHEL));
        assertEquals(List.of("curl", "chrony", "htop", "nftables"), m.packages().forFamily(Distro.Family.DEBIAN));
    }

    @Test
    void firewallAllowUnionAndPolicyOverride() {
        Profile a = p("a", "firewall: {policy: deny, allow: [22/tcp, 51820/udp]}\n");
        Profile b = p("b", "firewall: {allow: [80/tcp, 22/tcp]}\n");

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals(List.of("22/tcp", "51820/udp", "80/tcp"), m.firewall().allow());
        assertEquals("deny", m.firewall().policy());
    }

    @Test
    void dockerDaemonMergedDeeply() {
        Profile a = p("a", """
                dockerDaemon:
                  log-driver: local
                  log-opts: {max-size: 20m, max-file: "3"}
                """);
        Profile b = p("b", """
                dockerDaemon:
                  max-concurrent-downloads: 2
                  log-opts: {max-size: 10m}
                """);

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals("local", m.dockerDaemon().get("log-driver"));
        assertEquals(2, m.dockerDaemon().get("max-concurrent-downloads"));
        assertEquals(Map.of("max-size", "10m", "max-file", "3"), m.dockerDaemon().get("log-opts"));
        // ulazni profil se ne mijenja
        assertEquals(Map.of("max-size", "20m", "max-file", "3"), a.dockerDaemon().get("log-opts"));
    }

    @Test
    void fail2banFieldsMergedSeparately() {
        Profile a = p("a", """
                fail2ban:
                  backend: systemd
                  sshd: {maxretry: 5, findtime: 10m, bantime: 1h, bantimeIncrement: true, maxtime: 1w}
                  recidive: true
                  ignoreip: [127.0.0.1/8]
                """);
        Profile b = p("b", "fail2ban: {ignoreip: [192.0.2.10]}\n");

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals(new Jail(5, "10m", "1h", true, "1w"), m.fail2ban().sshd());
        assertTrue(m.fail2ban().recidive());
        assertEquals("systemd", m.fail2ban().backend());
        assertEquals(List.of("127.0.0.1/8", "192.0.2.10"), m.fail2ban().ignoreip());
    }

    @Test
    void jailMergedFieldByField() {
        Profile a = p("a", """
                fail2ban:
                  sshd: {maxretry: 5, findtime: 10m, bantime: 1h, bantimeIncrement: true, maxtime: 1w}
                """);
        Profile b = p("b", "fail2ban: {sshd: {maxretry: 3}}\n");
        Profile c = p("c", "fail2ban: {sshd: {bantimeIncrement: false}}\n");

        Profile m = ProfileMerger.merge(List.of(a, b, c));

        assertEquals(new Jail(3, "10m", "1h", false, "1w"), m.fail2ban().sshd());
    }

    @Test
    void recidiveFalseOverridesTrue() {
        Profile a = p("a", "fail2ban: {recidive: true}\n");
        Profile b = p("b", "fail2ban: {recidive: false}\n");
        Profile c = p("c", "fail2ban: {ignoreip: [192.0.2.1]}\n");

        assertEquals(false, ProfileMerger.merge(List.of(a, b, c)).fail2ban().recidive());
        assertEquals(true, ProfileMerger.merge(List.of(a, c)).fail2ban().recidive());
    }

    @Test
    void sshdKeysMergedCaseInsensitively() {
        Profile a = p("a", "sshd: {PermitRootLogin: prohibit-password, MaxAuthTries: \"3\"}\n");
        Profile b = p("b", "sshd: {permitrootlogin: \"no\"}\n");

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals(2, m.sshd().size(), m.sshd().toString());
        assertEquals("no", m.sshd().get("PermitRootLogin"));
        assertEquals("3", m.sshd().get("MaxAuthTries"));
    }

    @Test
    void filesReplacedByPathAndHooksUnion() {
        Profile a = p("a", """
                files:
                  - {path: /etc/a.conf, mode: "0644", content: x}
                  - {path: /etc/b.conf, mode: "0600", content: b}
                hooks: [profiles/hooks/a.sh]
                """);
        Profile b = p("b", """
                files:
                  - {path: /etc/a.conf, mode: "0640", content: y}
                hooks: [profiles/hooks/a.sh, profiles/hooks/b.sh]
                """);

        Profile m = ProfileMerger.merge(List.of(a, b));

        assertEquals(List.of(new FileSpec("/etc/a.conf", "0640", "y"), new FileSpec("/etc/b.conf", "0600", "b")),
                m.files());
        assertEquals(List.of("profiles/hooks/a.sh", "profiles/hooks/b.sh"), m.hooks());
    }

    @Test
    void mergedProfileHasNoNullCollections() {
        Profile m = ProfileMerger.merge(List.of(p("a", "{}\n")));

        assertEquals(List.of(), m.packages().common());
        assertEquals(List.of(), m.packages().rhel());
        assertEquals(Map.of(), m.dockerDaemon());
        assertEquals(Map.of(), m.sshd());
        assertEquals(Map.of(), m.sysctl());
        assertEquals(Map.of(), m.journald());
        assertEquals(List.of(), m.firewall().allow());
        assertEquals(List.of(), m.fail2ban().ignoreip());
        assertEquals(List.of(), m.files());
        assertEquals(List.of(), m.hooks());
        assertEquals(List.of(), m.basePathMountOptions());
    }
}
