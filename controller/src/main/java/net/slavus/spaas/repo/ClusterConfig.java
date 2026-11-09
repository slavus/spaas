package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;

public record ClusterConfig(
        String name,
        String baseDomain,
        String acmeEmail,
        String dnsProvider,
        TlsMode tlsMode,
        Network network,
        String edgeNode,
        String basePath,
        boolean allowServicesOnEdge,
        String defaultLanguage,
        String wgSubnet,
        int hostPortStart,
        CaddyState caddy) {

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, null);
    }

    public ClusterConfig {
        if (tlsMode == null) tlsMode = TlsMode.DNS;
        if (network == null) network = Network.WIREGUARD;
        if (basePath == null) basePath = "/services";
        if (defaultLanguage == null) defaultLanguage = "hr";
        if (wgSubnet == null) wgSubnet = "10.10.0.0/24";
        if (hostPortStart == 0) hostPortStart = 18000;
    }

    /**
     * Stanje preuzetog Caddyja na edge nodeu: stari projekt (ili samostalni kontejner) je zaustavljen, a spaas Caddy
     * se uz mrežu {@code edge} spaja i na {@code extraNetworks} starog Caddyja. {@code dir} je direktorij spaas
     * Caddyja ispod {@code basePath} (zadano {@code caddy}; {@code spaas-caddy} kad je {@code caddy} zauzet).
     */
    public record CaddyState(boolean takenOver, String oldProject, String oldContainer, List<String> extraNetworks,
            String dir) {

        /** Zadani direktorij (i ime compose projekta) spaas Caddyja ispod {@code basePath}. */
        public static final String DEFAULT_DIR = "caddy";

        public CaddyState {
            if (dir == null || dir.isBlank()) dir = DEFAULT_DIR;
            if (!ServiceName.isValid(dir)) {
                throw new IllegalArgumentException("Neispravan direktorij spaas Caddyja: " + dir);
            }
        }
    }

    /** Direktorij spaas Caddyja ispod {@code basePath} ({@code <basePath>/<dir>/compose.yml, conf/}). */
    public String caddyDir() {
        return caddy == null ? CaddyState.DEFAULT_DIR : caddy.dir();
    }

    public enum TlsMode {
        DNS,
        INTERNAL;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public enum Network {
        WIREGUARD,
        SWARM;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
