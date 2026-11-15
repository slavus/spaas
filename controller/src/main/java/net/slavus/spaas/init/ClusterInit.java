package net.slavus.spaas.init;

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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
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
import net.slavus.spaas.repo.RepoFormat;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.RecipientsFile;
import org.eclipse.jgit.transport.URIish;

/**
 * Inicijalizacija klastera ({@code spaas init} i čarobnjak postavljanja): SSH ključ kontrolera (postojeći se ponovno
 * koristi), host ključ git poslužitelja u {@code known_hosts}, novi age ključ, a u repo {@code cluster.yml},
 * {@code nodes/edge.yml}, primatelji, početni Caddyfile i ugrađeni profili u jednom commitu koji se pusha.
 *
 * <p>Ponovljivo: repo koji već ima {@code cluster.yml} se ne dira ({@link #EXIT_HAS_CLUSTER}); kad kloniranje ne uspije
 * (deploy ključ još nije dodan), ništa se ne mijenja osim ključa i {@code known_hosts} ({@link #EXIT_REPO}).
 */
public final class ClusterInit {

    /** Ime prvog noda (gatewaya) nove instalacije; postojeći klasteri zadržavaju svoje ({@code edgeNode}). */
    public static final String EDGE = "gateway";
    static final String COMMIT_MESSAGE = "spaas: init klastera";
    private static final String AUTHOR = "spaas";

    public static final int EXIT_OK = 0;
    public static final int EXIT_ERROR = 1;
    public static final int EXIT_REPO = 3;
    /** Repo već ima {@code cluster.yml} (zasebna vrijednost, da čarobnjak zna razlog). */
    public static final int EXIT_HAS_CLUSTER = 5;
    /**
     * Repo već ima klaster koji je pushao upravo ovaj kontroler (prekinuto pokretanje nakon pusha): oznaka
     * {@value #PUSHED_MARKER} je za isti repo, a age primatelj lokalnog {@code age.key} je u primateljima repoa. Samo
     * na ovaj izlaz install.sh nastavlja; tuđi klaster je uvijek {@link #EXIT_HAS_CLUSTER}.
     */
    public static final int EXIT_OWN_CLUSTER = 6;
    /** Host ključ SSH git poslužitelja ili edgea nije zadan (bez TOFU-a): otisak se ispiše, ništa se ne mijenja. */
    public static final int EXIT_HOST_KEY_REQUIRED = 7;
    /** Oznaka uspješnog pusha u {@code <state-dir>}: {@code repo=}, {@code commit=}, {@code recipient=}. */
    public static final String PUSHED_MARKER = "init-pushed";

    /**
     * {@code exit} 0 uspjeh; {@code commit}: pushani init commit; {@code sshPublicKey}: javni ključ kontrolera
     * ({@code ssh-ed25519 …}, i kad init ne uspije, ako je ključ nastao); {@code error}: razlog neuspjeha (bez tajni);
     * {@code caddyfile}: početni Caddyfile iz commita (Caddy ga dobiva prije prve primjene kontrolera).
     */
    public record Result(int exit, String commit, String sshPublicKey, String error, String caddyfile) {}

    private ClusterInit() {}

