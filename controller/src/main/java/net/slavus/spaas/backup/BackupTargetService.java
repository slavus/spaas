package net.slavus.spaas.backup;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Cilj backupa u {@code cluster.yml} i šifrirane vjerodajnice cilja (po nodeu i administratorske). */
@ApplicationScoped
public class BackupTargetService {

    static final String AUDIT_TARGET = "backup cilj promijenjen";
    static final String AUDIT_CREDENTIALS = "backup vjerodajnice promijenjene";

    private final GitStore git;
    private final Audit audit;
    private final BackupSecrets secrets;
    private final Supplier<String> identity;

    @Inject
    public BackupTargetService(GitStore git, Audit audit, @ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(git, audit, new BackupSecrets(git, new JaggedAgeCrypto()),
                () -> AgeKeys.load(Path.of(keysDir, "age.key")));
    }

    public BackupTargetService(GitStore git, Audit audit, BackupSecrets secrets, Supplier<String> identity) {
        this.git = git;
        this.audit = audit;
        this.secrets = secrets;
        this.identity = identity;
    }

    /** Postavljeni cilj ili null. */
    public BackupTarget target() {
        return ClusterState.load(git).cluster().backup();
    }

    /** @return hash commita */
    public String putTarget(BackupTarget requested, String author) {
        BackupTarget t = validate(requested);
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            root.set("backup", RepoYaml.read(RepoYaml.write(t), ObjectNode.class));
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.clusterYml(), RepoYaml.write(root)),
                    Set.of(), "backup: cilj", author);
            audit.record(author, AUDIT_TARGET, t.type());
            return commit;
        });
    }

    /** @return hash commita */
    public String putNodeCredentials(String node, Map<String, String> env, String author) {
        ServiceName.validate(node);
        return putCredentials(RepoPaths.nodeBackupCreds(node), env, "backup: vjerodajnice noda " + node, author, node,
                true);
    }

    /** @return hash commita */
    public String putAdminCredentials(Map<String, String> env, String author) {
        return putCredentials(RepoPaths.backupAdmin(), env, "backup: administratorske vjerodajnice", author,
                "admin", false);
    }

    public List<String> nodeCredentialKeys(String node) {
        ServiceName.validate(node);
        return keys(RepoPaths.nodeBackupCreds(node));
    }

    public List<String> adminCredentialKeys() {
        return keys(RepoPaths.backupAdmin());
    }

    private List<String> keys(String path) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            return secrets.keyNames(path, identity.get());
        });
    }

    private String putCredentials(String path, Map<String, String> env, String message, String author, String object,
            boolean mustBeNode) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            if (mustBeNode && !ClusterState.load(git).nodes().containsKey(object)) {
                throw new jakarta.ws.rs.NotFoundException();
            }
            byte[] cipher = secrets.encryptEnv(env, Recipients.read(git));
            String commit = CommitPush.run(git, git.head(), Map.of(path, cipher), Set.of(), message, author);
            audit.record(author, AUDIT_CREDENTIALS, object);
            return commit;
        });
    }

    /** Normalizirani cilj: tip iz prefiksa adrese, zadana pravila čuvanja. */
    static BackupTarget validate(BackupTarget t) {
        if (t == null || t.url() == null || t.url().isBlank()) {
            throw violation("BACKUP_TARGET_INVALID", "Nedostaje adresa cilja backupa");
        }
        String url = t.url().strip();
        String type = BackupTarget.typeOf(url);
        if (type == null) {
            throw violation("BACKUP_TARGET_INVALID",
                    "Adresa cilja mora počinjati sa s3: ili rest: (npr. s3:https://host/bucket)");
        }
        if (t.type() != null && !t.type().equals(type)) {
            throw violation("BACKUP_TARGET_INVALID",
                    "Tip cilja (" + t.type() + ") ne odgovara prefiksu adrese (" + type + ":)");
        }
        if (type.equals("sftp")) {
            // spaas/node nema ssh klijent, ključ noda ni known_hosts: restic bi na svakom nodeu pao (plan 4)
            throw violation("BACKUP_TARGET_UNSUPPORTED", "SFTP još nije podržan; koristi S3 ili rest-server");
        }
        if (credentialsInUrl(url)) {
            throw violation("BACKUP_TARGET_CREDENTIALS_IN_URL",
                    "Adresa cilja ne smije sadržavati lozinku (korisnik:lozinka@). Vjerodajnice se spremaju zasebno."
                            + " Znak @ u putanji iza host:port piše se kao %40.");
        }
        ServiceSpec.Keep k = t.defaults();
        if (k != null && (k.local() < 1 || k.daily() < 0 || k.weekly() < 0 || k.monthly() < 0)) {
            throw violation("BACKUP_TARGET_INVALID", "Pravila čuvanja moraju biti nenegativna, a lokalnih najmanje 1");
        }
        return new BackupTarget(type, url, k, t.offsiteInCluster());
    }

    /**
     * Lozinka u adresi cilja ({@code korisnik:lozinka@}): iza prefiksa tipa ({@code rest:}, {@code s3:}) je URL sa
     * shemom ili, za s3, samo {@code host/bucket}. Najprije {@link URI} (userinfo s {@code :}); ako lozinka sadrži
     * {@code /} ili {@code @}, URI je ne vidi kao userinfo, pa se uzima sve do zadnjeg {@code @} u dijelu iza
     * {@code //}: ako sadrži {@code :}, to je vjerodajnica.
     *
     * <p>Odluka: {@code korisnik:2024/x@host} i {@code host:8000/put@x} se ne mogu razlikovati, pa se odbija i
     * {@code @} u putanji iza {@code host:port}; u putanji ga treba pisati kao {@code %40}. Bez porta
     * ({@code host/put@x}) je {@code @} u putanji dopušten.
     */
    static boolean credentialsInUrl(String url) {
        String type = BackupTarget.typeOf(url);
        String rest = type == null ? url : url.substring(type.length() + 1);
        if (!rest.contains("://")) {
            rest = "//" + rest;
        }
        try {
            String userInfo = new URI(rest).getRawUserInfo();
            if (userInfo != null && userInfo.contains(":")) {
                return true;
            }
        } catch (URISyntaxException e) {
            // neispravan URI (npr. lozinka s posebnim znakovima): odlučuje provjera ispod
        }
        String afterScheme = rest.substring(rest.indexOf("//") + 2);
        int at = afterScheme.lastIndexOf('@');
        if (at < 0) {
            return false;
        }
        return afterScheme.substring(0, at).contains(":");
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
