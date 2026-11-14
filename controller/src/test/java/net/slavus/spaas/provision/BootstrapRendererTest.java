package net.slavus.spaas.provision;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.provision.Distro.Family;
import net.slavus.spaas.provision.Profile.Fail2ban;
import net.slavus.spaas.provision.Profile.FileSpec;
import net.slavus.spaas.provision.Profile.Firewall;
import net.slavus.spaas.provision.Profile.Jail;
import net.slavus.spaas.provision.Profile.Packages;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoYaml;
import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BootstrapRendererTest {

    static final String KEY = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIGq0c9yQK0lF7mYw6X3x0o1H7lYfX1m8bQd3wqk2c0Zp "
            + "spaas-control";
    static final List<String> KEYS = List.of(KEY);

    @TempDir Path tmp;

    static ClusterConfig cluster(List<String> adminIps) {
        return new ClusterConfig("test", "test.local", "admin@test.local", "hetzner", null, null, "edge", null, false,
                null, null, 0, null,
                new ClusterConfig.BackupTarget(null, "s3:https://s3.example.hr/tajni-bucket", null, false),
                adminIps);
    }

    /** Node koji je pripremio spaas (vatrozid: deny iz profila). */
    static NodeConfig node(String name, int sshPort, String basePath) {
        return new NodeConfig(name, "203.0.113.5", sshPort, "root", "SHA256:hostkeyhostkey", "10.10.0.2", Map.of(),
                List.of(), null, basePath, null, null, null, NodeConfig.ORIGIN_SPAAS, null);
    }

    /** Preuzeti node s izričitom politikom vatrozida (deny|allow|deferred). */
    static NodeConfig adopted(List<String> firewallAllow, String policy) {
        NodeConfig n = adopted(firewallAllow);
        return new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(), n.wgIp(), n.labels(),
                n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), n.os(), n.origin(),
                n.firewallAllow(), n.hw(), n.dockerVersion(), n.provisioning(), n.provisioningStep(), policy);
    }

    /** Preuzeti node s portovima koje koriste postojeći servisi (revizija vatrozida, Task 7). */
    static NodeConfig adopted(List<String> firewallAllow) {
        return new NodeConfig("n1", "203.0.113.5", 22, "root", "SHA256:hostkeyhostkey", "10.10.0.2", Map.of(),
                List.of(), null, "/services", null, null, null, NodeConfig.ORIGIN_ADOPTED, firewallAllow);
    }

    static Profile builtins(String... names) {
        return ProfileMerger.merge(Stream.of(names).map(ProfileStore::builtin).toList());
    }

    static Profile all() {
        return builtins("base", "edge", "tools", "db", "small");
    }

    static String render(Profile p, Family f) {
        return BootstrapRenderer.render(p, f, node("n1", 22, "/services"), cluster(List.of()), KEYS);
    }

    /** Sadržaj varijable skripte {@code IME='base64'} dekodiran. */
    static String b64var(String script, String name) {
        Matcher m = Pattern.compile("(?m)^" + name + "='([A-Za-z0-9+/=]*)'$").matcher(script);
        assertTrue(m.find(), "nema varijable " + name);
        return new String(Base64.getDecoder().decode(m.group(1)), StandardCharsets.UTF_8);
    }

    /** Elementi bash polja {@code IME=(...)} (svaki u jednostrukim navodnicima). */
    static List<String> array(String script, String name) {
        Matcher m = Pattern.compile("(?ms)^" + name + "=\\((.*?)\\)$").matcher(script);
        assertTrue(m.find(), "nema polja " + name);
        List<String> out = new ArrayList<>();
        Matcher e = Pattern.compile("'([^']*)'").matcher(m.group(1));
        while (e.find()) out.add(e.group(1));
        return out;
    }

    /** {@code path -> sadržaj} iz polja FILES (trojke putanja, mode, base64). */
    static Map<String, String> files(String script) {
        List<String> a = array(script, "FILES");
        Map<String, String> out = new LinkedHashMap<>();
        for (int i = 0; i < a.size(); i += 3) {
            out.put(a.get(i) + " " + a.get(i + 1),
                    new String(Base64.getDecoder().decode(a.get(i + 2)), StandardCharsets.UTF_8));
        }
        return out;
    }

    static Profile with(Profile p, List<FileSpec> files, List<String> hooks, String description) {
        return new Profile(p.name(), p.packages(), p.dockerDaemon(), p.sshd(), p.fail2ban(), p.firewall(), p.sysctl(),
                p.journald(), p.autoUpdates(), p.zram(), files, hooks, description, p.timezone(), p.timeSync(),
                p.selinux(), p.rootShell(), p.transparentHugepages(), p.basePathMountOptions());
    }

    @Test
    void scriptStructure() {
        for (Family f : Family.values()) {
            String s = render(all(), f);
            assertTrue(s.startsWith("#!/usr/bin/env bash\n"), f.toString());
            assertTrue(s.contains("\nset -euo pipefail\n"), f.toString());
            for (BootstrapStep step : BootstrapStep.values()) {
                assertTrue(s.contains("\nstep_" + step.scriptName() + "() {\n"), step + " " + f);
            }
            assertEquals(Stream.of(BootstrapStep.values()).map(BootstrapStep::scriptName).toList(),
                    List.of(Pattern.compile("(?m)^STEPS=\\(([^)]*)\\)$").matcher(s).results().findFirst()
                            .orElseThrow().group(1).split(" ")));
            assertTrue(s.contains("--check") && s.contains("--step") && s.contains("--skip-upgrade"));
            assertTrue(s.contains("/etc/spaas/bootstrap.sha256"));
            assertTrue(s.endsWith("\nmain \"$@\"\n"), f.toString());
            assertTrue(s.contains("FAMILY='" + f.name().toLowerCase() + "'"));
        }
    }

    /** Hrvatske riječi koje se ne pojavljuju u engleskim komentarima. */
    private static final Pattern CROATIAN = Pattern.compile("[čćšžđČĆŠŽĐ]|\\b(je|se|ili|samo|nije|iz|za|kad|ako|noda|skripta|korak)\\b");

    @Test
    void scriptCommentsInEnglish() {
        for (Family f : Family.values()) {
            for (boolean partial : List.of(false, true)) {
                String s = partial
                        ? BootstrapRenderer.render(all(), f, node("n1", 22, "/services"), cluster(List.of()), KEYS,
                                Map.of(), List.of(BootstrapStep.FAIL2BAN), true)
                        : render(all(), f);
                List<String> bad = s.lines().filter(l -> l.stripLeading().startsWith("#") && !l.startsWith("#!"))
                        .filter(l -> CROATIAN.matcher(l).find()).toList();
                assertEquals(List.of(), bad, f + " partial=" + partial);
            }
            assertTrue(render(all(), f).contains("\n# spaas: bootstrap script for node "), f.toString());
        }
    }

    @Test
    void renderIsDeterministic() {
        for (Family f : Family.values()) assertEquals(render(all(), f), render(all(), f));
    }

    @Test
    void noSecretsInScript() {
        for (Family f : Family.values()) {
            String s = render(all(), f);
            String all = s + String.join("\n", files(s).values()) + b64var(s, "FAIL2BAN_B64")
                    + b64var(s, "DAEMON_JSON_B64") + b64var(s, "NFT_B64");
            for (String forbidden : List.of("PrivateKey", "PRIVATE KEY", "wg0.key", ".env", "tajni-bucket",
                    "SHA256:hostkey", "203.0.113.5", "admin@test.local", "password=", "PASSWORD")) {
                assertFalse(all.contains(forbidden), forbidden + " u skripti " + f);
            }
        }
    }

    @Test
    void filesAreBase64WithPlaceholdersSubstituted() {
        String s = BootstrapRenderer.render(all(), Family.DEBIAN, node("web-1", 22, "/srv/svc"), cluster(List.of()),
                KEYS);
        Map<String, String> files = files(s);
        assertTrue(files.get("/usr/local/bin/spaas-motd 0755").contains("echo \"spaas node web-1\""));
        assertTrue(files.get("/usr/local/bin/spaas-motd 0755").contains("Servisi u /srv/svc:"));
        assertTrue(files.get("/root/.config/fish/conf.d/spaas.fish 0644").contains("abbr -a sv 'cd /srv/svc'"));
        files.values().forEach(c -> assertFalse(c.contains("{{"), c));
        assertTrue(s.contains("BASE_PATH='/srv/svc'"));
        // sadržaj datoteka nikad nije doslovno u skripti (ni heredoc, ni echo)
        assertFalse(s.contains("abbr -a"));
        assertFalse(Pattern.compile("(?<!<)<<(?!<)").matcher(s).find(), "heredoc u skripti");
    }

    @Test
    void contentWithShellMetacharactersStaysData() {
        String evil = "'; rm -rf / #\nEOF\n$(reboot) `id` \\ \"{{node}}\"\n";
        Profile p = with(builtins("base"), List.of(new FileSpec("/etc/evil.conf", "0600", evil)), List.of(), null);
        String s = render(p, Family.RHEL);
        assertEquals(evil.replace("{{node}}", "n1"), files(s).get("/etc/evil.conf 0600"));
        assertFalse(s.contains("$(reboot)"));
    }

    @Test
    void leftoverOrUnknownPlaceholderFails() {
        for (String content : List.of("x {{adminIps}}", "{{foo}}", "{{ node }}")) {
            Profile p = with(builtins("base"), List.of(new FileSpec("/etc/x.conf", null, content)), List.of(), null);
            var e = assertThrows(IllegalArgumentException.class, () -> render(p, Family.DEBIAN));
            assertTrue(e.getMessage().contains("/etc/x.conf"), e.getMessage());
        }
    }

    @Test
    void hooksEmbeddedAndRunWithBash() {
        Profile p = with(builtins("base"), List.of(), List.of("profiles/hooks/x.sh"), null);
        var missing = assertThrows(IllegalArgumentException.class, () -> render(p, Family.DEBIAN));
        assertTrue(missing.getMessage().contains("profiles/hooks/x.sh"), missing.getMessage());
        assertTrue(missing.getMessage().contains("ne postoji"), missing.getMessage());

        String hook = "#!/bin/bash\necho hook <<EOF\n";
        String s = BootstrapRenderer.render(p, Family.DEBIAN, node("n1", 22, "/services"), cluster(List.of()), KEYS,
                Map.of("profiles/hooks/x.sh", hook.getBytes(StandardCharsets.UTF_8)));
        List<String> hooks = array(s, "HOOKS");
        assertEquals("profiles/hooks/x.sh", hooks.get(0));
        assertEquals(hook, new String(Base64.getDecoder().decode(hooks.get(1)), StandardCharsets.UTF_8));
        assertTrue(s.contains("bash \"$TMPD/hook"));
        assertFalse(Pattern.compile("(?m)^\\s*(source|\\.) ").matcher(s).find(), "hook se ne smije sourceati");
    }

    @Test
    void descriptionNeverRendered() {
        Profile p = with(builtins("base"), List.of(), List.of(), "OPIS-ZA-GUI-123");
        assertFalse(render(p, Family.RHEL).contains("OPIS-ZA-GUI-123"));
    }

    @Test
    void invalidInputsRejected() {
        Profile base = builtins("base");
        ClusterConfig c = cluster(List.of());
        List<Runnable> bad = List.of(
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "relative"), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/srv/a b"), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/srv/$(x)"), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("Bad_Name", 22, "/services"), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 70000, "/services"), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/services"),
                        new ClusterConfig("t", "t.local", "a@t.local", "hetzner", null, null, "edge", null, false,
                                null, "10.10.0.1/24", 0),
                        KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/services"), c, List.of()),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/services"), c,
                        List.of(KEY + "\nssh-ed25519 AAAA evil")),
                () -> BootstrapRenderer.render(base, Family.RHEL, node("n1", 22, "/services"), c,
                        List.of("# >>> spaas")),
                () -> render(new Profile("x", new Packages(List.of("curl'; reboot"), null, null), null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null),
                        Family.RHEL),
                () -> render(new Profile("x", null, null, Map.of("Match", "all"), null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null), Family.RHEL),
                () -> render(new Profile("x", null, null, Map.of("MaxAuthTries", "3\nPermitRootLogin yes"), null,
                        null, null, null, null, null, null, null, null, null, null, null, null, null, null),
                        Family.RHEL),
                () -> render(new Profile("x", null, null, null, null, null, Map.of("vm.swappiness", "$(reboot)"),
                        null, null, null, null, null, null, null, null, null, null, null, null), Family.RHEL),
                () -> render(new Profile("x", null, null, null, null, new Firewall(List.of("22/sctp"), "deny"), null,
                        null, null, null, null, null, null, null, null, null, null, null, null), Family.RHEL),
                () -> render(new Profile("x", null, null, null,
                        new Fail2ban(null, null, List.of("not-an-ip"), null), null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null), Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/var/x", null, "x")), List.of(), null), Family.RHEL),
                // datoteke kojima upravlja skripta
                () -> render(with(base, List.of(new FileSpec("/etc/docker/daemon.json", null, "{}")), List.of(),
                        null), Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/root/.ssh/authorized_keys", null, "x")), List.of(),
                        null), Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/etc/ssh/sshd_config.d/00-spaas.conf", null, "x")),
                        List.of(), null), Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/etc/spaas/x", null, "x")), List.of(), null),
                        Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/etc/ssh/sshd_config.d/10-x.conf", null, "Port 2")),
                        List.of(), null), Family.RHEL),
                () -> render(with(base, List.of(new FileSpec("/etc/wireguard/wg0.conf", null, "x")), List.of(),
                        null), Family.RHEL),
                // port i adresu SSH-a profil ne smije mijenjati (zaključavanje kroz vatrozid)
                () -> render(new Profile("x", null, null, Map.of("Port", "2200"), null, null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null), Family.RHEL),
                () -> render(new Profile("x", null, null, Map.of("listenaddress", "10.0.0.1"), null, null, null, null,
                        null, null, null, null, null, null, null, null, null, null, null), Family.RHEL),
                () -> BootstrapRenderer.render(base, Family.RHEL, adopted(List.of("8080")), c, KEYS),
                () -> BootstrapRenderer.render(base, Family.RHEL, adopted(List.of("70000/tcp")), c, KEYS),
                () -> render(with(base, List.of(), List.of("profiles/hooks/../../etc/passwd"), null), Family.RHEL));
        for (int i = 0; i < bad.size(); i++) {
            assertThrows(IllegalArgumentException.class, bad.get(i)::run, "slučaj " + i);
        }
    }

    @Test
    void daemonJsonSerializedWithSortedKeys() throws Exception {
        String json = b64var(render(all(), Family.RHEL), "DAEMON_JSON_B64");
        var tree = new ObjectMapper().readTree(json);
        List<String> keys = new ArrayList<>();
        tree.fieldNames().forEachRemaining(keys::add);
        assertEquals(List.of("live-restore", "log-driver", "log-opts", "max-concurrent-downloads",
                "userland-proxy"), keys);
        assertEquals("local", tree.get("log-driver").asText());
        assertEquals("20m", tree.get("log-opts").get("max-size").asText());
        assertEquals("3", tree.get("log-opts").get("max-file").asText());
        assertTrue(tree.get("live-restore").asBoolean());
        assertFalse(tree.get("userland-proxy").asBoolean());
        assertEquals(2, tree.get("max-concurrent-downloads").asInt());
        assertTrue(json.endsWith("}\n"));
    }

    @Test
    void sshPortAllowedInFirewallAndFail2banJail() {
        for (Family f : Family.values()) {
            String s = BootstrapRenderer.render(all(), f, node("n1", 2222, "/services"), cluster(List.of()), KEYS);
            String nft = b64var(s, "NFT_B64");
            String f2b = b64var(s, "FAIL2BAN_B64");
            assertTrue(f2b.contains("\n[sshd]\nenabled = true\nport = 2222\n"), f2b);
            // dopušteni portovi: profil (22, 80, 443 edge), port SSH-a noda, WireGuard
            assertTrue(nft.contains("meta l4proto tcp ct original proto-dst { 22, 80, 443, 2222 } return"), nft);
            assertTrue(nft.contains("meta l4proto udp ct original proto-dst { 443, 51820 } return"), nft);
            if (f == Family.DEBIAN) {
                assertTrue(nft.contains("tcp dport { 22, 80, 443, 2222 } accept"), nft);
                assertTrue(nft.contains("udp dport { 443, 51820 } accept"), nft);
            } else {
                String zone = b64var(s, "FIREWALLD_ZONE_B64");
                assertTrue(zone.contains("<port port=\"2222\" protocol=\"tcp\"/>"), zone);
                assertTrue(zone.contains("<port port=\"51820\" protocol=\"udp\"/>"), zone);
                assertTrue(zone.contains("<zone target=\"default\">"), zone);
            }
        }
        // WireGuard port je uvijek dopušten, i kad ga profil ne navodi
        Profile noWg = new Profile("x", null, Map.of(), Map.of(), null, new Firewall(List.of("22/tcp"), "deny"),
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertTrue(b64var(render(noWg, Family.DEBIAN), "NFT_B64").contains("udp dport { 51820 } accept"));
    }

    @Test
    void nodeL4AllowIsAllowedLikeFirewallAllow() {
        NodeConfig n = adopted(List.of("8080/tcp"));
        NodeConfig withL4 = new NodeConfig(n.name(), n.address(), n.sshPort(), n.sshUser(), n.hostKey(), n.wgIp(),
                n.labels(), n.profiles(), n.mode(), n.basePath(), n.extraPackages(), n.hook(), n.os(), n.origin(),
                n.firewallAllow(), n.hw(), n.dockerVersion(), n.provisioning(), n.provisioningStep(),
                n.firewallPolicy(), n.updates(), n.backupSshKey(), n.schedulable(), n.scriptStale(),
                List.of("636/tcp", "5353/udp"));
        String nft = b64var(BootstrapRenderer.render(all(), Family.DEBIAN, withL4, cluster(List.of()), KEYS),
                "NFT_B64");
        assertTrue(nft.contains("ct original proto-dst { 22, 80, 443, 636, 8080 } return"), nft);
        assertTrue(nft.contains("ct original proto-dst { 443, 5353, 51820 } return"), nft);
    }

    @Test
    void nodeFirewallAllowMergedIntoAllowedPorts() {
        for (Family f : Family.values()) {
            String s = BootstrapRenderer.render(all(), f, adopted(List.of("8080/tcp", "5353/udp", "443/tcp")),
                    cluster(List.of()), KEYS);
            String nft = b64var(s, "NFT_B64");
            assertTrue(nft.contains("ct original proto-dst { 22, 80, 443, 8080 } return"), nft);
            assertTrue(nft.contains("ct original proto-dst { 443, 5353, 51820 } return"), nft);
            assertTrue(s.contains("FW_TCP=('22' '80' '443' '8080')"), s);
            if (f == Family.RHEL) {
                assertTrue(b64var(s, "FIREWALLD_ZONE_B64").contains("<port port=\"8080\" protocol=\"tcp\"/>"));
            }
        }
    }

    @Test
    void nodePortRangesMergedWithoutOverlap() {
        for (Family f : Family.values()) {
            String s = BootstrapRenderer.render(all(), f, adopted(List.of("8000-9000/tcp", "8080/tcp", "20-30/tcp",
                    "10000-10100/udp"), "deny"), cluster(List.of()), KEYS);
            String nft = b64var(s, "NFT_B64");
            // 22 je u 20-30, 8080 u 8000-9000: nft ne prima preklapanja u skupu
            assertTrue(nft.contains("ct original proto-dst { 20-30, 80, 443, 8000-9000 } return"), nft);
            assertTrue(nft.contains("ct original proto-dst { 443, 10000-10100, 51820 } return"), nft);
            assertTrue(s.contains("FW_TCP=('20-30' '80' '443' '8000-9000')"), s);
            if (f == Family.RHEL) {
                assertTrue(b64var(s, "FIREWALLD_ZONE_B64").contains("<port port=\"8000-9000\" protocol=\"tcp\"/>"));
            }
        }
        for (String bad : List.of("9000-8000/tcp", "0-10/tcp", "1-70000/udp", "80-/tcp")) {
            assertThrows(IllegalArgumentException.class, () -> BootstrapRenderer.render(all(), Family.DEBIAN,
                    adopted(List.of(bad), "deny"), cluster(List.of()), KEYS), bad);
        }
    }

    @Test
    void nodeFirewallPolicy() {
        // novi node (spaas): deny iz profila; preuzeti bez politike: odgođeno, korak vatrozida se ne izvodi
        assertTrue(BootstrapRenderer.render(all(), Family.DEBIAN, node("n1", 22, "/s"), cluster(List.of()), KEYS)
                .contains("\nSTEPS=(keys repos upgrade packages docker sshd fail2ban firewall wireguard system "
                        + "selinux spaas_dirs)\n"));
        String deferred = BootstrapRenderer.render(all(), Family.DEBIAN, adopted(List.of("8080/tcp")),
                cluster(List.of()), KEYS);
        assertFalse(deferred.lines().filter(l -> l.startsWith("STEPS=(")).findFirst().orElseThrow()
                .contains("firewall"), deferred);
        assertTrue(deferred.contains("RECORD_SHA='1'"), "cijela skripta noda i bez vatrozida");
        String allow = BootstrapRenderer.render(all(), Family.DEBIAN, adopted(List.of(), "allow"),
                cluster(List.of()), KEYS);
        assertTrue(allow.contains("FIREWALL_POLICY='allow'"));
        assertTrue(BootstrapRenderer.render(all(), Family.DEBIAN, adopted(List.of(), "deny"), cluster(List.of()),
                KEYS).contains("FIREWALL_POLICY='deny'"));
        assertThrows(IllegalArgumentException.class, () -> adopted(List.of(), "drop"));
        assertEquals("deferred", adopted(List.of()).effectiveFirewallPolicy());
        assertEquals("deny", node("n1", 22, "/s").effectiveFirewallPolicy());
    }

    @Test
    void publishedPortsOnlyFromWgEstablishedAndAllowedPorts() {
        String deb = b64var(render(all(), Family.DEBIAN), "NFT_B64");
        assertTrue(deb.startsWith("#!/usr/sbin/nft -f\n"), deb);
        assertTrue(deb.contains("table inet spaas\ndelete table inet spaas\ntable inet spaas {\n"), deb);
        assertFalse(deb.contains("flush ruleset"), deb);
        assertTrue(deb.contains("type filter hook input priority filter; policy drop;"), deb);
        assertTrue(deb.contains("iifname \"wg0\" accept"), deb);
        assertTrue(deb.contains("ct state established,related accept"), deb);
        assertTrue(deb.contains("ct status dnat ct state new jump published"), deb);
        assertTrue(deb.contains("iifname \"wg0\" return"), deb);
        assertTrue(deb.contains("iifname \"br-*\" return"), deb);
        assertTrue(deb.trim().endsWith("drop\n\t}\n}"), deb);

        String rhel = b64var(render(all(), Family.RHEL), "NFT_B64");
        assertFalse(rhel.contains("hook input"), "na RHEL-u ulaz filtrira firewalld");
        assertTrue(rhel.contains("ct status dnat ct state new jump published"), rhel);

        Profile open = new Profile("x", null, Map.of(), Map.of(), null, new Firewall(List.of("22/tcp"), "allow"),
                null, null, null, null, null, null, null, null, null, null, null, null, null);
        for (Family f : Family.values()) {
            String nft = b64var(render(open, f), "NFT_B64");
            assertFalse(nft.contains("drop"), nft);
        }
        assertTrue(b64var(render(open, Family.RHEL), "FIREWALLD_ZONE_B64").contains("<zone target=\"ACCEPT\">"));
    }

    /**
     * Kontroler u Dockeru na edgeu održava S3/rest repozitorij i kad je cilj u klasteru (npr. Garage na wg IP-u):
     * promet iz mostova Dockera prema wg0 je proslijeđen (forward bez DNAT-a), a vatrozid noda smije odbaciti samo
     * nove DNAT veze na neobjavljene portove. Promet na wg IP vlastitog hosta ide kroz ulaz s mosta ({@code br-*}).
     */
    @Test
    void containerTrafficToWgIsNotDropped() {
        for (Family f : Family.values()) {
            String nft = b64var(render(all(), f), "NFT_B64");
            String forward = nft.substring(nft.indexOf("\tchain forward {"), nft.indexOf("\t}", nft.indexOf(
                    "\tchain forward {")));
            assertTrue(forward.contains("policy accept;"), forward);
            assertFalse(forward.contains("drop"), forward);
            assertTrue(forward.lines().filter(l -> l.contains("jump")).allMatch(l -> l.contains("ct status dnat")),
                    forward);
            assertFalse(nft.contains("oifname \"wg0\""), "ništa ne filtrira izlaz prema wg0: " + nft);
            if (f == Family.DEBIAN) {
                assertTrue(nft.contains("\t\tiifname \"br-*\" accept\n"), nft);
            }
        }
    }

    @Test
    void fail2banRendersOnlySetFieldsAndExpandsAdminIps() {
        String s = BootstrapRenderer.render(builtins("base"), Family.DEBIAN, node("n1", 22, "/services"),
                cluster(List.of("203.0.113.7", "2001:db8::/32")), KEYS);
        String f2b = b64var(s, "FAIL2BAN_B64");
        assertTrue(f2b.contains("ignoreip = 127.0.0.1/8 ::1 10.10.0.0/24 203.0.113.7 2001:db8::/32\n"), f2b);
        assertTrue(f2b.contains("banaction = nftables-multiport\n"), f2b);
        assertTrue(f2b.contains("""
                [sshd]
                enabled = true
                port = 22
                backend = systemd
                maxretry = 5
                findtime = 10m
                bantime = 1h
                bantime.increment = true
                bantime.maxtime = 1w
                """), f2b);
        assertTrue(f2b.contains("[recidive]\nenabled = true\n"), f2b);

        String noAdmins = b64var(render(builtins("base"), Family.RHEL), "FAIL2BAN_B64");
        assertTrue(noAdmins.contains("ignoreip = 127.0.0.1/8 ::1 10.10.0.0/24\n"), noAdmins);
        assertTrue(noAdmins.contains("banaction = firewallcmd-rich-rules[actiontype=<multiport>]\n"), noAdmins);

        Profile partial = new Profile("x", null, Map.of(), Map.of(), new Fail2ban(
                new Jail(4, null, null, null, null), false, List.of("{{wgSubnet}}"), null), null, null, null,
                null, null, null, null, null, null, null, null, null, null, null);
        String p = b64var(render(partial, Family.DEBIAN), "FAIL2BAN_B64");
        assertTrue(p.contains("[sshd]\nenabled = true\nport = 22\nmaxretry = 4\n"), p);
        assertFalse(p.contains("findtime") || p.contains("bantime") || p.contains("backend") || p.contains("recidive"),
                p);
        assertTrue(p.contains("ignoreip = 10.10.0.0/24\n"), p);
    }

    @Test
    void autoUpdatesSecurityOnlyWithoutRebootOrRestarts() {
        String deb = render(all(), Family.DEBIAN);
        assertTrue(deb.contains("$nrconf{restart} = 'l';"), "needrestart samo popis");
        assertTrue(deb.contains("Unattended-Upgrade::Automatic-Reboot \"false\";"));
        assertTrue(deb.contains("#clear Unattended-Upgrade::Origins-Pattern;"));
        assertTrue(deb.contains("label=Debian-Security"));
        assertTrue(deb.contains("NEEDRESTART_MODE=l"));
        String rhel = render(all(), Family.RHEL);
        assertTrue(rhel.contains("upgrade_type = security"));
        assertTrue(rhel.contains("apply_updates = yes"));
        assertTrue(rhel.contains("reboot = never"));
    }

    @Test
    void packagesQuotedAndPassedAfterDoubleDash() {
        String rhel = render(all(), Family.RHEL);
        List<String> pk = array(rhel, "PACKAGES");
        assertEquals(List.of("ca-certificates", "curl", "wireguard-tools", "fail2ban", "chrony"), pk.subList(0, 5));
        assertTrue(pk.contains("firewalld") && pk.contains("zram-generator") && pk.contains("vim-enhanced"));
        assertFalse(pk.contains("nftables"));
        assertTrue(rhel.contains("dnf -y install -- \"$@\""));
        String deb = render(all(), Family.DEBIAN);
        assertTrue(array(deb, "PACKAGES").contains("systemd-zram-generator"));
        assertTrue(deb.contains("install -y -- \"$@\""));
    }

    @Test
    void sshdDropInFromValidatedPairs() {
        String s = render(builtins("base"), Family.RHEL);
        assertEquals(List.of("PasswordAuthentication", "no", "KbdInteractiveAuthentication", "no", "PermitRootLogin",
                "prohibit-password", "MaxAuthTries", "3"), array(s, "SSHD_CONF"));
        assertTrue(s.contains("printf '%s %s\\n'"));
        assertTrue(s.contains("SSHD_DROPIN=/etc/ssh/sshd_config.d/00-spaas.conf"));
    }

    @Test
    void systemSettingsRendered() {
        String s = render(all(), Family.DEBIAN);
        String sysctl = b64var(s, "SYSCTL_B64");
        assertTrue(sysctl.contains("vm.swappiness = 10\n") && sysctl.contains("net.core.rmem_max = 7500000\n")
                && sysctl.contains("vm.dirty_ratio = 10\n"), sysctl);
        assertEquals("[Journal]\nSystemMaxUse=200M\n", b64var(s, "JOURNALD_B64").replaceAll("(?m)^#.*\n", ""));
        assertTrue(s.contains("ZRAM_PERCENT='50'"));
        assertTrue(s.contains("THP='never'"));
        assertTrue(s.contains("TIMEZONE='UTC'"));
        assertTrue(s.contains("ROOT_SHELL='fish'"));
        assertFalse(s.contains("SELINUX_MODE="), "SELinux samo na RHEL obitelji");
        assertTrue(render(all(), Family.RHEL).contains("SELINUX_MODE='enforcing'"));
        assertEquals(List.of("noatime"), array(s, "MOUNT_OPTIONS"));
        String keys = b64var(s, "AUTHORIZED_KEYS_B64");
        assertTrue(keys.startsWith("# >>> spaas\n") && keys.endsWith("\n# <<< spaas\n") && keys.contains(KEY + "\n"),
                keys);
        // bez zram i THP u profilu: prazne vrijednosti
        String base = render(builtins("base"), Family.RHEL);
        assertTrue(base.contains("ZRAM_PERCENT=''") && base.contains("THP=''"));
    }

    @Test
    void forNodeUsesStoredOsFamilyAndRepoHooks() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        JGitStore git = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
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
                os: {id: rocky, version: "9.4", family: rhel}
                origin: spaas
                """));
        files.put("nodes/w1.yml", utf8("""
                address: 10.0.0.3
                sshUser: root
                hostKey: SHA256:ghi
                hook: profiles/hooks/w1.sh
                origin: spaas
                """));
        // preuzeti server (zapis iz plana 2, bez origin) s portovima iz revizije vatrozida
        files.put("nodes/old.yml", utf8("""
                address: 10.0.0.4
                sshUser: root
                hostKey: SHA256:jkl
                os: {id: debian, version: "12", family: debian}
                firewallAllow: [8080/tcp]
                """));
        files.put("profiles/hooks/w1.sh", utf8("echo w1\n"));
        git.commit(files, Set.of(), "init", "test");
        ClusterState state = ClusterState.load(git);

        NodeConfig edge = state.nodes().get("edge");
        assertEquals(new NodeConfig.Os("rocky", "9.4", "rhel"), edge.os());
        String s = BootstrapRenderer.forNode(state, edge, KEYS);
        assertTrue(s.contains("FAMILY='rhel'") && s.contains("NODE='edge'"));
        assertTrue(b64var(s, "NFT_B64").contains("{ 22, 80, 443 }"), "edge profil");

        // preuzeti node samo uz izričit allowAdopted (Task 7 nakon revizije)
        NodeConfig old = state.nodes().get("old");
        var refused = assertThrows(IllegalStateException.class, () -> BootstrapRenderer.forNode(state, old, KEYS));
        assertTrue(refused.getMessage().contains("preuzet"), refused.getMessage());
        assertThrows(IllegalStateException.class, () -> BootstrapRenderer.forNode(state, old, Family.DEBIAN, KEYS));
        String o = BootstrapRenderer.forNode(state, old, Family.DEBIAN, KEYS, true);
        assertTrue(b64var(o, "NFT_B64").contains("tcp dport { 22, 8080 } accept"), b64var(o, "NFT_B64"));
        // prije revizije: skripta samo s ranim korakom; vatrozid se u nju ne može staviti
        String early = BootstrapRenderer.forAdoptedSteps(state, old, Family.DEBIAN, KEYS,
                Set.of(BootstrapStep.FAIL2BAN));
        assertTrue(early.contains("\nSTEPS=('fail2ban')\n") || early.contains("\nSTEPS=(fail2ban)\n"), early);
        assertTrue(early.contains("# Only steps: fail2ban"), early);
        assertThrows(IllegalArgumentException.class, () -> BootstrapRenderer.forAdoptedSteps(state, old,
                Family.DEBIAN, KEYS, Set.of(BootstrapStep.FAIL2BAN, BootstrapStep.FIREWALL)));
        assertThrows(IllegalArgumentException.class, () -> BootstrapRenderer.forAdoptedSteps(state, old,
                Family.DEBIAN, KEYS, Set.of()));
        assertTrue(o.contains("\nSTEPS=(keys repos upgrade packages docker sshd fail2ban wireguard system "
                + "selinux spaas_dirs)\n"), "preuzeti node bez politike (odgođeno): bez koraka vatrozida");
        assertTrue(early.contains("RECORD_SHA='0'"), "skripta s dijelom koraka ne zapisuje sažetak");

        NodeConfig w1 = state.nodes().get("w1");
        var e = assertThrows(IllegalStateException.class, () -> BootstrapRenderer.forNode(state, w1, KEYS));
        assertTrue(e.getMessage().contains("os"), e.getMessage());
        String w = BootstrapRenderer.forNode(state, w1, Family.DEBIAN, KEYS);
        List<String> hooks = array(w, "HOOKS");
        assertEquals("profiles/hooks/w1.sh", hooks.get(0));
        assertEquals("echo w1\n", new String(Base64.getDecoder().decode(hooks.get(1)), StandardCharsets.UTF_8));

        // os se zapisuje i čita u nodes/<n>.yml
        NodeConfig withOs = new NodeConfig("n2", "10.0.0.9", 22, "root", "SHA256:x", null, null, null, null, null,
                null, null, Distro.parse("ID=ubuntu\nVERSION_ID=\"24.04\"\n").toOs());
        String yml = new String(RepoYaml.write(withOs), StandardCharsets.UTF_8);
        assertTrue(yml.contains("os:\n  id: ubuntu\n"), yml);
        NodeConfig back = RepoYaml.read(utf8(yml), NodeConfig.class);
        assertEquals(new NodeConfig.Os("ubuntu", "24.04", "debian"), back.os());
        assertEquals(Family.DEBIAN, Distro.family(back));
        // verzija ostaje tekst (9.10 nije 9.1)
        NodeConfig rocky = new NodeConfig("n3", "10.0.0.9", 22, "root", "SHA256:x", null, null, null, null, null,
                null, null, new NodeConfig.Os("rocky", "9.10", "rhel"));
        assertEquals("9.10", RepoYaml.read(RepoYaml.write(rocky), NodeConfig.class).os().version());
        assertThrows(IllegalArgumentException.class, () -> new NodeConfig.Os("x", "1", "arch"));
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
