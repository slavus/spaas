package net.slavus.spaas.upgrade;

import java.util.List;
import net.slavus.spaas.compose.Violation;

/**
 * Pregled nadogradnje kontejnera prije potvrde (ništa nije promijenjeno). {@code backupBefore} je stvarni izbor
 * (za Postgres novu glavnu verziju uvijek true, tada je {@code backupForced}); {@code steps} su koraci posla redom,
 * {@code composeDiff} razlika {@code compose.yml} u gitu. {@code warnings} s kodom {@code BACKUP_RUNNING} znače da
 * pokretanje trenutno čeka backup. {@code downtimeMinutes}: procjena zastoja (null kad je kratak, samo restart
 * kontejnera).
 */
public record UpgradePlan(String service, String container, String fromImage, String toImage, boolean backupBefore,
        boolean backupForced, boolean pgMajor, List<String> steps, String composeDiff, List<Violation> warnings,
        Integer downtimeMinutes) {}
