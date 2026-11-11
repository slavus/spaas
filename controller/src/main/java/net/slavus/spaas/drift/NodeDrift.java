package net.slavus.spaas.drift;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.backup.BackupInstaller;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.provision.ProfileDriftService;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Drift noda ({@link Drift#NODE}, predmet je node): odstupanja od profila iz zadnje provjere profila
 * ({@link ProfileDriftService#status}, bez nove SSH provjere; ona ostaje na 6 h) i generirane datoteke backupa
 * ({@code /etc/spaas/backup/<svc>.sh} i crontab {@code spaas-node}, {@link BackupInstaller#expectedNodeFiles}).
 *
 * <p>Odjeljci diffa: {@code <korak>/<stavka>} za stavku profila i apsolutna putanja za generiranu datoteku.
 * Prihvaćanje upisuje stavke profila u {@code driftAccepted} u {@code nodes/<n>.yml}; sigurnosni koraci
 * ({@link ProfileDriftService#SECURITY_STEPS}) i generirane datoteke se ne prihvaćaju ({@link Drift#blocked()}),
 * samo pregazuju. Promjena host ključa noda nikad nije drift: spajanje baca {@code HostKeyMismatchException}, pa je to
 * greška provjere, a ne red s akcijom „prihvati“.
 *
 * <p>Pregazivanje je posao koji drži {@link NodeOps} noda (zauzimanje izvan RepoLocka, bez čekanja pod njim): node iz
 * čarobnjaka dobiva ponovnu primjenu profila ({@link ProfileDriftService#startApply}: sshd kroz {@code sshd -t},
 * reload i novu sesiju uz povratak, a postojeća sesija ostaje) i ponovnu instalaciju backupa; preuzeti server samo
 * ponovnu instalaciju backupa, a za stavke profila poruku i put do postupnog ojačavanja.
 */
public final class NodeDrift {

    /** Razlog uz stavku sigurnosnog koraka. */
    public static final String SECURITY = "sigurnosna postavka; samo pregazi";
    /** Razlog uz generiranu datoteku. */
    public static final String GENERATED = "generirana datoteka";
    static final String MISSING = "datoteka nedostaje na nodeu";
    static final String AUDIT_ACCEPT = "drift noda prihvaćen";
    static final String AUDIT_OVERWRITE = "drift noda pregažen";
    /** Poruka za stavke profila preuzetog servera (pregazivanje ih ne primjenjuje). */
    static final String ADOPTED_PROFILE = "Preuzeti server: stavke profila se ne primjenjuju pregazivanjem, nego kroz"
            + " postupno ojačavanje (detalj noda → Ojačavanje), uz reviziju vatrozida, Dockera i SELinuxa.";

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final NodeOps nodeOps;
    private final JobService jobs;
    private final ProfileDriftService profile;
    private final BackupInstaller backup;

    public NodeDrift(GitStore git, NodeExecutors executors, Audit audit, NodeOps nodeOps, JobService jobs,
            ProfileDriftService profile, BackupInstaller backup) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.nodeOps = nodeOps;
        this.jobs = jobs;
        this.profile = profile;
        this.backup = backup;
    }

    /** Instalater backupa (null: bez generiranih datoteka). */
    BackupInstaller backup() {
        return backup;
    }

    // ---------------------------------------------------------------- otkrivanje

    /** Je li odjeljak generirana datoteka (apsolutna putanja), a ne stavka profila. */
    static boolean generated(String id) {
        return id.startsWith("/");
    }

    static String id(ProfileDriftService.Item i) {
        return i.step() + "/" + i.item();
    }

    /**
     * Drift noda {@code node} prema gitu {@code s}: stavke profila iz zadnje uspjele provjere (prihvaćene u
     * {@code driftAccepted} nisu drift) i generirane datoteke pročitane s noda. Ne uzima brave: zovi izvan RepoLocka,
     * sa snimkom stanja. Prazno kad nema drifta.
     *
     * @throws RuntimeException node se ne može pročitati (npr. host ključ ne odgovara): greška provjere, ne drift
     */
    public Optional<Drift> detect(ClusterState s, String node) {
        NodeConfig n = s.nodes().get(node);
        if (n == null) return Optional.empty();
        StringBuilder diff = new StringBuilder();
        List<String> files = new ArrayList<>();
        Map<String, String> blocked = new LinkedHashMap<>();
        for (ProfileDriftService.Item i : profileItems(n)) {
            String id = id(i);
            if (files.contains(id)) continue;
            files.add(id);
            if (ProfileDriftService.SECURITY_STEPS.contains(i.step())) blocked.put(id, SECURITY);
            DriftDetector.section(diff, id, "- " + value(i.want()) + "\n+ " + value(i.have()) + "\n");
        }
        if (backup != null) {
            Map<String, Optional<byte[]>> read = new HashMap<>();
            Map<String, byte[]> expected;
            try (NodeExecutor ex = executors.forNode(node)) {
                // očekivane datoteke čita sam expectedNodeFiles (redak COMMIT= i crontab)
                expected = backup.expectedNodeFiles(s, node, p -> read.computeIfAbsent(p, ex::read));
            }
            for (var e : expected.entrySet()) {
                Optional<byte[]> actual = read.get(e.getKey());
                if (actual.isPresent() && Arrays.equals(actual.get(), e.getValue())) continue;
                files.add(e.getKey());
                blocked.put(e.getKey(), GENERATED);
                DriftDetector.section(diff, e.getKey(), actual.isEmpty() ? MISSING + "\n"
                        : DriftDetector.unified(e.getKey(), e.getValue(), actual.get()));
            }
        }
        if (files.isEmpty()) return Optional.empty();
        String rowBlocked = blocked.keySet().containsAll(files) ? Drift.ALL_ITEMS_BLOCKED : null;
        return Optional.of(new Drift(Drift.NODE, node, node, Instant.now(), diff.toString(), files, rowBlocked,
                blocked));
    }

    /** Stavke profila koje odstupaju; provjera koja nije uspjela ne daje stavke (zastarjele su). */
    private List<ProfileDriftService.Item> profileItems(NodeConfig n) {
        if (profile == null) return List.of();
        ProfileDriftService.Status st = profile.status(n.name());
        if (st.checkedAt() == null || ProfileDriftService.UNKNOWN.equals(st.state())) return List.of();
        return st.items().stream().filter(ProfileDriftService.Item::drift)
                .filter(i -> !i.acceptedBy(n.driftAccepted())).toList();
    }

    private static String value(String v) {
        return v == null ? "—" : v;
    }

    // ---------------------------------------------------------------- prihvaćanje

    /**
     * Odabrane stavke profila ({@code items} prazno: sve koje se mogu prihvatiti) postaju {@code driftAccepted} u
     * {@code nodes/<node>.yml} (commit izvora {@code drift}); node se ne dira. Vraća prihvaćene odjeljke.
     *
     * @throws ValidationException {@value DriftService#NOT_ACCEPTABLE} za sigurnosnu stavku ili generiranu datoteku
     *     (i kad nema ništa što se može prihvatiti), {@code DRIFT_FILE_UNKNOWN} za stavku koja ne odstupa
     */
    public Set<String> accept(String node, Set<String> items, String user) {
        NodeConfig n = RepoLock.run(() -> ClusterState.load(git).nodes().get(node));
        if (n == null) throw new IllegalArgumentException("Node ne postoji: " + node);
        Map<String, ProfileDriftService.Item> current = new LinkedHashMap<>();
        profileItems(n).forEach(i -> current.putIfAbsent(id(i), i));
        Set<String> selected = items == null ? Set.of() : items;
        for (String id : selected) {
            String reason = generated(id) ? GENERATED
                    : ProfileDriftService.SECURITY_STEPS.contains(id.substring(0, Math.max(0, id.indexOf('/'))))
                            ? SECURITY : null;
            if (reason != null) {
                throw new ValidationException(List.of(new Violation(DriftService.NOT_ACCEPTABLE, null,
                        "Odstupanje " + id + " na nodeu " + node + " se ne može prihvatiti u git: " + reason)));
            }
            if (!current.containsKey(id)) {
                throw new ValidationException(List.of(new Violation("DRIFT_FILE_UNKNOWN", null, "Stavka " + id
                        + " ne odstupa od profila noda " + node)));
            }
        }
        List<ProfileDriftService.Item> taken = (selected.isEmpty() ? current.keySet() : selected).stream()
                .map(current::get).filter(i -> !ProfileDriftService.SECURITY_STEPS.contains(i.step())).toList();
        if (taken.isEmpty()) {
            throw new ValidationException(List.of(new Violation(DriftService.NOT_ACCEPTABLE, null, "Node " + node
                    + " nema odstupanja koja se mogu prihvatiti u git (sigurnosne postavke i generirane datoteke se"
                    + " samo pregazuju)")));
        }
        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        List<NodeConfig.AcceptedItem> accepted = RepoLock.run(() -> commitAccepted(node, taken, user, at));
        profile.markAccepted(node, accepted);
        audit.record(user, AUDIT_ACCEPT, "node/" + node);
        Set<String> out = new LinkedHashSet<>();
        taken.forEach(i -> out.add(id(i)));
        return out;
    }

    /** Pod RepoLockom: {@code driftAccepted} noda (ista stavka se zamjenjuje) i commit samo {@code nodes/<n>.yml}. */
    private List<NodeConfig.AcceptedItem> commitAccepted(String node, List<ProfileDriftService.Item> taken,
            String user, String at) {
        git.fetchAndFastForward();
        String oldHead = git.head();
        String path = RepoPaths.nodeYml(node);
        ObjectNode yml = RepoYaml.read(git.read(path).orElseThrow(() -> new IllegalStateException(path
                + " nije u repou")), ObjectNode.class);
        ArrayNode old = yml.path("driftAccepted").isArray() ? (ArrayNode) yml.get("driftAccepted")
                : yml.arrayNode();
        ArrayNode list = yml.arrayNode();
        for (var e : old) {
            boolean replaced = taken.stream().anyMatch(i -> i.step().equals(e.path("step").asText(null))
                    && i.item().equals(e.path("item").asText(null)));
            if (!replaced) list.add(e);
        }
        for (ProfileDriftService.Item i : taken) {
            ObjectNode a = list.addObject();
            a.put("step", i.step());
            a.put("item", i.item());
            a.put("have", i.have());
            a.put("acceptedBy", user);
            a.put("at", at);
        }
        yml.set("driftAccepted", list);
        String names = String.join(", ", taken.stream().map(NodeDrift::id).toList());
        CommitPush.run(CommitSource.DRIFT, git, oldHead, Map.of(path, RepoYaml.write(yml)), Set.of(),
                node + ": prihvaćeno odstupanje " + names, user);
        return ClusterState.load(git).nodes().get(node).driftAccepted();
    }

    // ---------------------------------------------------------------- pregazivanje

    /** Ishod pregazivanja: posao (ili null kad nije pokrenut) i napomena (ili null). */
    public record Overwrite(String jobId, String note) {}

    /**
     * Pregazivanje drifta noda iz reda {@code row} kao posao pod {@link NodeOps} noda (zauzimanje bez čekanja, izvan
     * RepoLocka; zauzet node daje 409 {@code NODE_BUSY}). {@code after} radi na kraju posla, dok posao još drži node
     * (ponovna provjera drifta noda).
     */
    public Overwrite overwrite(String node, Drift row, String user, Runnable after) {
        if (RepoLock.heldByCurrentThread()) {
            throw new IllegalStateException("Pregazivanje drifta noda " + node + " pod RepoLockom");
        }
        NodeConfig n = RepoLock.run(() -> ClusterState.load(git).nodes().get(node));
        if (n == null) throw new IllegalArgumentException("Node ne postoji: " + node);
        List<String> files = row == null ? List.of() : row.files();
        boolean profileItems = files.stream().anyMatch(f -> !generated(f));
        boolean generatedFiles = row == null || files.stream().anyMatch(NodeDrift::generated);
        if (n.provisionedBySpaas() && profileItems) {
            String id = profile.startApply(node, user, job -> {
                reinstall(job, node);
                after.run();
            });
            audit.record(user, AUDIT_OVERWRITE, "node/" + node);
            return new Overwrite(id, null);
        }
        String note = profileItems ? ADOPTED_PROFILE : null;
        if (!generatedFiles) return new Overwrite(null, note);
        nodeOps.claim(node, "pregazivanje drifta noda");
        try {
            String id = jobs.start("Ponovna instalacija generiranih datoteka na " + node, user, job -> {
                try {
                    nodeOps.asOwner(node, () -> {
                        reinstall(job, node);
                        after.run();
                    });
                } finally {
                    nodeOps.release(node);
                }
            });
            audit.record(user, AUDIT_OVERWRITE, "node/" + node);
            return new Overwrite(id, note);
        } catch (RuntimeException e) {
            nodeOps.release(node);
            throw e;
        }
    }

    private void reinstall(Job job, String node) {
        if (backup != null) backup.installNode(node, job.step("Skripte i raspored backupa na " + node));
    }
}
