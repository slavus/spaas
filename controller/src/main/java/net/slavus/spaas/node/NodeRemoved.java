package net.slavus.spaas.node;

/**
 * Stanje kontrolera vezano uz node (SQLite, keševi) koje uklanjanje noda briše, da node dodan ponovno pod istim imenom
 * krene čist. Zove se nakon commita uklanjanja, dok uklanjanje drži node ({@link NodeOps}), izvan RepoLocka.
 */
public interface NodeRemoved {

    /** Briše stanje noda {@code node}; ne baca zbog noda koji stanja nema. */
    void forget(String node);
}
