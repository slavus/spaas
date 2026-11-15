package net.slavus.spaas.setup;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.Optional;
import net.slavus.spaas.init.InitOptions;
import net.slavus.spaas.repo.GitStoreProducer;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Način postavljanja (install.sh bez zastavica init-a): kontroler nema repo ni u {@code spaas.repo-url} ni u
 * {@code <state-dir>/repo-url} i nema {@code <state-dir>/setup.done}. Token postavljanja ({@code SPAAS_SETUP_TOKEN} u
 * {@code /apps/spaas/.env}, 0600) vrijedi samo dok je postavljanje potrebno; nakon uspjeha prestaje odmah (i prije
 * restarta), a nakon restarta ga {@code setup.done} trajno gasi.
 *
 * <p>{@code SPAAS_SETUP_BASE_PATH} i {@code SPAAS_SETUP_EDGE_PORT} upisuje install.sh (bazna putanja servisa i SSH port
 * hosta iz {@code sshd -T}).
 */
@ApplicationScoped
public class SetupState {

    public static final String DONE_FILE = "setup.done";
    static final String DEFAULT_BASE_PATH = net.slavus.spaas.repo.ClusterConfig.DEFAULT_BASE_PATH;
    static final String EDGE_ADDRESS = "host.docker.internal";

    private final Optional<String> repoUrl;
    private final Path stateDir;
    private final Optional<String> token;
    private final String basePath;
    private final int edgePort;
    private final List<String> edgeHostKeys;
    private final String publicAddress;
    /** Postavljanje je uspjelo u ovom procesu (restart još nije gotov). */
    private volatile boolean done;

    /**
     * {@code edgeHostKeys}: {@code SPAAS_SETUP_EDGE_HOSTKEYS}, otisci ({@code SHA256:…}, zarezom odvojeni) ključeva
     * {@code /etc/ssh/ssh_host_*_key.pub} koje je install.sh pročitao kao root na hostu; ključ edgea se prihvaća samo
     * ako je među njima (bez TOFU-a).
     */
    @Inject
    public SetupState(@ConfigProperty(name = "spaas.repo-url") Optional<String> repoUrl,
            @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.setup.token") Optional<String> token,
            @ConfigProperty(name = "spaas.setup.base-path", defaultValue = DEFAULT_BASE_PATH) String basePath,
            @ConfigProperty(name = "spaas.setup.edge-port", defaultValue = "22") int edgePort,
            @ConfigProperty(name = "spaas.setup.edge-hostkeys") Optional<String> edgeHostKeys,
            @ConfigProperty(name = "spaas.setup.public-address") Optional<String> publicAddress) {
        this.publicAddress = publicAddress.map(String::strip).filter(net.slavus.spaas.repo.NodeConfig::isValidPublicAddress)
                .orElse(null);
        this.edgeHostKeys = edgeHostKeys.map(s -> java.util.Arrays.stream(s.split(","))
                .map(String::strip).filter(k -> k.startsWith("SHA256:")).toList()).orElse(List.of());
        this.repoUrl = repoUrl;
        this.stateDir = Path.of(stateDir);
        this.token = token.map(String::strip).filter(t -> !t.isEmpty());
        String b = basePath == null ? DEFAULT_BASE_PATH : basePath.strip();
        while (b.length() > 1 && b.endsWith("/")) b = b.substring(0, b.length() - 1);
        this.basePath = InitOptions.isValidBasePath(b) ? b : DEFAULT_BASE_PATH;
        this.edgePort = edgePort >= 1 && edgePort <= 65535 ? edgePort : 22;
    }

    /** Je li kontroler u načinu postavljanja. */
    public boolean required() {
        if (done) return false;
        if (GitStoreProducer.remoteConfigured(repoUrl, stateDir.toString())) return false;
        return !Files.exists(stateDir.resolve(DONE_FILE));
    }

    /**
     * Odgovara li {@code candidate} tokenu postavljanja: usporedba sažetaka u konstantnom vremenu (duljina tokena se ne
     * otkriva); bez postavljenog tokena uvijek false.
     */
    public boolean tokenMatches(String candidate) {
        if (token.isEmpty() || candidate == null || candidate.isEmpty()) return false;
        return MessageDigest.isEqual(sha256(token.get()), sha256(candidate));
    }

    public String basePath() {
        return basePath;
    }

    public String edgeAddress() {
        return EDGE_ADDRESS;
    }

    public int edgePort() {
        return edgePort;
    }

    /**
     * Javna adresa edgea koju je install.sh prepoznao ({@code SPAAS_SETUP_PUBLIC_ADDRESS}, izvor zadane rute ili
     * {@code --public-address}); čarobnjak je nudi kao zadanu. Null: nije prepoznata (admin je upisuje).
     */
    public String publicAddress() {
        return publicAddress;
    }

    /** Dopušteni otisci host ključa edgea (prazno: nepoznati, postavljanje se odbija). */
    public List<String> edgeHostKeys() {
        return edgeHostKeys;
    }

    Path stateDir() {
        return stateDir;
    }

    /** Uspjelo postavljanje: {@code setup.done} na disku i odmah u memoriji (token više ne vrijedi). */
    void markDone() {
        done = true;
        try {
            Files.createDirectories(stateDir);
            Files.writeString(stateDir.resolve(DONE_FILE), java.time.Instant.now() + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Zapis " + stateDir.resolve(DONE_FILE) + " nije uspio", e);
        }
    }

    /** Samo testovi: ponovno u načinu postavljanja. */
    void resetForTests() {
        done = false;
        try {
            Files.deleteIfExists(stateDir.resolve(DONE_FILE));
            Files.deleteIfExists(stateDir.resolve(GitStoreProducer.REPO_URL_FILE));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
