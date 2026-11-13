package net.slavus.spaas.change;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.routes.ExternalRoute;
import net.slavus.spaas.wg.ExternalPeer;
import org.jboss.logging.Logger;

/**
 * Snimka stanja klastera iz trenutnog HEAD-a repoa (cluster.yml, nodes/*.yml, services/*, routes/*.yml,
 * wireguard/external/*.yml).
 */
public final class ClusterState {

    private static final Logger LOG = Logger.getLogger(ClusterState.class);
    private static final String NODES_DIR = "nodes";
    private static final String SERVICES_DIR = "services";
    private static final String YML = ".yml";

    private final ClusterConfig cluster;
    private final Map<String, NodeConfig> nodes;
    private final Map<String, ServiceSpec> services;
    private final Map<String, byte[]> composes;
    private final Map<String, byte[]> appYmls;
    private final Map<String, byte[]> envs;
    /** Ključ je repo putanja ({@link RepoPaths#adoptedFile}); samo za servise s {@code adoption} blokom. */
    private final Map<String, byte[]> adoptedFiles;
    /** Datoteke ispod {@code caddy/conf/} po relativnom imenu. */
    private final Map<String, byte[]> caddyConf;
    /** Datoteke ispod {@code profiles/} po relativnom imenu (npr. {@code base.yml}, {@code hooks/x.sh}). */
    private final Map<String, byte[]> profiles;
    /** Vanjske rute ({@code routes/<ime>.yml}) po imenu. */
    private final Map<String, ExternalRoute> routes;
    /** WireGuard peerovi izvan klastera ({@code wireguard/external/<ime>.yml}) po imenu. */
    private final Map<String, ExternalPeer> externalPeers;

    private ClusterState(ClusterConfig cluster, Map<String, NodeConfig> nodes, Map<String, ServiceSpec> services,
            Map<String, byte[]> composes, Map<String, byte[]> appYmls, Map<String, byte[]> envs,
            Map<String, byte[]> adoptedFiles, Map<String, byte[]> caddyConf, Map<String, byte[]> profiles,
            Map<String, ExternalRoute> routes, Map<String, ExternalPeer> externalPeers) {
        this.routes = Collections.unmodifiableMap(routes);
        this.externalPeers = Collections.unmodifiableMap(externalPeers);
        this.cluster = cluster;
        this.nodes = Collections.unmodifiableMap(nodes);
        this.services = Collections.unmodifiableMap(services);
        this.composes = composes;
        this.appYmls = appYmls;
        this.envs = envs;
        this.adoptedFiles = adoptedFiles;
        this.caddyConf = caddyConf;
        this.profiles = profiles;
    }

