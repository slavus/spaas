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
        @JsonInclude(JsonInclude.Include.NON_NULL) GitSettings git,
        @JsonInclude(JsonInclude.Include.NON_NULL) Swarm swarm,
        @JsonInclude(JsonInclude.Include.NON_NULL) NetworkMigration networkMigration,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer formatVersion,
        @JsonInclude(JsonInclude.Include.NON_NULL) String gatewayNetwork) {

    /**
     * Docker mreža gatewaya na koju se spajaju Caddy, kontroler i izloženi kontejneri ({@code gatewayNetwork} u
     * cluster.yml). Klaster bez zapisa (postavljen prije plana 13) ostaje na mreži {@value #LEGACY_GATEWAY_NETWORK};
     * nova instalacija zapisuje {@value #DEFAULT_GATEWAY_NETWORK}. Ime se ne mijenja na živom klasteru (Docker mrežu ne
     * zna preimenovati bez prekida), pa nema ni migracije repoa.
     */
    public static final String LEGACY_GATEWAY_NETWORK = "edge";
    public static final String DEFAULT_GATEWAY_NETWORK = "spaas-network";
    /** Obje mreže gatewaya: ne smiju biti overlay ni postojati na radnom serveru. */
    public static final java.util.Set<String> GATEWAY_NETWORKS = java.util.Set.of(LEGACY_GATEWAY_NETWORK,
            DEFAULT_GATEWAY_NETWORK);
    /** Bazna putanja servisa nove instalacije; klaster bez {@code basePath} ostaje na {@value #LEGACY_BASE_PATH}. */
    public static final String DEFAULT_BASE_PATH = "/apps";
    public static final String LEGACY_BASE_PATH = "/services";

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup, List<String> adminIps,
            List<CatalogSource> catalogs, List<Registry> registries, GitSettings git, Swarm swarm,
            NetworkMigration networkMigration, Integer formatVersion) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs, registries, git, swarm,
                networkMigration, formatVersion, null);
    }

    /** Ime Docker mreže gatewaya ({@link #LEGACY_GATEWAY_NETWORK} kad ga cluster.yml ne navodi). */
    public String gatewayNetworkName() {
        return gatewayNetwork == null ? LEGACY_GATEWAY_NETWORK : gatewayNetwork;
    }

    /** Isti klaster s mrežom gatewaya {@code name} (nova instalacija). */
    public ClusterConfig withGatewayNetwork(String name) {
        return new ClusterConfig(this.name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath,
                allowServicesOnEdge, defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs,
                registries, git, swarm, networkMigration, formatVersion, name);
    }

    public ClusterConfig(String name, String baseDomain, String acmeEmail, String dnsProvider, TlsMode tlsMode,
            Network network, String edgeNode, String basePath, boolean allowServicesOnEdge, String defaultLanguage,
            String wgSubnet, int hostPortStart, CaddyState caddy, BackupTarget backup, List<String> adminIps,
            List<CatalogSource> catalogs, List<Registry> registries, GitSettings git) {
        this(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath, allowServicesOnEdge,
                defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs, registries, git, null,
                null, null);
    }

    /**
     * Postavke Swarm overlaya ({@code swarm} u cluster.yml, plan 9): {@code addrPool} se zadaje samo pri
     * {@code docker swarm init} ({@code --default-addr-pool}; zadani Dockerov {@code 10.0.0.0/8} preklapa wg
     * podmrežu), {@code overlaySubnet} i {@code mtu} (wg0 1420 − VXLAN 50) su postavke attachable overlaya
     * {@code overlay}. {@code clusterId} je ID swarma koji je spaas stvorio (nakon {@code swarm init}); node u swarmu s
     * drugim ID-om je tuđi i spaas ga ne dira. {@code members} su ne-edge nodeovi koji su se pridružili (prijelaz mreže,
     * priprema noda u Swarm načinu); samo na njih smije servis s domenom. Vrijednosti idu u naredbe na nodeu, pa se
     * provjeravaju strogo.
     */
    public record Swarm(String addrPool, String overlaySubnet, Integer mtu, String overlay,
            @JsonInclude(JsonInclude.Include.NON_NULL) String clusterId,
            @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> members) {

        public static final String DEFAULT_ADDR_POOL = "10.248.0.0/16";
        public static final String DEFAULT_OVERLAY_SUBNET = "10.249.0.0/24";
        public static final int DEFAULT_MTU = 1370;
        public static final String DEFAULT_OVERLAY = "spaas-overlay";
        /** Ime Docker mreže: kao ime servisa (ide u compose i u naredbe {@code docker network}). */
        private static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("^[a-z0-9][a-z0-9_.-]{0,62}$");
        private static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile("^[A-Za-z0-9]{1,64}$");

        public Swarm {
            if (addrPool == null || addrPool.isBlank()) addrPool = DEFAULT_ADDR_POOL;
            if (overlaySubnet == null || overlaySubnet.isBlank()) overlaySubnet = DEFAULT_OVERLAY_SUBNET;
            if (mtu == null) mtu = DEFAULT_MTU;
            if (overlay == null || overlay.isBlank()) overlay = DEFAULT_OVERLAY;
            if (!IpCidr.isValid(addrPool) || !addrPool.contains("/") || addrPool.contains(":")) {
                throw new IllegalArgumentException("swarm.addrPool: neispravan IPv4 CIDR: " + addrPool);
            }
            if (!IpCidr.isValid(overlaySubnet) || !overlaySubnet.contains("/") || overlaySubnet.contains(":")) {
                throw new IllegalArgumentException("swarm.overlaySubnet: neispravan IPv4 CIDR: " + overlaySubnet);
            }
            if (mtu < 576 || mtu > 9000) {
                throw new IllegalArgumentException("swarm.mtu mora biti od 576 do 9000: " + mtu);
            }
            if (!NAME.matcher(overlay).matches() || GATEWAY_NETWORKS.contains(overlay) || overlay.equals("internal")) {
                throw new IllegalArgumentException("swarm.overlay: neispravno ime mreže: " + overlay);
            }
            if (clusterId != null && !ID.matcher(clusterId).matches()) {
                throw new IllegalArgumentException("swarm.clusterId: neispravan ID: " + clusterId);
            }
            members = members == null ? List.of() : List.copyOf(members);
        }

        public Swarm(String addrPool, String overlaySubnet, Integer mtu, String overlay) {
            this(addrPool, overlaySubnet, mtu, overlay, null, null);
        }

        public Swarm(String addrPool, String overlaySubnet, Integer mtu, String overlay, String clusterId) {
            this(addrPool, overlaySubnet, mtu, overlay, clusterId, null);
        }

        /** Zadane postavke (kad {@code swarm} u cluster.yml nema). */
        public static final Swarm DEFAULTS = new Swarm(null, null, null, null, null, null);

        public Swarm withClusterId(String id) {
            return new Swarm(addrPool, overlaySubnet, mtu, overlay, id, members);
        }

        /** Je li ne-edge node član spaasovog swarma. */
        public boolean isMember(String node) {
            return members.contains(node);
        }
    }

    /** Isti klaster s {@code formatVersion} (novi repo dobiva {@link RepoFormat#CURRENT}). */
    public ClusterConfig withFormatVersion(int version) {
        return new ClusterConfig(name, baseDomain, acmeEmail, dnsProvider, tlsMode, network, edgeNode, basePath,
                allowServicesOnEdge, defaultLanguage, wgSubnet, hostPortStart, caddy, backup, adminIps, catalogs,
                registries, git, swarm, networkMigration, version, gatewayNetwork);
    }

    /** {@code swarm} iz cluster.yml ili zadane postavke ({@link Swarm#DEFAULTS}). */
    public Swarm swarmSettings() {
        return swarm == null ? Swarm.DEFAULTS : swarm;
    }

    /**
     * Prijelaz mreže u tijeku ({@code networkMigration} u cluster.yml): {@code from} i {@code to} su
     * {@code wireguard}/{@code swarm}, {@code pending} nodeovi koji još nisu prebačeni (redom primjene), {@code done}
     * prebačeni; {@code failedNode} i {@code error} opisuju gdje je primjena stala. Zapis nestaje u završnom commitu.
     */
    public record NetworkMigration(String from, String to, List<String> pending, List<String> done,
            @JsonInclude(JsonInclude.Include.NON_NULL) String failedNode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String error, String startedBy, String startedAt) {

        public NetworkMigration {
            pending = pending == null ? List.of() : List.copyOf(pending);
            done = done == null ? List.of() : List.copyOf(done);
        }

        /** Prijelaz ide prema Swarmu. */
        public boolean toSwarm() {
            return Network.SWARM.yamlValue().equals(to);
        }

        /** Node je već prebačen na ciljnu mrežu. */
        public boolean isDone(String node) {
            return done.contains(node);
        }
    }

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
        if (basePath == null) basePath = LEGACY_BASE_PATH;
        if (gatewayNetwork != null && !GATEWAY_NETWORKS.contains(gatewayNetwork)) {
            throw new IllegalArgumentException("gatewayNetwork: dopuštene su samo mreže " + LEGACY_GATEWAY_NETWORK
                    + " i " + DEFAULT_GATEWAY_NETWORK + ", ne " + gatewayNetwork);
        }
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
     *
     * <p>{@code mode: external}: Caddy je korisnikov ({@code container}); spaas ga ne zaustavlja, ne rekreira i ne mijenja
     * mu datoteke, nego zapisuje samo {@code /etc/caddy/spaas/}, koji korisnikov Caddyfile uvozi. Zadani način
     * ({@code managed}) se ne zapisuje.
     */
    public record CaddyState(boolean takenOver, String oldProject, String oldContainer, List<String> extraNetworks,
            String dir, @JsonInclude(JsonInclude.Include.NON_NULL) CaddyMode mode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String container) {

        /** Zadani direktorij (i ime compose projekta) spaas Caddyja ispod {@code basePath}. */
        public static final String DEFAULT_DIR = "caddy";
        /** Ime Docker kontejnera (ide u naredbe na gatewayu). */
        private static final java.util.regex.Pattern CONTAINER =
                java.util.regex.Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}$");

        public CaddyState {
            if (mode == CaddyMode.MANAGED) mode = null;
            if (mode == CaddyMode.EXTERNAL) {
                if (container == null || !CONTAINER.matcher(container).matches()) {
                    throw new IllegalArgumentException("caddy.container: neispravno ime kontejnera: " + container);
                }
                if (takenOver) {
                    throw new IllegalArgumentException("caddy: takenOver i mode: external se isključuju");
                }
            } else if (container != null) {
                throw new IllegalArgumentException("caddy.container vrijedi samo uz mode: external");
            }
            if (dir == null || dir.isBlank()) dir = DEFAULT_DIR;
            if (!ServiceName.isValid(dir)) {
                throw new IllegalArgumentException("Neispravan direktorij spaas Caddyja: " + dir);
            }
        }

        public CaddyState(boolean takenOver, String oldProject, String oldContainer, List<String> extraNetworks,
                String dir) {
            this(takenOver, oldProject, oldContainer, extraNetworks, dir, null, null);
        }

        /** Korisnikov Caddy u kontejneru {@code container}. */
        public static CaddyState external(String container) {
            return new CaddyState(false, null, null, List.of(), null, CaddyMode.EXTERNAL, container);
        }
    }

    public enum CaddyMode {
        MANAGED,
        EXTERNAL;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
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

    /** Rute idu kroz korisnikov Caddy ({@code caddy.mode: external}). */
    public boolean externalCaddy() {
        return caddy != null && caddy.mode() == CaddyMode.EXTERNAL;
    }

    /** Caddy na koji se primjenjuju rute: spaasov direktorij ili korisnikov kontejner. */
    public net.slavus.spaas.caddy.CaddyTarget caddyTarget() {
        return externalCaddy()
                ? new net.slavus.spaas.caddy.CaddyTarget(caddyDir(), caddy.container(), gatewayNetworkName())
                : net.slavus.spaas.caddy.CaddyTarget.managed(caddyDir());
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
