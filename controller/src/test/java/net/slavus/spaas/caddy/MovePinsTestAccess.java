package net.slavus.spaas.caddy;

/** Pristup paketnoj metodi {@link MovePins#upstreamOf} iz testova drugih paketa. */
public final class MovePinsTestAccess {

    private MovePinsTestAccess() {}

    public static String upstream(String caddyfile, String svc) {
        return MovePins.upstreamOf(caddyfile, svc, null);
    }
}
