package net.slavus.spaas.backup;

import java.util.List;
import java.util.Map;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Vraćanje snimke kao povratak na stanje prije commita („Vrati na stanje prije“ u Povijesti): naslov posla i poruka
 * commita navode povratak, commit nosi trailer {@code Spaas-Backup} sigurnosne snimke, a servis mora i dalje biti na
 * nodeu {@code expectedNode} (premješten servis se ne vraća ovim putem) s {@code compose.yml} u gitu jednakim
 * {@code expectedCompose} (ili null: bez te provjere), kakvo je bilo kad je povratak provjeren. {@code trailers} su
 * dodatni traileri commita (npr. oznaka povratka za usklađivanje nakon pada kontrolera).
 *
 * <p>{@code layout} (ili null): snimka ima drugu glavnu verziju Postgresa nego servis sada, pa se dump ne smije
 * vraćati u trenutni direktorij podataka ni u trenutni image. Nakon zaustavljanja servisa trenutni direktorij ide na
 * stranu (s trajnim upisom), na mjesto dolazi prazni, a na node compose iz snimke (stari image i stari mount); baza se
 * tada inicijalizira i dump vraća u nju.
 */
public record RestoreRollback(String title, String message, String expectedNode, byte[] expectedCompose,
        Map<String, String> trailers, DataLayout layout) {

    public RestoreRollback {
        trailers = trailers == null ? Map.of() : Map.copyOf(trailers);
    }

    /** Bez provjere composea i bez dodatnih trailera. */
    public RestoreRollback(String title, String message, String expectedNode, DataLayout layout) {
        this(title, message, expectedNode, null, Map.of(), layout);
    }

    /** Zamjena direktorija podataka baze za vraćanje snimke druge glavne verzije (vidi opis zapisa). */
    public interface DataLayout {

        /**
         * Servis je zaustavljen, a ništa još nije vraćeno: trenutni direktorij na stranu (trajni upis prije
         * premještanja), prazni na njegovo mjesto i {@code snapshotCompose} na node. Baca kad ne uspije; tada se zove
         * {@link #undo}.
         */
        void prepare(NodeExecutor ex, Job job, byte[] snapshotCompose);

        /** Baze {@code live} pokrenute su na praznom direktoriju: čeka kraj inicijalizacije prije vraćanja dumpa. */
        void awaitInitialized(NodeExecutor ex, Job job, List<String> live);

        /** Commit je napravljen (i kad primjena nije uspjela): direktorij na strani čuva se do roka. Ne baca. */
        void done(Job job);

        /**
         * Vraćanje nije uspjelo nakon {@link #prepare} (a prije commita): trenutni direktorij i compose natrag, servis
         * pokrenut. Ne baca; true kad je servis vraćen i pokrenut.
         */
        boolean undo(NodeExecutor ex, Job job);

        /**
         * Kraj posla, umjesto puštanja servisa: s nedovršenim povratkom (trajni upis postoji) servis ostaje zauzet bez
         * trenutka u kojem je slobodan, inače se pušta. Ne baca.
         */
        void handOver();
    }
}
