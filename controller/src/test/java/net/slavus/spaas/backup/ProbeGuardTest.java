package net.slavus.spaas.backup;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import org.junit.jupiter.api.Test;

class ProbeGuardTest {

    static final String WG = "10.10.0.0/24";
    static final BackupTarget CURRENT = new BackupTarget("sftp", "sftp://u1@10.0.0.9:2222/spaas", null, false,
            "ssh-ed25519 AAAA", List.of("backup.lan"));

    /** Razrješavanje bez DNS-a: samo zadana imena, IP literali kao takvi. */
    static final ProbeGuard.Resolver FAKE = host -> {
        Map<String, String[]> names = Map.of(
                "example.org", new String[] {"93.184.216.34"},
                "rebind.example", new String[] {"93.184.216.34", "192.168.1.10"},
                "v6.example", new String[] {"2606:4700::1111"});
        String[] ips = names.get(host);
        if (ips == null) {
            if (host.matches("[0-9.]+") || host.contains(":")) {
                return new InetAddress[] {InetAddress.getByName(host)};
            }
            throw new UnknownHostException(host);
        }
        List<InetAddress> out = new ArrayList<>();
        for (String ip : ips) out.add(InetAddress.getByName(ip));
        return out.toArray(InetAddress[]::new);
    };

    static String check(String host, int port) {
        return ProbeGuard.check(host, port, CURRENT, CURRENT.probeAllow(), WG, FAKE);
    }

    static void refused(String host, int port) {
        ValidationException e = assertThrows(ValidationException.class, () -> check(host, port), host + ":" + port);
        assertEquals(ProbeGuard.CODE, e.violations().getFirst().code());
    }

    @Test
    void probeGuard() {
        refused("127.0.0.1", 22);
        refused("10.0.0.5", 22);
        refused("169.254.169.254", 80);
        refused("169.254.169.254", 22);
        refused("1.1.1.1", 5432);
        refused("example.org", 5432);
        // trenutni cilj i host iz probeAllow prolaze, i na nejavnoj adresi i drugom portu
        assertEquals("10.0.0.9", check("10.0.0.9", 2222));
        assertEquals("backup.lan", check("backup.lan", 2222));
        assertEquals("BACKUP.lan.", check("BACKUP.lan.", 22));
        // javni host: proba ide na razriješenu adresu
        assertEquals("93.184.216.34", check("example.org", 22));
        assertEquals("1.1.1.1", check("1.1.1.1", 23));
    }

    @Test
    void internalRangesRefused() {
        for (String ip : List.of("0.0.0.0", "100.64.1.1", "100.127.255.254", "172.16.0.1", "192.168.0.1",
                "224.0.0.1", "255.255.255.255", "10.10.0.7", "::1", "fd00::1", "fe80::1", "::ffff:127.0.0.1",
                "64:ff9b::a00:1")) {
            refused(ip, 22);
        }
        refused("host.docker.internal", 22);
        refused("localhost", 22);
        refused("rebind.example", 22);
        refused("nepoznat.example", 22);
        // isti port trenutnog cilja na drugom hostu ne vrijedi
        refused("10.0.0.8", 2222);
    }

    @Test
    void wgSubnetRefusedEvenWhenPublic() {
        ValidationException e = assertThrows(ValidationException.class,
                () -> ProbeGuard.check("8.8.8.8", 22, null, List.of(), "8.8.8.0/24", FAKE));
        assertEquals(ProbeGuard.CODE, e.violations().getFirst().code());
        assertEquals("2606:4700:0:0:0:0:0:1111", ProbeGuard.check("v6.example", 22, null, null, null, FAKE));
    }

    @Test
    void probeUsesGuardedAddress() throws Exception {
        List<String> asked = new ArrayList<>();
        assertThrows(ValidationException.class, () -> BackupTargetService.probeSftp("sftp://u@127.0.0.1:22/x",
                (h, p) -> {
                    asked.add(h);
                    return null;
                }, (h, p) -> ProbeGuard.check(h, p, null, List.of(), WG, FAKE)));
        assertEquals(List.of(), asked);
    }

    /** Proba git remotea: trenutni remote, git.probeAllow, inače javni host na 22/443/2222 (razriješena adresa). */
    @Test
    void gitProbeGuard() {
        java.util.function.BiFunction<String, Integer, String> git = (h, p) -> ProbeGuard.checkGit(h, p,
                "git.lan", 2200, List.of("gitea.lan"), WG, FAKE);
        assertEquals("git.lan", git.apply("git.lan", 2200));
        assertEquals("gitea.lan", git.apply("gitea.lan", 3022));
        assertEquals("93.184.216.34", git.apply("example.org", 443));
        assertEquals("93.184.216.34", git.apply("example.org", 2222));
        for (var bad : List.of(Map.entry("example.org", 8080), Map.entry("10.0.0.5", 22), Map.entry("127.0.0.1", 22),
                Map.entry("rebind.example", 22), Map.entry("git.lan", 22))) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> git.apply(bad.getKey(), bad.getValue()), bad.toString());
            assertEquals(ProbeGuard.CODE, e.violations().getFirst().code());
        }
    }
}
