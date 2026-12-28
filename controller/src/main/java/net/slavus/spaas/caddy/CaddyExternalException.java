package net.slavus.spaas.caddy;

import net.slavus.spaas.repo.ClusterConfig;

/** Radnja vrijedi samo za Caddy kojim upravlja spaas, a klaster koristi korisnikov: 409 {@value #CODE}. */
public class CaddyExternalException extends IllegalStateException {

    public static final String CODE = "CADDY_EXTERNAL";

    public CaddyExternalException(String message) {
        super(message);
    }

    /** Baca kad klaster koristi korisnikov Caddy ({@code caddy.mode: external}). */
    public static void requireManaged(ClusterConfig c, String what) {
        if (c.externalCaddy()) {
            throw new CaddyExternalException(what + " nije dostupno: gateway koristi tvoj Caddy ("
                    + c.caddyTarget().container() + "), a spaas mu ne mijenja konfiguraciju ni image");
        }
    }
}
