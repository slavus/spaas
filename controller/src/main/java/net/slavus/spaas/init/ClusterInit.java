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

    static final String EDGE = "edge";
    static final String COMMIT_MESSAGE = "spaas: init klastera";
    private static final String AUTHOR = "spaas";

    public static final int EXIT_OK = 0;
    public static final int EXIT_ERROR = 1;
    public static final int EXIT_REPO = 3;
    /** Repo već ima {@code cluster.yml} (zasebna vrijednost, da čarobnjak zna razlog). */
    public static final int EXIT_HAS_CLUSTER = 5;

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
            trustGitServer(repo, o.parsedRepoHostKey(), keysDir.resolve("known_hosts"), probe, out);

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
                String why = "repo već sadrži " + RepoPaths.clusterYml() + "; klaster je već inicijaliziran";
                out.println("Greška: " + why + ". Ništa nije promijenjeno.");
                return new Result(EXIT_HAS_CLUSTER, null, publicKey, why, null);
            }

            String edgeHostKey = o.edgeHostKey() != null ? o.edgeHostKey()
                    : SshNodeExecutor.fingerprint(probe.probe(o.edgeAddress(), o.edgePort()));
            if (!o.edgeHostKeysAllowed().isEmpty() && !o.edgeHostKeysAllowed().contains(edgeHostKey)) {
                // bez TOFU-a: ključ koji je edge ponudio nije nijedan od ključeva iz /etc/ssh hosta
                String why = "host ključ edge noda " + o.edgeAddress() + ":" + o.edgePort() + " (" + edgeHostKey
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
                    null, EDGE, null, true, o.language(), null, 0)
                    .withFormatVersion(RepoFormat.CURRENT);
            NodeConfig edge = new NodeConfig(EDGE, o.edgeAddress(), o.edgePort(), "root", edgeHostKey, null, null,
                    null, NodeConfig.Mode.SSH, o.basePath());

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

            out.println("Klaster " + cluster.baseDomain() + " je inicijaliziran i pushan u " + repo + ".");
            printKeyInstructions(out, sshKey, o.edgeAddress());
            out.println("Otisak host ključa edge noda (" + o.edgeAddress() + ":" + o.edgePort() + "): " + edgeHostKey);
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
            for (int i = 1; Files.exists(backup); i++) backup = file.resolveSibling("age.key." + stamp + "-" + i + ".bak");
            Files.move(file, backup);
            out.println("Postojeći age ključ premješten u " + backup + ".");
        }
        AgeKeys.KeyPair age = AgeKeys.generate();
        AgeKeys.save(file, age.identity());
        return age;
    }

    /**
     * Host ključ SSH git poslužitelja u {@code known_hosts}: potvrđeni ključ (čarobnjak) zamjenjuje zapis bez probe;
     * bez njega (CLI) TOFU: za host bez zapisa ključ se dohvati jednom i ispiše otisak za provjeru.
     */
    private static void trustGitServer(String repo, PublicKey confirmed, Path knownHosts,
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
        if (!ssh) return;
        int port = uri.getPort() > 0 ? uri.getPort() : InitOptions.SSH_PORT;
        if (confirmed != null) {
            KnownHosts.replace(knownHosts, uri.getHost(), port, confirmed);
            return;
        }
        if (KnownHosts.contains(knownHosts, uri.getHost(), port)) return;
        PublicKey key = probe.probe(uri.getHost(), port);
        KnownHosts.add(knownHosts, uri.getHost(), port, key);
        out.println("Host ključ git poslužitelja " + uri.getHost() + ":" + port + " je "
                + SshNodeExecutor.fingerprint(key) + " (spremljen u " + knownHosts + ").");
        out.println("Usporedi otisak s onim koji objavljuje git poslužitelj; ubuduće se drugi ključ odbija.");
    }

    private static void printKeyInstructions(PrintStream out, String publicKey, String edgeAddress) {
        out.println();
        out.println("Javni SSH ključ kontrolera:");
        out.println("  " + publicKey + " spaas");
        out.println("Dodaj ga:");
        out.println("  1. u ~/.ssh/authorized_keys korisnika root na edge nodeu"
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
