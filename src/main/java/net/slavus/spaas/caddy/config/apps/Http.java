package net.slavus.spaas.caddy.config.apps;

import java.util.List;
import java.util.Map;

public record Http(
    Integer httpPort,
    Integer httpsPort,
    Integer gracePeriod,
    Integer shutdownDelay,
    Map<String, Server> servers,
    Metrics metrics
) {
    // Static inner record za Metrics
    public static record Metrics(Boolean perHost) {
    }

    // Static inner record za Server
    public static record Server(
        List<String> listen,
        List<ListenerWrapper> listenerWrappers,
        Integer readTimeout,
        Integer readHeaderTimeout,
        Integer writeTimeout,
        Integer idleTimeout,
        Integer keepaliveInterval,
        Integer maxHeaderBytes,
        Boolean enableFullDuplex,
        List<Route> routes,
        Errors errors,
        Map<String, Route> namedRoutes,
        List<TlsConnectionPolicy> tlsConnectionPolicies,
        AutomaticHttps automaticHttps,
        Boolean strictSniHost,
        Object trustedProxies,
        List<String> clientIpHeaders,
        Integer trustedProxiesStrict,
        Logs logs,
        List<String> protocols,
        List<List<String>> listenProtocols,
        Metrics metrics
    ) {
        // Inner records za Server
        public static record ListenerWrapper(
            String wrapper,
            Map<String, Object> config
        ) {
        }

        public static record Route(
            String group,
            List<Map<String, Object>> match,
            List<Map<String, Object>> handle,
            Boolean terminal
        ) {
        }
        
        public static record Errors(
            List<Route> routes
        ) {
        }
        
        public static record TlsConnectionPolicy(
            Object match,
            CertificateSelection certificateSelection,
            List<String> cipherSuites,
            List<String> curves,
            List<String> alpn,
            String protocolMin,
            String protocolMax,
            Boolean drop,
            ClientAuthentication clientAuthentication,
            String defaultSni,
            String fallbackSni,
            String insecureSecretsLog,
            Object handshakeContext
        ) {
            public static record CertificateSelection(
                List<Object> serialNumber,
                List<String> subjectOrganization,
                Integer publicKeyAlgorithm,
                List<String> anyTag,
                List<String> allTags
            ) {
            }
            
            public static record ClientAuthentication(
                Object ca,
                List<String> trustedCaCerts,
                List<String> trustedCaCertsPemFiles,
                List<String> trustedLeafCerts,
                List<Object> verifiers,
                String mode
            ) {
            }
        }
        
        public static record AutomaticHttps(
            Boolean disable,
            Boolean disableRedirects,
            Boolean disableCertificates,
            List<String> skip,
            List<String> skipCertificates,
            Boolean ignoreLoadedCertificates,
            Boolean preferWildcard
        ) {
        }
        
        public static record Logs(
            String defaultLoggerName,
            Map<String, List<String>> loggerNames,
            List<String> skipHosts,
            Boolean skipUnmappedHosts,
            Boolean shouldLogCredentials,
            Boolean trace
        ) {
        }
    }
}
