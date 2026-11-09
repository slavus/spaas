package net.slavus.spaas.provision;

import java.util.Locale;

/**
 * Koraci skripte pripreme ({@code bootstrap/<node>.sh}), redom iz spec 13 (koraci 1–11). Svaki korak je u skripti
 * funkcija {@code step_<ime>} i može se pokrenuti sam ({@code --step <ime>}). Korake 11–13 (compose projekt
 * {@code spaas-node}, mreža {@code edge}, WG handshake i commit) izvodi kontroler.
 */
public enum BootstrapStep {
    KEYS,
    REPOS,
    UPGRADE,
    PACKAGES,
    DOCKER,
    SSHD,
    FAIL2BAN,
    FIREWALL,
    WIREGUARD,
    SYSTEM,
    SELINUX,
    SPAAS_DIRS;

    /** Ime koraka u skripti ({@code step_<ime>}, {@code --step <ime>}, polje {@code step} u izlazu {@code --check}). */
    public String scriptName() {
        return name().toLowerCase(Locale.ROOT);
    }
}
