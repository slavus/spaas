package net.slavus.spaas.adopt;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import tools.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyfileRenderer;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.CommitPush;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.RepoLock;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.jobs.Job;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Preuzimanje postojećeg Caddyja na edge nodeu: stari Caddyfile postaje ručni dio spaas Caddyfilea, stari Caddy
 * se zaustavlja, a spaas Caddy pokreće. U git se ništa ne zapisuje dok sve stare domene ne odgovore; svaki neuspjeh
 * od zaustavljanja starog Caddyja nadalje vraća prethodno stanje (stari Caddy radi, git nepromijenjen).
 */
@ApplicationScoped
public class CaddyTakeover {

    static final String BACKUP_ROOT = "/etc/spaas/adopt-backup";
    /** {@code <kontejner> <politika>} starog Caddyja, za prekid preuzimanja nakon pada kontrolera. */
    static final String RESTART_POLICY_FILE = BACKUP_ROOT + "/restart-policy";
    static final java.util.regex.Pattern POLICY = java.util.regex.Pattern.compile("^[a-z-]+(:[0-9]+)?$");
    static final String GLOBAL_COMMENT = "# iz starog globalnog bloka:";
    /** Direktorij spaas Caddyja kad je zadani {@code <base>/caddy} zauzet tuđim Caddyjem. */
    static final String FALLBACK_DIR = "spaas-caddy";
    /** Opcije koje spaas sam generira u globalnom bloku; stare vrijednosti se ne prenose ni kao komentar. */
    private static final Set<String> GENERATED_OPTIONS = Set.of("admin", "metrics");
    private static final Set<String> SKIPPED_NETWORKS = Set.of(ClusterConfig.LEGACY_GATEWAY_NETWORK,
            ClusterConfig.DEFAULT_GATEWAY_NETWORK, "bridge", "host", "none");
    private static final Set<String> SECRET_DIRECTIVES = Set.of("token", "password", "secret", "key");
    /** Portovi koje spaas Caddy uvijek objavljuje. */
    private static final Set<String> DEFAULT_PORTS = Set.of("80:80", "443:443", "443:443/udp");
    private static final tools.jackson.databind.ObjectMapper JSON =
            net.slavus.spaas.Mappers.json();
    /** Mountovi koje spaas Caddy ima u vlastitom rasporedu (conf, _data). */
    private static final Set<String> OWN_MOUNTS = Set.of("/etc/caddy", "/etc/caddy/Caddyfile", "/data", "/config");
    private static final java.util.regex.Pattern ENV_PLACEHOLDER = java.util.regex.Pattern.compile(
            "\\{env\\.([A-Za-z_][A-Za-z0-9_]*)}|\\{\\$([A-Za-z_][A-Za-z0-9_]*)(?::[^}]*)?}");
    private static final List<String> SECRET_SUFFIXES = List.of("_token", "_password", "_secret", "_key");
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration UP_TIMEOUT = Duration.ofMinutes(5);
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    /**
     * Plan preuzimanja. {@code networks} su mreže starog Caddyja (bez {@code edge}, {@code bridge}, {@code host},
     * {@code none}) na koje se spaja i spaas Caddy. {@code oldCompose} je null za samostalni kontejner, a
     * {@code oldService} je tada null. {@code importFiles} su datoteke iz {@code import} linija unutar starog
     * konfiguracijskog direktorija, po relativnom imenu. {@code domains} su sve domene stranica, a {@code checks}
     * ono što se provjerava (bez {@code http://} i {@code :80}). {@code dir} je direktorij spaas Caddyja ispod
     * {@code basePath} (ujedno ime compose projekta), a {@code oldData} izvor starog {@code /data} u obliku
     * {@code volume:<ime>} ili {@code bind:<putanja>} (null ako ga nema). Import linije s apsolutnom putanjom
     * unutar starog direktorija su u {@code oldSites} prepisane na relativnu. {@code extraPorts} su ostali objavljeni
     * portovi starog Caddyja (kratka sintaksa, uz 80/443 koje spaas Caddy ionako objavljuje), {@code extraMounts}
     * njegovi ostali mountovi kao {@code <izvor>:<odredište>:ro}, a {@code envNames} varijable iz {@code {env.X}} i
     * {@code {$X}} u starom Caddyfileu i uvezenim datotekama (vrijednosti se kopiraju iz starog kontejnera u .env
     * spaas Caddyja, nikad u git).
     */
    public record TakeoverPlan(
            ProxyInfo old,
            byte[] oldCaddyfile,
            String oldGlobalBlock,
            String oldSites,
            List<String> domains,
            List<String> networks,
            ComposeProjectInfo oldCompose,
            String oldService,
            Map<String, byte[]> importFiles,
            List<String> warnings,
            String dir,
            String oldData,
            List<DomainCheck> checks,
            List<String> extraPorts,
            List<String> extraMounts,
            List<String> envNames) {}

    /** Provjera jedne domene: {@code https://<domain>:<port>/} preko 127.0.0.1 na edge nodeu. */
    public record DomainCheck(String domain, int port) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final JobService jobs;
    private final int domainAttempts;
    private final Duration domainRetryDelay;
    /** Preuzimanje ili prekid upravo radi. */
    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();

    /** Osnovica drifta Caddyja nakon preuzimanja (null: ne bilježi se, npr. u testovima). */
    private volatile net.slavus.spaas.change.ApplyState applyState;

    private volatile net.slavus.spaas.node.NodeOps nodeOps = new net.slavus.spaas.node.NodeOps();

    @Inject
    public CaddyTakeover(GitStore git, NodeExecutors executors, JobService jobs,
            net.slavus.spaas.change.ApplyState applyState, net.slavus.spaas.node.NodeOps nodeOps) {
        // novi Caddy možda tek dohvaća certifikate; svaka domena dobiva do minute
        this(git, executors, jobs, 12, Duration.ofSeconds(5));
        this.applyState = applyState;
        this.nodeOps = nodeOps;
    }

    /** Preuzimanje zapisuje sažetak Caddyfilea i conf datoteka koje je stavilo na edge (osnovica drifta Caddyja). */
    public CaddyTakeover recordingBaseline(net.slavus.spaas.change.ApplyState applyState) {
        this.applyState = applyState;
        return this;
    }

    public CaddyTakeover(GitStore git, NodeExecutors executors, JobService jobs, int domainAttempts,
            Duration domainRetryDelay) {
        this.git = git;
        this.executors = executors;
        this.jobs = jobs;
        this.domainAttempts = domainAttempts;
        this.domainRetryDelay = domainRetryDelay;
    }

    /** Preuzimanje i njegov prekid drže gateway u {@code ops} (isključuje se s načinom external i nadogradnjom). */
    public CaddyTakeover holding(net.slavus.spaas.node.NodeOps ops) {
        this.nodeOps = ops;
        return this;
    }

    // ---- plan ----

