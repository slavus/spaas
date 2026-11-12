package net.slavus.spaas.rbac;

/**
 * CDI događaj: {@code cluster/rbac.yml} se promijenio u commitu {@code commit} (spremanje kroz {@link RbacService},
 * početni {@link RbacBootstrap} ili push s remotea koji je dohvatio {@code RepoWatcher}). Ide nakon otpuštanja
 * {@code RepoLock}a. Provjera prava ionako čita {@code rbac.yml} na svakom zahtjevu (po HEAD-u); događaj služi
 * pozadinskim poslovima (npr. SSH ključevi korisnika na nodeovima).
 */
public record RbacChanged(String commit) {}
