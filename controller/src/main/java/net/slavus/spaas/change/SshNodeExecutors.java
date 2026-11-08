package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Produkcijski {@link NodeExecutors}: nova SSH veza po pozivu, iz {@code nodes/<n>.yml} i ključa kontrolera. */
@ApplicationScoped
public class SshNodeExecutors implements NodeExecutors {

    private final GitStore git;
    private final Path keyFile;

    @Inject
    public SshNodeExecutors(GitStore git, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this.git = git;
        this.keyFile = Path.of(keysDir, "id_ed25519");
    }

    @Override
    public NodeExecutor forNode(String name) {
        NodeConfig node = ClusterState.load(git).nodes().get(name);
        if (node == null) {
            throw new IllegalArgumentException("Node ne postoji u nodes/: " + name);
        }
        if (node.mode() != NodeConfig.Mode.SSH) {
            throw new IllegalStateException("Način rada " + node.mode().yamlValue() + " nije podržan (node " + name + ")");
        }
        return forConfig(node);
    }

    @Override
    public NodeExecutor forConfig(NodeConfig node) {
        return new SshNodeExecutor(node, SshKeys.load(keyFile));
    }
}
