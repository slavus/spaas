package net.slavus.spaas.change;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.regex.Pattern;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.CaddyCompose;
import net.slavus.spaas.caddy.DnsProviders;
import net.slavus.spaas.caddy.EdgeCaddyChange;
import net.slavus.spaas.caddy.EdgeFirewall;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.DeployResult;
import net.slavus.spaas.i18n.Languages;
import net.slavus.spaas.jobs.JobService;
import net.slavus.spaas.jobs.JobStep;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.NodeOps;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.CommitSource;
import net.slavus.spaas.repo.GitRemoteCheck;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.repo.KnownHosts;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.sync.RepoWatcher;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Postavke → Klaster: opće postavke iz {@code cluster.yml} (bazna domena, ACME e-mail, zadani jezik), DNS provider
 * (vrijednosti samo u {@code .env} Caddyja na edgeu), git remote kontrolera i prikaz runtimea.
 *
 * <p>Brave kao kod vanjskih ruta: NodeOps edgea pa RepoLock; SSH prema edgeu ide izvan RepoLocka, osim primjene
 * Caddyja nakon commita (kao {@code ExternalRouteService}).
 */
@ApplicationScoped
public class ClusterSettingsService {

    private static final Logger LOG = Logger.getLogger(ClusterSettingsService.class);

    static final String AUDIT_SETTINGS = "postavke klastera";
    static final String AUDIT_DNS = "dns provider";
    static final String AUDIT_REMOTE = "git remote";
    /** Novi remote odbija deploy ključ kontrolera. */
    static final String REMOTE_AUTH = "REMOTE_AUTH";
    /** Novi remote nije dostupan (mreža, host ključ se ne slaže s potvrđenim). */
    static final String REMOTE_UNREACHABLE = "REMOTE_UNREACHABLE";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    /** ACME e-mail ide doslovno u globalni blok Caddyfilea: bez razmaka, navodnika, vitičastih zagrada i komentara. */
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    /**
     * Vrijednost varijable DNS providera u {@code .env} ({@code KEY='vrijednost'}, compose je čita doslovno): vidljivi
     * ASCII bez navodnika i obrnute kose crte.
     */
    private static final Pattern ENV_VALUE = Pattern.compile("^[\\x21-\\x7e&&[^'\"\\\\]]{1,512}$");
    private static final Pattern HOST_KEY = Pattern.compile("^[a-z0-9@.\\-]+ [A-Za-z0-9+/]+={0,2}( [^\\n\\r]*)?$");

    /** Zatražen je restart nakon promjene remotea (testovi: bez izlaza iz procesa). */
    private static final AtomicBoolean RESTART_REQUESTED = new AtomicBoolean();

    // ---------------------------------------------------------------- DTO-i

    public record NodeRuntime(String node, String dockerVersion) {}

    /** {@code syncedAt}: zadnji uspješni dohvat remotea (ISO-8601) ili null; {@code error}: greška watchera. */
    public record GitInfo(String url, String head, String syncedAt, String error) {}

    /**
     * {@code dnsTokenSet}: sve varijable trenutnog providera postoje u {@code .env} Caddyja (vrijednost se nikad ne
     * čita u kontroler); null kad edge nije dostupan. {@code caddyImage}: image Caddyja na edgeu (null: nepoznat).
     * {@code deployKey}: javni ključ kontrolera (deploy key s pravom pisanja za novi remote).
     */
    public record ClusterSettingsView(String head, String name, String baseDomain, String acmeEmail, String tlsMode,
            String dnsProvider, Boolean dnsTokenSet, String defaultLanguage, String network, String runtime,
            List<NodeRuntime> nodes, GitInfo git, List<DnsProviders.Provider> dnsProviders, String caddyImage,
            String deployKey) {}

    public record SettingsRequest(String expectedHead, String baseDomain, String acmeEmail, String defaultLanguage) {}

    /** Upozorenje uz spremanje; {@code count} za {@code SERVICES_ON_OLD_BASE}. */
    public record Warning(String code, String message, Integer count) {}

    /** {@code applyError}: Caddy nije primijenjen (ostaje na čekanju, watcher ponavlja); {@code notes}: napomene. */
    public record Saved(String commit, List<Warning> warnings, String applyError, List<String> notes) {}

