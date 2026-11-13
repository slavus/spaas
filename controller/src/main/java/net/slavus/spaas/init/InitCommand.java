package net.slavus.spaas.init;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Breakglass;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.provision.ProfileStore;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.JGitStore;
import net.slavus.spaas.repo.KnownHosts;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.PushRejectedException;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.secrets.AgeKeys;
import org.eclipse.jgit.transport.URIish;

/**
 * Ulazna točka: {@code spaas init ...} inicijalizira klaster (bez podizanja Quarkusa), bilo što drugo pokreće
 * poslužitelj.
 *
 * <p>{@code init} je ponovljiv: postojeći SSH ključ se ponovno koristi (operater ga najprije mora dodati kao deploy
 * key), a ako repo već ima {@code cluster.yml}, ništa se ne mijenja.
 */
@QuarkusMain
public class InitCommand implements QuarkusApplication {

    static final String EDGE = "edge";
    static final String DEFAULT_EDGE_ADDRESS = "host.docker.internal";
    static final String COMMIT_MESSAGE = "spaas: init klastera";
    static final String BREAKGLASS_RESET = "breakglass-reset";
    private static final String AUTHOR = "spaas";
    private static final int SSH_PORT = 22;
    private static final Set<String> FLAGS = Set.of(
            "--base-domain", "--acme-email", "--dns-provider", "--repo", "--edge-address", "--edge-port", "--tls",
            "--base-path");
    private static final String USAGE = "Upotreba: spaas init --base-domain <domena> --acme-email <e-mail>"
            + " --dns-provider <provider> --repo <url> [--edge-address <host>] [--edge-port <port>] [--tls internal]"
            + " [--base-path <putanja servisa na edge nodeu, zadano /services>]";

    /** Dohvat host ključa SSH poslužitelja (u testu zamjenjiv). */
    @FunctionalInterface
    public interface HostKeyProbe {
        PublicKey probe(String host, int port);
    }

    /** MINA SSHD bez BouncyCastle providera (vidi application.properties); BC ostaje samo za Argon2. */
    static final String SSHD_BC_ENABLED = "org.apache.sshd.security.provider.BC.enabled";

    public static void main(String... args) {
        if (System.getProperty(SSHD_BC_ENABLED) == null) System.setProperty(SSHD_BC_ENABLED, "false");
        if (args.length > 0 && "init".equals(args[0])) {
            Path keysDir = Path.of(setting("spaas.keys-dir", "SPAAS_KEYS_DIR", "/data/keys"));
            Path stateDir = Path.of(setting("spaas.state-dir", "SPAAS_STATE_DIR", "/data/state"));
            System.exit(init(Arrays.asList(args), keysDir, stateDir, SshNodeExecutor::probeHostPublicKey, System.out));
        }
        if (args.length > 0 && BREAKGLASS_RESET.equals(args[0])) {
            if (args.length > 1) {
                System.out.println("Upotreba: spaas " + BREAKGLASS_RESET);
                System.exit(2);
            }
            Path keysDir = Path.of(setting("spaas.keys-dir", "SPAAS_KEYS_DIR", "/data/keys"));
            Path stateDir = Path.of(setting("spaas.state-dir", "SPAAS_STATE_DIR", "/data/state"));
            System.exit(breakglassReset(stateDir, keysDir, System.out));
        }
        Quarkus.run(InitCommand.class, args);
    }

    @Override
    public int run(String... args) {
        Quarkus.waitForExit();
        return 0;
    }

    private static String setting(String property, String env, String fallback) {
        String v = System.getProperty(property);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? fallback : v;
    }

