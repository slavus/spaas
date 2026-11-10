package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.compose.Violation;

/**
 * Ishod spremanja: commit je uvijek pushan; {@code applyError} je null kad primjena nije tražena ili je uspjela.
 * {@code warnings} su upozorenja koja ne blokiraju spremanje (npr. vlastita domena: DNS mora pokazivati na edge).
 */
public record ChangeResult(String commit, boolean applied, String applyError, List<Violation> warnings) {

    public ChangeResult(String commit, boolean applied, String applyError) {
        this(commit, applied, applyError, List.of());
    }
}