    /** Otkrivanje na nodeu pa plan; node mora biti edge node klastera. */
    public TakeoverPlan plan(String node) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        requireEdge(state, node);
        DiscoveryReport report;
        try (NodeExecutor ex = executors.forNode(node)) {
            report = NodeDiscovery.discover(ex);
        }
        return plan(report);
    }

    /** Plan i pokretanje posla; greške plana bacaju se odmah ({@link ValidationException}). */
    public String start(String node, String user) {
        requireEdge(RepoLock.run(() -> ClusterState.load(git)), node);
        claim(node, "preuzimanje Caddyja");
        try {
            TakeoverPlan p = plan(node);
            return jobs.start("Preuzimanje Caddyja", user, job -> {
                try {
                    nodeOps.asOwner(node, () -> run(p, user, job));
                } finally {
                    release(node);
                }
            });
        } catch (RuntimeException e) {
            release(node);
            throw e;
        }
    }

    /**
     * Prekid preuzimanja koje je prekinuo pad kontrolera (stari Caddy zaustavljen, Caddy nije preuzet): spaas Caddy
     * {@code down} (bez {@code -v}), stari Caddy {@code docker start} i njegova restart politika natrag.
     *
     * @throws ValidationException CADDY_ALREADY_TAKEN_OVER, NO_TAKEOVER_TO_ABORT, CADDY_TAKEOVER_RUNNING
     */
    public String abort(String node, String user) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        requireEdge(state, node);
        if (state.cluster().caddy() != null && state.cluster().caddy().takenOver()) {
            throw violation("CADDY_ALREADY_TAKEN_OVER", "Caddy na gatewayu je već preuzet; nema što prekinuti");
        }
        String base = edgeNode(state).basePath();
        String[] saved;
        try (NodeExecutor ex = executors.forNode(node)) {
            saved = ex.read(RESTART_POLICY_FILE).map(b -> new String(b, StandardCharsets.UTF_8).strip().split("\\s+"))
                    .orElse(new String[0]);
        }
        if (saved.length != 2 || saved[0].isBlank()) {
            throw violation("NO_TAKEOVER_TO_ABORT", "Nema prekinutog preuzimanja Caddyja (" + RESTART_POLICY_FILE
                    + " ne postoji)");
        }
        claim(node, "prekid preuzimanja Caddyja");
        try {
            return jobs.start("Prekid preuzimanja Caddyja", user, job -> {
                try (NodeExecutor ex = executors.forNode(node)) {
                    runAbort(ex, job, base, saved[0], saved[1]);
                } finally {
                    release(node);
                }
            });
        } catch (RuntimeException e) {
            release(node);
            throw e;
        }
    }

    private void runAbort(NodeExecutor ex, Job job, String base, String container, String policy) {
        JobStep s = job.step("Povratak na stari Caddy");
        List<String> errors = new ArrayList<>();
        for (String dir : List.of(ClusterConfig.CaddyState.DEFAULT_DIR, FALLBACK_DIR)) {
            String compose = base + "/" + dir + "/compose.yml";
            boolean spaas = net.slavus.spaas.caddy.CaddyApplier.isSpaasCaddy(ex.read(compose).orElse(null));
            if (spaas) {
                abortCmd(ex, job, "docker compose -f " + quote(compose) + " down", errors);
            }
        }
        boolean started = abortCmd(ex, job, "docker start " + quote(container), errors);
        if (POLICY.matcher(policy).matches() && !policy.equals("no")) {
            abortCmd(ex, job, "docker update " + quote("--restart=" + policy) + " " + quote(container), errors);
        }
        if (started) {
            abortCmd(ex, job, "rm -f " + quote(RESTART_POLICY_FILE), errors);
            job.rolledBack();
        }
        if (errors.isEmpty()) {
            s.ok("stari Caddy " + container + " ponovno radi");
        } else {
            s.fail(String.join("; ", errors));
        }
    }

    private static boolean abortCmd(NodeExecutor ex, Job job, String cmd, List<String> errors) {
        job.log("$ " + cmd);
        ExecResult r = ex.exec(cmd, TIMEOUT);
        String out = (r.stdout() + r.stderr()).strip();
        if (!out.isEmpty()) job.log(out);
        if (!r.ok()) errors.add(cmd + ": " + output(r));
        return r.ok();
    }

    private void claim(String node, String what) {
        if (!running.compareAndSet(false, true)) {
            throw violation("CADDY_TAKEOVER_RUNNING", "Preuzimanje Caddyja ili njegov prekid već radi");
        }
        try {
            nodeOps.claimWaiting(node, what);
        } catch (RuntimeException e) {
            running.set(false);
            throw e;
        }
    }

    private void release(String node) {
        nodeOps.release(node);
        running.set(false);
    }

    /** Čita stari Caddyfile s edge noda (preko {@code configHostPath}) i dijeli ga na globalni blok i stranice. */
    public TakeoverPlan plan(DiscoveryReport r) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        ClusterConfig c = state.cluster();
        if (c.caddy() != null && c.caddy().takenOver()) {
            throw violation("CADDY_ALREADY_TAKEN_OVER", "Caddy na gatewayu je već preuzet");
        }
        NodeConfig edge = edgeNode(state);
        String external = c.externalCaddy() ? c.caddyTarget().container() : null;
        List<ProxyInfo> candidates = external != null ? userCaddy(r, external) : r.proxies().stream()
                .filter(p -> isCaddy(p.image()))
                .filter(p -> !isSpaasCaddy(p, r, c, edge.basePath()))
                .toList();
        if (candidates.isEmpty()) {
            throw violation("CADDY_NOT_FOUND", "Na nodeu nije pronađen postojeći Caddy");
        }
        if (candidates.size() > 1) {
            throw violation("CADDY_AMBIGUOUS", "Na nodeu je više Caddy kontejnera: "
                    + String.join(", ", candidates.stream().map(ProxyInfo::container).toList()));
        }
        ProxyInfo old = candidates.get(0);
        if (old.configHostPath() == null) {
            throw violation("CADDY_CONFIG_UNKNOWN", "Za Caddy " + old.container()
                    + " nije poznat Caddyfile: konfiguracija nije bind mount na /etc/caddy ili /etc/caddy/Caddyfile");
        }

        ComposeProjectInfo compose = null;
        String service = null;
        if (old.project() != null) {
            compose = r.projects().stream().filter(p -> p.name().equals(old.project())).findFirst().orElse(null);
            service = compose == null ? null : compose.containers().stream()
                    .filter(ci -> ci.name().equals(old.container())).map(ContainerInfo::service)
                    .findFirst().orElse(null);
            if (service == null || service.isBlank()) {
                throw violation("CADDY_SERVICE_UNKNOWN", "Nije poznat compose servis kontejnera " + old.container());
            }
        }

        String defaultRoot = edge.basePath() + "/" + ClusterConfig.CaddyState.DEFAULT_DIR;
        String oldWorkingDir = compose == null || compose.workingDir() == null ? null : trimSlash(compose.workingDir());
        boolean occupied = defaultRoot.equals(oldWorkingDir)
                || (trimSlash(old.configHostPath()) + "/").startsWith(defaultRoot + "/");
        String dir = occupied ? FALLBACK_DIR : ClusterConfig.CaddyState.DEFAULT_DIR;
        String spaasConf = edge.basePath() + "/" + dir + "/";

        List<String> warnings = new ArrayList<>();
        if (occupied) {
            warnings.add(defaultRoot + " koristi postojeći Caddy; spaas Caddy ide u " + edge.basePath() + "/" + dir);
        }
        String oldData = dataMount(r, old.container());
        byte[] bytes;
        String oldDir;
        Map<String, byte[]> importFiles = new LinkedHashMap<>();
        Caddyfile parsed;
        try (NodeExecutor ex = executors.forNode(c.edgeNode())) {
            String path = trimSlash(old.configHostPath());
            boolean isDir = ex.exec("test -d " + quote(path), TIMEOUT).ok();
            String file = isDir ? path + "/Caddyfile" : path;
            oldDir = isDir ? path : parent(path);
            bytes = ex.read(file).orElseThrow(() ->
                    violation("CADDY_CONFIG_UNREADABLE", "Stari Caddyfile " + file + " nije čitljiv na nodeu"));
            String text = new String(bytes, StandardCharsets.UTF_8);
            parsed = Caddyfile.parse(dropSpaasImports(text, "", oldDir));
            for (String arg : parsed.fileImports()) {
                String rel = importRelative(arg, oldDir);
                if (rel == null) {
                    warnings.add("Uvoz " + arg + " je izvan starog direktorija konfiguracije i nije kopiran;"
                            + " datoteka mora postojati i u novom Caddyju");
                } else if (rel.contains("*")) {
                    warnings.add("Uvoz s uzorkom " + arg + " nije kopiran; kopiraj datoteke u "
                            + spaasConf + "conf/ ručno");
                } else {
                    Optional<byte[]> content = ex.read(oldDir + "/" + rel);
                    if (content.isPresent()) {
                        int slash = rel.lastIndexOf('/');
                        importFiles.put(rel, dropSpaasImports(
                                new String(content.get(), StandardCharsets.UTF_8),
                                slash < 0 ? "" : rel.substring(0, slash + 1), oldDir)
                                .getBytes(StandardCharsets.UTF_8));
                    } else {
                        warnings.add("Uvezena datoteka " + oldDir + "/" + rel + " ne postoji na nodeu");
                    }
                }
            }
            // stari Caddyfile i uvezene datoteke idu u git: doslovne tajne se odbijaju prije bilo čega
            List<Violation> secrets = new ArrayList<>(literalSecrets(file, new String(bytes, StandardCharsets.UTF_8)));
            importFiles.forEach((rel, content) -> secrets.addAll(
                    literalSecrets(oldDir + "/" + rel, new String(content, StandardCharsets.UTF_8))));
            if (!secrets.isEmpty()) {
                throw new ValidationException(secrets);
            }
        }
        if (old.project() == null) {
            warnings.add("Stari Caddy " + old.container() + " je samostalni kontejner (bez composea)");
        } else if (old.project().equals(dir)) {
            warnings.add("Stari Caddy je compose projekt '" + dir + "', kao i spaas Caddy; kod povratka"
                    + " se ponovno podiže iz izvornih compose datoteka");
        }
        if (oldData == null) {
            warnings.add("Stari Caddy nema /data mount; certifikati se izdaju ponovno");
        }
        if (!parsed.globalOptions().isEmpty()) {
            warnings.add("Opcije starog globalnog bloka bit će samo komentar u Caddyfileu: "
                    + String.join(", ", parsed.globalOptions()));
        }
        List<String> networks = old.networks() == null ? List.of() : old.networks().stream()
                .filter(n -> !SKIPPED_NETWORKS.contains(n) && !n.equals(c.gatewayNetworkName())).distinct().toList();
        ContainerInfo oldInfo = container(r, old.container());
        List<String> extraPorts = extraPorts(oldInfo == null ? List.of() : oldInfo.ports());
        List<String> extraMounts = extraMounts(oldInfo == null ? List.of() : oldInfo.mounts());
        Set<String> names = new LinkedHashSet<>(envNames(new String(bytes, StandardCharsets.UTF_8)));
        importFiles.values().forEach(b -> names.addAll(envNames(new String(b, StandardCharsets.UTF_8))));
        List<String> envNames = List.copyOf(names);
        if (!extraPorts.isEmpty()) {
            warnings.add("Spaas Caddy objavljuje i ostale portove starog Caddyja: " + String.join(", ", extraPorts));
        }
        if (!extraMounts.isEmpty()) {
            warnings.add("Spaas Caddy dobiva ostale mountove starog Caddyja (samo za čitanje): "
                    + String.join(", ", extraMounts));
        }
        if (!envNames.isEmpty()) {
            warnings.add("Varijable " + String.join(", ", envNames) + " kopiraju se iz starog kontejnera u "
                    + spaasConf + ".env (ne u git)");
        }
        return new TakeoverPlan(old, bytes, parsed.globalBlock(), rewriteImports(parsed.sites(), oldDir),
                parsed.domains(), networks, compose, service, Map.copyOf(importFiles), List.copyOf(warnings), dir,
                oldData, parsed.checks(), extraPorts, extraMounts, envNames);
    }

    /**
     * Korisnikov Caddy iz {@code cluster.yml}: određuje ga ime kontejnera, jer vlastiti image ne mora imati „caddy“ u
     * imenu, a direktorij može biti i onaj koji bi inače koristio spaas Caddy.
     */
    private static List<ProxyInfo> userCaddy(DiscoveryReport r, String name) {
        ContainerInfo ci = container(r, name);
        if (ci == null) return List.of();
        String project = r.projects().stream().filter(p -> p.containers().contains(ci))
                .map(ComposeProjectInfo::name).findFirst().orElse(null);
        String conf = null;
        for (String m : ci.mounts() == null ? List.<String>of() : ci.mounts()) {
            if (m.startsWith("bind:") && m.endsWith(":/etc/caddy")) {
                conf = m.substring("bind:".length(), m.length() - ":/etc/caddy".length());
            }
        }
        return List.of(new ProxyInfo(name, project, ci.image(), conf, ci.networks()));
    }

    /** Spaasove datoteke u direktoriju {@code spaas/}, izravno ili uzorkom ({@code spaas/*.caddy}). */
    private static final java.util.regex.Pattern SPAAS_IMPORT =
            java.util.regex.Pattern.compile("spaas/(?:sites\\.caddy|global\\.caddy|[^/]*\\*[^/]*)");

    /**
     * Bez {@code import} redaka spaasovih datoteka: nakon preuzimanja te rute generira spaas u istom Caddyfileu.
     * {@code dir} je direktorij datoteke ispod {@code /etc/caddy} (prazno ili sa {@code /} na kraju), jer se relativni
     * uvoz računa od njega.
     */
    static String dropSpaasImports(String text, String dir, String oldDir) {
        StringBuilder sb = new StringBuilder();
        for (String line : Caddyfile.splitLines(text)) {
            List<String> t = Caddyfile.tokens(line);
            if (t.size() == 2 && t.get(0).equals("import")) {
                String arg = Caddyfile.unquote(t.get(1));
                String rel = importRelative(arg.startsWith("/") ? arg : dir + arg, oldDir);
                if (rel != null && SPAAS_IMPORT.matcher(rel).matches()) continue;
            }
            sb.append(line);
        }
        return sb.toString();
    }

    /** Kontejner po imenu iz izvještaja otkrivanja, ili null. */
    private static ContainerInfo container(DiscoveryReport r, String name) {
        List<ContainerInfo> all = new ArrayList<>(r.standalone());
        r.projects().forEach(pr -> all.addAll(pr.containers()));
        return all.stream().filter(ci -> ci.name().equals(name)).findFirst().orElse(null);
    }

    /**
     * Objavljeni portovi ({@code 0.0.0.0:8443->8443/tcp}) u kratkoj sintaksi, bez 80/443 koje spaas Caddy već
     * objavljuje; {@code 0.0.0.0} i {@code ::} se ne pišu, ostale adrese (npr. {@code 127.0.0.1}) ostaju.
     */
    static List<String> extraPorts(List<String> ports) {
        Set<String> out = new LinkedHashSet<>();
        for (String p : ports == null ? List.<String>of() : ports) {
            int arrow = p.indexOf("->");
            if (arrow < 0) continue;
            String host = p.substring(0, arrow);
            String target = p.substring(arrow + 2);
            int colon = host.lastIndexOf(':');
            if (colon < 0) continue;
            String ip = host.substring(0, colon);
            String published = host.substring(colon + 1);
            String proto = target.endsWith("/udp") ? "/udp" : "";
            String targetPort = target.replaceAll("/.*$", "");
            String shortPort = published + ":" + targetPort + proto;
            if (DEFAULT_PORTS.contains(shortPort) && (ip.equals("0.0.0.0") || ip.equals("[::]") || ip.equals("::"))) {
                continue;
            }
            boolean any = ip.equals("0.0.0.0") || ip.equals("[::]") || ip.equals("::") || ip.isEmpty();
            out.add(any ? shortPort : ip + ":" + shortPort);
        }
        return List.copyOf(out);
    }

    /** Ostali mountovi ({@code bind:<izvor>:<odr>}, {@code volume:<ime>:<odr>}) kao {@code <izvor>:<odr>:ro}. */
    static List<String> extraMounts(List<String> mounts) {
        List<String> out = new ArrayList<>();
        for (String m : mounts == null ? List.<String>of() : mounts) {
            int first = m.indexOf(':');
            int last = m.lastIndexOf(':');
            if (first <= 0 || last <= first) continue;
            String type = m.substring(0, first);
            String dst = m.substring(last + 1);
            if (!type.equals("bind") && !type.equals("volume")) continue;
            if (OWN_MOUNTS.contains(trimSlash(dst))) continue;
            out.add(m.substring(first + 1, last) + ":" + dst + ":ro");
        }
        return out;
    }

    /** Imena iz {@code {env.X}} i {@code {$X}} / {@code {$X:zadano}}, redom pojavljivanja. */
    static List<String> envNames(String text) {
        Set<String> out = new LinkedHashSet<>();
        java.util.regex.Matcher m = ENV_PLACEHOLDER.matcher(text);
        while (m.find()) {
            out.add(m.group(1) != null ? m.group(1) : m.group(2));
        }
        return List.copyOf(out);
    }

    // ---- izvođenje ----

    /** Koraci preuzimanja kao koraci posla; neuspjeh od zaustavljanja starog Caddyja nadalje radi povratak. */
    public void run(TakeoverPlan p, String user, Job job) {
        ClusterState state = RepoLock.run(() -> ClusterState.load(git));
        NodeConfig edge = edgeNode(state);
        try (NodeExecutor ex = executors.forNode(state.cluster().edgeNode())) {
            new Run(p, user, job, ex, edge.basePath(), state).execute();
        }
    }

    /** Stanje jednog izvođenja (prijašnji sadržaj zapisanih datoteka, HEAD prije preuzimanja). */
    private final class Run {
        private final TakeoverPlan p;
        private final String user;
        private final Job job;
        private final NodeExecutor ex;
        private final String base;
        private final ClusterState state;
        private final String root;
        private final String composePath;
        private final String composeCmd;
        /** Datoteke koje je preuzimanje zapisalo na node i njihov prijašnji sadržaj (prazno: nije postojala). */
        private final Map<String, Optional<byte[]>> previous = new LinkedHashMap<>();
        private final String manual;
        /** Vrijednosti varijabli Caddyja: u ispisu naredbi (npr. greška Caddyja) se skrivaju. */
        private final Set<String> secrets = new java.util.HashSet<>();
        /** Domene iz spaasa koje moraju raditi i na novom Caddyju. */
        private List<DomainCheck> spaasChecks = List.of();
        private String oldHead;
        private byte[] caddyfile;
        /** Restart politika starog Caddyja prije zaustavljanja (null: još nije zaustavljen). */
        private String restartPolicy;

        Run(TakeoverPlan p, String user, Job job, NodeExecutor ex, String base, ClusterState state) {
            this.p = p;
            this.user = user;
            this.job = job;
            this.ex = ex;
            this.base = base;
            this.state = state;
            this.root = base + "/" + p.dir();
            this.composePath = root + "/compose.yml";
            this.composeCmd = "docker compose -f " + quote(composePath);
            this.manual = manualPart(p);
        }

        void execute() {
            // image prije ičega: produkcijski Caddy se nikad ne zaustavlja zbog imagea koji nedostaje
            if (!ensureImage() || !backup() || !prepareCaddyfile() || !writeFiles() || !validateNew()) {
                return;
            }
            if (!stopOld() || !startNew() || !checkDomains() || !commit()) {
                rollback();
            } else {
                // Caddy je preuzet; zapis za prekid nakon pada više ne treba
                run("rm -f " + quote(RESTART_POLICY_FILE), new ArrayList<>());
                recordBaseline();
                if (state.cluster().externalCaddy()) {
                    net.slavus.spaas.caddy.EdgeCaddyState.forgetExternal();
                    // rute izostavljene ili spremljene za vrijeme preuzimanja: watcher ih uskladi
                    if (applyState != null) {
                        applyState.setCaddyPending(true);
                        // stari Caddy je zaustavljen: nema se više s čega uklanjati
                        applyState.caddyCleanups().forEach(applyState::removeCaddyCleanup);
                    }
                }
            }
        }

        /**
         * Osnovica drifta Caddyja: bajtovi koje je preuzimanje zapisalo na edge (Caddyfile i conf datoteke), jer
         * preuzimanje ne ide kroz {@link net.slavus.spaas.caddy.CaddyApplier}.
         */
        private void recordBaseline() {
            if (applyState == null) return;
            Map<String, String> applied = new LinkedHashMap<>();
            applied.put(CaddyApplier.CADDYFILE, CaddyApplier.sha256(caddyfile));
            p.importFiles().forEach((rel, content) -> applied.put(CaddyApplier.CONF_PREFIX + rel,
                    CaddyApplier.sha256(content)));
            try {
                applyState.setCaddyAppliedSha(applied);
            } catch (RuntimeException e) {
                job.log("osnovica drifta Caddyja nije zapisana: " + e.getMessage());
            }
        }

        private boolean backup() {
            JobStep s = job.step("Kopija starog Caddyfilea");
            try {
                String dir = BACKUP_ROOT + "/" + STAMP.format(Instant.now());
                must(s, "mkdir -p " + quote(dir), TIMEOUT);
                ex.write(dir + "/Caddyfile", p.oldCaddyfile(), "0600");
                s.ok(dir + "/Caddyfile");
                return true;
            } catch (StepFailed e) {
                return false;
            } catch (RuntimeException e) {
                s.fail(e.getMessage());
                return false;
            }
        }

        private boolean prepareCaddyfile() {
            JobStep s = job.step("Priprema Caddyfilea");
            try {
                oldHead = git.head();
                caddyfile = render(state);
                p.warnings().forEach(w -> job.log("upozorenje: " + w));
                s.ok(RepoPaths.caddyfile() + " (bez commita)");
                return true;
            } catch (RuntimeException e) {
                s.fail(e.getMessage());
                return false;
            }
        }

        /**
         * {@code SpaasImages.caddy()} na edgeu; bez njega se povlači iz registryja ili gradi (minute), a neuspjeh
         * prekida prije zaustavljanja.
         */
        private boolean ensureImage() {
            JobStep s = job.step("Image " + net.slavus.spaas.SpaasImages.caddy() + " na gatewayu");
            try {
                s.ok(net.slavus.spaas.caddy.CaddyImageUpgrade.ensureImage(ex, job::log));
                return true;
            } catch (RuntimeException e) {
                s.fail(e.getMessage() + "; stari Caddy nije zaustavljen, ništa nije promijenjeno");
                return false;
            }
        }

        private boolean writeFiles() {
            JobStep s = job.step("Zapis compose datoteke spaas Caddyja");
            try {
                String conf = root + "/conf";
                String data = root + "/_data/data";
                Set<String> dirs = new LinkedHashSet<>(List.of(conf, data, root + "/_data/config"));
                p.importFiles().keySet().forEach(rel -> dirs.add(parent(conf + "/" + rel)));
                must(s, "mkdir -p " + String.join(" ", dirs.stream().map(d -> quote(d)).toList()), TIMEOUT);
                String gw = state.cluster().gatewayNetworkName();
                must(s, "docker network inspect " + gw + " >/dev/null 2>&1 || docker network create " + gw, TIMEOUT);

                copyOldData(s, data);
                requireDnsEnv(writeEnv(root + "/.env"));
                for (var e : p.importFiles().entrySet()) {
                    put(conf + "/" + e.getKey(), e.getValue(), "0644");
                }
                put(conf + "/Caddyfile", caddyfile, "0644");
                byte[] compose = caddyCompose(p.dir(), gw, p.networks(), p.extraPorts(), p.extraMounts());
                if (net.slavus.spaas.caddy.CaddyCompose.onOverlay(state.cluster())) {
                    // Swarm: upstreami ne-edge nodeova su na overlayu (kao dodatna mreža starog Caddyja)
                    compose = net.slavus.spaas.caddy.CaddyCompose.withNetwork(
                            new String(compose, StandardCharsets.UTF_8), state.cluster().swarmSettings().overlay(),
                            true).getBytes(StandardCharsets.UTF_8);
                }
                put(composePath, compose, "0644");
                s.ok(composePath + " (mreže: " + String.join(", ", networksOf(gw, p)) + ")");
                return true;
            } catch (StepFailed e) {
                restoreFiles();
                return false;
            } catch (RuntimeException e) {
                s.fail(e.getMessage());
                restoreFiles();
                return false;
            }
        }

        /**
         * Nova konfiguracija u privremenom kontejneru (bez portova), dok stari Caddy još radi: sudar s korisnikovom
         * wildcard stranicom ili modul koji spaas Caddy nema ne smije uzrokovati ispad.
         */
        private boolean validateNew() {
            JobStep s = job.step("Provjera nove konfiguracije");
            try {
                must(s, composeCmd + " run --rm --no-deps -T caddy caddy validate --config /etc/caddy/Caddyfile"
                        + " --adapter caddyfile", UP_TIMEOUT);
                spaasChecks = servedBySpaas();
                s.ok("valjana; stari Caddy još radi");
                return true;
            } catch (StepFailed e) {
                restoreFiles();
                return false;
            } catch (RuntimeException e) {
                s.fail(e.getMessage());
                restoreFiles();
                return false;
            }
        }

        /**
         * Domene iz spaasa koje korisnikov Caddy sada uspješno poslužuje: moraju raditi i nakon preuzimanja. Servis koji
         * ni prije nije odgovarao ne ruši preuzimanje.
         */
        private List<DomainCheck> servedBySpaas() {
            if (!state.cluster().externalCaddy()) return List.of();
            byte[] sites = RepoLock.run(() -> git.read(RepoPaths.externalSites())).orElse(new byte[0]);
            Set<String> own = p.checks().stream().filter(d -> d.port() == 443).map(DomainCheck::domain)
                    .collect(java.util.stream.Collectors.toSet());
            List<DomainCheck> out = new ArrayList<>();
            for (String domain : CaddyfileRenderer.siteDomains(sites)) {
                if (own.contains(domain)) continue;
                String code = DomainProbe.probe(ex, domain, 443, 1, Duration.ZERO);
                if (DomainProbe.accepted(code)) out.add(new DomainCheck(domain, 443));
                else job.log("upozorenje: " + domain + " ni prije preuzimanja ne odgovara (" + code + ")");
            }
            return out;
        }

        private boolean stopOld() {
            JobStep s = job.step("Zaustavljanje starog Caddyja");
            String cmd = p.oldCompose() == null
                    ? "docker stop " + quote(p.old().container())
                    : "docker compose -p " + quote(p.old().project()) + " stop " + quote(p.oldService());
            return attempt(s, () -> {
                // zaustavljeni kontejner s restart politikom bi se vratio nakon restarta dockera ili noda
                String container = p.old().container();
                ExecResult policy = exec("docker inspect -f '{{.HostConfig.RestartPolicy.Name}}' "
                        + quote(container), TIMEOUT);
                restartPolicy = policy.ok() ? policy.stdout().strip() : "";
                if (!restartPolicy.isEmpty()) {
                    ex.write(RESTART_POLICY_FILE, (container + " " + restartPolicy + "\n")
                            .getBytes(StandardCharsets.UTF_8), "0600");
                }
                must(s, cmd, TIMEOUT);
                must(s, "docker update --restart=no " + quote(container), TIMEOUT);
                s.ok(cmd + (restartPolicy.isEmpty() || restartPolicy.equals("no") ? ""
                        : "; restart politika " + restartPolicy + " privremeno isključena"));
            });
        }

        private boolean startNew() {
            JobStep s = job.step("Pokretanje spaas Caddyja");
            return attempt(s, () -> {
                // image se gradi na edgeu (nadogradnja Caddyja), nikad ne povlači s registryja
                must(s, composeCmd + " up -d --pull never", UP_TIMEOUT);
                must(s, composeCmd + " exec -T caddy caddy validate --config /etc/caddy/Caddyfile"
                        + " --adapter caddyfile", TIMEOUT);
                s.ok("pokrenut i Caddyfile valjan");
            });
        }

        private boolean checkDomains() {
            JobStep s = job.step("Provjera domena");
            return attempt(s, () -> {
                List<String> results = new ArrayList<>();
                boolean allOk = true;
                List<DomainCheck> checks = new ArrayList<>(p.checks());
                checks.addAll(spaasChecks);
                for (DomainCheck d : checks) {
                    String code = checkDomain(d);
                    results.add(d.domain() + (d.port() == 443 ? "" : ":" + d.port()) + ": " + code);
                    allOk &= DomainProbe.accepted(code);
                }
                String detail = results.isEmpty() ? "nema domena za provjeru" : String.join(", ", results);
                if (allOk) {
                    s.ok(detail);
                } else {
                    s.fail(detail);
                    throw new StepFailed();
                }
            });
        }

        private String checkDomain(DomainCheck d) {
            return DomainProbe.probe(ex, d.domain(), d.port(), domainAttempts, domainRetryDelay);
        }

        private boolean commit() {
            JobStep s = job.step("Commit");
            return attempt(s, () -> {
                String oldName = p.old().project() == null ? p.old().container() : p.old().project();
                ClusterConfig.CaddyState caddy = takenOver();
                String commit = RepoLock.run(() -> {
                    git.fetchAndFastForward();
                    ClusterState fresh = ClusterState.load(git);
                    if (!java.util.Objects.equals(fresh.cluster().caddy(), state.cluster().caddy())) {
                        throw new IllegalStateException("caddy u cluster.yml se u međuvremenu promijenio");
                    }
                    Set<String> deletes = new java.util.TreeSet<>();
                    if (fresh.cluster().externalCaddy()) {
                        for (String f : List.of(RepoPaths.externalSites(), RepoPaths.externalGlobal())) {
                            if (git.read(f).isPresent()) deletes.add(f);
                        }
                    }
                    Map<String, byte[]> writes = new LinkedHashMap<>();
                    writes.put(RepoPaths.caddyfile(), render(fresh));
                    p.importFiles().forEach((rel, content) ->
                            writes.put(RepoPaths.caddyConfDir() + "/" + rel, content));
                    writes.put(RepoPaths.clusterYml(), withCaddyState(
                            git.read(RepoPaths.clusterYml()).orElseThrow(), caddy));
                    return CommitPush.run(git, git.head(), writes, deletes,
                            "caddy: preuzet postojeći " + oldName, user);
                });
                s.ok(commit);
            });
        }

        private void rollback() {
            JobStep s = job.step("Povratak");
            List<String> errors = new ArrayList<>();
            run(composeCmd + " down", errors);
            restoreFiles();
            String start;
            if (p.oldCompose() == null) {
                start = "docker start " + quote(p.old().container());
            } else if (p.old().project().equals(p.dir())) {
                // isti projekt kao spaas Caddy: "up/down" spaas Caddyja je uklonio stari kontejner
                StringBuilder sb = new StringBuilder("docker compose --project-directory ")
                        .append(quote(p.oldCompose().workingDir())).append(" -p ").append(quote(p.dir()));
                p.oldCompose().configFiles().forEach(f -> sb.append(" -f ").append(quote(f)));
                start = sb.append(" up -d ").append(quote(p.oldService())).toString();
            } else {
                start = "docker compose -p " + quote(p.old().project()) + " start " + quote(p.oldService());
            }
            List<String> startErrors = new ArrayList<>();
            boolean oldStarted = run(start, startErrors);
            if (!oldStarted && p.oldCompose() != null) {
                // compose možda ne zna servis (npr. promijenjene datoteke); kontejner još postoji
                oldStarted = run("docker start " + quote(p.old().container()), startErrors);
            }
            if (!oldStarted) {
                errors.addAll(startErrors);
            }
            restoreRestartPolicy(p.old().container(), restartPolicy, errors);
            if (oldStarted) {
                run("rm -f " + quote(RESTART_POLICY_FILE), errors); // ništa više za prekid
            }
            try {
                if (oldHead != null) {
                    RepoLock.run(() -> git.resetHard(oldHead));
                }
            } catch (RuntimeException e) {
                errors.add("git: " + e.getMessage());
            }
            if (oldStarted) {
                job.rolledBack();
            }
            if (errors.isEmpty()) {
                s.ok("stari Caddy ponovno radi, git nepromijenjen");
            } else {
                s.fail(String.join("; ", errors));
            }
        }

        // ---- pomoćne ----

        /**
         * .env spaas Caddyja (0600, nikad u git): postojeće vrijednosti ostaju, a varijable koje stari Caddyfile
         * koristi kao {@code {env.X}} dodaju se iz okoline starog kontejnera ({@code docker inspect}).
         */
        private Set<String> writeEnv(String path) {
            Optional<byte[]> existing = ex.read(path);
            net.slavus.spaas.secrets.EnvFile env = existing.isEmpty() ? new net.slavus.spaas.secrets.EnvFile(List.of())
                    : net.slavus.spaas.secrets.EnvFile.parseLenient(existing.get()).env();
            Set<String> present = new java.util.HashSet<>();
            env.entries().forEach(e -> present.add(e.key()));
            Map<String, String> oldEnv = new LinkedHashMap<>();
            if (!p.envNames().isEmpty()) {
                // bez zapisa u posao: ispis je cijela okolina starog Caddyja
                ExecResult r = ex.exec("docker inspect -f '{{json .Config.Env}}' " + quote(p.old().container()), TIMEOUT);
                if (r.ok()) {
                    try {
                        for (tools.jackson.databind.JsonNode n : JSON.readTree(r.stdout())) {
                            String kv = n.asString("");
                            int eq = kv.indexOf('=');
                            if (eq > 0) oldEnv.put(kv.substring(0, eq), kv.substring(eq + 1));
                        }
                    } catch (RuntimeException e) {
                        job.log("upozorenje: okolina starog Caddyja nije pročitana");
                    }
                }
            }
            secrets.addAll(oldEnv.values());
            env.entries().forEach(e -> secrets.add(e.value()));
            boolean changed = existing.isEmpty();
            for (String name : p.envNames()) {
                if (present.contains(name)) continue;
                String value = oldEnv.get(name);
                if (value == null) {
                    job.log("upozorenje: varijabla " + name + " iz starog Caddyfilea nije u okolini starog Caddyja;"
                            + " upiši je u " + path);
                    continue;
                }
                try {
                    env = env.with(name, value);
                    present.add(name);
                    changed = true;
                } catch (net.slavus.spaas.secrets.EnvFile.InvalidEntryException e) {
                    job.log("upozorenje: " + e.getMessage() + "; upiši je u " + path + " ručno");
                }
            }
            if (changed) {
                put(path, env.serialize(), "0600");
            }
            if (!present.contains("DNS_API_TOKEN")) {
                job.log("upozorenje: " + path + " nema DNS_API_TOKEN; wildcard certifikat preko DNS-01 neće"
                        + " raditi dok se ne doda (tls internal radi i bez njega)");
            }
            return present;
        }

        /**
         * Uz korisnikov Caddy rute spaasa već rade sa svojim certifikatima; spaas Caddy ih uz {@code tlsMode: dns}
         * dobiva samo DNS-01 izazovom, pa bi bez podataka providera sve ostale bez certifikata.
         */
        private void requireDnsEnv(Set<String> present) {
            ClusterConfig c = state.cluster();
            if (!c.externalCaddy() || c.tlsMode() != ClusterConfig.TlsMode.DNS) return;
            List<String> missing = net.slavus.spaas.caddy.DnsProviders.find(c.dnsProvider())
                    .map(net.slavus.spaas.caddy.DnsProviders.Provider::envKeys).orElse(List.of("DNS_API_TOKEN")).stream()
                    .filter(k -> !present.contains(k)).toList();
            if (!missing.isEmpty()) {
                throw new IllegalStateException("Za wildcard certifikat (DNS provider " + c.dnsProvider()
                        + ") nedostaje " + String.join(", ", missing) + "; upiši u " + root
                        + "/.env na gatewayu pa ponovi preuzimanje. Drugi provider: dnsProvider u cluster.yml.");
            }
        }

        /** Vraća zabilježenu restart politiku starog Caddyja ({@code no} ili nepoznata: ništa). */
        private void restoreRestartPolicy(String container, String policy, List<String> errors) {
            if (policy != null && POLICY.matcher(policy).matches() && !policy.equals("no")) {
                run("docker update " + quote("--restart=" + policy) + " " + quote(container), errors);
            }
        }

        /** Kopija starog /data (samo za čitanje) u prazan {@code _data/data}; stari podaci ostaju netaknuti. */
        private void copyOldData(JobStep s, String target) {
            if (p.oldData() == null) {
                job.log("upozorenje: stari Caddy nema /data mount; novi Caddy izdaje certifikate ponovno");
                return;
            }
            ExecResult ls = exec("ls -A " + quote(target), TIMEOUT);
            if (!ls.ok() || !ls.stdout().isBlank()) {
                job.log(target + " nije prazan; stari /data se ne kopira");
                return;
            }
            String src = p.oldData().substring(p.oldData().indexOf(':') + 1);
            must(s, "docker run --rm -v " + quote(src + ":/from:ro") + " -v " + quote(target + ":/to")
                    + " alpine:3.20 cp -a /from/. /to/", UP_TIMEOUT);
        }

        /** {@code caddy} u cluster.yml nakon preuzimanja; {@code mode} i {@code container} nestaju. */
        private ClusterConfig.CaddyState takenOver() {
            return new ClusterConfig.CaddyState(true, p.old().project(), p.old().container(), p.networks(), p.dir());
        }

        private byte[] render(ClusterState current) {
            byte[] existing = (CaddyfileRenderer.MARKER + "\n" + manual).getBytes(StandardCharsets.UTF_8);
            ClusterState st = current;
            List<net.slavus.spaas.repo.ServiceSpec> services = List.copyOf(st.services().values());
            if (current.cluster().externalCaddy()) {
                // cijeli Caddyfile umjesto datoteke za korisnikov Caddy; domene njegovih stranica ostaju njegove
                st = current.withCluster(RepoYaml.read(withCaddyState(RepoYaml.write(current.cluster()), takenOver()),
                        ClusterConfig.class));
                services = net.slavus.spaas.change.ChangeChecks.renderable(st, st.services(), st::compose,
                        new net.slavus.spaas.change.ChangeChecks.DomainOwnership(Map.of(), Set.of()),
                        new java.util.HashMap<>(), existing);
            }
            var routes = net.slavus.spaas.change.ChangeChecks.renderableRoutes(st,
                    services.stream().filter(net.slavus.spaas.repo.ServiceSpec::isRouted).toList(), existing,
                    Map.of(), new java.util.HashMap<>());
            return CaddyfileRenderer.render(st.cluster(), services, routes, st.nodes(), existing, st::compose);
        }

        private void put(String path, byte[] content, String mode) {
            if (!previous.containsKey(path)) {
                previous.put(path, ex.read(path));
            }
            ex.write(path, content, mode);
        }

        /** Vraća prijašnji sadržaj zapisanih datoteka; one koje nisu postojale briše. */
        private void restoreFiles() {
            List<String> paths = new ArrayList<>(previous.keySet());
            java.util.Collections.reverse(paths);
            for (String path : paths) {
                try {
                    Optional<byte[]> before = previous.get(path);
                    if (before.isPresent()) {
                        ex.write(path, before.get(), path.endsWith("/.env") ? "0600" : "0644");
                    } else {
                        run("rm -f " + quote(path), new ArrayList<>());
                    }
                } catch (RuntimeException e) {
                    job.log("✗ vraćanje " + path + ": " + e.getMessage());
                }
            }
            previous.clear();
        }

        private boolean attempt(JobStep s, Runnable body) {
            try {
                body.run();
                return true;
            } catch (StepFailed e) {
                return false;
            } catch (RuntimeException e) {
                s.fail(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
                return false;
            }
        }

        /** Naredba mora uspjeti; inače korak pada s izlazom naredbe. */
        private void must(JobStep s, String cmd, Duration timeout) {
            ExecResult r = exec(cmd, timeout);
            if (!r.ok()) {
                s.fail(CaddyApplier.redact(cmd + ": " + output(r), secrets));
                throw new StepFailed();
            }
        }

        private boolean run(String cmd, List<String> errors) {
            try {
                ExecResult r = exec(cmd, TIMEOUT);
                if (!r.ok()) {
                    errors.add(CaddyApplier.redact(cmd + ": " + output(r), secrets));
                }
                return r.ok();
            } catch (RuntimeException e) {
                errors.add(cmd + ": " + e.getMessage());
                return false;
            }
        }

        private ExecResult exec(String cmd, Duration timeout) {
            job.log("$ " + cmd);
            ExecResult r = ex.exec(cmd, timeout);
            String out = (r.stdout() + r.stderr()).strip();
            if (!out.isEmpty()) {
                job.log(CaddyApplier.redact(out, secrets));
            }
            return r;
        }
    }

    /** Korak je već označen kao neuspio. */
    private static final class StepFailed extends RuntimeException {
        StepFailed() {
            super(null, null, false, false);
        }
    }

    /** Ručni dio: stare globalne opcije kao komentar, pa stare stranice i snippeti doslovno. */
    static String manualPart(TakeoverPlan p) {
        StringBuilder sb = new StringBuilder();
        String comment = Caddyfile.commentedOptions(p.oldGlobalBlock());
        if (!comment.isEmpty()) {
            sb.append(GLOBAL_COMMENT).append('\n').append(comment).append('\n');
        }
        sb.append(p.oldSites());
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
            sb.append('\n');
        }
        return sb.toString();
    }

    /** cluster.yml s novim blokom {@code caddy}; ostali ključi i njihov redoslijed ostaju. */
    static byte[] withCaddyState(byte[] clusterYml, ClusterConfig.CaddyState caddy) {
        ObjectNode root = RepoYaml.read(clusterYml, ObjectNode.class);
        root.set("caddy", RepoYaml.read(RepoYaml.write(caddy), ObjectNode.class));
        return RepoYaml.write(root);
    }

    /**
     * Compose spaas Caddyja: isti raspored kao deploy/gateway/caddy/compose.yml (conf → /etc/caddy, _data, .env),
     * uz mrežu {@code edge} i dodatne vanjske mreže starog Caddyja.
     */
    static byte[] caddyCompose(String dir, List<String> extraNetworks) {
        return caddyCompose(dir, ClusterConfig.LEGACY_GATEWAY_NETWORK, extraNetworks, List.of(), List.of());
    }

    /**
     * Kao {@link #caddyCompose(String, List)}, uz ostale objavljene portove i mountove starog Caddyja
     * ({@code <izvor>:<odr>:ro}; izvor bez {@code /} je imenovani volumen, vanjski).
     */
    static byte[] caddyCompose(String dir, List<String> extraNetworks, List<String> extraPorts,
            List<String> extraMounts) {
        return caddyCompose(dir, ClusterConfig.LEGACY_GATEWAY_NETWORK, extraNetworks, extraPorts, extraMounts);
    }

    /** Kao gore, s mrežom gatewaya klastera {@code gw} ({@code spaas-network} ili stara {@code edge}). */
    static byte[] caddyCompose(String dir, String gw, List<String> extraNetworks, List<String> extraPorts,
            List<String> extraMounts) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Caddy na gatewayu. Caddyfile generira kontroler u ./conf/Caddyfile.\n");
        sb.append("# Admin API sluša samo na localhost:2019 unutar kontejnera; port 2019 se namjerno ne objavljuje.\n");
        sb.append("name: ").append(dir).append("\n\n");
        sb.append("services:\n  caddy:\n    image: ").append(net.slavus.spaas.SpaasImages.caddy())
                .append("\n    restart: unless-stopped\n");
        sb.append("    ports:\n      - \"80:80\"\n      - \"443:443\"\n      - \"443:443/udp\"\n");
        for (String p : extraPorts) {
            sb.append("      - \"").append(p).append("\"\n");
        }
        // portovi L4 ruta: CaddyApplier ih drži u ovom bloku
        sb.append("      ").append(net.slavus.spaas.caddy.CaddyCompose.BEGIN).append("\n      ")
                .append(net.slavus.spaas.caddy.CaddyCompose.END).append('\n');
        sb.append("    env_file: .env # DNS_API_TOKEN=<API token DNS providera>\n");
        sb.append("    volumes:\n      - ./conf:/etc/caddy\n      - ./_data/data:/data\n      - ./_data/config:/config\n");
        List<String> volumes = new ArrayList<>();
        for (String m : extraMounts) {
            sb.append("      - \"").append(m).append("\"\n");
            String source = m.substring(0, m.indexOf(':'));
            if (!source.startsWith("/")) volumes.add(source);
        }
        sb.append("    networks:\n      - ").append(gw).append("\n");
        for (String n : extraNetworks) {
            sb.append("      - \"").append(n).append("\"\n");
        }
        sb.append("\nnetworks:\n  ").append(gw).append(":\n    external: true\n");
        for (String n : extraNetworks) {
            sb.append("  \"").append(n).append("\":\n    external: true\n");
        }
        if (!volumes.isEmpty()) {
            sb.append("\nvolumes:\n");
            for (String v : volumes.stream().distinct().toList()) {
                sb.append("  \"").append(v).append("\":\n    external: true\n");
            }
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ---- statičke pomoćne ----

    private static List<String> networksOf(String gw, TakeoverPlan p) {
        List<String> all = new ArrayList<>(List.of(gw));
        all.addAll(p.networks());
        return all;
    }

    /**
     * Relativno ime uvezene datoteke unutar starog direktorija konfiguracije, ili null ako je izvan njega.
     * Putanje u kontejneru ({@code /etc/caddy/...}) i relativne putanje odgovaraju starom direktoriju.
     */
    static String importRelative(String arg, String oldDir) {
        String rel;
        if (arg.startsWith("/etc/caddy/")) {
            rel = arg.substring("/etc/caddy/".length());
        } else if (arg.startsWith(oldDir + "/")) {
            rel = arg.substring(oldDir.length() + 1);
        } else if (arg.startsWith("/")) {
            return null;
        } else {
            rel = arg;
        }
        String norm = Path.of(rel).normalize().toString();
        if (norm.isEmpty() || norm.startsWith("..") || norm.startsWith("/")) {
            return null;
        }
        return norm;
    }

    /** Ime imagea spaas Caddyja bez taga: {@code [registry/...]spaas/caddy} ili {@code [registry/...]spaas-caddy}. */
    private static final java.util.regex.Pattern SPAAS_IMAGE_NAME = java.util.regex.Pattern.compile(
            "(?:[^\\s/]+/)*" + net.slavus.spaas.caddy.CaddyCompose.NAME);

    /**
     * Spaas Caddy: image {@code spaas/caddy} / {@code spaas-caddy} ili compose projekt u već zapisanom direktoriju
     * spaas Caddyja.
     */
    private static boolean isSpaasCaddy(ProxyInfo p, DiscoveryReport r, ClusterConfig c, String basePath) {
        if (SPAAS_IMAGE_NAME.matcher(imageName(p.image())).matches()) return true;
        if (c.caddy() == null || p.project() == null) return false;
        String spaasRoot = basePath + "/" + c.caddy().dir();
        return r.projects().stream().anyMatch(pr -> pr.name().equals(p.project()) && pr.workingDir() != null
                && trimSlash(pr.workingDir()).equals(spaasRoot));
    }

    /** Izvor /data mounta kontejnera ({@code volume:<ime>} ili {@code bind:<putanja>}), ili null. */
    static String dataMount(DiscoveryReport r, String container) {
        List<ContainerInfo> all = new ArrayList<>(r.standalone());
        r.projects().forEach(pr -> all.addAll(pr.containers()));
        for (ContainerInfo ci : all) {
            if (!ci.name().equals(container) || ci.mounts() == null) continue;
            for (String m : ci.mounts()) {
                int first = m.indexOf(':');
                int last = m.lastIndexOf(':');
                if (first > 0 && last > first && m.substring(last + 1).equals("/data")) {
                    String type = m.substring(0, first);
                    if (type.equals("volume") || type.equals("bind")) return type + ":" + m.substring(first + 1, last);
                }
            }
        }
        return null;
    }

    /**
     * Doslovne tajne u Caddy konfiguraciji: argumenti {@code dns}/{@code acme_dns} iza imena providera i argumenti
     * direktiva {@code token}, {@code password}, {@code secret}, {@code key} (i {@code *_token}, {@code *_key}, ...)
     * koji nisu placeholder ({@code {env.X}}, {@code {$X}}), barem 6 znakova. Poruka imenuje datoteku i liniju,
     * nikad vrijednost.
     */
    static List<Violation> literalSecrets(String file, String text) {
        return literalSecrets(file, text, "pa ponovno pokreni preuzimanje");
    }

    /** Kao {@link #literalSecrets(String, String)}, s uputom {@code next} na kraju poruke (što dalje). */
    public static List<Violation> literalSecrets(String file, String text, String next) {
        List<Violation> out = new ArrayList<>();
        List<String> lines = Caddyfile.splitLines(text);
        for (int i = 0; i < lines.size(); i++) {
            List<String> t = Caddyfile.tokens(lines.get(i));
            if (t.isEmpty()) continue;
            String name = t.get(0).toLowerCase(Locale.ROOT);
            int from;
            if (name.equals("dns") || name.equals("acme_dns")) {
                from = 2;
            } else if (SECRET_DIRECTIVES.contains(name) || SECRET_SUFFIXES.stream().anyMatch(name::endsWith)) {
                from = 1;
            } else {
                continue;
            }
            for (int j = from; j < t.size(); j++) {
                String arg = Caddyfile.unquote(t.get(j));
                if (arg.equals("{") || (arg.startsWith("{") && arg.endsWith("}"))) continue;
                if (arg.length() >= 6) {
                    out.add(new Violation("SECRET_IN_CADDYFILE", null, "Doslovna tajna u " + file + ":" + (i + 1)
                            + " (" + t.get(0) + "); zamijeni je placeholderom {env.IME} i upiši vrijednost u .env"
                            + " spaas Caddyja, " + next));
                    break;
                }
            }
        }
        return out;
    }

    /** Import linije s apsolutnom putanjom unutar starog direktorija postaju relativne (datoteke idu u conf/). */
    static String rewriteImports(String sites, String oldDir) {
        StringBuilder sb = new StringBuilder();
        for (String line : Caddyfile.splitLines(sites)) {
            List<String> t = Caddyfile.tokens(line);
            if (t.size() >= 2 && t.get(0).equals("import")) {
                String arg = Caddyfile.unquote(t.get(1));
                String rel = importRelative(arg, oldDir);
                if (rel != null && arg.startsWith(oldDir + "/")) {
                    int at = line.indexOf(t.get(1), line.indexOf("import") + "import".length());
                    line = line.substring(0, at) + rel + line.substring(at + t.get(1).length());
                }
            }
            sb.append(line);
        }
        return sb.toString();
    }

    private static String imageName(String image) {
        String n = image == null ? "" : image.toLowerCase(Locale.ROOT);
        int at = n.indexOf('@');
        if (at >= 0) n = n.substring(0, at);
        int colon = n.lastIndexOf(':');
        if (colon > n.lastIndexOf('/')) n = n.substring(0, colon);
        return n;
    }

    private static boolean isCaddy(String image) {
        String n = image == null ? "" : image.toLowerCase(Locale.ROOT);
        int at = n.indexOf('@');
        if (at >= 0) n = n.substring(0, at);
        String last = n.substring(n.lastIndexOf('/') + 1);
        return last.startsWith("caddy");
    }

    private static void requireEdge(ClusterState state, String node) {
        if (!state.nodes().containsKey(node)) {
            throw new jakarta.ws.rs.NotFoundException();
        }
        if (!node.equals(state.cluster().edgeNode())) {
            throw violation("NOT_EDGE_NODE", "Caddy se preuzima samo na gatewayu (" + state.cluster().edgeNode()
                    + "), ne na " + node);
        }
    }

    private static NodeConfig edgeNode(ClusterState state) {
        NodeConfig edge = state.nodes().get(state.cluster().edgeNode());
        if (edge == null) {
            throw new IllegalStateException("Gateway ne postoji u nodes/: " + state.cluster().edgeNode());
        }
        return edge;
    }

    private static String trimSlash(String path) {
        return path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    }

    private static String parent(String path) {
        int i = path.lastIndexOf('/');
        return i <= 0 ? "/" : path.substring(0, i);
    }

    private static String output(ExecResult r) {
        String err = r.stderr() == null ? "" : r.stderr().strip();
        return err.isEmpty() ? (r.stdout() == null ? "" : r.stdout().strip()) : err;
    }

    /**
     * Domene stranica u ručnom dijelu Caddyfilea (iza {@link CaddyfileRenderer#MARKER}), mala slova; prazno kad
     * ručnog dijela nema.
     *
     * @throws IllegalArgumentException kad se ručni dio ne može raščlaniti (sudar domena se tada ne može isključiti)
     */
    public static List<String> manualDomains(byte[] caddyfile) {
        try {
            return net.slavus.spaas.caddy.CaddyfileBlocks.domains(ManualCaddyfile.manualPart(caddyfile));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Ručni dio Caddyfilea (ispod oznake „" + CaddyfileRenderer.MARKER
                    + "“) se ne može raščlaniti: " + e.getMessage(), e);
        }
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    /**
     * Raščlanjeni stari Caddyfile. Tokeni se odvajaju razmacima, navodnici i backtickovi se poštuju, a {@code #} na
     * početku tokena započinje komentar; blok otvara token {@code {}, a zatvara token {@code }}.
     */
    record Caddyfile(String globalBlock, String sites, List<String> domains, List<String> fileImports,
            List<String> globalOptions, List<DomainCheck> checks) {

        static Caddyfile parse(String text) {
            List<String> lines = splitLines(text);
            int start = -1;
            for (int i = 0; i < lines.size(); i++) {
                List<String> t = tokens(lines.get(i));
                if (t.isEmpty()) continue;
                if (t.equals(List.of("{"))) start = i;
                break;
            }
            String global = "";
            StringBuilder sites = new StringBuilder();
            if (start < 0) {
                sites.append(text);
            } else {
                int end = blockEnd(lines, start);
                StringBuilder g = new StringBuilder();
                for (int i = start; i <= end; i++) g.append(lines.get(i));
                global = g.toString();
                for (int i = 0; i < start; i++) sites.append(lines.get(i));
                int i = end + 1;
                // prazne linije odmah iza globalnog bloka ne nose ništa
                while (i < lines.size() && lines.get(i).isBlank()) i++;
                for (; i < lines.size(); i++) sites.append(lines.get(i));
            }
            String s = sites.toString();
            List<String> siteLines = splitLines(s);
            Set<String> snippets = new LinkedHashSet<>();
            List<String> headers = headers(siteLines);
            for (String h : headers) {
                String first = h.split("[\\s,]+")[0];
                if (first.startsWith("(") && first.endsWith(")")) snippets.add(first.substring(1, first.length() - 1));
            }
            Set<String> domains = new LinkedHashSet<>();
            Set<DomainCheck> checks = new LinkedHashSet<>();
            for (String h : headers) {
                String first = h.split("[\\s,]+")[0];
                if (first.startsWith("(") || first.startsWith("&(")) continue;
                for (String addr : h.split("[\\s,]+")) {
                    String d = domain(addr);
                    if (d != null) domains.add(d);
                    DomainCheck ch = check(addr);
                    if (ch != null) checks.add(ch);
                }
            }
            Set<String> imports = new LinkedHashSet<>();
            for (String line : splitLines(text)) {
                List<String> t = tokens(line);
                if (t.size() >= 2 && t.get(0).equals("import")) {
                    String arg = unquote(t.get(1));
                    if (!snippets.contains(arg)) imports.add(arg);
                }
            }
            return new Caddyfile(global, s, List.copyOf(domains), List.copyOf(imports), optionNames(global),
                    List.copyOf(checks));
        }

        /** Imena opcija globalnog bloka koje spaas ne generira. */
        private static List<String> optionNames(String global) {
            List<String> names = new ArrayList<>();
            forEachOption(global, (name, text) -> names.add(name));
            return names;
        }

        /** Opcije globalnog bloka koje spaas ne generira, svaka linija kao komentar {@code # <linija>}. */
        static String commentedOptions(String global) {
            StringBuilder sb = new StringBuilder();
            forEachOption(global, (name, text) -> {
                for (String line : splitLines(text)) {
                    sb.append("# ").append(stripEol(line)).append('\n');
                }
            });
            return sb.length() == 0 ? "" : sb.substring(0, sb.length() - 1);
        }

        private static void forEachOption(String global, java.util.function.BiConsumer<String, String> action) {
            List<String> lines = splitLines(global);
            if (lines.size() < 2) return;
            int depth = 0;
            String name = null;
            StringBuilder cur = new StringBuilder();
            for (int i = 1; i < lines.size() - 1; i++) {
                String line = lines.get(i);
                List<String> t = tokens(line);
                if (depth == 0) {
                    if (t.isEmpty()) continue;
                    name = t.get(0);
                    cur.setLength(0);
                }
                cur.append(line);
                for (String tok : t) {
                    if (tok.equals("{")) depth++;
                    else if (tok.equals("}")) depth--;
                }
                if (depth <= 0) {
                    depth = 0;
                    if (!GENERATED_OPTIONS.contains(name)) action.accept(name, cur.toString());
                }
            }
        }

        /** Zaglavlja (adrese) blokova na vrhu datoteke; adrese mogu ići kroz više linija s zarezom na kraju. */
        private static List<String> headers(List<String> lines) {
            List<String> result = new ArrayList<>();
            int depth = 0;
            List<String> pending = new ArrayList<>();
            for (String line : lines) {
                List<String> t = tokens(line);
                if (depth == 0 && !t.isEmpty()) {
                    int open = t.indexOf("{");
                    if (open >= 0) {
                        pending.addAll(t.subList(0, open));
                        result.add(String.join(" ", pending));
                        pending.clear();
                    } else if (t.get(t.size() - 1).endsWith(",")) {
                        pending.addAll(t);
                    } else {
                        pending.clear();
                    }
                }
                for (String tok : t) {
                    if (tok.equals("{")) depth++;
                    else if (tok.equals("}")) depth = Math.max(0, depth - 1);
                }
            }
            return result;
        }

        /** Domena iz adrese stranice: bez sheme, puta i porta; null za wildcard, goli port i placeholder. */
        /** Provjera za adresu: null za {@code http://}, port 80 i adrese bez domene; inače HTTPS na portu (443). */
        static DomainCheck check(String addr) {
            String d = domain(addr);
            if (d == null) return null;
            String a = addr.strip();
            int scheme = a.indexOf("://");
            if (scheme >= 0) {
                if (a.substring(0, scheme).equalsIgnoreCase("http")) return null;
                a = a.substring(scheme + 3);
            }
            int slash = a.indexOf('/');
            if (slash >= 0) a = a.substring(0, slash);
            int colon = a.lastIndexOf(':');
            int port = 443;
            if (colon >= 0) {
                try {
                    port = Integer.parseInt(a.substring(colon + 1));
                } catch (NumberFormatException e) {
                    return null;
                }
            }
            return port == 80 ? null : new DomainCheck(d, port);
        }

        static String domain(String addr) {
            return net.slavus.spaas.caddy.CaddyfileBlocks.domain(addr);
        }

        private static int blockEnd(List<String> lines, int start) {
            int depth = 0;
            for (int i = start; i < lines.size(); i++) {
                for (String tok : tokens(lines.get(i))) {
                    if (tok.equals("{")) depth++;
                    else if (tok.equals("}")) depth--;
                }
                if (depth == 0) return i;
            }
            throw violation("CADDYFILE_UNBALANCED", "Globalni blok starog Caddyfilea nije zatvoren");
        }

        /** Linije sa završecima ({@code \n} ili {@code \r\n}), da se tekst može točno ponovno složiti. */
        static List<String> splitLines(String text) {
            List<String> lines = new ArrayList<>();
            int from = 0;
            while (from < text.length()) {
                int nl = text.indexOf('\n', from);
                int to = nl < 0 ? text.length() : nl + 1;
                lines.add(text.substring(from, to));
                from = to;
            }
            return lines;
        }

        static List<String> tokens(String line) {
            List<String> out = new ArrayList<>();
            StringBuilder cur = new StringBuilder();
            boolean quote = false;
            boolean backtick = false;
            String l = stripEol(line);
            for (int i = 0; i < l.length(); i++) {
                char ch = l.charAt(i);
                if (quote) {
                    cur.append(ch);
                    if (ch == '\\' && i + 1 < l.length()) cur.append(l.charAt(++i));
                    else if (ch == '"') quote = false;
                    continue;
                }
                if (backtick) {
                    cur.append(ch);
                    if (ch == '`') backtick = false;
                    continue;
                }
                if (Character.isWhitespace(ch)) {
                    if (!cur.isEmpty()) {
                        out.add(cur.toString());
                        cur.setLength(0);
                    }
                    continue;
                }
                if (ch == '#' && cur.isEmpty()) break;
                if (ch == '"') quote = true;
                else if (ch == '`') backtick = true;
                cur.append(ch);
            }
            if (!cur.isEmpty()) out.add(cur.toString());
            return out;
        }

        private static String stripEol(String line) {
            String l = line.endsWith("\n") ? line.substring(0, line.length() - 1) : line;
            return l.endsWith("\r") ? l.substring(0, l.length() - 1) : l;
        }

        static String unquote(String s) {
            return s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("`") && s.endsWith("`"))
                    ? s.substring(1, s.length() - 1) : s;
        }
    }
}
