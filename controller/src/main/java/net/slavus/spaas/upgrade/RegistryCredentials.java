package net.slavus.spaas.upgrade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.NotFoundException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Registryji u {@code cluster.yml} ({@code registries: [{host, insecure}]}) i njihove vjerodajnice u
 * {@code secrets/registry/<host>.age} (age, {@code USERNAME=}/{@code PASSWORD=}). Lozinka se nikad ne vraća ni ne
 * logira; popis daje samo {@code hasCredentials}.
 */
@ApplicationScoped
public class RegistryCredentials {

    static final String AUDIT_PUT = "registry promijenjen";
    static final String AUDIT_DELETE = "registry obrisan";
    static final String AUDIT_DELETE_CREDENTIALS = "vjerodajnice registryja obrisane";
    static final String USERNAME = "USERNAME";
    static final String PASSWORD = "PASSWORD";

    /** Vjerodajnice registryja. {@code toString} ne ispisuje lozinku. */
    public record Creds(String username, String password) {
        @Override
        public String toString() {
            return "Creds[username=" + username + ", password=***]";
        }
    }

    /** Registry za GUI: bez korisnika i lozinke. */
    public record RegistryView(String host, boolean insecure, boolean hasCredentials) {}

    private final GitStore git;
    private final AgeCrypto crypto;
    private final Supplier<String> identity;
    private final Audit audit;