    public record DnsRequest(String expectedHead, String provider, Map<String, String> values) {}

    public record DnsSaved(String commit, String jobId) {}

    public record RemoteProbe(String hostKey, String fingerprint, boolean reachable, boolean empty,
            boolean containsHead, String error) {}

    public record RemoteRequest(String url, String hostKey, String expectedHead) {}

    private final GitStore git;
    private final NodeExecutors executors;
    private final Audit audit;
    private final ApplyState applyState;
    private final NodeOps nodeOps;
    private final JobService jobs;
    private final RepoWatcher watcher;
    private final CaddyApplier caddy;
    private final EdgeCaddyChange edgeCaddy;
    private final Path stateDir;
    private final Path keysDir;
    private final boolean exitOnRemoteChange;
    /** Dohvat host ključa bez prijave (adresa, port). */
    BiFunction<String, Integer, PublicKey> hostKeyProbe = SshNodeExecutor::probeHostPublicKey;

    @Inject
    public ClusterSettingsService(GitStore git, NodeExecutors executors, Audit audit, ApplyState applyState,
            NodeOps nodeOps, JobService jobs, RepoWatcher watcher,
            @ConfigProperty(name = "spaas.state-dir") String stateDir,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.exit-on-remote-change", defaultValue = "true") boolean exitOnRemoteChange) {
        this.git = git;
        this.executors = executors;
        this.audit = audit;
        this.applyState = applyState;
        this.nodeOps = nodeOps;
        this.jobs = jobs;
        this.watcher = watcher;
        this.stateDir = Path.of(stateDir);
        this.keysDir = Path.of(keysDir);
        this.exitOnRemoteChange = exitOnRemoteChange;
        this.caddy = new CaddyApplier(nodeOps);
        this.edgeCaddy = new EdgeCaddyChange(git, executors, audit, applyState, caddy, this::controlKey);
    }

    private String controlKey() {
        return net.slavus.spaas.node.SshKeys.publicOpenSsh(keysDir.resolve("id_ed25519")) + " "
                + net.slavus.spaas.provision.ClusterKeys.CONTROL;
    }

    // ---------------------------------------------------------------- prikaz

    private record Snapshot(String head, ClusterState state) {}

    public ClusterSettingsView view() {
        Snapshot s = RepoLock.run(() -> new Snapshot(git.head(), ClusterState.load(git)));
        ClusterConfig c = s.state().cluster();
        List<NodeRuntime> nodes = s.state().nodes().values().stream()
                .map(n -> new NodeRuntime(n.name(), n.dockerVersion())).toList();
        Boolean tokenSet = null;
        String image = null;
        NodeConfig edge = s.state().nodes().get(c.edgeNode());
        Optional<DnsProviders.Provider> provider = DnsProviders.find(c.dnsProvider());
        if (edge != null) {
            String root = edge.basePath() + "/" + c.caddyDir();
            try (NodeExecutor ex = executors.forNode(edge.name())) {
                image = ex.read(root + "/compose.yml").map(b -> CaddyCompose.image(new String(b,
                        StandardCharsets.UTF_8))).orElse(null);
                if (provider.isPresent()) {
                    tokenSet = keysSet(ex, root + "/.env", provider.get().envKeys())
                            .containsAll(provider.get().envKeys());
                } else {
                    tokenSet = false;
                }
            } catch (RuntimeException e) {
                LOG.debugf("Edge nije dostupan za postavke klastera: %s", e.getMessage());
                tokenSet = null;
            }
        }
        String deployKey;
        try {
            deployKey = controlKey();
        } catch (RuntimeException e) {
            deployKey = null;
        }
        GitInfo gi = new GitInfo(displayUrl(git.remoteUrl()), s.head(),
                watcher.lastSyncAt().map(Object::toString).orElse(null), watcher.lastError());
        return new ClusterSettingsView(s.head(), c.name(), c.baseDomain(), c.acmeEmail(), c.tlsMode().yamlValue(),
                c.dnsProvider(), tokenSet, c.defaultLanguage(), c.network().yamlValue(), "docker", nodes, gi,
                DnsProviders.SUPPORTED, image, deployKey);
    }

