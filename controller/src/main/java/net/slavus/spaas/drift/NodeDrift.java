package net.slavus.spaas.drift;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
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
import net.slavus.spaas.change.ApplyState;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.ServiceBusy;
import net.slavus.spaas.node.ExecResult;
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
    /** Null: svi servisi su primijenjeni (bez oznaka „samo commitano“ i neuspjele primjene). */
    private final ApplyState applyState;
    /** Null: nijedan servis nije zauzet. */
    private final ServiceBusy busy;

    public NodeDrift(GitStore git, NodeExecutors executors, Audit audit, NodeOps nodeOps, JobService jobs,
            ProfileDriftService profile, BackupInstaller backup, ApplyState applyState, ServiceBusy busy) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.nodeOps = nodeOps;
        this.jobs = jobs;
        this.profile = profile;
        this.backup = backup;
        this.applyState = applyState;
        this.busy = busy;
    }

    /** Skripta servisa kojeg na nodeu više nema (obrisan, premješten ili preuzet). */
    static final String LEFTOVER = "skripta servisa koji nije usklađeni servis ovog noda; pregazivanje je uklanja";

    /**
     * Servisi kojima na nodeu radi stanje prije gita (samo commitani, neuspjela primjena): njihova skripta i redak
     * crontaba se ne uspoređuju i pregazivanje ih ne dira.
     */
    private Set<String> notApplied() {
        if (applyState == null) return Set.of();
        Set<String> out = new java.util.HashSet<>(applyState.commitOnlyServices());
        out.addAll(applyState.pendingServices());
        return out;
    }

    /** Imena datoteka u {@link BackupInstaller#SCRIPT_DIR}; prazno kad direktorija nema. */
    private static List<String> scriptNames(NodeExecutor ex) {
        ExecResult r = ex.exec("ls -1A -- " + quote(BackupInstaller.SCRIPT_DIR), Duration.ofSeconds(30));
        if (!r.ok()) return List.of();
        return r.stdout().lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
    }

    static String leftoverId(String svc) {
        return BackupInstaller.scriptPath(svc);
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
        return detect(s, node, null);
    }

    /**
     * Kao {@link #detect(ClusterState, String)}; kad zadnja provjera profila nije uspjela (npr. node nakratko
     * nedostupan), stavke profila se preuzimaju iz {@code previous} (dosadašnji red), da ne nestanu do sljedeće
     * provjere (6 h).
     */
    public Optional<Drift> detect(ClusterState s, String node, Drift previous) {
        NodeConfig n = s.nodes().get(node);
        if (n == null) return Optional.empty();
        StringBuilder diff = new StringBuilder();
        List<String> files = new ArrayList<>();
        Map<String, String> blocked = new LinkedHashMap<>();
        if (profileUnknown(n) && previous != null) {
            for (String id : previous.files()) {
                if (generated(id) || files.contains(id)) continue;
                files.add(id);
                String reason = previous.blocked().get(id);
                if (reason != null) blocked.put(id, reason);
                DriftDetector.section(diff, id, sectionBody(previous.diff(), id));
            }
        }
        for (ProfileDriftService.Item i : profileItems(n)) {
            String id = id(i);
            if (files.contains(id)) continue;
            files.add(id);
            if (ProfileDriftService.isSecurity(i.step(), i.item())) blocked.put(id, SECURITY);
            DriftDetector.section(diff, id, "- " + value(i.want()) + "\n+ " + value(i.have()) + "\n");
        }
        if (backup != null) {
            Map<String, Optional<byte[]>> read = new HashMap<>();
            Map<String, byte[]> expected;
            Set<String> leftover;
            try (NodeExecutor ex = executors.forNode(node)) {
                // očekivane datoteke čita sam expectedNodeFiles (redak COMMIT= i crontab)
                expected = backup.expectedNodeFiles(s, node, p -> read.computeIfAbsent(p, ex::read), notApplied());
                leftover = new java.util.TreeSet<>(BackupInstaller.leftoverScripts(s, node, scriptNames(ex)));
            }
            // servis usred posla (brisanje, premještanje): skripta se uklanja tim poslom
            if (busy != null) leftover.removeIf(svc -> busy.reason(svc).isPresent());
            for (var e : expected.entrySet()) {
                Optional<byte[]> actual = read.get(e.getKey());
                if (actual.isPresent() && Arrays.equals(actual.get(), e.getValue())) continue;
                files.add(e.getKey());
                blocked.put(e.getKey(), GENERATED);
                DriftDetector.section(diff, e.getKey(), actual.isEmpty() ? MISSING + "\n"
                        : DriftDetector.unified(e.getKey(), e.getValue(), actual.get()));
            }
            for (String svc : leftover) {
                String id = leftoverId(svc);
                if (files.contains(id)) continue;
                files.add(id);
                blocked.put(id, GENERATED);
                DriftDetector.section(diff, id, LEFTOVER + "\n");
            }
        }
        if (files.isEmpty()) return Optional.empty();
        String rowBlocked = blocked.keySet().containsAll(files) ? Drift.ALL_ITEMS_BLOCKED : null;
        return Optional.of(new Drift(Drift.NODE, node, node, Instant.now(), diff.toString(), files, rowBlocked,
                blocked));
    }

    /** Stavke profila koje odstupaju; provjera koja nije uspjela ne daje stavke (zastarjele su). */
    /** Zadnja provjera profila nije uspjela (stavke iz nje su zastarjele). */
    private boolean profileUnknown(NodeConfig n) {
        if (profile == null) return false;
        ProfileDriftService.Status st = profile.status(n.name());
        return st.checkedAt() != null && ProfileDriftService.UNKNOWN.equals(st.state());
    }

    /** Tijelo odjeljka {@code === name ===} iz diffa (bez naslova). */
    static String sectionBody(String diff, String name) {
        StringBuilder out = new StringBuilder();
        boolean in = false;
        for (String line : diff.split("\n", -1)) {
            if (line.startsWith("=== ") && line.endsWith(" ===")) {
                in = line.equals("=== " + name + " ===");
                continue;
            }
            if (in) out.append(line).append('\n');
        }
        return out.toString().replaceAll("\n+$", "\n");
    }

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
    /** Ishod prihvaćanja: prihvaćeni odjeljci i commit. */
    public record Accepted(Set<String> items, String commit) {}

    /**
     * Kao {@link #accept(String, Set, String)}; prazan odabir prihvaća samo stavke iz {@code shown} (odjeljci reda koji
     * je korisnik vidio; null: sve koje sad odstupaju), da prihvaćanje ne uzme stavku koja se pojavila nakon prikaza.
     */
    public Accepted accept(String node, Set<String> items, List<String> shown, String user) {
        NodeConfig n = RepoLock.run(() -> ClusterState.load(git).nodes().get(node));
        if (n == null) throw new IllegalArgumentException("Node ne postoji: " + node);
        Map<String, ProfileDriftService.Item> current = new LinkedHashMap<>();
        profileItems(n).forEach(i -> current.putIfAbsent(id(i), i));
        Set<String> selected = items == null ? Set.of() : items;
        for (String id : selected) {
            int slash = id.indexOf('/');
            String reason = generated(id) ? GENERATED
                    : slash > 0 && ProfileDriftService.isSecurity(id.substring(0, slash), id.substring(slash + 1))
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
        Set<String> pool = selected.isEmpty() ? new LinkedHashSet<>(current.keySet()) : selected;
        if (selected.isEmpty() && shown != null) pool.retainAll(shown);
        List<ProfileDriftService.Item> taken = pool.stream().map(current::get)
                .filter(i -> !ProfileDriftService.isSecurity(i.step(), i.item())).toList();
        if (taken.isEmpty()) {
            throw new ValidationException(List.of(new Violation(DriftService.NOT_ACCEPTABLE, null, "Node " + node
                    + " nema odstupanja koja se mogu prihvatiti u git (sigurnosne postavke i generirane datoteke se"
                    + " samo pregazuju)")));
        }
        String at = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        Committed c = RepoLock.run(() -> commitAccepted(node, taken, user, at));
        profile.markAccepted(node, c.accepted());
        audit.record(user, AUDIT_ACCEPT, "node/" + node);
        Set<String> out = new LinkedHashSet<>();
        taken.forEach(i -> out.add(id(i)));
        return new Accepted(out, c.commit());
    }

    /** Kao {@link #accept(String, Set, List, String)} bez ograničenja na prikazani red; vraća prihvaćene odjeljke. */
    public Set<String> accept(String node, Set<String> items, String user) {
        return accept(node, items, null, user).items();
    }

    private record Committed(String commit, List<NodeConfig.AcceptedItem> accepted) {}

    /** Pod RepoLockom: {@code driftAccepted} noda (ista stavka se zamjenjuje) i commit samo {@code nodes/<n>.yml}. */
    private Committed commitAccepted(String node, List<ProfileDriftService.Item> taken,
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
        String commit = CommitPush.run(CommitSource.DRIFT, git, oldHead, Map.of(path, RepoYaml.write(yml)), Set.of(),
                node + ": prihvaćeno odstupanje " + names, user);
        return new Committed(commit, ClusterState.load(git).nodes().get(node).driftAccepted());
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
                reinstall(job, node, files);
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
                        reinstall(job, node, files);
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

    /**
     * Skripte i crontab iz gita (servisi kojima na nodeu radi stanje prije gita ostaju kakvi jesu), pa uklanjanje
     * zaostalih skripti iz reda ({@code files}) za servise koji nisu usklađeni servisi noda i nisu zauzeti.
     */
    private void reinstall(Job job, String node, List<String> files) {
        if (backup == null) return;
        backup.installNode(node, job.step("Skripte i raspored backupa na " + node), notApplied());
        String prefix = BackupInstaller.SCRIPT_DIR + "/";
        List<String> names = files.stream().filter(f -> f.startsWith(prefix) && f.indexOf('/', prefix.length()) < 0)
                .map(f -> f.substring(prefix.length())).toList();
        if (names.isEmpty()) return;
        ClusterState s = RepoLock.run(() -> ClusterState.load(git));
        for (String svc : BackupInstaller.leftoverScripts(s, node, names)) {
            if (busy != null && busy.reason(svc).isPresent()) continue;
            var step = job.step("Uklanjanje zaostale skripte backupa " + svc);
            try {
                backup.uninstallService(node, svc);
                step.ok(BackupInstaller.scriptPath(svc) + " uklonjena");
            } catch (RuntimeException e) {
                step.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
    }
}
