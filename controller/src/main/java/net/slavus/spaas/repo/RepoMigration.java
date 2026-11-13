package net.slavus.spaas.repo;

/**
 * Migracija formata repoa s {@link #from()} na {@code from() + 1}. Mijenja samo kroz {@link MigrationContext} (ništa
 * ne commita ni ne pusha sama) i mora podići {@code formatVersion} u {@code cluster.yml} na {@code from() + 1}. Ne smije
 * izgubiti podatke: polja koja ne poznaje ostavlja kakva jesu. Greška (iznimka) znači da cijeli lanac ne ide u git.
 */
public interface RepoMigration {

    int from();

    /** Kratak opis za log (hrvatski). */
    String title();

    void apply(MigrationContext ctx);
}