    public static ClusterState load(GitStore git) {
        String clusterPath = RepoPaths.clusterYml();
        byte[] clusterBytes = git.read(clusterPath)
                .orElseThrow(() -> new IllegalStateException("U repou nedostaje " + clusterPath));
        // noviji format repoa (kontroler samo čita) smije imati polja i vrijednosti koje ovaj kod ne zna
        boolean lenient = newerFormat(clusterBytes);
        ClusterConfig cluster = parse(clusterBytes, ClusterConfig.class, clusterPath, lenient);

        Map<String, NodeConfig> nodes = new TreeMap<>();
        for (String file : git.list(NODES_DIR)) {
            if (!file.endsWith(YML)) continue;
            String name = file.substring(0, file.length() - YML.length());
            String path = NODES_DIR + "/" + file;
            try {
                ServiceName.validate(name);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Neispravno ime noda u repou: " + path, e);
            }
            NodeConfig n = parse(git.read(path).orElseThrow(), NodeConfig.class, path, lenient);
            nodes.put(name, withDefaults(n, name, cluster));
        }

        Map<String, ServiceSpec> services = new TreeMap<>();
        Map<String, byte[]> composes = new LinkedHashMap<>();
        Map<String, byte[]> appYmls = new LinkedHashMap<>();
        Map<String, byte[]> envs = new LinkedHashMap<>();
        Map<String, byte[]> adoptedFiles = new LinkedHashMap<>();
        for (String svc : git.list(SERVICES_DIR)) {
            try {
                ServiceName.validate(svc);
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("Neispravno ime servisa u repou: " + SERVICES_DIR + "/" + svc, e);
            }
            String appPath = RepoPaths.appYml(svc);
            git.read(appPath).ifPresent(b -> {
                ServiceSpec spec = parse(b, ServiceSpec.class, appPath, lenient);
                if (!svc.equals(spec.name())) {
                    // ime određuje putanju i compose projekt na nodeu: mora biti ime direktorija
                    throw new IllegalStateException("Ime u " + appPath + " (" + spec.name()
                            + ") ne odgovara direktoriju servisa " + svc);
                }
                services.put(svc, spec);
                appYmls.put(svc, b);
            });
            git.read(RepoPaths.composeYml(svc)).ifPresent(b -> composes.put(svc, b));
            git.read(RepoPaths.envAge(svc)).ifPresent(b -> envs.put(svc, b));
            ServiceSpec spec = services.get(svc);
            if (spec != null && spec.adoption() != null) {
                List<String> names = new java.util.ArrayList<>(
                        spec.adoption().composeFiles() == null ? List.of() : spec.adoption().composeFiles());
                List<String> paths = new java.util.ArrayList<>();
                for (String name : names) {
                    paths.add(RepoPaths.adoptedFile(svc, name));
                    paths.add(RepoPaths.adoptedFileAge(svc, name));
                }
                paths.add(RepoPaths.adoptedEnvAge(svc));
                for (String path : paths) {
                    git.read(path).ifPresent(b -> adoptedFiles.put(path, b));
                }
            }
        }
        Map<String, byte[]> caddyConf = new TreeMap<>();
        collect(git, RepoPaths.caddyConfDir(), "", caddyConf);
        Map<String, byte[]> profiles = new TreeMap<>();
        collect(git, RepoPaths.profilesDir(), "", profiles);
        Map<String, ExternalRoute> routes = named(git, RepoPaths.routesDir(), ExternalRoute.class,
                ExternalRoute::name, lenient);
        Map<String, ExternalPeer> peers = named(git, RepoPaths.wgExternalDir(), ExternalPeer.class,
                ExternalPeer::name, lenient);
        return new ClusterState(cluster, nodes, services, composes, appYmls, envs, adoptedFiles, caddyConf, profiles,
                routes, peers);
    }

    /**
     * {@code <dir>/<ime>.yml} po imenu. Datoteka s neispravnim imenom, YAML-om ili imenom koje ne odgovara datoteci se
     * preskače uz upozorenje u logu: vanjska ruta ili peer gurnut mimo kontrolera ne smije srušiti cijeli klaster.
     */
    private static <T> Map<String, T> named(GitStore git, String dir, Class<T> type,
            java.util.function.Function<T, String> name, boolean lenient) {
        Map<String, T> out = new TreeMap<>();
        for (String file : git.list(dir)) {
            if (!file.endsWith(YML)) continue;
            String n = file.substring(0, file.length() - YML.length());
            String path = dir + "/" + file;
            try {
                ServiceName.validate(n);
                byte[] raw = git.read(path).orElseThrow();
                T value = lenient ? RepoYaml.readLenient(raw, type) : RepoYaml.read(raw, type);
                if (!n.equals(name.apply(value))) {
                    throw new IllegalArgumentException("ime u datoteci ne odgovara imenu datoteke");
                }
                out.put(n, value);
            } catch (RuntimeException e) {
                LOG.warnf("%s se preskače: %s", path, e.getMessage());
            }
        }
        return out;
    }

    /** Rekurzivno skuplja datoteke direktorija repoa po imenu relativnom na početni direktorij. */
    private static void collect(GitStore git, String dir, String prefix, Map<String, byte[]> out) {
        for (String name : git.list(dir)) {
            String path = dir + "/" + name;
            var content = git.read(path);
            if (content.isPresent()) {
                out.put(prefix + name, content.get());
            } else {
                collect(git, path, prefix + name + "/", out);
            }
        }
    }

