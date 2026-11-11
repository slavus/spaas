package net.slavus.spaas.backup;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeKeys;
import net.slavus.spaas.secrets.JaggedAgeCrypto;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** Cilj backupa u {@code cluster.yml} i šifrirane vjerodajnice cilja (po nodeu i administratorske). */
@ApplicationScoped
public class BackupTargetService {

    static final String AUDIT_TARGET = "backup cilj promijenjen";
    static final String AUDIT_TARGET_OFF = "backup cilj isključen";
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
            ObjectNode next = RepoYaml.read(RepoYaml.write(t), ObjectNode.class);
            // probeAllow se mijenja samo u cluster.yml, ne kroz API (inače bi PUT cilja otvorio probu bilo kamo)
            if (root.get("backup") instanceof ObjectNode old && old.has("probeAllow")) {
                next.set("probeAllow", old.get("probeAllow"));
            }
            root.set("backup", next);
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.clusterYml(), RepoYaml.write(root)),
                    Set.of(), "backup: cilj", author);
            audit.record(author, AUDIT_TARGET, t.type());
            return commit;
        });
    }

    /**
     * Cilj „isključeno“: miče {@code backup} iz {@code cluster.yml}. Lokalni backupi i dalje rade, samo se preskače
     * offsite (skripte se ponovno instaliraju bez cilja; održavanje i stanje offsitea se preskaču). Repozitoriji na
     * starom cilju se ne diraju.
     *
     * @return hash commita ili null kad cilja nije ni bilo (ništa se ne commita)
     */
    public String removeTarget(String author) {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            if (root.remove("backup") == null) {
                return null;
            }
            String commit = CommitPush.run(git, git.head(), Map.of(RepoPaths.clusterYml(), RepoYaml.write(root)),
                    Set.of(), "backup: cilj isključen", author);
            audit.record(author, AUDIT_TARGET_OFF, "isključeno");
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

    /**
     * Vjerodajnice klastera samo za čitanje ({@link RepoPaths#backupReader()}): dohvat snimke na drugom nodeu
     * (kopija, premještanje). @return hash commita
     */
    public String putReaderCredentials(Map<String, String> env, String author) {
        return putCredentials(RepoPaths.backupReader(), env, "backup: vjerodajnice za čitanje", author, "reader",
                false);
    }

    public List<String> readerCredentialKeys() {
        return keys(RepoPaths.backupReader());
    }

    public List<String> nodeCredentialKeys(String node) {
        ServiceName.validate(node);
        return keys(RepoPaths.nodeBackupCreds(node));
    }

    /** Imena ključeva vjerodajnica svih nodeova (node → ključevi), jednim čitanjem repoa; vrijednosti nikad. */
    public Map<String, List<String>> nodeCredentialKeys() {
        return RepoLock.run(() -> {
            git.fetchAndFastForward();
            Map<String, List<String>> out = new java.util.TreeMap<>();
            for (String node : ClusterState.load(git).nodes().keySet()) {
                out.put(node, secrets.keyNames(RepoPaths.nodeBackupCreds(node), identity.get()));
            }
            return out;
        });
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
                    "Adresa cilja mora počinjati sa s3:, rest: ili sftp: (npr. s3:https://host/bucket)");
        }
        if (t.type() != null && !t.type().equals(type)) {
            throw violation("BACKUP_TARGET_INVALID",
                    "Tip cilja (" + t.type() + ") ne odgovara prefiksu adrese (" + type + ":)");
        }
        if (credentialsInUrl(url)) {
            throw violation("BACKUP_TARGET_CREDENTIALS_IN_URL",
                    "Adresa cilja ne smije sadržavati lozinku (korisnik:lozinka@). Vjerodajnice se spremaju zasebno."
                            + " Znak @ u putanji iza host:port piše se kao %40.");
        }
        String hostKey = null;
        if (type.equals("sftp")) {
            try {
                SftpTarget.parse(url);
            } catch (IllegalArgumentException e) {
                throw violation("BACKUP_TARGET_INVALID", e.getMessage());
            }
            hostKey = pinnedHostKey(t.sftpHostKey());
        }
        ServiceSpec.Keep k = t.defaults();
        if (k != null && (k.local() < 1 || k.daily() < 0 || k.weekly() < 0 || k.monthly() < 0)) {
            throw violation("BACKUP_TARGET_INVALID", "Pravila čuvanja moraju biti nenegativna, a lokalnih najmanje 1");
        }
        return new BackupTarget(type, url, k, t.offsiteInCluster(), hostKey);
    }

    /** Otisak (za potvrdu u GUI-ju) i javni host ključ SFTP cilja (za {@code sftpHostKey}). */
    public record SftpProbe(String fingerprint, String hostKey) {}

    /**
     * Host ključ SFTP cilja bez prijave, s hosta i porta iz adrese; potvrđuje ga korisnik (PUT cilja). Odredište
     * ograničava {@link ProbeGuard} (trenutni cilj, {@code backup.probeAllow} ili javni host na portu 22/23).
     */
    public SftpProbe probeSftp(String url) {
        var cluster = ClusterState.load(git).cluster();
        BackupTarget current = cluster.backup();
        List<String> allow = current == null ? List.of() : current.probeAllow();
        return probeSftp(url, SshNodeExecutor::probeHostPublicKey,
                (host, port) -> ProbeGuard.check(host, port, current, allow, cluster.wgSubnet()));
    }

    static SftpProbe probeSftp(String url, BiFunction<String, Integer, PublicKey> prober) {
        return probeSftp(url, prober, (host, port) -> host);
    }

    /** {@code guard} vraća adresu na koju se proba smije spojiti ili baca grešku. */
    static SftpProbe probeSftp(String url, BiFunction<String, Integer, PublicKey> prober,
            BiFunction<String, Integer, String> guard) {
        SftpTarget s;
        try {
            s = SftpTarget.parse(url == null ? null : url.strip());
        } catch (IllegalArgumentException e) {
            throw violation("BACKUP_TARGET_INVALID", e.getMessage());
        }
        String address = guard.apply(s.host(), s.port());
        PublicKey key = prober.apply(address, s.port());
        return new SftpProbe(SshNodeExecutor.fingerprint(key), PublicKeyEntry.toString(key));
    }

    /**
     * Potvrđeni host ključ ({@code <vrsta> <base64> [komentar]}, jedan redak) normaliziran bez komentara.
     *
     * @throws ValidationException BACKUP_TARGET_HOST_KEY_MISSING (nema auto-prihvaćanja),
     *                             BACKUP_TARGET_HOST_KEY_INVALID
     */
    static String pinnedHostKey(String hostKey) {
        if (hostKey == null || hostKey.isBlank()) {
            throw violation("BACKUP_TARGET_HOST_KEY_MISSING", "Za SFTP cilj potreban je potvrđeni host ključ:"
                    + " dohvati ga probom i provjeri otisak");
        }
        String s = hostKey.strip();
        String[] parts = s.split(" ");
        if (s.contains("\n") || s.contains("\r") || parts.length < 2 || !HOST_KEY_TYPE.matcher(parts[0]).matches()
                || !parts[1].matches("[A-Za-z0-9+/]+={0,2}")) {
            throw invalidHostKey();
        }
        // SSH zapis ključa: string vrste (jednak navedenoj), za ed25519 još točno 32 bajta ključa; ostale vrste
        // samo ispravni nizovi (string). Bez MINA/JCA, da provjera ne ovisi o registriranim providerima.
        byte[] blob;
        try {
            blob = java.util.Base64.getDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            throw invalidHostKey();
        }
        java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(blob);
        List<byte[]> fields = new java.util.ArrayList<>();
        while (b.hasRemaining()) {
            if (b.remaining() < 4) {
                throw invalidHostKey();
            }
            int len = b.getInt();
            if (len < 0 || len > b.remaining()) {
                throw invalidHostKey();
            }
            byte[] f = new byte[len];
            b.get(f);
            fields.add(f);
        }
        if (fields.size() < 2 || !parts[0].equals(new String(fields.get(0), java.nio.charset.StandardCharsets.US_ASCII))
                || (parts[0].equals("ssh-ed25519") && (fields.size() != 2 || fields.get(1).length != 32))) {
            throw invalidHostKey();
        }
        return parts[0] + " " + java.util.Base64.getEncoder().encodeToString(blob);
    }

    private static final java.util.regex.Pattern HOST_KEY_TYPE =
            java.util.regex.Pattern.compile("^(ssh-ed25519|ecdsa-sha2-nistp(256|384|521)|ssh-rsa)$");

    private static ValidationException invalidHostKey() {
        return violation("BACKUP_TARGET_HOST_KEY_INVALID",
                "Host ključ SFTP cilja nije ispravan javni ključ (npr. ssh-ed25519 AAAA...)");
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
