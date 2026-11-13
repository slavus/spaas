package net.slavus.spaas.init;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InitCommandTest {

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

    private int runInit(String... extra) {
        List<String> args = new ArrayList<>(List.of("init",
                "--base-domain", "apps.example.hr",
                "--acme-email", "admin@example.hr",
                "--dns-provider", "hetzner",
                "--repo", bare.toUri().toString()));
        args.addAll(List.of(extra));
        InitCommand.HostKeyProbe probe = (host, port) -> {
            probed.add(host + ":" + port);
            return edgeKey;
        };
        return InitCommand.init(args, keys, state, probe, new PrintStream(out, true, StandardCharsets.UTF_8));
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
        int code = runInit();

        assertEquals(0, code, output());
        Path age = keys.resolve("age.key");
        Path ssh = keys.resolve("id_ed25519");
        assertTrue(Files.exists(age));
        assertTrue(Files.exists(ssh));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(age)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(ssh)));

        String cluster = remoteFile("cluster.yml");
        assertTrue(cluster.contains("basePath: /services"), cluster);
        assertTrue(cluster.contains("allowServicesOnEdge: true"), cluster);
        assertTrue(cluster.contains("edgeNode: edge"), cluster);
        assertTrue(cluster.contains("baseDomain: apps.example.hr"), cluster);
        assertTrue(cluster.contains("dnsProvider: hetzner"), cluster);
        // novi repo je odmah u trenutnom formatu: bez migracije pri prvom pokretanju kontrolera
        assertTrue(cluster.contains("formatVersion: " + net.slavus.spaas.repo.RepoFormat.CURRENT), cluster);

        String edge = remoteFile("nodes/edge.yml");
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
    void initWritesBuiltinProfilesInInitCommit() throws Exception {
        int code = runInit();

        assertEquals(0, code, output());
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
        int code = runInit("--edge-address", "10.0.0.5", "--tls", "internal");

        assertEquals(0, code, output());
        assertEquals(List.of("10.0.0.5:22"), probed);
        assertTrue(remoteFile("nodes/edge.yml").contains("address: 10.0.0.5"));
        assertTrue(remoteFile("cluster.yml").contains("tlsMode: internal"));
        assertTrue(remoteFile("caddy/Caddyfile").contains("tls internal"));
    }

    @Test
    void initUsesGivenEdgePort() throws Exception {
        int code = runInit("--edge-address", "10.0.0.5", "--edge-port", "2222");

        assertEquals(0, code, output());
        assertEquals(List.of("10.0.0.5:2222"), probed);
        assertTrue(remoteFile("nodes/edge.yml").contains("sshPort: 2222"), remoteFile("nodes/edge.yml"));
        assertTrue(output().contains("10.0.0.5:2222"), output());
    }

    @Test
    void initSetsEdgeBasePath() throws Exception {
        int code = runInit("--base-path", "/apps/");

        assertEquals(0, code, output());
        String edge = remoteFile("nodes/edge.yml");
        assertTrue(edge.contains("basePath: /apps\n"), edge);
    }

    @Test
    void initRejectsInvalidBasePath() {
        for (String path : List.of("apps", "/apps/../etc", "/")) {
            out.reset();
            int code = runInit("--base-path", path);

            assertEquals(2, code, output());
            assertTrue(output().contains("--base-path"), output());
        }
        assertTrue(probed.isEmpty());
    }

    @Test
    void initRejectsInvalidEdgePort() {
        for (String port : List.of("0", "65536", "ssh")) {
            out.reset();
            int code = runInit("--edge-port", port);

            assertEquals(2, code, output());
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

        int code = runInit();

        assertNotEquals(0, code);
        assertEquals(before, headOfRemote());
        assertTrue(output().contains("cluster.yml"), output());
        assertFalse(Files.exists(keys.resolve("age.key")), "age ključ ne smije nastati za postojeći klaster");
        assertTrue(probed.isEmpty(), "edge se ne smije ni dirati");
        assertFalse(Files.exists(state.resolve("repo")), "privremena radna kopija se ne zadržava");
    }

    @Test
    void initRejectsMissingRequiredFlag() {
        InitCommand.HostKeyProbe probe = (h, p) -> edgeKey;
        int code = InitCommand.init(List.of("init", "--base-domain", "apps.example.hr"), keys, state, probe,
                new PrintStream(out, true, StandardCharsets.UTF_8));

        assertNotEquals(0, code);
        assertTrue(output().contains("--acme-email"), output());
        assertFalse(Files.exists(keys.resolve("id_ed25519")));
    }

    private String headOfRemote() throws Exception {
        try (Git g = Git.open(bare.toFile())) {
            return g.getRepository().resolve(Constants.HEAD).name();
        }
    }
}
