package net.slavus.spaas.provision;

import java.util.List;
import java.util.Optional;

/**
 * Izvor stanja ažuriranja OS-a za popis "treba pažnju" ({@link NodeAttention}). Implementira ga
 * {@code osupdate.OsUpdateStatusService} kao CDI bean; bez implementacije pažnja ne sadrži ažuriranja ni restart.
 */
public interface OsUpdateHints {

    /** Dodatna napomena (npr. paketi Dockera zadržani, restart zakazan ili preskočen): vrsta, težina i poruka. */
    record Note(String kind, String severity, String message) {}

    /**
     * Broj sigurnosnih ažuriranja koja čekaju, treba li node restart (npr. nakon novog kernela) i dodatne napomene.
     */
    record Hint(int securityUpdates, boolean rebootRequired, List<Note> notes) {

        public Hint(int securityUpdates, boolean rebootRequired) {
            this(securityUpdates, rebootRequired, List.of());
        }
    }

    /** Zadnje poznato stanje noda; prazno ako još nije provjereno. */
    Optional<Hint> hint(String node);
}
