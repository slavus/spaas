package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import net.slavus.spaas.i18n.Languages;
import net.slavus.spaas.templates.CatalogSource;

/**
 * {@code adminIps}: IP adrese ili CIDR-ovi admina (npr. fail2ban ih ne blokira); prazno ako nisu navedeni.
 * {@code catalogs}: izvori kataloga predložaka ({@link CatalogSource}); prazno dok se ne dodaju.
 */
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
        CaddyState caddy,
        BackupTarget backup,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> adminIps,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<CatalogSource> catalogs,
        @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Registry> registries,
        @JsonInclude(JsonInclude.Include.NON_NULL) GitSettings git) {

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup, List<String> adminIps,
            List<CatalogSource> catalogs, List<Registry> registries) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs, registries, null);
    }

    /**
     * Postavke gita klastera ({@code git} u cluster.yml). {@code probeAllow}: hostovi na koje proba novog remotea
     * ({@code POST /api/cluster/git-remote/probe}) smije i kad nisu javni ili nisu na uobičajenom SSH portu (git
     * poslužitelj u vlastitoj mreži); mijenja se samo u {@code cluster.yml}.
     */
    public record GitSettings(@JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> probeAllow) {
        public GitSettings {
            probeAllow = probeAllow == null ? List.of() : List.copyOf(probeAllow);
        }
    }

    /** {@code git.probeAllow} ili prazno. */
    public List<String> gitProbeAllow() {
        return git == null ? List.of() : git.probeAllow();
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup, List<String> adminIps,
            List<CatalogSource> catalogs) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs, null);
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup, List<String> adminIps) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, null);
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, null, null);
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, null);
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, null);
    }

    public ClusterConfig {
        if (tlsMode == null) tlsMode = TlsMode.DNS;
        if (network == null) network = Network.WIREGUARD;
        if (basePath == null) basePath = "/services";
        if (defaultLanguage == null) defaultLanguage = Languages.DEFAULT;
        if (!Languages.isSupported(defaultLanguage)) {
            // ručno upisan cluster.yml: nepoznat jezik ne ruši učitavanje klastera
            // jednom po vrijednosti: ClusterState.load se zove stalno
            if (UNKNOWN_LANGS_WARNED.add(String.valueOf(defaultLanguage))) {
                org.jboss.logging.Logger.getLogger(ClusterConfig.class).warnf(
                        "cluster.yml: nepoznat defaultLanguage '%s', koristi se %s", defaultLanguage,
                        Languages.DEFAULT);
            }
            defaultLanguage = Languages.DEFAULT;
        }
        if (wgSubnet == null) wgSubnet = "10.10.0.0/24";
        if (hostPortStart == 0) hostPortStart = 18000;
        if (adminIps == null) adminIps = List.of();
        for (String ip : adminIps) {
            if (!IpCidr.isValid(ip)) {
                throw new IllegalArgumentException("adminIps: neispravna IP adresa ili CIDR: " + ip);
            }
        }
        adminIps = List.copyOf(adminIps);
        // izvori kataloga se ovdje ne provjeravaju (CatalogSource#validate pri izmjeni i dohvatu): ručno pokvaren
        // unos prikazuje se uz katalog, a ne ruši učitavanje cijelog klastera
        catalogs = catalogs == null ? List.of() : catalogs.stream().filter(java.util.Objects::nonNull).toList();
        registries = registries == null ? List.of()
                : registries.stream().filter(r -> r != null && r.host() != null).toList();
    }

    /** Nepoznati {@code defaultLanguage} za koje je upozorenje već zapisano. */
    private static final java.util.Set<String> UNKNOWN_LANGS_WARNED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Registry imageova s posebnim postavkama ({@code registries} u cluster.yml). Host bez zapisa je javni registry
     * bez vjerodajnica, preko HTTPS-a. {@code insecure: true} dopušta HTTP (samo izričito); vjerodajnice su u
     * {@code secrets/registry/<host>.age}, nikad ovdje.
     */
    public record Registry(String host, boolean insecure) {}

    /**
     * Postavke registryja ili null kad host nema zapis. Host se uspoređuje bez obzira na velika i mala slova (ručno
     * upisan {@code cluster.yml}); Docker Hub alias pozivatelj normalizira ({@code RegistryCredentials.normalizeHost}).
     */
    public Registry registry(String host) {
        if (host == null) return null;
        return registries.stream().filter(r -> r.host().equalsIgnoreCase(host)).findFirst().orElse(null);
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

    /**
     * Cilj backupa klastera ({@code backup} u cluster.yml). {@code type} je {@code s3}, {@code sftp} ili
     * {@code rest} i mora odgovarati prefiksu {@code url}; {@code defaults} su zadana pravila čuvanja;
     * {@code offsiteInCluster} je true kad je cilj u istom klasteru (GUI tada upozorava da nije offsite).
     * {@code sftpHostKey} je potvrđeni javni host ključ SFTP cilja ({@code ssh-ed25519 AAAA...}, iz
     * {@code POST /api/backup/target/probe}); iz njega nastaje {@code /etc/spaas/ssh/known_hosts} na nodeovima.
     */
    public record BackupTarget(String type, String url, ServiceSpec.Keep defaults, boolean offsiteInCluster,
            @JsonInclude(JsonInclude.Include.NON_NULL) String sftpHostKey,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> probeAllow) {

        public static final ServiceSpec.Keep DEFAULT_KEEP = new ServiceSpec.Keep(3, 7, 4, 6);

        /**
         * {@code probeAllow}: hostovi na koje {@code POST /api/backup/target/probe} smije i kad nisu javni ili nisu
         * na portu 22/23 (SFTP u vlastitoj mreži); mijenja se samo u {@code cluster.yml}.
         */
        public BackupTarget {
            if (type == null && url != null) type = typeOf(url);
            if (defaults == null) defaults = DEFAULT_KEEP;
            probeAllow = probeAllow == null ? List.of() : List.copyOf(probeAllow);
        }

        public BackupTarget(String type, String url, ServiceSpec.Keep defaults, boolean offsiteInCluster,
                String sftpHostKey) {
            this(type, url, defaults, offsiteInCluster, sftpHostKey, null);
        }

        public BackupTarget(String type, String url, ServiceSpec.Keep defaults, boolean offsiteInCluster) {
            this(type, url, defaults, offsiteInCluster, null, null);
        }

        /** Tip izveden iz prefiksa adrese ({@code s3:}, {@code sftp:}, {@code rest:}); null ako je nepoznat. */
        public static String typeOf(String url) {
            for (String t : List.of("s3", "sftp", "rest")) {
                if (url.startsWith(t + ":")) return t;
            }
            return null;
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
