package net.slavus.spaas.change;

import java.util.List;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;

/**
 * Imena servisa koja su direktoriji pored servisa ispod bazne putanje: kontroler ({@code /apps/spaas}) i Caddy
 * ({@code /apps/<caddy.dir>}). Provjerava se pri stvaranju, preuzimanju (i izvedenom imenu) i usklađivanju.
 */
public final class ReservedNames {

    public static final String CONTROLLER_DIR = "spaas";

    private ReservedNames() {}

    /** @throws ValidationException SERVICE_NAME_RESERVED */
    public static void check(String svc, ClusterConfig c) {
        boolean controller = CONTROLLER_DIR.equals(svc);
        if (!controller && !c.caddyDir().equals(svc)) return;
        throw new ValidationException(List.of(new Violation("SERVICE_NAME_RESERVED", null,
                "Ime " + svc + " rezervirano je za direktorij " + (controller ? "kontrolera" : "Caddyja")
                        + " ispod bazne putanje (npr. /apps/" + svc + "). Odaberi drugo ime.")));
    }
}
