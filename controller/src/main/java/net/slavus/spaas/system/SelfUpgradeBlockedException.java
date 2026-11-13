package net.slavus.spaas.system;

import java.util.Set;

/**
 * Nadogradnja spaasa se ne može pokrenuti (blokada plana): 409 kad nešto drugo radi ({@code JOBS_RUNNING},
 * {@code SERVICE_BUSY}, {@code NETWORK_MIGRATION_ACTIVE}, {@code SELF_UPGRADE_RUNNING}), inače 422.
 */
public class SelfUpgradeBlockedException extends RuntimeException {

    private static final Set<String> CONFLICTS = Set.of(SelfUpgradeService.JOBS_RUNNING,
            SelfUpgradeService.SERVICE_BUSY, SelfUpgradeService.NETWORK_MIGRATION_ACTIVE,
            SelfUpgradeService.SELF_UPGRADE_RUNNING);

    private final String code;

    public SelfUpgradeBlockedException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public int status() {
        return CONFLICTS.contains(code) ? 409 : 422;
    }
}
