package net.slavus.spaas.backup;

import java.util.List;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Vraćanje snimke kao povratak na stanje prije commita („Vrati na stanje prije“ u Povijesti): naslov posla i poruka
 * commita navode povratak, commit nosi trailer {@code Spaas-Backup} sigurnosne snimke, a servis mora i dalje biti na
 * nodeu {@code expectedNode} (premješten servis se ne vraća ovim putem).
 *
 * <p>{@code layout} (ili null): snimka ima drugu glavnu verziju Postgresa nego servis sada, pa se dump ne smije
 * vraćati u trenutni direktorij podataka ni u trenutni image. Nakon zaustavljanja servisa trenutni direktorij ide na
 * stranu (s trajnim upisom), na mjesto dolazi prazni, a na node compose iz snimke (stari image i stari mount); baza se
 * tada inicijalizira i dump vraća u nju.
 */
public record RestoreRollback(String title, String message, String expectedNode, DataLayout layout) {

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

        /** Commit je napravljen: direktorij na strani čuva se do roka. Ne baca. */
        void done(Job job);

        /**
         * Vraćanje nije uspjelo nakon {@link #prepare} (a prije commita): trenutni direktorij i compose natrag, servis
         * pokrenut. Ne baca; true kad je servis vraćen i pokrenut.
         */
        boolean undo(NodeExecutor ex, Job job);

        /** Posao je pustio servis: nedovršen povratak (trajni upis postoji) ga ponovno zauzima. Ne baca. */
        void released();
    }
}
