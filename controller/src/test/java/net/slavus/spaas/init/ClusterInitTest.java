package net.slavus.spaas.init;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.StreamSupport;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.provision.ProfileStore;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link ClusterInit} (logika {@code spaas init}, i za čarobnjak postavljanja) i {@link InitOptions}. */
class ClusterInitTest {

    @TempDir Path tmp;
    Path bare;
    Path keys;
    Path state;
    PublicKey edgeKey;
    List<String> probed;
    ByteArrayOutputStream out;

    @BeforeEach
    void setUp() throws Exception {
        bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        keys = tmp.resolve("data/keys");
        state = tmp.resolve("data/state");
        edgeKey = SshKeys.generateEd25519().getPublic();
        probed = new ArrayList<>();
        out = new ByteArrayOutputStream();
    }

    private List<String> args(String... extra) {
        List<String> args = new ArrayList<>(List.of(
                "--base-domain", "apps.example.hr",
                "--acme-email", "admin@example.hr",
                "--dns-provider", "hetzner",
                "--repo", bare.toUri().toString(),
                // bez TOFU-a: otisak ključa edgea je poznat unaprijed (install.sh ga čita iz /etc/ssh)
                "--edge-host-keys", SshNodeExecutor.fingerprint(edgeKey),
                // zadana adresa edgea je host.docker.internal: bez javne adrese init odbija (wg endpoint)
                "--public-address", "203.0.113.10"));
        args.addAll(List.of(extra));
        return args;
    }

    /** Bez {@code --edge-host-keys}: otisak se ispiše, ništa se ne pusha (R-m2, bez TOFU-a). */
    @Test
    void edgeWithoutHostKeysRefused() throws Exception {
        List<String> noEdgeKeys = new ArrayList<>(args());
        int k = noEdgeKeys.indexOf("--edge-host-keys");
        noEdgeKeys.subList(k, k + 2).clear();

        ClusterInit.Result r = run(InitOptions.parse(noEdgeKeys));

        assertEquals(ClusterInit.EXIT_HOST_KEY_REQUIRED, r.exit(), output());
        assertTrue(output().contains(SshNodeExecutor.fingerprint(edgeKey)), output());
        assertTrue(output().contains("--edge-host-keys"), output());
        assertTrue(output().contains("ssh-keygen -lf"), output());
        try (Git g = Git.open(bare.toFile())) {
            assertNull(g.getRepository().resolve("HEAD"), "ništa se ne smije pushati");
        }
        assertFalse(Files.exists(keys.resolve("age.key")));
    }

    /** SSH repo bez {@code --repo-host-key}: otisak i redak ključa se ispišu, ništa se ne pamti ni ne klonira. */
    @Test
    void sshRepoWithoutHostKeyRefused() throws Exception {
        PublicKey gitKey = SshKeys.generateEd25519().getPublic();
        InitCommand.HostKeyProbe gitProbe = (h, p) -> {
            probed.add(h + ":" + p);
            return gitKey;
        };
        InitOptions o = InitOptions.parse(List.of("--base-domain", "apps.example.hr", "--acme-email",
                "admin@example.hr", "--tls", "internal", "--repo", "ssh://git@git.example.hr/infra/klaster.git",
                "--edge-host-keys", SshNodeExecutor.fingerprint(edgeKey), "--public-address", "203.0.113.10"));

        ClusterInit.Result r = ClusterInit.run(o, keys, state, gitProbe, new PrintStream(out, true, StandardCharsets.UTF_8));

        assertEquals(ClusterInit.EXIT_HOST_KEY_REQUIRED, r.exit(), output());
        assertTrue(output().contains(SshNodeExecutor.fingerprint(gitKey)), output());
        assertTrue(output().contains("--repo-host-key") && output().contains("ssh-keyscan"), output());
        assertFalse(Files.exists(keys.resolve("known_hosts")), "ključ se ne smije zapamtiti bez potvrde");
        assertEquals(List.of("git.example.hr:22"), probed);
    }