    private static NodeConfig withDefaults(NodeConfig n, String fileName, ClusterConfig c) {
        return new NodeConfig(
                n.name() == null ? fileName : n.name(),
                n.address(),
                n.sshPort() == 0 ? 22 : n.sshPort(),
                n.sshUser(),
                n.hostKey(),
                n.wgIp(),
                n.labels(),
                n.profiles(),
                n.mode() == null ? NodeConfig.Mode.SSH : n.mode(),
                n.basePath() == null ? c.basePath() : n.basePath(),
                n.extraPackages(),
                n.hook(),
                n.os(),
                n.origin(),
                n.firewallAllow(),
                n.hw(),
                n.dockerVersion(),
                n.provisioning(),
                n.provisioningStep(),
                n.firewallPolicy(),
                n.updates(),
                n.backupSshKey(),
                n.schedulable(),
                n.scriptStale(),
                n.l4Allow(),
                n.driftAccepted(),
                n.publicAddress());
    }

    /** Je li {@code cluster.yml} u formatu novijem od podržanog; nečitljiv format nije „noviji“ (stroga greška). */
    private static boolean newerFormat(byte[] clusterYml) {
        try {
            return RepoFormat.read(clusterYml) > RepoFormat.CURRENT;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static <T> T parse(byte[] yaml, Class<T> type, String path, boolean lenient) {
        try {
            return lenient ? RepoYaml.readLenient(yaml, type) : RepoYaml.read(yaml, type);
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException("Neispravan YAML u " + path + ": " + cause.getMessage(), e);
        }
    }

    public ClusterConfig cluster() {
        return cluster;
    }

    /** Nodeovi po imenu datoteke, sa zadanim vrijednostima (sshPort 22, mode ssh, basePath iz cluster.yml). */
    public Map<String, NodeConfig> nodes() {
        return nodes;
    }

    /** Servisi koji imaju app.yml, po imenu direktorija. */
    public Map<String, ServiceSpec> services() {
        return services;
    }

    /** Sadržaj compose.yml ili null ako ga nema. */
    public byte[] compose(String svc) {
        byte[] b = composes.get(svc);
        return b == null ? null : b.clone();
    }

    /** Bajtovi app.yml iz repoa ili null ako ga nema. */
    public byte[] appYml(String svc) {
        byte[] b = appYmls.get(svc);
        return b == null ? null : b.clone();
    }

    /** Dešifrirani .env; prazan ako servis nema .env.age. */
    public EnvFile env(String svc, AgeCrypto crypto, String identity) {
        byte[] cipher = envs.get(svc);
        if (cipher == null) return new EnvFile(List.of());
        return EnvFile.parse(crypto.decrypt(cipher, identity));
    }

    /**
     * Kopija izvorne compose datoteke preuzetog servisa kao tekst u gitu ({@code services/<svc>/source/<name>}) ili
     * null (nema je ili je šifrirana, vidi {@link #adoptedSource}).
     */
    public byte[] adoptedFile(String svc, String name) {
        byte[] b = adoptedFiles.get(RepoPaths.adoptedFile(svc, name));
        return b == null ? null : b.clone();
    }

    /** Izvorna compose datoteka sadrži doslovne tajne pa je u gitu samo šifrirana ({@code <name>.age}). */
    public boolean adoptedSourceEncrypted(String svc, String name) {
        return adoptedFiles.containsKey(RepoPaths.adoptedFileAge(svc, name));
    }

    /** Sadržaj izvorne compose datoteke, dešifriran ako je u gitu šifriran; null ako je nema. */
    public byte[] adoptedSource(String svc, String name, AgeCrypto crypto, String identity) {
        byte[] cipher = adoptedFiles.get(RepoPaths.adoptedFileAge(svc, name));
        return cipher != null ? crypto.decrypt(cipher, identity) : adoptedFile(svc, name);
    }

    /** Dešifrirani izvorni .env preuzetog servisa (tolerantno parsiran); prazno ako u repou nema .env.age. */
    public Optional<EnvFile> adoptedEnv(String svc, AgeCrypto crypto, String identity) {
        byte[] cipher = adoptedFiles.get(RepoPaths.adoptedEnvAge(svc));
        if (cipher == null) return Optional.empty();
        return Optional.of(EnvFile.parseLenient(crypto.decrypt(cipher, identity)).env());
    }

    /** Datoteke ispod {@code caddy/conf/} u repou, po relativnom imenu (kopije). */
    public Map<String, byte[]> caddyConfFiles() {
        Map<String, byte[]> copy = new TreeMap<>();
        caddyConf.forEach((k, v) -> copy.put(k, v.clone()));
        return copy;
    }

    /** Sadržaj {@code profiles/<name>.yml} iz repoa ili null ako ga nema (tada vrijedi ugrađeni profil). */
    public byte[] profileYaml(String name) {
        byte[] b = profiles.get(name + YML);
        return b == null ? null : b.clone();
    }

    /**
     * Datoteka ispod {@code profiles/} po putanji relativnoj na taj direktorij (npr. {@code hooks/x.sh}) ili null ako
     * je nema.
     */
    public byte[] profileFile(String relativePath) {
        byte[] b = profiles.get(relativePath);
        return b == null ? null : b.clone();
    }

    /**
     * Ista snimka s profilom {@code profiles/<name>.yml} zamijenjenim sa {@code yaml} (null: profila nema u repou).
     * Za iscrtavanje skripti prije commita koji profil mijenja.
     */
    public ClusterState withProfile(String name, byte[] yaml) {
        Map<String, byte[]> p = new TreeMap<>(profiles);
        if (yaml == null) p.remove(name + YML);
        else p.put(name + YML, yaml.clone());
        return new ClusterState(cluster, new TreeMap<>(nodes), new TreeMap<>(services), composes, appYmls, envs,
                adoptedFiles, caddyConf, p, routes, externalPeers);
    }

    /** Ista snimka s rutom {@code name} zamijenjenom s {@code route} (null: bez rute), za Caddyfile prije commita. */
    public ClusterState withRoute(String name, ExternalRoute route) {
        Map<String, ExternalRoute> r = new TreeMap<>(routes);
        if (route == null) r.remove(name);
        else r.put(name, route);
        return new ClusterState(cluster, new TreeMap<>(nodes), new TreeMap<>(services), composes, appYmls, envs,
                adoptedFiles, caddyConf, profiles, r, externalPeers);
    }

    /** Vanjske rute iz {@code routes/} po imenu (neispravne datoteke su preskočene). */
    public Map<String, ExternalRoute> routes() {
        return routes;
    }

    /** WireGuard peerovi izvan klastera iz {@code wireguard/external/} po imenu (neispravne datoteke su preskočene). */
    public Map<String, ExternalPeer> externalPeers() {
        return externalPeers;
    }

    /** Ista snimka s drugim {@code cluster.yml} (npr. nova bazna domena), za Caddyfile prije commita. */
    public ClusterState withCluster(ClusterConfig cluster) {
        return new ClusterState(cluster, new TreeMap<>(nodes), new TreeMap<>(services), composes, appYmls, envs,
                adoptedFiles, caddyConf, profiles, routes, externalPeers);
    }

    /** Ista snimka s novim composeovima servisa ({@code servis → compose}), za Caddyfile prije commita. */
    public ClusterState withComposes(Map<String, byte[]> changed) {
        Map<String, byte[]> c = new LinkedHashMap<>(composes);
        c.putAll(changed);
        return new ClusterState(cluster, new TreeMap<>(nodes), new TreeMap<>(services), c, appYmls, envs,
                adoptedFiles, caddyConf, profiles, routes, externalPeers);
    }

    /** Ista snimka s nodeom {@code node} (novi ili zamijenjen), za iscrtavanje skripte prije commita. */
    public ClusterState withNode(NodeConfig node) {
        Map<String, NodeConfig> n = new TreeMap<>(nodes);
        n.put(node.name(), node);
        return new ClusterState(cluster, n, new TreeMap<>(services), composes, appYmls, envs, adoptedFiles, caddyConf,
                profiles, routes, externalPeers);
    }

    /** Šifrirani .env.age ili null ako ga nema. */
    byte[] envCipher(String svc) {
        return envs.get(svc);
    }
}
