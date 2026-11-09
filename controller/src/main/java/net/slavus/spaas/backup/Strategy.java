package net.slavus.spaas.backup;

import java.util.Locale;
import net.slavus.spaas.compose.BackupKind;
import net.slavus.spaas.compose.ComposeFile;

/** Strategija backupa jednog kontejnera (spec 11). */
public enum Strategy {
    POSTGRES,
    MARIADB,
    REDIS,
    SQLITE,
    FILES,
    NONE;

    public static final String LABEL = "spaas.backup";
    public static final String SQLITE_PATH_LABEL = "spaas.backup.sqlite";

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Baza koja se dumpa dok radi (u načinu app-stop ostaje pokrenuta). */
    public boolean isDatabase() {
        return this == POSTGRES || this == MARIADB || this == REDIS;
    }

    /** Iz labele {@code spaas.backup}; bez ispravne labele prepoznaje se po imageu ({@link BackupKind#detect}). */
    public static Strategy of(ComposeFile f, String container) {
        String label = f.labels(container).get(LABEL);
        if (label != null) {
            for (Strategy s : values()) {
                if (s.label().equals(label.trim())) {
                    return s;
                }
            }
        }
        return valueOf(BackupKind.detect(f.image(container), !f.volumes(container).isEmpty()).name());
    }
}
