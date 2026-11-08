package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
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
        int hostPortStart) {

    public ClusterConfig {
        if (tlsMode == null) tlsMode = TlsMode.DNS;
        if (network == null) network = Network.WIREGUARD;
        if (basePath == null) basePath = "/services";
        if (defaultLanguage == null) defaultLanguage = "hr";
        if (wgSubnet == null) wgSubnet = "10.10.0.0/24";
        if (hostPortStart == 0) hostPortStart = 18000;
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
