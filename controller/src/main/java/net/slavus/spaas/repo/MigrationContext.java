package net.slavus.spaas.repo;

import java.util.List;
import java.util.Optional;

/**
 * Pogled migracije na repo: HEAD uz izmjene prethodnih koraka lanca (zapisi i brisanja još nisu u gitu). Sve izmjene
 * lanca idu u jedan commit tek kad svi koraci uspiju.
 */
public interface MigrationContext {

    /** Sadržaj datoteke (s izmjenama lanca); prazno kad je nema ili je obrisana. */
    Optional<byte[]> read(String path);

    void write(String path, byte[] b);

    void delete(String path);

    /** Sve putanje datoteka (rekurzivno, abecedno) koje počinju s {@code prefix}, s izmjenama lanca. */
    List<String> list(String prefix);
}