    @Inject
    public RegistryCredentials(GitStore git, Audit audit, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, new JaggedAgeCrypto(), () -> AgeKeys.load(Path.of(keysDir, "age.key")), audit);
    }

    public RegistryCredentials(GitStore git, AgeCrypto crypto, Supplier<String> identity, Audit audit) {
        this.git = git;
        this.crypto = crypto;
        this.identity = identity;
        this.audit = audit;
    }

    /** Mala slova; Docker Hub pod bilo kojim imenom je {@code docker.io}. */
    public static String normalizeHost(String host) {
        String h = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
        return switch (h) {
            case "index.docker.io", "registry-1.docker.io", "registry.hub.docker.com" -> ImageRef.DOCKER_HUB;
            default -> h;
        };
    }

    private static String validHost(String host) {
        String h = normalizeHost(host);
        if (!RepoPaths.isRegistryHost(h)) {
            throw invalid("Neispravan host registryja: [" + (host == null ? "" : host.strip())
                    + "] (npr. ghcr.io ili registry.example.hr:5000)");
        }
        return h;
    }

    /** Vjerodajnice za host registryja (iz {@link ImageRef#registry()}); prazno kad ih nema. */
    public Optional<Creds> get(String host) {
        String h = normalizeHost(host);
        if (!RepoPaths.isRegistryHost(h)) return Optional.empty();
        return RepoLock.run(() -> read(h));
    }

    private Optional<Creds> read(String host) {
        return git.read(RepoPaths.registryCreds(host)).map(cipher -> {
            Map<String, String> env = new HashMap<>();
            for (EnvEntry e : EnvFile.parse(crypto.decrypt(cipher, identity.get())).entries()) {
                env.put(e.key(), e.value());
            }
            return new Creds(env.getOrDefault(USERNAME, ""), env.getOrDefault(PASSWORD, ""));
        });
    }

    /** Je li host izričito označen kao {@code insecure} (HTTP). */
    public boolean insecure(String host) {
        ClusterConfig.Registry r = RepoLock.run(() -> ClusterState.load(git).cluster().registry(normalizeHost(host)));
        return r != null && r.insecure();
    }

    public List<RegistryView> list() {
        return RepoLock.run(() -> {
            List<RegistryView> out = new ArrayList<>();
            for (ClusterConfig.Registry r : ClusterState.load(git).cluster().registries()) {
                boolean has = RepoPaths.isRegistryHost(r.host()) && git.read(RepoPaths.registryCreds(r.host())).isPresent();
                out.add(new RegistryView(r.host(), r.insecure(), has));
            }
            return out;
        });
    }

    /**
     * Dodaje ili mijenja registry. {@code c} null (ili bez korisnika i lozinke) ostavlja vjerodajnice kakve jesu;
     * prazna lozinka uz korisnika zadržava postojeću lozinku (GUI je nikad ne prikazuje, pa je ne može ni vratiti).
     *
     * @return hash commita
     * @throws ValidationException {@code REGISTRY_INSECURE_CREDENTIALS} za insecure uz nove ili spremljene
     *         vjerodajnice (vjerodajnice se insecure registryju nikad ne šalju)
     */
    public String put(String host, Creds c, boolean insecure, String author) {
        String h = validHost(host);
        String user = c == null || c.username() == null ? "" : c.username().strip();
        String pass = c == null || c.password() == null ? "" : c.password();
        boolean newCreds = !user.isEmpty() || !pass.isEmpty();
        if (insecure && newCreds) throw insecureWithCredentials(h);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            // insecure (HTTP) registry nikad ne dobiva vjerodajnice; spremljene se prvo uklanjaju
            if (insecure && git.read(RepoPaths.registryCreds(h)).isPresent()) throw insecureWithCredentials(h);
            Map<String, byte[]> writes = new HashMap<>();
            if (newCreds) {
                if (user.isEmpty()) throw invalid("Nedostaje korisničko ime registryja " + h);
                String password = pass;
                if (password.isEmpty()) {
                    password = read(h).map(Creds::password).filter(p -> !p.isEmpty())
                            .orElseThrow(() -> invalid("Nedostaje lozinka ili token za registry " + h));
                }
                EnvFile env;
                try {
                    env = new EnvFile(List.of()).with(USERNAME, user).with(PASSWORD, password);
                } catch (EnvFile.InvalidEntryException e) {
                    // poruka imenuje ključ, nikad vrijednost
                    throw invalid("Neispravna vrijednost " + e.key() + " za registry " + h
                            + " (bez novog reda i jednostrukog navodnika)");
                }
                writes.put(RepoPaths.registryCreds(h), crypto.encrypt(env.serialize(), Recipients.read(git)));
            }
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            ArrayNode list = registries(root);
            ObjectNode entry = null;
            for (JsonNode n : list) {
                if (h.equals(n.path("host").asText())) entry = (ObjectNode) n;
            }
            if (entry == null) entry = list.addObject().put("host", h);
            entry.put("insecure", insecure);
            writes.put(RepoPaths.clusterYml(), RepoYaml.write(root));
            String commit = CommitPush.run(CommitSource.GUI, git, git.head(), writes, Set.of(),
                    "registry: " + h, author);
            audit.record(author, AUDIT_PUT, h);
            return commit;
        });
    }

    /** Briše samo vjerodajnice; zapis u {@code cluster.yml} ostaje. 404 kad vjerodajnica nema. */
    public String deleteCredentials(String host, String author) {
        String h = validHost(host);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            String secret = RepoPaths.registryCreds(h);
            if (git.read(secret).isEmpty()) throw new NotFoundException();
            String commit = CommitPush.run(CommitSource.GUI, git, git.head(), Map.of(), Set.of(secret),
                    "registry: " + h + " bez vjerodajnica", author);
            audit.record(author, AUDIT_DELETE_CREDENTIALS, h);
            return commit;
        });
    }

    /** Briše zapis i vjerodajnice; 404 kad registry nije zapisan. */
    public String delete(String host, String author) {
        String h = validHost(host);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            ArrayNode list = registries(root);
            boolean found = false;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (h.equals(list.get(i).path("host").asText())) {
                    list.remove(i);
                    found = true;
                }
            }
            String secret = RepoPaths.registryCreds(h);
            boolean hasSecret = git.read(secret).isPresent();
            if (!found && !hasSecret) throw new NotFoundException();
            if (list.isEmpty()) root.remove("registries");
            String commit = CommitPush.run(CommitSource.GUI, git, git.head(),
                    Map.of(RepoPaths.clusterYml(), RepoYaml.write(root)), hasSecret ? Set.of(secret) : Set.of(),
                    "registry: " + h + " obrisan", author);
            audit.record(author, AUDIT_DELETE, h);
            return commit;
        });
    }

    private static ArrayNode registries(ObjectNode root) {
        JsonNode n = root.get("registries");
        if (n instanceof ArrayNode a) return a;
        return root.putArray("registries");
    }

    private static ValidationException insecureWithCredentials(String host) {
        return new ValidationException(List.of(new Violation("REGISTRY_INSECURE_CREDENTIALS", null,
                "Registry " + host + " bez HTTPS-a (insecure) ne smije imati vjerodajnice: preko HTTP-a bi išle"
                        + " nešifrirane. Ukloni vjerodajnice ili koristi HTTPS.")));
    }

    private static ValidationException invalid(String message) {
        return new ValidationException(List.of(new Violation("REGISTRY_INVALID", null, message)));
    }
}
