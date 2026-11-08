package net.slavus.spaas.change;

import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;

/** Daje izvršitelja za node po imenu; pozivatelj ga zatvara nakon operacije. */
@FunctionalInterface
public interface NodeExecutors {
    NodeExecutor forNode(String node);

    /** Izvršitelj za node koji još nije u repou (npr. provjera veze prije dodavanja). */
    default NodeExecutor forConfig(NodeConfig node) {
        throw new UnsupportedOperationException("forConfig nije podržan");
    }
}