    /**
     * Imena varijabli iz {@code keys} koje u {@code .env} imaju nepraznu vrijednost. Naredba ispisuje samo imena;
     * vrijednost ne napušta edge.
     */
    static Set<String> keysSet(NodeExecutor ex, String envFile, List<String> keys) {
        StringBuilder cmd = new StringBuilder("f=").append(net.slavus.spaas.deploy.ComposeCmd.quote(envFile)).append("; for k in");
        for (String k : keys) cmd.append(' ').append(k);
        cmd.append("; do grep -Eq \"^$k='?[^'[:space:]]\" \"$f\" 2>/dev/null && echo \"$k\"; done; true");
        ExecResult r = ex.exec(cmd.toString(), TIMEOUT);
        if (!r.ok()) throw new IllegalStateException("Provjera .env Caddyja nije uspjela: " + r.stderr().strip());
        Set<String> out = new TreeSet<>();
        for (String line : r.stdout().split("\n")) {
            if (keys.contains(line.strip())) out.add(line.strip());
        }
        return out;
    }

    /** Adresa bez lozinke (https://korisnik:token@… se ne prikazuje). */
    static String displayUrl(String url) {
        if (url == null) return null;
        try {
            URIish u = new URIish(url);
            return u.getPass() == null ? url : u.setPass(null).toString();
        } catch (java.net.URISyntaxException e) {
            return url;
        }
    }

    // ---------------------------------------------------------------- opće postavke