    /** Izvodi {@code init}; vraća izlazni kod (0 uspjeh). {@code args[0]} je {@code "init"}. */
    public static int init(List<String> args, Path keysDir, Path stateDir, HostKeyProbe probe, PrintStream out) {
        Map<String, String> opts;
        try {
            opts = parse(args.subList(1, args.size()));
        } catch (IllegalArgumentException e) {
            out.println("Greška: " + e.getMessage());
            out.println(USAGE);
            return 2;
        }
        Path work = null;
        try {
            Files.createDirectories(keysDir);
            Files.createDirectories(stateDir);
            Path sshKeyFile = keysDir.resolve("id_ed25519");
            KeyPair sshKey = loadOrCreateSshKey(sshKeyFile, out);
            String repo = opts.get("--repo");
            trustGitServer(repo, keysDir.resolve("known_hosts"), probe, out);

            work = Files.createTempDirectory(stateDir, "init-");
            JGitStore git;
            try {
                git = new JGitStore(work.resolve("repo"), repo, sshKeyFile);
            } catch (RuntimeException e) {
                out.println("Greška: repo " + repo + " nije dostupan: " + rootMessage(e));
                printKeyInstructions(out, sshKey, null);
                out.println("Nakon dodavanja ključa ponovno pokreni init (postojeći ključ se ponovno koristi).");
                return 3;
            }
            if (git.read(RepoPaths.clusterYml()).isPresent()) {
                out.println("Greška: repo već sadrži " + RepoPaths.clusterYml() + "; klaster je već inicijaliziran."
                        + " Ništa nije promijenjeno.");
                return 1;
            }

            String edgeAddress = opts.getOrDefault("--edge-address", DEFAULT_EDGE_ADDRESS);
            int edgePort = opts.containsKey("--edge-port") ? Integer.parseInt(opts.get("--edge-port")) : SSH_PORT;
            String edgeHostKey = SshNodeExecutor.fingerprint(probe.probe(edgeAddress, edgePort));
            AgeKeys.KeyPair age = createAgeKey(keysDir.resolve("age.key"), out);

            ClusterConfig cluster = new ClusterConfig(
                    opts.get("--base-domain"),
                    opts.get("--base-domain"),
                    opts.get("--acme-email"),
                    opts.get("--dns-provider"),
                    "internal".equals(opts.get("--tls")) ? ClusterConfig.TlsMode.INTERNAL : ClusterConfig.TlsMode.DNS,
                    null, EDGE, null, true, null, null, 0)
                    .withFormatVersion(net.slavus.spaas.repo.RepoFormat.CURRENT);
            NodeConfig edge = new NodeConfig(EDGE, edgeAddress, edgePort, "root", edgeHostKey, null, null, null,
                    NodeConfig.Mode.SSH, opts.containsKey("--base-path") ? trimSlash(opts.get("--base-path")) : null);

            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.clusterYml(), RepoYaml.write(cluster));
            writes.put(RepoPaths.nodeYml(EDGE), RepoYaml.write(edge));
            writes.put(Recipients.PATH, ("# age primatelji za tajne klastera\n" + age.recipient() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            // nema još tajni: sve (ništa) je šifrirano za ove primatelje
            writes.put(net.slavus.spaas.secrets.RecipientsFile.MARKER,
                    (net.slavus.spaas.secrets.RecipientsFile.fingerprint(List.of(age.recipient())) + "\n")
                            .getBytes(StandardCharsets.UTF_8));
            writes.put(RepoPaths.caddyfile(),
                    CaddyfileRenderer.render(cluster, List.of(), Map.of(EDGE, edge), null));
            writes.putAll(ProfileStore.builtinRepoFiles());
            git.commit(writes, Set.of(), COMMIT_MESSAGE, AUTHOR);
            try {
                git.push();
            } catch (PushRejectedException e) {
                out.println("Greška: push odbijen, netko je u međuvremenu pushao u repo. Pokreni init ponovno.");
                return 1;
            }

            out.println("Klaster " + cluster.baseDomain() + " je inicijaliziran i pushan u " + repo + ".");
            printKeyInstructions(out, sshKey, edgeAddress);
            out.println("Otisak host ključa edge noda (" + edgeAddress + ":" + edgePort + "): " + edgeHostKey);
            return 0;
        } catch (IOException e) {
            out.println("Greška: " + e.getMessage());
            return 1;
        } catch (RuntimeException e) {
            out.println("Greška: " + rootMessage(e));
            return 1;
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    /**
     * {@code spaas breakglass-reset}: bez Quarkusa, izravno nad {@code <state-dir>/spaas.db}. Nova lozinka računa
     * breakglass ispisuje se jednom na {@code out}; TOTP i sesije breakglassa se brišu, a audit dobiva
     * {@code breakglass resetiran}. Vraća izlazni kod (0 uspjeh).
     */
    public static int breakglassReset(Path stateDir, Path keysDir, PrintStream out) {
        Path db = stateDir.resolve("spaas.db");
        if (!Files.isRegularFile(db)) {
            out.println("Greška: baza " + db + " ne postoji (kontroler još nije pokrenut ili je SPAAS_STATE_DIR"
                    + " pogrešan).");
            return 1;
        }
        try {
            org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + db);
            // kontroler koji radi može držati bazu zaključanom: čekaj umjesto odmah SQLITE_BUSY
            ds.setBusyTimeout(10_000);
            String password = Breakglass.reset(ds, keysDir);
            out.println("Nova lozinka računa breakglass: " + password);
            out.println("Lozinka se ne sprema nigdje; zapiši je sada. TOTP i sesije breakglassa su obrisani.");
            return 0;
        } catch (RuntimeException e) {
            out.println("Greška: " + rootMessage(e));
            return 1;
        }
    }

    static Map<String, String> parse(List<String> args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i++) {
            String flag = args.get(i);
            if (!FLAGS.contains(flag)) throw new IllegalArgumentException("nepoznat argument " + flag);
            if (i + 1 >= args.size() || args.get(i + 1).isBlank()) {
                throw new IllegalArgumentException(flag + " traži vrijednost");
            }
            opts.put(flag, args.get(++i));
        }
        for (String required : List.of("--base-domain", "--acme-email", "--repo")) {
            if (!opts.containsKey(required)) throw new IllegalArgumentException("nedostaje " + required);
        }
        String edgePort = opts.get("--edge-port");
        if (edgePort != null && !validPort(edgePort)) {
            throw new IllegalArgumentException("--edge-port mora biti broj od 1 do 65535");
        }
        String basePath = opts.get("--base-path");
        if (basePath != null && !isValidBasePath(basePath)) {
            throw new IllegalArgumentException("--base-path mora biti apsolutna putanja bez '..' (npr. /apps)");
        }
        String tls = opts.get("--tls");
        if (tls != null && !tls.equals("internal")) {
            throw new IllegalArgumentException("--tls podržava samo vrijednost internal");
        }
        if (tls == null && !opts.containsKey("--dns-provider")) {
            throw new IllegalArgumentException("nedostaje --dns-provider (ili --tls internal)");
        }
        return opts;
    }

    /** Apsolutna putanja bez {@code ..} i bez praznih ili {@code .} dijelova; sam {@code /} nije dopušten. */
    public static boolean isValidBasePath(String p) {
        if (p == null || !p.startsWith("/")) return false;
        String t = trimSlash(p);
        if (t.equals("/") || t.isEmpty()) return false;
        List<String> parts = List.of(t.substring(1).split("/"));
        return !parts.contains("..") && !parts.contains(".") && !parts.contains("") && !t.contains("\\");
    }

    private static String trimSlash(String p) {
        String t = p;
        while (t.length() > 1 && t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    private static boolean validPort(String s) {
        if (!s.matches("^[0-9]{1,5}$")) return false;
        int port = Integer.parseInt(s);
        return port >= 1 && port <= 65535;
    }

    private static KeyPair loadOrCreateSshKey(Path file, PrintStream out) {
        if (Files.exists(file)) {
            out.println("Koristim postojeći SSH ključ " + file + ".");
            return SshKeys.load(file);
        }
        KeyPair kp = SshKeys.generateEd25519();
        SshKeys.save(file, kp);
        return kp;
    }

    /**
     * Novi age ključ. Postojeći ključ ne pripada nijednom klasteru u ovom repou (nema {@code cluster.yml}), ali se
     * ipak ne briše nego premješta u {@code age.key.<vrijeme>.bak}.
     */
    private static AgeKeys.KeyPair createAgeKey(Path file, PrintStream out) throws IOException {
        if (Files.exists(file)) {
            Path backup = file.resolveSibling("age.key." + Instant.now().getEpochSecond() + ".bak");
            Files.move(file, backup);
            out.println("Postojeći age ključ premješten u " + backup + ".");
        }
        AgeKeys.KeyPair age = AgeKeys.generate();
        AgeKeys.save(file, age.identity());
        return age;
    }

    /** TOFU: za SSH remote bez zapisa u known_hosts dohvaća host ključ jednom i ispisuje otisak za provjeru. */
    private static void trustGitServer(String repo, Path knownHosts, HostKeyProbe probe, PrintStream out) {
        URIish uri;
        try {
            uri = new URIish(repo);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("neispravan --repo: " + repo, e);
        }
        String scheme = uri.getScheme();
        boolean ssh = scheme == null ? uri.getHost() != null
                : List.of("ssh", "git+ssh", "ssh+git").contains(scheme);
        if (!ssh) return;
        int port = uri.getPort() > 0 ? uri.getPort() : SSH_PORT;
        if (KnownHosts.contains(knownHosts, uri.getHost(), port)) return;
        PublicKey key = probe.probe(uri.getHost(), port);
        KnownHosts.add(knownHosts, uri.getHost(), port, key);
        out.println("Host ključ git poslužitelja " + uri.getHost() + ":" + port + " je "
                + SshNodeExecutor.fingerprint(key) + " (spremljen u " + knownHosts + ").");
        out.println("Usporedi otisak s onim koji objavljuje git poslužitelj; ubuduće se drugi ključ odbija.");
    }

    private static void printKeyInstructions(PrintStream out, KeyPair key, String edgeAddress) {
        out.println();
        out.println("Javni SSH ključ kontrolera:");
        out.println("  " + SshKeys.publicOpenSsh(key) + " spaas");
        out.println("Dodaj ga:");
        out.println("  1. u ~/.ssh/authorized_keys korisnika root na edge nodeu"
                + (edgeAddress == null ? "" : " (" + edgeAddress + ")") + " i na svakom sljedećem nodeu,");
        out.println("  2. u git repo kao deploy key s pravom pisanja.");
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) t = t.getCause();
        return t == e ? String.valueOf(e.getMessage()) : e.getMessage() + " (" + t.getMessage() + ")";
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
