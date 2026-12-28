package net.slavus.spaas.adopt;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupSecrets;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.Recipients;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.ComposeSecrets;
import net.slavus.spaas.secrets.EnvFile;
import net.slavus.spaas.secrets.JaggedAgeCrypto;

/**
 * Uvoz postojećeg compose projekta s noda u git bez ikakve promjene na nodeu: čita se samo preko
 * {@link NodeDiscovery} i {@link NodeExecutor#read}. Servis nastaje kao nepreuzet (unmanaged).
 */
@ApplicationScoped
public class AdoptService {

    static final String AUDIT_ACTION = "servis preuzet";

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final AgeCrypto crypto;
    private final BackupSecrets backupSecrets;

    @Inject
    public AdoptService(GitStore git, NodeExecutors executors, Audit audit) {
        this(git, executors, audit, new JaggedAgeCrypto());
    }

    public AdoptService(GitStore git, NodeExecutors executors, Audit audit, AgeCrypto crypto) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.crypto = crypto;
        this.backupSecrets = new BackupSecrets(git, crypto);
    }

    /**
     * @param notes ključevi iz .env-a koji se nisu mogli prenijeti i izvorne datoteke spremljene šifrirano zbog
     *     doslovnih tajni (samo imena, nikad vrijednosti)
     */
    public record ImportResult(String commit, List<String> notes) {}

    /**
     * @param serviceName željeno ime; prazno znači izvesti ga iz imena projekta
     * @throws ValidationException PROJECT_NOT_FOUND, COMPOSE_OUTSIDE_PROJECT, SERVICE_EXISTS, ...
     */
    public ImportResult importProject(String node, String project, String serviceName, String user) {
        if (node == null || node.isBlank() || project == null || project.isBlank()) {
            throw new IllegalArgumentException("Nedostaje node ili projekt");
        }
        ClusterState cluster = ClusterState.load(git);
        if (!cluster.nodes().containsKey(node)) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        ComposeProjectInfo info;
        Map<String, byte[]> sources = new LinkedHashMap<>();
        byte[] envBytes;
        List<String> relNames = new ArrayList<>();
        String workingDir;
        try (NodeExecutor ex = executors.forNode(node)) {
            info = NodeDiscovery.discover(ex, NodeService.exclusionsFor(cluster, node, cluster.nodes().get(node)))
                    .projects().stream()
                    .filter(p -> p.name().equals(project)).findFirst().orElse(null);
            if (info == null) {
                throw violation("PROJECT_NOT_FOUND", "Compose projekt " + project + " nije pronađen na nodeu " + node);
            }
            requireNotUserCaddy(cluster.cluster(), node, info);
            if (info.workingDir() == null || info.workingDir().isBlank() || info.configFiles().isEmpty()) {
                throw violation("COMPOSE_FILES_UNKNOWN",
                        "Za projekt " + project + " nije moguće utvrditi compose datoteke i radni direktorij");
            }
            workingDir = normalize(info.workingDir());
            for (String file : info.configFiles()) {
                String rel = relativeTo(workingDir, file);
                byte[] content = ex.read(file).orElseThrow(() ->
                        violation("COMPOSE_FILE_MISSING", "Compose datoteka " + file + " nije čitljiva na nodeu"));
                relNames.add(rel);
                sources.put(rel, content);
            }
            envBytes = ex.read(workingDir + "/.env").orElse(null);
        }

        String svc = serviceName == null || serviceName.isBlank() ? deriveName(project) : serviceName;
        if (!ServiceName.isValid(svc)) {
            throw violation("SERVICE_NAME_INVALID", "Neispravno ime servisa: " + svc
                    + ". Dopuštena su mala slova, brojke i '-', 2 do 31 znak.");
        }
        net.slavus.spaas.change.ReservedNames.check(svc, cluster.cluster());

        List<String> notes = new ArrayList<>();
        byte[] envPlain = null;
        if (envBytes != null) {
            EnvFile.LenientResult parsed = EnvFile.parseLenient(envBytes);
            notes.addAll(parsed.skipped());
            envPlain = parsed.env().serialize();
        }

        ServiceSpec spec = new ServiceSpec(svc, node, Map.of(), null, null, null, null, null,
                new ServiceSpec.Adoption(ServiceSpec.Adoption.State.UNMANAGED, workingDir, info.name(),
                        List.copyOf(relNames), List.of()));
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.appYml(svc), RepoYaml.write(spec));
        Map<String, byte[]> secretFiles = new LinkedHashMap<>();
        sources.forEach((rel, content) -> {
            Set<String> secrets = ComposeSecrets.literalSecretKeys(content);
            if (secrets.isEmpty()) {
                writes.put(RepoPaths.adoptedFile(svc, rel), content);
            } else {
                secretFiles.put(RepoPaths.adoptedFileAge(svc, rel), content);
                notes.add(secretNote(rel, secrets));
            }
        });
        if (envPlain != null) {
            secretFiles.put(RepoPaths.adoptedEnvAge(svc), envPlain);
        }

        String commit = RepoLock.run(() -> {
            git.fetchAndFastForward();
            ClusterState now = ClusterState.load(git);
            requireNotUserCaddy(now.cluster(), node, info);
            if (now.services().containsKey(svc) || git.read(RepoPaths.appYml(svc)).isPresent()) {
                throw violation("SERVICE_EXISTS", "Servis već postoji: " + svc + ". Odaberi drugo ime.");
            }
            // šifriranje pod RepoLockom nakon dohvata: rotacija ključa ili novi recovery ključ u međuvremenu ne smiju
            // ostaviti datoteku šifriranu za stare primatelje
            List<String> recipients = Recipients.read(git);
            secretFiles.forEach((path, plain) -> writes.put(path, crypto.encrypt(plain, recipients)));
            writes.putAll(backupSecrets.passwordWrites(svc));
            String c = CommitPush.run(git, git.head(), writes, Set.of(),
                    svc + ": preuzet s " + node + " (nije usklađen)", user);
            audit.record(user, AUDIT_ACTION, svc);
            return c;
        });
        return new ImportResult(commit, List.copyOf(notes));
    }

    /** Projekt korisnikova Caddyja ({@code caddy.mode: external}) ostaje izvan spaasa: servis bi ga smio rekreirati. */
    public static void requireNotUserCaddy(net.slavus.spaas.repo.ClusterConfig c, String node, ComposeProjectInfo p) {
        if (c.externalCaddy() && node.equals(c.edgeNode())
                && p.containers().stream().anyMatch(x -> x.name().equals(c.caddyTarget().container()))) {
            throw violation("CADDY_IS_SERVICE", "Projekt " + p.name() + " je tvoj Caddy na gatewayu i ne preuzima se kao"
                    + " servis");
        }
    }

    /** Napomena o šifriranoj izvornoj datoteci; samo imena ključeva, nikad vrijednosti. */
    public static String secretNote(String rel, Set<String> keys) {
        return "Datoteka " + rel + " sadrži doslovne tajne (" + String.join(", ", keys) + ") pa je u gitu"
                + " šifrirana (source/" + rel + ".age).";
    }

    /** Malim slovima, '_' i '.' u '-', izbaci nedopuštene znakove i obreži '-' s rubova. */
    static String deriveName(String project) {
        String s = project.toLowerCase(Locale.ROOT).replace('_', '-').replace('.', '-')
                .replaceAll("[^a-z0-9-]", "");
        return s.replaceAll("^-+", "").replaceAll("-+$", "");
    }

    private static String normalize(String absolute) {
        String n = Path.of(absolute).normalize().toString();
        return n.length() > 1 && n.endsWith("/") ? n.substring(0, n.length() - 1) : n;
    }

    /** Putanja datoteke relativno na radni direktorij; izvan njega nije dopušteno. */
    private static String relativeTo(String workingDir, String file) {
        String f = file.startsWith("/") ? normalize(file) : null;
        String prefix = workingDir.equals("/") ? "/" : workingDir + "/";
        if (f == null || !f.startsWith(prefix) || f.length() == prefix.length()) {
            throw violation("COMPOSE_OUTSIDE_PROJECT", "Compose datoteka " + file
                    + " nije unutar radnog direktorija projekta " + workingDir + " i ne može se preuzeti");
        }
        String rel = f.substring(prefix.length());
        if (List.of(rel.split("/")).contains("..")) {
            throw violation("COMPOSE_OUTSIDE_PROJECT", "Neispravna putanja compose datoteke: " + file);
        }
        return rel;
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
