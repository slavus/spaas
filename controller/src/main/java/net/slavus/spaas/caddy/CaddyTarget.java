package net.slavus.spaas.caddy;

/**
 * Caddy gatewaya na koji se primjenjuju rute: {@code dir} je direktorij spaas Caddyja ispod {@code basePath}. Uz
 * {@code caddy.mode: external} {@code container} je ime korisnikova kontejnera, a {@code network} mreža gatewaya na
 * kojoj mora biti; inače su null.
 */
public record CaddyTarget(String dir, String container, String network) {

    /** spaas Caddy u {@code <basePath>/<dir>}. */
    public static CaddyTarget managed(String dir) {
        return new CaddyTarget(dir, null, null);
    }

    public boolean external() {
        return container != null;
    }
}
