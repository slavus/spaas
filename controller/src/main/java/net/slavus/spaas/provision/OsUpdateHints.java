package net.slavus.spaas.provision;

import java.util.Optional;

/**
 * Izvor stanja ažuriranja OS-a za popis "treba pažnju" ({@link NodeAttention}). Implementira ga Task 9
 * ({@code OsUpdateStatus}) kao CDI bean; bez implementacije pažnja ne sadrži ažuriranja ni restart.
 */
public interface OsUpdateHints {

    /** Broj sigurnosnih ažuriranja koja čekaju i treba li node restart (npr. nakon novog kernela). */
    record Hint(int securityUpdates, boolean rebootRequired) {}

    /** Zadnje poznato stanje noda; prazno ako još nije provjereno. */
    Optional<Hint> hint(String node);
}
