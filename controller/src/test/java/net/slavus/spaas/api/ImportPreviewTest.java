package net.slavus.spaas.api;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.slavus.spaas.api.dto.ImportRequest;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ImportResult;
import net.slavus.spaas.repo.JGitStore;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.lib.PersonIdent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Pregled uvoza za izabrani node: ono što korisnik vidi je ono što se commita. */
class ImportPreviewTest {

    static final String COMPOSE = """
            services:
              web:
                image: nginx:1.27
                ports: ["8080:80"]
            """;

    @TempDir Path tmp;
    JGitStore store;

    @BeforeEach
    void setUp() throws Exception {
        Path bare = tmp.resolve("remote.git");
        Git.init().setBare(true).setInitialBranch("main").setDirectory(bare.toFile()).call().close();
        Path dir = tmp.resolve("seed");
        Git.init().setInitialBranch("main").setDirectory(dir.toFile()).call().close();
        Map<String, String> files = Map.of(
                "cluster.yml", "name: t\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n",
                "nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\nwgIp: 10.10.0.1\n",
                "nodes/n2.yml", "name: n2\naddress: 127.0.0.2\nhostKey: SHA256:y\nwgIp: 10.10.0.2\n",
                "services/svc-a/app.yml", "name: svc-a\nnode: n2\ndomain: a.test.local\nexpose: {container: web, port: 80}\n"
                        + "hostPort: 18000\n");
        try (Git g = Git.open(dir.toFile())) {
            g.remoteAdd().setName("origin").setUri(new org.eclipse.jgit.transport.URIish(bare.toUri().toString())).call();
            for (var e : files.entrySet()) {
                Path f = dir.resolve(e.getKey());
                Files.createDirectories(f.getParent() == null ? dir : f.getParent());
                Files.writeString(f, e.getValue());
                g.add().addFilepattern(e.getKey()).call();
            }
            PersonIdent r = new PersonIdent("r", "r@x");
            g.commit().setMessage("seed").setAuthor(r).setCommitter(r).call();
            g.push().setRemote("origin").add("HEAD:refs/heads/main").call();
        }
        store = new JGitStore(tmp.resolve("work"), bare.toUri().toString(), null);
    }

    private ImportResult preview(String node, String domain) {
        return ImportResource.preview(new ImportRequest("svc", COMPOSE, node, domain), () -> ClusterState.load(store));
    }

    private static ComposeFile parse(ImportResult r) {
        return ComposeFile.parse(r.compose());
    }

    @Test
    void withoutNodeIsEdgeImport() {
        ComposeFile f = parse(preview(null, null));
        assertEquals(List.of("internal", "edge"), f.networks("web"));
        assertEquals(List.of(), f.ports("web"));
    }

    @Test
    void customDomainPreviewWarnsAboutDns() {
        List<String> notes = preview("edge", "www.drugi.hr").notes();
        assertTrue(notes.stream().anyMatch(n -> n.contains("www.drugi.hr") && n.contains("DNS")), notes.toString());
        assertTrue(preview("edge", "svc.test.local").notes().stream().noneMatch(n -> n.contains("DNS")));
    }

    @Test
    void edgeNodeIsEdgeImport() {
        assertArrayEquals(preview(null, null).compose(), preview("edge", "svc.test.local").compose());
    }

    @Test
    void remoteNodeWithDomainPublishesOnWgIpWithNextFreePort() {
        ComposeFile f = parse(preview("n2", "svc.test.local"));
        assertEquals(List.of("10.10.0.2:18001:80"), f.ports("web"));
        assertEquals(List.of("internal"), f.networks("web"));
    }

    @Test
    void remoteNodeWithoutDomainHasNoEdgeNetworkAndNoPublish() {
        ComposeFile f = parse(preview("n2", null));
        assertEquals(List.of(), f.ports("web"));
        assertEquals(List.of("internal"), f.networks("web"));
        assertFalse(f.definitions("networks").containsKey("edge"));
    }

    @Test
    void unknownNodeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> preview("nema", null));
    }
}
