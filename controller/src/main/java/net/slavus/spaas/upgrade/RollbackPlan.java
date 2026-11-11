package net.slavus.spaas.upgrade;

import java.util.List;
import net.slavus.spaas.repo.CommitInfo;

/**
 * Pregled „Vrati na stanje prije“ za commit {@code commit} servisa {@code service} (ništa nije promijenjeno).
 * {@code snapshotTs} je snimka iz traileru {@code Spaas-Backup}; {@code method} je {@value #KEPT_DIR} (stari
 * direktorij podataka nakon nove glavne verzije Postgresa još postoji) ili {@value #RESTORE} (vraćanje snimke).
 * {@code laterCommits} su kasniji commitovi servisa, najnoviji prvi: povratak ih poništava.
 */
public record RollbackPlan(String commit, String service, String snapshotTs, String method,
        List<CommitInfo> laterCommits, List<String> steps, List<String> warnings) {

    public static final String RESTORE = "restore";
    public static final String KEPT_DIR = "kept-dir";

    public RollbackPlan {
        laterCommits = List.copyOf(laterCommits);
        steps = List.copyOf(steps);
        warnings = List.copyOf(warnings);
    }
}