    public static Result run(InitOptions o, Path keysDir, Path stateDir, InitCommand.HostKeyProbe probe,
            PrintStream out) {
        Path work = null;
        String publicKey = null;
        try {
            Files.createDirectories(keysDir);
            Files.createDirectories(stateDir);
            Path sshKeyFile = keysDir.resolve("id_ed25519");
            publicKey = ensureSshKey(sshKeyFile, out);
            String sshKey = publicKey;
            String repo = o.repo();
            String refused = trustGitServer(repo, o.parsedRepoHostKey(), keysDir.resolve("known_hosts"), probe, out);
            if (refused != null) return new Result(EXIT_HOST_KEY_REQUIRED, null, publicKey, refused, null);

            work = Files.createTempDirectory(stateDir, "init-");
            JGitStore git;
            try {
                git = new JGitStore(work.resolve("repo"), repo, sshKeyFile);
            } catch (RuntimeException e) {
                String why = "repo " + repo + " nije dostupan: " + rootMessage(e);
                out.println("Greška: " + why);
                printKeyInstructions(out, sshKey, null);
                out.println("Nakon dodavanja ključa ponovno pokreni init (postojeći ključ se ponovno koristi).");
                return new Result(EXIT_REPO, null, publicKey, why, null);
            }
            if (git.read(RepoPaths.clusterYml()).isPresent()) {
                Optional<String> own = ownPush(git, repo, keysDir.resolve("age.key"), stateDir);
                if (own.isPresent()) {
                    out.println("Repo " + repo + " već sadrži klaster koji je pushao ovaj kontroler (commit "
                            + own.get() + "); ništa nije promijenjeno.");
                    return new Result(EXIT_OWN_CLUSTER, own.get(), publicKey, null, null);
                }
                String why = "repo već sadrži " + RepoPaths.clusterYml() + "; klaster je već inicijaliziran";
                out.println("Greška: " + why + ". Ništa nije promijenjeno.");
                return new Result(EXIT_HAS_CLUSTER, null, publicKey, why, null);
            }

            String edgeHostKey = o.edgeHostKey();
            if (edgeHostKey == null) {
                edgeHostKey = SshNodeExecutor.fingerprint(probe.probe(o.edgeAddress(), o.edgePort()));
                if (o.edgeHostKeysAllowed().isEmpty()) {
                    // bez TOFU-a: otisak se ispiše, a prihvaća se tek kad ga operater potvrdi zastavicom
                    String why = "host ključ gatewaya " + o.edgeAddress() + ":" + o.edgePort() + " nije potvrđen";
                    out.println("Greška: " + why + ". Gateway je ponudio ključ s otiskom " + edgeHostKey + ".");
                    out.println("Na gatewayu usporedi ga s otiscima ključeva hosta:");
                    out.println("  for f in /etc/ssh/ssh_host_*_key.pub; do ssh-keygen -lf \"$f\"; done");
                    out.println("i ponovi init s --edge-host-keys " + edgeHostKey + " (više otisaka odvoji zarezom)."
                            + " Ništa nije promijenjeno.");
                    return new Result(EXIT_HOST_KEY_REQUIRED, null, publicKey, why, null);
                }
            }
            if (!o.edgeHostKeysAllowed().isEmpty() && !o.edgeHostKeysAllowed().contains(edgeHostKey)) {
                // bez TOFU-a: ključ koji je edge ponudio nije nijedan od ključeva iz /etc/ssh hosta
                String why = "host ključ gatewaya " + o.edgeAddress() + ":" + o.edgePort() + " (" + edgeHostKey
                        + ") nije među ključevima hosta (" + String.join(", ", o.edgeHostKeysAllowed()) + ")";
                out.println("Greška: " + why + ". Ništa nije promijenjeno.");
                return new Result(EXIT_ERROR, null, publicKey, why, null);
            }
            AgeKeys.KeyPair age = createAgeKey(keysDir.resolve("age.key"), out);

            ClusterConfig cluster = new ClusterConfig(
                    o.baseDomain(),
                    o.baseDomain(),
                    o.acmeEmail(),
                    o.dnsProvider(),
                    o.tlsInternal() ? ClusterConfig.TlsMode.INTERNAL : ClusterConfig.TlsMode.DNS,
                    null, EDGE, ClusterConfig.DEFAULT_BASE_PATH, true, o.language(), null, 0)
                    .withFormatVersion(RepoFormat.CURRENT)
                    .withGatewayNetwork(ClusterConfig.DEFAULT_GATEWAY_NETWORK);
            NodeConfig edge = new NodeConfig(EDGE, o.edgeAddress(), o.edgePort(), "root", edgeHostKey, null, null,
                    null, NodeConfig.Mode.SSH, o.basePath(), null, null, null, null, null, null, null, null, null, null,
                    null, null, null, null, null, null, o.publicAddress());

            byte[] caddyfile = CaddyfileRenderer.render(cluster, List.of(), Map.of(EDGE, edge), null);
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.clusterYml(), RepoYaml.write(cluster));
            writes.put(RepoPaths.nodeYml(EDGE), RepoYaml.write(edge));
            writes.put(Recipients.PATH, ("# age primatelji za tajne klastera\n" + age.recipient() + "\n")
                    .getBytes(StandardCharsets.UTF_8));
            // nema još tajni: sve (ništa) je šifrirano za ove primatelje
            writes.put(RecipientsFile.MARKER,
                    (RecipientsFile.fingerprint(List.of(age.recipient())) + "\n").getBytes(StandardCharsets.UTF_8));
            writes.put(RepoPaths.caddyfile(), caddyfile);
            writes.putAll(ProfileStore.builtinRepoFiles());
            String commit = git.commit(writes, Set.of(), COMMIT_MESSAGE, AUTHOR);
            try {
                git.push();
            } catch (PushRejectedException e) {
                String why = "push odbijen, netko je u međuvremenu pushao u repo";
                out.println("Greška: " + why + ". Pokreni init ponovno.");
                return new Result(EXIT_ERROR, null, publicKey, why, null);
            }

            writePushedMarker(stateDir, repo, commit, age.recipient());
            out.println("Klaster " + cluster.baseDomain() + " je inicijaliziran i pushan u " + repo + ".");
            printKeyInstructions(out, sshKey, o.edgeAddress());
            out.println("Otisak host ključa gatewaya (" + o.edgeAddress() + ":" + o.edgePort() + "): " + edgeHostKey);
            return new Result(EXIT_OK, commit, publicKey, null, new String(caddyfile, StandardCharsets.UTF_8));
        } catch (IOException e) {
            out.println("Greška: " + e.getMessage());
            return new Result(EXIT_ERROR, null, publicKey, e.getMessage(), null);
        } catch (RuntimeException e) {
            String why = rootMessage(e);
            out.println("Greška: " + why);
            return new Result(EXIT_ERROR, null, publicKey, why, null);
        } finally {
            if (work != null) deleteTree(work);
        }
    }

    /**
     * SSH ključ kontrolera: postojeći se ponovno koristi (javni ključ se čita iz datoteke bez kripto providera), inače
     * novi Ed25519 (0600). Vraća redak {@code ssh-ed25519 AAAA…}.
     */
    static String ensureSshKey(Path file, PrintStream out) {
        if (Files.exists(file)) {
            if (out != null) out.println("Koristim postojeći SSH ključ " + file + ".");
            return SshKeys.publicOpenSsh(file);
        }
        KeyPair kp = SshKeys.generateEd25519();
        SshKeys.save(file, kp);
        return SshKeys.publicOpenSsh(kp);
    }

    /**
     * Novi age ključ. Postojeći ključ ne pripada nijednom klasteru u ovom repou (nema {@code cluster.yml}), ali se
     * ipak ne briše nego premješta u {@code age.key.<vrijeme>.bak}.
     */
    private static AgeKeys.KeyPair createAgeKey(Path file, PrintStream out) throws IOException {
        if (Files.exists(file)) {
            // ponovljeni pokušaj u istoj sekundi (čarobnjak) ne smije pasti na postojećoj kopiji
            String stamp = String.valueOf(Instant.now().getEpochSecond());
            Path backup = file.resolveSibling("age.key." + stamp + ".bak");
            for (int i = 1; Files.exists(backup); i++) {
                backup = file.resolveSibling("age.key." + stamp + "-" + i + ".bak");
            }
            Files.move(file, backup);
            out.println("Postojeći age ključ premješten u " + backup + ".");
        }
        AgeKeys.KeyPair age = AgeKeys.generate();
        AgeKeys.save(file, age.identity());
        return age;
    }

    /** Oznaka uspješnog pusha (0600): dokaz za ponovno pokretanje da je klaster u repou naš ({@link #ownPush}). */
    private static void writePushedMarker(Path stateDir, String repo, String commit, String recipient)
            throws IOException {
        Path f = stateDir.resolve(PUSHED_MARKER);
        Path tmp = Files.createTempFile(stateDir, PUSHED_MARKER, ".tmp",
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(tmp, "repo=" + repo + "\ncommit=" + commit + "\nrecipient=" + recipient + "\n",
                StandardCharsets.UTF_8);
        Files.move(tmp, f, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Commit iz oznake {@value #PUSHED_MARKER} kad je klaster u repou naš: oznaka je za isti repo, lokalni
     * {@code age.key} je onaj iz oznake, a njegov primatelj je među primateljima repoa (tuđi klaster ih nema).
     */
    static Optional<String> ownPush(JGitStore git, String repo, Path ageKey, Path stateDir) throws IOException {
        Path f = stateDir.resolve(PUSHED_MARKER);
        if (!Files.isRegularFile(f) || !Files.isRegularFile(ageKey)) return Optional.empty();
        Map<String, String> m = new LinkedHashMap<>();
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
            int i = line.indexOf('=');
            if (i > 0) m.put(line.substring(0, i), line.substring(i + 1).strip());
        }
        String recipient = m.get("recipient");
        if (!repo.equals(m.get("repo")) || recipient == null || recipient.isEmpty()) return Optional.empty();
        String local;
        try {
            local = net.slavus.spaas.secrets.AgeIdentity.recipientOf(AgeKeys.load(ageKey));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
        if (!recipient.equals(local)) return Optional.empty();
        boolean listed = git.read(Recipients.PATH)
                .map(b -> new String(b, StandardCharsets.UTF_8).lines().map(String::strip).anyMatch(recipient::equals))
                .orElse(false);
        return listed ? Optional.ofNullable(m.get("commit")) : Optional.empty();
    }

    /**
     * Host ključ SSH git poslužitelja u {@code known_hosts}: potvrđeni ključ zamjenjuje zapis bez probe; ranije
     * potvrđen zapis ostaje. Bez njega se ništa ne pamti (bez TOFU-a): ključ se dohvati samo da se ispišu otisak i redak za
     * {@code --repo-host-key}, a vraća se razlog odbijanja. {@code file://} (razvoj, testovi) nema host ključa.
     */
    private static String trustGitServer(String repo, PublicKey confirmed, Path knownHosts,
            InitCommand.HostKeyProbe probe, PrintStream out) {
        URIish uri;
        try {
            uri = new URIish(repo);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("neispravan --repo: " + repo, e);
        }
        String scheme = uri.getScheme();
        boolean ssh = scheme == null ? uri.getHost() != null
                : List.of("ssh", "git+ssh", "ssh+git").contains(scheme);
        if (!ssh) return null;
        int port = uri.getPort() > 0 ? uri.getPort() : InitOptions.SSH_PORT;
        if (confirmed != null) {
            KnownHosts.replace(knownHosts, uri.getHost(), port, confirmed);
            return null;
        }
        if (KnownHosts.contains(knownHosts, uri.getHost(), port)) return null;
        PublicKey key = probe.probe(uri.getHost(), port);
        String why = "host ključ git poslužitelja " + uri.getHost() + ":" + port + " nije potvrđen";
        out.println("Greška: " + why + ". Poslužitelj je ponudio ključ s otiskom " + SshNodeExecutor.fingerprint(key)
                + ":");
        out.println("  " + org.apache.sshd.common.config.keys.PublicKeyEntry.toString(key));
        out.println("Usporedi otisak s onim koji objavljuje git poslužitelj (npr. ssh-keyscan -t ed25519 "
                + uri.getHost() + " | ssh-keygen -lf -) i ponovi init s --repo-host-key \"<vrsta> <base64>\"."
                + " Ništa nije promijenjeno.");
        return why;
    }

    private static void printKeyInstructions(PrintStream out, String publicKey, String edgeAddress) {
        out.println();
        out.println("Javni SSH ključ kontrolera:");
        out.println("  " + publicKey + " spaas");
        out.println("Dodaj ga:");
        out.println("  1. u ~/.ssh/authorized_keys korisnika root na gatewayu"
                + (edgeAddress == null ? "" : " (" + edgeAddress + ")") + " i na svakom sljedećem nodeu,");
        out.println("  2. u git repo kao deploy key s pravom pisanja.");
    }

    static String rootMessage(Throwable e) {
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