    /**
     * Ponovno pokretanje nakon pusha (R-I1): repo s klasterom koji je pushao upravo ovaj kontroler (oznaka
     * {@code <state>/init-pushed}, isti primatelj u repou) daje {@link ClusterInit#EXIT_OWN_CLUSTER}; tuđi klaster i dalje
     * {@link ClusterInit#EXIT_HAS_CLUSTER}.
     */
    @Test
    void ownPushRecognisedForeignClusterRefused() throws Exception {
        assertEquals(0, runInit().exit(), output());
        String marker = Files.readString(state.resolve(ClusterInit.PUSHED_MARKER));
        assertTrue(marker.contains("repo=" + bare.toUri()), marker);
        assertTrue(marker.contains("commit=" + headOfRemote()), marker);

        out.reset();
        assertEquals(ClusterInit.EXIT_OWN_CLUSTER, runInit().exit(), output());

        // drugi repo s tuđim klasterom (isti kontroler, oznaka je za prvi repo)
        Path foreign = tmp.resolve("tudji.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(foreign.toFile()).call().close();
        Path seed = tmp.resolve("seed-tudji");
        try (Git g = Git.cloneRepository().setURI(foreign.toUri().toString()).setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("cluster.yml"), "name: tudji\n");
            Files.createDirectories(seed.resolve("cluster"));
            Files.writeString(seed.resolve("cluster/recipients.txt"), "age1tudjiprimatelj\n");
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("r", "r@x");
            g.commit().setMessage("tuđi klaster").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        List<String> other = new ArrayList<>(args());
        other.set(other.indexOf("--repo") + 1, foreign.toUri().toString());
        out.reset();
        assertEquals(ClusterInit.EXIT_HAS_CLUSTER, run(InitOptions.parse(other)).exit(), output());

        // isti repo, ali klaster u njemu je zamijenjen tuđim (primatelj više nije naš)
        Path seed2 = tmp.resolve("seed-zamjena");
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(seed2.toFile()).call()) {
            Files.writeString(seed2.resolve("cluster/recipients.txt"), "age1tudjiprimatelj\n");
            g.add().addFilepattern(".").call();
            PersonIdent who = new PersonIdent("r", "r@x");
            g.commit().setMessage("zamjena").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        out.reset();
        assertEquals(ClusterInit.EXIT_HAS_CLUSTER, runInit().exit(), output());
    }

    private InitCommand.HostKeyProbe probe() {
        return (host, port) -> {
            probed.add(host + ":" + port);
            return edgeKey;
        };
    }

    private ClusterInit.Result run(InitOptions o) {
        return ClusterInit.run(o, keys, state, probe(), new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    private ClusterInit.Result runInit(String... extra) {
        return run(InitOptions.parse(args(extra)));
    }

    /** CLI omotač ({@code spaas init ...}): izlazni kod. */
    private int cli(List<String> flags) {
        List<String> all = new ArrayList<>(List.of("init"));
        all.addAll(flags);
        return InitCommand.init(all, keys, state, probe(), new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    private String output() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String remoteFile(String path) throws Exception {
        Path clone = tmp.resolve("check-" + System.nanoTime());
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(clone.toFile()).call()) {
            return Files.readString(clone.resolve(path));
        }
    }

    @Test
    void initWritesClusterAndKeys() throws Exception {
        ClusterInit.Result r = runInit();

        assertEquals(0, r.exit(), output());
        Path age = keys.resolve("age.key");
        Path ssh = keys.resolve("id_ed25519");
        assertTrue(Files.exists(age));
        assertTrue(Files.exists(ssh));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(age)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(ssh)));

        String cluster = remoteFile("cluster.yml");
        assertTrue(cluster.contains("basePath: /apps\n"), cluster);
        assertTrue(cluster.contains("gatewayNetwork: spaas-network"), cluster);
        assertTrue(cluster.contains("allowServicesOnEdge: true"), cluster);
        assertTrue(cluster.contains("edgeNode: gateway"), cluster);
        assertTrue(cluster.contains("baseDomain: apps.example.hr"), cluster);
        assertTrue(cluster.contains("dnsProvider: hetzner"), cluster);
        // novi repo je odmah u trenutnom formatu: bez migracije pri prvom pokretanju kontrolera
        assertTrue(cluster.contains("formatVersion: " + net.slavus.spaas.repo.RepoFormat.CURRENT), cluster);

        String edge = remoteFile("nodes/gateway.yml");
        assertTrue(edge.contains("address: host.docker.internal"), edge);
        assertTrue(edge.contains("hostKey: " + SshNodeExecutor.fingerprint(edgeKey)), edge);
        assertEquals(List.of("host.docker.internal:22"), probed);

        String recipients = remoteFile("cluster/recipients.txt");
        assertTrue(recipients.contains("age1"), recipients);

        String caddyfile = remoteFile("caddy/Caddyfile");
        assertTrue(caddyfile.contains("*.apps.example.hr {"), caddyfile);
        assertTrue(caddyfile.contains("dns hetzner {env.DNS_API_TOKEN}"), caddyfile);
        assertTrue(caddyfile.contains(CaddyfileRenderer.MARKER), caddyfile);

        try (Git g = Git.open(bare.toFile())) {
            var head = g.log().setMaxCount(1).call().iterator().next();
            assertEquals("spaas: init klastera", head.getFullMessage().strip());
        }
        String publicKey = SshKeys.publicOpenSsh(SshKeys.load(ssh));
        assertTrue(output().contains(publicKey), output());
        assertTrue(output().contains("authorized_keys"), output());
    }

    @Test
    void resultCarriesCommitKeyAndCaddyfile() throws Exception {
        ClusterInit.Result r = runInit();

        assertEquals(0, r.exit(), output());
        assertNull(r.error());
        assertEquals(headOfRemote(), r.commit());
        assertEquals(SshKeys.publicOpenSsh(SshKeys.load(keys.resolve("id_ed25519"))), r.sshPublicKey());
        assertEquals(remoteFile("caddy/Caddyfile"), r.caddyfile());
    }

    @Test
    void initWritesBuiltinProfilesInInitCommit() throws Exception {
        assertEquals(0, runInit().exit(), output());
        for (String name : List.of("base", "tools", "edge", "db", "small")) {
            assertEquals(new String(ProfileStore.builtinYaml(name), StandardCharsets.UTF_8),
                    remoteFile("profiles/" + name + ".yml"), name);
        }
        try (Git g = Git.open(bare.toFile())) {
            assertEquals(1, StreamSupport.stream(g.log().call().spliterator(), false).count());
        }
    }

    @Test
    void initUsesGivenEdgeAddressAndInternalTls() throws Exception {
        assertEquals(0, runInit("--edge-address", "10.0.0.5", "--tls", "internal").exit(), output());
        assertEquals(List.of("10.0.0.5:22"), probed);
        assertTrue(remoteFile("nodes/gateway.yml").contains("address: 10.0.0.5"));
        assertTrue(remoteFile("cluster.yml").contains("tlsMode: internal"));
        assertTrue(remoteFile("caddy/Caddyfile").contains("tls internal"));
    }

    @Test
    void initUsesGivenEdgePort() throws Exception {
        assertEquals(0, runInit("--edge-address", "10.0.0.5", "--edge-port", "2222").exit(), output());
        assertEquals(List.of("10.0.0.5:2222"), probed);
        assertTrue(remoteFile("nodes/gateway.yml").contains("sshPort: 2222"), remoteFile("nodes/gateway.yml"));
        assertTrue(output().contains("10.0.0.5:2222"), output());
    }

    @Test
    void initSetsEdgeBasePath() throws Exception {
        assertEquals(0, runInit("--base-path", "/apps/").exit(), output());
        String edge = remoteFile("nodes/gateway.yml");
        assertTrue(edge.contains("basePath: /apps\n"), edge);
    }

    @Test
    void languageGoesToClusterYml() throws Exception {
        InitOptions o = InitOptions.parse(args()).withLanguage("en");

        assertEquals(0, run(o).exit(), output());
        assertTrue(remoteFile("cluster.yml").contains("defaultLanguage: en"), remoteFile("cluster.yml"));
    }

    @Test
    void cliHasNoLanguageAndKeepsDefault() throws Exception {
        assertEquals(0, runInit().exit(), output());
        assertTrue(remoteFile("cluster.yml").contains("defaultLanguage: hr"), remoteFile("cluster.yml"));
    }

    @Test
    void confirmedRepoHostKeyIsPinnedWithoutProbe() throws Exception {
        PublicKey gitKey = SshKeys.generateEd25519().getPublic();
        // port 1: nitko ne sluša, kloniranje ne uspije; host ključ git poslužitelja se ipak ne dohvaća (bez TOFU-a)
        InitOptions o = InitOptions.parse(List.of("--base-domain", "apps.example.hr", "--acme-email",
                "admin@example.hr", "--tls", "internal", "--repo", "ssh://git@127.0.0.1:1/infra/klaster.git",
                "--public-address", "203.0.113.10"))
                .withRepoHostKey(PublicKeyEntry.toString(gitKey));

        ClusterInit.Result r = run(o);

        assertEquals(3, r.exit(), output());
        assertNotNull(r.error());
        assertTrue(probed.isEmpty(), "ni git poslužitelj ni edge se ne smiju probati: " + probed);
        String hosts = Files.readString(keys.resolve("known_hosts"));
        assertTrue(hosts.contains(PublicKeyEntry.toString(gitKey).split(" ")[1]), hosts);
        assertTrue(hosts.contains("[127.0.0.1]:1"), hosts);
    }

    /** install.sh daje otiske ključeva iz /etc/ssh: edge s drugim ključem se odbija prije ikakvog zapisa (bez TOFU-a). */
    @Test
    void edgeHostKeyMustBeAllowed() throws Exception {
        String fp = SshNodeExecutor.fingerprint(edgeKey);
        ClusterInit.Result r = run(InitOptions.parse(args("--edge-host-keys", "SHA256:drugi," + "SHA256:treci")));

        assertEquals(ClusterInit.EXIT_ERROR, r.exit(), output());
        assertTrue(r.error().contains(fp), r.error());
        try (Git g = Git.open(bare.toFile())) {
            assertTrue(g.getRepository().resolve("HEAD") == null, "ništa se ne smije pushati");
        }
        assertFalse(Files.exists(keys.resolve("age.key")));

        out.reset();
        assertEquals(0, run(InitOptions.parse(args("--edge-host-keys", "SHA256:drugi," + fp))).exit(), output());
    }

    /** {@code --public-address}: javna adresa edgea u {@code nodes/gateway.yml} (wg endpoint), uz SSH adresu. */
    @Test
    void publicAddressFlag() throws Exception {
        assertEquals(0, run(InitOptions.parse(args("--public-address", "203.0.113.10"))).exit(), output());
        String edge = remoteFile("nodes/gateway.yml");
        assertTrue(edge.contains("address: host.docker.internal"), edge);
        assertTrue(edge.contains("publicAddress: 203.0.113.10"), edge);
        for (String bad : List.of("host.docker.internal", "127.0.0.1", "a b", "edge:51820")) {
            assertThrows(IllegalArgumentException.class, () -> InitOptions.parse(args("--public-address", bad)), bad);
        }
    }

    /**
     * Edge na {@code host.docker.internal} (zadano, ručna instalacija) bez {@code --public-address} dao bi ostalim
     * nodeovima nedostižan WireGuard endpoint: init odbija prije ikakvog zapisa (izlaz 2), kao install.sh.
     */
    @Test
    void hostDockerInternalEdgeNeedsPublicAddress() {
        List<String> without = new ArrayList<>(args());
        int i = without.indexOf("--public-address");
        without.subList(i, i + 2).clear();
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> InitOptions.parse(without));
        assertTrue(e.getMessage().contains("--public-address"), e.getMessage());
        List<String> explicit = new ArrayList<>(without);
        explicit.addAll(List.of("--edge-address", "host.docker.internal"));
        assertThrows(IllegalArgumentException.class, () -> InitOptions.parse(explicit));
        // edge na stvarnoj adresi: ona je i endpoint, javna adresa nije obavezna
        List<String> real = new ArrayList<>(without);
        real.addAll(List.of("--edge-address", "198.51.100.7"));
        assertNull(InitOptions.parse(real).publicAddress());
    }

    @Test
    void repoHostKeyFlag() {
        String key = net.slavus.spaas.testsupport.TestKeys.PUBLIC + " komentar";
        InitOptions o = InitOptions.parse(args("--repo-host-key", key));
        assertEquals(key, o.repoHostKey());
        assertThrows(IllegalArgumentException.class,
                () -> InitOptions.parse(args("--repo-host-key", "ssh-ed25519 nije-kljuc")));
        assertThrows(IllegalArgumentException.class,
                () -> InitOptions.parse(args("--edge-host-keys", "MD5:aa:bb")));
        assertEquals(List.of("SHA256:a", "SHA256:b"),
                InitOptions.parse(args("--edge-host-keys", "SHA256:a,SHA256:b")).edgeHostKeysAllowed());
    }

    /** CLI: vlastiti klaster (prekinuto pokretanje nakon pusha) ima svoj izlazni kod; install.sh nastavlja samo na njega. */
    @Test
    void cliExitCodeForOwnCluster() throws Exception {
        assertEquals(0, cli(args()), output());
        out.reset();
        assertEquals(ClusterInit.EXIT_OWN_CLUSTER, cli(args()), output());
    }

    @Test
    void invalidRepoHostKeyRefused() {
        InitOptions o = InitOptions.parse(args()).withRepoHostKey("ssh-ed25519 nije-kljuc");
        assertThrows(IllegalArgumentException.class, () -> o.parsedRepoHostKey());
    }

    @Test
    void initRejectsInvalidBasePath() {
        for (String path : List.of("apps", "/apps/../etc", "/")) {
            out.reset();
            assertEquals(2, cli(args("--base-path", path)), output());
            assertTrue(output().contains("--base-path"), output());
        }
        assertTrue(probed.isEmpty());
    }

    @Test
    void initRejectsInvalidEdgePort() {
        for (String port : List.of("0", "65536", "ssh")) {
            out.reset();
            assertEquals(2, cli(args("--edge-port", port)), output());
            assertTrue(output().contains("--edge-port"), output());
        }
        assertTrue(probed.isEmpty());
    }

    @Test
    void initRefusesExistingCluster() throws Exception {
        Path seed = tmp.resolve("seed");
        try (Git g = Git.cloneRepository().setURI(bare.toUri().toString()).setDirectory(seed.toFile()).call()) {
            Files.writeString(seed.resolve("cluster.yml"), "name: postojeci\n");
            g.add().addFilepattern("cluster.yml").call();
            PersonIdent who = new PersonIdent("r", "r@x");
            g.commit().setMessage("postojeći klaster").setAuthor(who).setCommitter(who).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        String before = headOfRemote();

        ClusterInit.Result r = runInit();

        assertNotEquals(0, r.exit());
        assertEquals(ClusterInit.EXIT_HAS_CLUSTER, r.exit());
        assertEquals(before, headOfRemote());
        assertTrue(output().contains("cluster.yml"), output());
        assertFalse(Files.exists(keys.resolve("age.key")), "age ključ ne smije nastati za postojeći klaster");
        assertTrue(probed.isEmpty(), "edge se ne smije ni dirati");
        assertFalse(Files.exists(state.resolve("repo")), "privremena radna kopija se ne zadržava");
    }

    @Test
    void initRejectsMissingRequiredFlag() {
        int code = cli(List.of("--base-domain", "apps.example.hr"));

        assertNotEquals(0, code);
        assertTrue(output().contains("--acme-email"), output());
        assertFalse(Files.exists(keys.resolve("id_ed25519")));
    }

    @Test
    void keygenCreatesOnceAndPrintsPublicKey() throws Exception {
        assertEquals(0, InitCommand.keygen(keys, new PrintStream(out, true, StandardCharsets.UTF_8)));
        String first = output().strip();
        assertTrue(first.startsWith("ssh-ed25519 "), first);
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(keys.resolve("id_ed25519"))));

        out.reset();
        assertEquals(0, InitCommand.keygen(keys, new PrintStream(out, true, StandardCharsets.UTF_8)));
        // samo ključ, jedan redak (install.sh ga čita), i isti ključ pri ponovnom pokretanju
        assertEquals(first, output().strip());
        assertEquals(1, output().strip().lines().count());
    }

    private String headOfRemote() throws Exception {
        try (Git g = Git.open(bare.toFile())) {
            return g.getRepository().resolve(Constants.HEAD).name();
        }
    }
}