    /**
     * Sprema baznu domenu, ACME e-mail i zadani jezik u jednom commitu; kad se mijenja domena ili e-mail, u istom
     * commitu je i ponovno iscrtan Caddyfile, koji se zatim primjenjuje. Domene postojećih servisa se ne mijenjaju
     * (upozorenje {@code SERVICES_ON_OLD_BASE}). Bez promjene: trenutni HEAD, bez commita.
     *
     * @throws ConflictException kad se HEAD pomaknuo od {@code expectedHead}
     * @throws ValidationException {@code LANG_UNKNOWN}, {@code BASE_DOMAIN_INVALID}, {@code ACME_EMAIL_INVALID}
     */
    public Saved put(SettingsRequest req, String author) {
        if (req == null) throw new IllegalArgumentException("Nedostaju postavke");
        String base = req.baseDomain() == null ? "" : req.baseDomain().strip().toLowerCase(Locale.ROOT);
        String email = req.acmeEmail() == null ? "" : req.acmeEmail().strip();
        String lang = req.defaultLanguage();
        List<Violation> v = new ArrayList<>();
        if (!Languages.isSupported(lang)) {
            v.add(new Violation("LANG_UNKNOWN", null, "Nepoznat jezik: " + lang + " (podržani: "
                    + String.join(", ", Languages.SUPPORTED) + ")"));
        }
        if (!ComposeValidator.isValidDomain(base) || base.startsWith("*.")) {
            v.add(new Violation("BASE_DOMAIN_INVALID", null, "Bazna domena nije ispravno ime hosta: "
                    + req.baseDomain()));
        }
        if (!EMAIL.matcher(email).matches()) {
            v.add(new Violation("ACME_EMAIL_INVALID", null, "ACME e-mail nije ispravna adresa"));
        }
        if (!v.isEmpty()) throw new ValidationException(v);
        String edgeName = RepoLock.run(() -> ClusterState.load(git).cluster().edgeNode());
        return nodeOps.hold(edgeName, "postavke klastera", () -> RepoLock.run(() -> {
            String oldHead = edgeCaddy.sync(author);
            if (!Objects.equals(oldHead, req.expectedHead())) throw new ConflictException(oldHead);
            ClusterState state = ClusterState.load(git);
            ClusterConfig c = state.cluster();
            ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
            root.put("baseDomain", base);
            root.put("acmeEmail", email);
            root.put("defaultLanguage", lang);
            byte[] clusterYml = RepoYaml.write(root);
            boolean caddyChange = !base.equals(c.baseDomain()) || !email.equals(c.acmeEmail());
            if (!caddyChange && lang.equals(c.defaultLanguage())) {
                return new Saved(oldHead, List.of(), null, List.of());
            }
            Map<String, byte[]> writes = new LinkedHashMap<>();
            writes.put(RepoPaths.clusterYml(), clusterYml);
            List<Warning> warnings = new ArrayList<>();
            List<String> notes = new ArrayList<>();
            ClusterState next = state.withCluster(RepoYaml.read(clusterYml, ClusterConfig.class));
            EdgeCaddyChange.Rendered r = null;
            EdgeFirewall.Plan fw = null;
            if (caddyChange) {
                byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
                r = edgeCaddy.render(next, gitCaddyfile, new HashMap<>());
                if (!java.util.Arrays.equals(gitCaddyfile, r.caddyfile())) writes.put(RepoPaths.caddyfile(), r.caddyfile());
                fw = edgeCaddy.firewall(next, r.caddyfile(), writes, notes);
            }
            if (!base.equals(c.baseDomain())) {
                long onOld = state.services().values().stream().map(ServiceSpec::domain)
                        .filter(d -> d != null && d.toLowerCase(Locale.ROOT).endsWith("." + c.baseDomain()))
                        .count();
                if (onOld > 0) {
                    warnings.add(new Warning("SERVICES_ON_OLD_BASE", onOld + " servis(a) ostaje na domeni ispod "
                            + c.baseDomain() + " (domene servisa se ne mijenjaju); certifikat im ide preko HTTP-01",
                            (int) onOld));
                }
                warnings.add(new Warning("CONTROLLER_ADDRESS_CHANGES", "Kontroler je nakon primjene Caddyja na "
                        + "spaas." + base + " (stara adresa spaas." + c.baseDomain() + " prestaje raditi)", null));
            }
            List<String> changed = new ArrayList<>();
            if (!base.equals(c.baseDomain())) changed.add("baseDomain " + base);
            if (!email.equals(c.acmeEmail())) changed.add("acmeEmail");
            if (!lang.equals(c.defaultLanguage())) changed.add("defaultLanguage " + lang);
            String commit = CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(),
                    "klaster: " + String.join(", ", changed), author);
            audit.record(author, AUDIT_SETTINGS, String.join(", ", changed));
            String err = caddyChange ? edgeCaddy.apply(next, r, next.caddyConfFiles(), fw) : null;
            return new Saved(commit, warnings, err, notes);
        }));
    }

    // ---------------------------------------------------------------- DNS provider

    private record Edge(String name, String root) {}

    /**
     * DNS provider: vrijednosti idu u {@code .env} Caddyja na edgeu (SSH, stdin, 0600; varijable drugih providera se
     * brišu, ostali retci ostaju), pa u jednom commitu {@code cluster.yml} i Caddyfile, pa posao rekreira Caddy s
     * novom okolinom ({@link CaddyApplier#applyRecreating}). Vrijednosti nisu u odgovoru, auditu, poruci posla ni
     * naredbi. Neuspio commit vraća prijašnji {@code .env}.
     *
     * @throws ValidationException {@code DNS_PROVIDER_UNSUPPORTED}, {@code DNS_VALUES_INVALID},
     *     {@code CADDY_NOT_TAKEN_OVER}, {@code CADDY_IMAGE_OUTDATED} (image bez plugina: nadogradnja Caddyja)
     */
    public DnsSaved putDns(DnsRequest req, String author) {
        if (req == null) throw new IllegalArgumentException("Nedostaje DNS provider");
        DnsProviders.Provider p = DnsProviders.find(req.provider()).orElseThrow(() -> violation(
                "DNS_PROVIDER_UNSUPPORTED", "DNS provider nije podržan: " + req.provider() + " (podržani: "
                        + String.join(", ", DnsProviders.SUPPORTED.stream().map(DnsProviders.Provider::id).toList())
                        + ")"));
        Map<String, String> values = req.values() == null ? Map.of() : req.values();
        if (!values.keySet().equals(new java.util.HashSet<>(p.envKeys()))) {
            throw violation("DNS_VALUES_INVALID", "Provider " + p.id() + " traži točno varijable "
                    + String.join(", ", p.envKeys()));
        }
        for (String k : p.envKeys()) {
            String val = values.get(k);
            if (val == null || !ENV_VALUE.matcher(val).matches()) {
                // ime varijable, nikad vrijednost
                throw violation("DNS_VALUES_INVALID", k + ": vrijednost je prazna, preduga ili ima razmake, "
                        + "navodnike ili obrnutu kosu crtu");
            }
        }
        Edge e = RepoLock.run(() -> {
            String head = git.head();
            if (!Objects.equals(head, req.expectedHead())) throw new ConflictException(head);
            ClusterState s = ClusterState.load(git);
            NodeConfig n = s.nodes().get(s.cluster().edgeNode());
            if (n == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + s.cluster().edgeNode());
            return new Edge(n.name(), n.basePath() + "/" + s.cluster().caddyDir());
        });
        nodeOps.claim(e.name(), "DNS provider " + p.id());
        boolean handedOver = false;
        try {
            String commit;
            try (NodeExecutor ex = executors.forNode(e.name())) {
                byte[] compose = ex.read(e.root() + "/compose.yml").orElse(null);
                if (!CaddyApplier.isSpaasCaddy(compose)) {
                    throw violation("CADDY_NOT_TAKEN_OVER", e.root() + "/compose.yml ne pokreće spaas/caddy: DNS "
                            + "provider se postavlja nakon preuzimanja postojećeg Caddyja");
                }
                String image = CaddyCompose.image(new String(compose, StandardCharsets.UTF_8));
                if (!p.supportedBy(image)) {
                    throw violation("CADDY_IMAGE_OUTDATED", "Caddy na edgeu (" + image + ") nema plugin " + p.id()
                            + ": treba spaas/caddy:" + p.since() + " ili noviji; pokreni nadogradnju Caddyja na "
                            + "stranici Rute");
                }
                String envFile = e.root() + "/.env";
                Optional<byte[]> before = ex.read(envFile);
                ex.write(envFile, mergedEnv(before.orElse(null), p, values), "0600");
                try {
                    commit = RepoLock.run(() -> commitDns(p, req.expectedHead(), author));
                } catch (RuntimeException err) {
                    restoreEnv(ex, envFile, before);
                    throw err;
                }
            }
            audit.record(author, AUDIT_DNS, p.id());
            String jobId = jobs.start("DNS provider " + p.id() + " na " + e.name(), author, job -> {
                try {
                    recreateCaddy(job, e);
                } finally {
                    nodeOps.release(e.name());
                }
            });
            handedOver = true;
            return new DnsSaved(commit, jobId);
        } finally {
            if (!handedOver) nodeOps.release(e.name());
        }
    }

    private String commitDns(DnsProviders.Provider p, String expectedHead, String author) {
        String oldHead = edgeCaddy.sync(author);
        if (!Objects.equals(oldHead, expectedHead)) throw new ConflictException(oldHead);
        ClusterState state = ClusterState.load(git);
        ObjectNode root = RepoYaml.read(git.read(RepoPaths.clusterYml()).orElseThrow(), ObjectNode.class);
        root.put("dnsProvider", p.id());
        byte[] clusterYml = RepoYaml.write(root);
        ClusterState next = state.withCluster(RepoYaml.read(clusterYml, ClusterConfig.class));
        Map<String, byte[]> writes = new LinkedHashMap<>();
        writes.put(RepoPaths.clusterYml(), clusterYml);
        byte[] gitCaddyfile = git.read(RepoPaths.caddyfile()).orElse(null);
        byte[] caddyfile = edgeCaddy.render(next, gitCaddyfile, new HashMap<>()).caddyfile();
        if (!java.util.Arrays.equals(gitCaddyfile, caddyfile)) writes.put(RepoPaths.caddyfile(), caddyfile);
        // isti provider i Caddyfile: commit ne mijenja ništa, ali nove vrijednosti i dalje traže rekreaciju
        return CommitPush.run(CommitSource.GUI, git, oldHead, writes, Set.of(), "klaster: DNS provider " + p.id(),
                author);
    }

    /**
     * {@code .env} Caddyja s varijablama providera {@code p} ({@code KEY='vrijednost'}, compose ih čita doslovno);
     * varijable svih providera iz prijašnjeg sadržaja se brišu, ostali retci ostaju redom.
     */
    static byte[] mergedEnv(byte[] before, DnsProviders.Provider p, Map<String, String> values) {
        List<String> drop = DnsProviders.allEnvKeys();
        StringBuilder sb = new StringBuilder();
        if (before != null) {
            for (String line : new String(before, StandardCharsets.UTF_8).split("\n", -1)) {
                String l = line.strip();
                boolean ours = drop.stream().anyMatch(k -> l.startsWith(k + "=") || l.startsWith("export " + k + "="));
                if (!ours && !line.isEmpty()) sb.append(line).append('\n');
            }
        }
        for (String k : p.envKeys()) sb.append(k).append("='").append(values.get(k)).append("'\n");
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static void restoreEnv(NodeExecutor ex, String envFile, Optional<byte[]> before) {
        try {
            if (before.isPresent()) {
                ex.write(envFile, before.get(), "0600");
            } else {
                ex.exec("rm -f " + net.slavus.spaas.deploy.ComposeCmd.quote(envFile), TIMEOUT);
            }
        } catch (RuntimeException err) {
            LOG.warnf("Vraćanje .env Caddyja nije uspjelo: %s", err.getMessage());
        }
    }

    /** Caddyfile iz gita s rekreacijom Caddyja (nova okolina); neuspjeh ostavlja Caddy na čekanju. */
    private void recreateCaddy(net.slavus.spaas.jobs.Job job, Edge e) {
        JobStep s = job.step("Caddy s novom okolinom (rekreacija, kratak prekid HTTP-a)");
        try {
            record Snap(ClusterState state, EdgeCaddyChange.Rendered rendered) {}
            Snap snap = RepoLock.run(() -> {
                ClusterState state = ClusterState.load(git);
                return new Snap(state, edgeCaddy.render(state, git.read(RepoPaths.caddyfile()).orElse(null),
                        new HashMap<>()));
            });
            NodeConfig edge = snap.state().nodes().get(e.name());
            if (edge == null) throw new IllegalStateException("Edge node ne postoji u nodes/: " + e.name());
            DeployResult d;
            try (NodeExecutor ex = executors.forNode(e.name())) {
                d = nodeOps.asOwner(e.name(), () -> caddy.applyRecreating(ex, edge.name(), edge.basePath(),
                        snap.state().cluster().caddyDir(), snap.rendered().caddyfile(), snap.state().caddyConfFiles()));
            }
            job.log(d.log());
            if (!d.ok()) {
                applyState.setCaddyPending(true);
                s.fail(d.error());
                return;
            }
            applyState.setCaddyPending(false);
            applyState.setCaddyAppliedSha(d.applied());
            applyState.caddyApplied(ChangeChecks.routeOwners(snap.rendered().routable(), snap.rendered().routes()));
            s.ok("Caddy rekreiran s novim DNS providerom i zdrav je");
        } catch (RuntimeException err) {
            applyState.setCaddyPending(true);
            s.fail(err.getMessage());
        }
    }

    // ---------------------------------------------------------------- git remote

    /**
     * Host ključ novog remotea (bez spremanja) i stanje remotea s tim ključem i deploy ključem kontrolera. Ključ
     * vrijedi samo za ovu provjeru; prihvaća se tek uz {@link #changeRemote} s istim ključem.
     */
    public RemoteProbe probeRemote(String url) {
        URIish u = parseUrl(url);
        String hostKey = null;
        String fingerprint = null;
        if (GitRemoteCheck.isSsh(u)) {
            PublicKey key;
            try {
                key = hostKeyProbe.apply(u.getHost(), GitRemoteCheck.port(u));
            } catch (RuntimeException e) {
                return new RemoteProbe(null, null, false, false, false, e.getMessage());
            }
            hostKey = PublicKeyEntry.toString(key);
            fingerprint = SshNodeExecutor.fingerprint(key);
        }
        String key = hostKey;
        GitRemoteCheck.Result r = RepoLock.run(() -> GitRemoteCheck.inspect(workDir(), url.strip(), sshKey(), key,
                git.head()));
        return new RemoteProbe(hostKey, fingerprint, r.reachable(), r.empty(), r.containsHead(), r.error());
    }

    /**
     * Novi remote: potvrđeni host ključ ide u {@code known_hosts}, prazan remote dobiva {@code main} (trenutni HEAD),
     * a remote s poviješću mora sadržavati trenutni HEAD. Adresa se zapisuje u {@code <state-dir>/repo-url} (0600);
     * pozivatelj nakon odgovora traži restart ({@link #requestRestart()}), a radna kopija tada prati novi remote.
     *
     * @throws ValidationException {@code REMOTE_URL_INVALID}, {@code REMOTE_HOST_KEY_INVALID}, {@code REMOTE_AUTH},
     *     {@code REMOTE_UNREACHABLE}, {@code REMOTE_DIVERGED}
     */
    public void changeRemote(RemoteRequest req, String author) {
        if (req == null) throw new IllegalArgumentException("Nedostaje remote");
        URIish u = parseUrl(req.url());
        String url = req.url().strip();
        PublicKey key = null;
        String hostKey = null;
        if (GitRemoteCheck.isSsh(u)) {
            key = parseHostKey(req.hostKey());
            hostKey = PublicKeyEntry.toString(key);
        }
        if (url.equals(git.remoteUrl())) throw violation("REMOTE_URL_INVALID", "To je već trenutni remote");
        String pinned = hostKey;
        PublicKey pinnedKey = key;
        RepoLock.run(() -> {
            String head = git.head();
            if (!Objects.equals(head, req.expectedHead())) throw new ConflictException(head);
            GitRemoteCheck.Result r = GitRemoteCheck.inspect(workDir(), url, sshKey(), pinned, head);
            if (!r.reachable()) {
                throw violation(r.authFailed() ? REMOTE_AUTH : REMOTE_UNREACHABLE, "Remote " + url
                        + (r.authFailed() ? " odbija deploy ključ kontrolera" : " nije dostupan") + ": " + r.error());
            }
            if (!r.empty() && !r.containsHead()) {
                throw violation("REMOTE_DIVERGED", "Remote " + url + " ima povijest koja ne sadrži trenutni commit "
                        + head + ": koristi prazan repo ili kopiju trenutnog");
            }
            if (r.empty()) GitRemoteCheck.pushHead(workDir(), url, sshKey(), pinned, head);
            if (pinnedKey != null) {
                Path kh = keysDir.resolve("known_hosts");
                boolean known = KnownHosts.lookup(kh, u.getHost(), GitRemoteCheck.port(u)).stream()
                        .anyMatch(k -> org.apache.sshd.common.config.keys.KeyUtils.compareKeys(k, pinnedKey));
                if (!known) KnownHosts.add(kh, u.getHost(), GitRemoteCheck.port(u), pinnedKey);
            }
            writeStateUrl(url);
            audit.record(author, AUDIT_REMOTE, url, r.empty() ? "prazan remote, gurnut main " + head
                    : "remote sadrži " + head, null);
            return null;
        });
    }

    /** Izlaz iz procesa nakon odgovora; Docker ({@code restart: unless-stopped}) kontroler pokreće s novim remoteom. */
    public void requestRestart() {
        RESTART_REQUESTED.set(true);
        if (!exitOnRemoteChange) return;
        Thread.ofVirtual().name("spaas-remote-restart").start(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            LOG.info("Novi git remote: kontroler se zaustavlja radi ponovnog pokretanja");
            io.quarkus.runtime.Quarkus.asyncExit(0);
        });
    }

    /** Je li zatražen restart (za testove, koji ne izlaze iz procesa). */
    public static boolean restartRequested() {
        return RESTART_REQUESTED.get();
    }

    private void writeStateUrl(String url) {
        Path f = stateDir.resolve(GitStoreProducer.REPO_URL_FILE);
        try {
            Files.createDirectories(stateDir);
            Path tmp = Files.createTempFile(stateDir, "repo-url", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(tmp, url + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Zapis " + f + " nije uspio", e);
        }
    }

    private Path workDir() {
        return stateDir.resolve("repo");
    }

    private Path sshKey() {
        return keysDir.resolve("id_ed25519");
    }

    private static URIish parseUrl(String url) {
        try {
            return GitRemoteCheck.parse(url);
        } catch (IllegalArgumentException e) {
            throw violation("REMOTE_URL_INVALID", e.getMessage());
        }
    }

    private static PublicKey parseHostKey(String hostKey) {
        if (hostKey == null || !HOST_KEY.matcher(hostKey.strip()).matches()) {
            throw violation("REMOTE_HOST_KEY_INVALID", "Za SSH remote potreban je potvrđeni host ključ iz provjere");
        }
        try {
            return PublicKeyEntry.parsePublicKeyEntry(hostKey.strip()).resolvePublicKey(null, Map.of(),
                    PublicKeyEntryResolver.FAILING);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            throw violation("REMOTE_HOST_KEY_INVALID", "Host ključ nije ispravan javni SSH ključ");
        }
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }
}
