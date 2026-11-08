package net.slavus.spaas.change;

import net.slavus.spaas.node.NodeExecutor;

/** Daje izvršitelja za node po imenu; pozivatelj ga zatvara nakon operacije. */
@FunctionalInterface
public interface NodeExecutors {
    NodeExecutor forNode(String node);
}
