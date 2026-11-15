package net.slavus.spaas.setup;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.Quarkus;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import net.slavus.spaas.SpaasImages;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.auth.LoginService;
import net.slavus.spaas.auth.UserStore;
import net.slavus.spaas.caddy.CaddyApplier;
import net.slavus.spaas.caddy.DnsProviders;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.i18n.Languages;
import net.slavus.spaas.init.ClusterInit;
import net.slavus.spaas.init.InitOptions;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.node.SshKeys;
import net.slavus.spaas.node.SshNodeExecutor;
import net.slavus.spaas.repo.GitRemoteCheck;
import net.slavus.spaas.repo.GitStoreProducer;
import net.slavus.spaas.repo.NodeConfig;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Čarobnjak postavljanja ({@code /api/setup}): isti {@code init} kao u CLI-ju ({@link ClusterInit}), ali git host ključ
 * vrijedi tek nakon potvrde otiska (bez TOFU-a), a Caddy na edgeu dobiva DNS varijable i početni Caddyfile.
 *
 * <p>Redoslijed čuva ponovljivost: sve provjere (ulaz, pristup repou deploy ključem s potvrđenim host ključem, SSH na
 * edge, stanje Caddyja) i lozinka admina idu prije pusha; neuspjeh do tada ništa ne ostavlja u repou, pa se čarobnjak
 * može ponoviti istim tokenom. Nakon pusha neuspjeh pokretanja Caddyja ne ruši postavljanje (javlja se u odgovoru).
 * Zatim {@code <state-dir>/repo-url} (0600), {@code setup.done}, brisanje tokena iz {@code /apps/spaas/.env}, audit i
 * izlaz procesa (Docker ga ponovno pokreće u normalnom načinu).
 *
 * <p>Tajne (DNS vrijednosti, lozinka admina, token) ne idu u log, audit, odgovor, naredbe ni git: DNS vrijednosti idu
 * samo u {@code <base>/caddy/.env} (SSH {@code write}, stdin, 0600).
 *
 * <p>Proba git poslužitelja nije ograničena {@code ProbeGuard}-om (za razliku od Postavke → Klaster): tko ima token ima
 * i root na hostu (token je u {@code /apps/spaas/.env} 0600 i u ispisu instalacije), a repo je često na privatnoj mreži
 * koju još nema {@code cluster.yml} s {@code git.probeAllow}.
 */
@Singleton
public class SetupService {

    private static final Logger LOG = Logger.getLogger(SetupService.class);

    static final String AUDIT = "postavljanje";
    static final String CODE_RUNNING = "SETUP_RUNNING";
    static final String REPO_AUTH = "REPO_AUTH";
    static final String REPO_HAS_CLUSTER = "REPO_HAS_CLUSTER";
    static final String SETUP_FAILED = "SETUP_FAILED";
    static final String HOST_KEY_MISMATCH = "NODE_HOST_KEY_MISMATCH";
    static final String ADMIN = "admin";
    /** {@code .env} kontrolera na hostu (install.sh); token se iz nje briše nakon postavljanja. */
    static final String INSTALL_ENV = "/apps/spaas/.env";
    /** .env instalacije prije plana 13 (kontroler u /opt/spaas). */
    static final String LEGACY_INSTALL_ENV = "/opt/spaas/.env";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CADDY_TIMEOUT = Duration.ofSeconds(300);
    private static final Pattern EMAIL = Pattern.compile("^[A-Za-z0-9._%+\\-]+@[A-Za-z0-9.\\-]+\\.[A-Za-z]{2,}$");
    /** Vrijednost DNS varijable: vidljivi ASCII bez navodnika i obrnute kose crte (ide u .env kao {@code K='v'}). */
    private static final Pattern ENV_VALUE = Pattern.compile("^[\\x21-\\x7e&&[^'\"\\\\]]{1,512}$");

    public record DnsProviderInfo(String id, List<String> envKeys) {}

    /** {@code GET /api/setup}: javni ključ kontrolera (deploy ključ i authorized_keys), bazna putanja, adresa edgea. */
    public record SetupInfo(String sshPublicKey, String basePath, String edgeAddress, List<DnsProviderInfo> dnsProviders,
            String publicAddress) {}

    /** {@code hostKey}: kad je zadan (potvrđen otisak), provjerava se i pristup deploy ključem. */
    public record RepoProbeRequest(String repo, String hostKey) {}

    /** Host ključ i otisak SSH git poslužitelja; uz potvrđeni ključ i dostupnost ({@code reachable}, {@code authFailed}). */
    public record RepoProbe(String hostKey, String fingerprint, Boolean reachable, Boolean authFailed, String error) {}

    /**
     * {@code tls}: {@code dns} (zadano) ili {@code internal}; {@code dnsValues} samo za {@code dns}. {@code publicAddress}:
     * javna adresa edgea (WireGuard endpoint ostalih nodeova, {@code publicAddress} u {@code nodes/edge.yml}).
     */
    public record SetupRequest(String baseDomain, String acmeEmail, String tls, String dnsProvider,
            Map<String, String> dnsValues, String repo, String repoHostKey, String adminPassword, String language,
            String publicAddress) {}

    /** {@code caddy}: {@code started}, {@code skipped} (postojeći server) ili {@code failed} uz {@code caddyError}. */
    public record SetupDone(boolean restart, String caddy, String caddyError) {}

    /** Provjera remotea deploy ključem i potvrđenim host ključem (u testu zamjenjiva). */
    @FunctionalInterface
    interface RemoteCheck {
        GitRemoteCheck.Result check(Path workDir, String url, Path sshKey, String hostKey, boolean allowFile);
    }

    static final RemoteCheck REAL_REMOTE_CHECK = (workDir, url, sshKey, hostKey, allowFile) ->
            GitRemoteCheck.inspect(workDir, url, null, sshKey, hostKey, null, allowFile);

    /** Host ključ SSH poslužitelja: redak {@code <vrsta> <base64>} i otisak {@code SHA256:…}. */
    record HostKey(String line, String fingerprint) {}

    /** Dohvat host ključa bez prijave (git poslužitelj, edge). */
    @FunctionalInterface
    interface HostKeys {
        HostKey lookup(String host, int port);
    }

    static final HostKeys REAL_HOST_KEYS = (host, port) -> {
        PublicKey k = SshNodeExecutor.probeHostPublicKey(host, port);
        return new HostKey(PublicKeyEntry.toString(k), SshNodeExecutor.fingerprint(k));
    };

    /**
     * U testu zamjenjivo (MINA ključevi u Quarkus testu globalno registriraju EdDSA provider iz Quarkusova classloadera
     * i ruše obične testove u istom JVM-u, vidi testsupport/TestKeys).
     */
    HostKeys hostKeys = REAL_HOST_KEYS;
    RemoteCheck remoteCheck = REAL_REMOTE_CHECK;

    private final SetupState state;
    private final NodeExecutors executors;
    private final UserStore users;
    private final Audit audit;
    private final Path keysDir;
    private final boolean exitAfter;
    /** {@code file://} remote: samo izvan produkcije (razvoj, testovi). */
    private final boolean allowFileRemote;
    private final AtomicBoolean running = new AtomicBoolean();

    @Inject
    public SetupService(SetupState state, NodeExecutors executors, UserStore users, Audit audit,
            @ConfigProperty(name = "spaas.keys-dir") String keysDir,
            @ConfigProperty(name = "spaas.setup.exit", defaultValue = "true") boolean exitAfter) {
        this.state = state;
        this.executors = executors;
        this.users = users;
        this.audit = audit;
        this.keysDir = Path.of(keysDir);
        this.exitAfter = exitAfter;
        this.allowFileRemote = LaunchMode.current() != LaunchMode.NORMAL;
    }

    public SetupInfo info() {
        List<DnsProviderInfo> dns = DnsProviders.SUPPORTED.stream()
                .map(p -> new DnsProviderInfo(p.id(), p.envKeys())).toList();
        return new SetupInfo(publicKey(), state.basePath(), state.edgeAddress(), dns, state.publicAddress());
    }

    /**
     * Host ključ git poslužitelja (ništa se ne pamti). Uz {@code hostKey} (korisnik je potvrdio otisak) i provjera
     * pristupa deploy ključem kontrolera s točno tim ključem.
     *
     * @throws ValidationException {@code REMOTE_URL_INVALID}, {@code REMOTE_HOST_KEY_INVALID}
     */
    public RepoProbe probe(RepoProbeRequest req) {
        URIish u = parseRepo(req == null ? null : req.repo());
        String url = req.repo().strip();
        String hostKey = null;
        String fingerprint = null;
        if (GitRemoteCheck.isSsh(u)) {
            if (req.hostKey() == null || req.hostKey().isBlank()) {
                HostKey key;
                try {
                    key = hostKeys.lookup(u.getHost(), GitRemoteCheck.port(u));
                } catch (RuntimeException e) {
                    // bez teksta iznimke utičnice
                    return new RepoProbe(null, null, false, false, "Host ključ nije dohvaćen");
                }
                return new RepoProbe(key.line(), key.fingerprint(), null, null, null);
            }
            PublicKey confirmed = parseHostKey(req.hostKey());
            hostKey = PublicKeyEntry.toString(confirmed);
            fingerprint = SshNodeExecutor.fingerprint(confirmed);
        }
        // file:// (razvoj, testovi) nema host ključa: odmah provjera
        GitRemoteCheck.Result r = remoteCheck.check(workDir(), url, ensureKey(), hostKey, allowFileRemote);
        return new RepoProbe(hostKey, fingerprint, r.reachable(), r.authFailed(), r.error());
    }

    /**
     * Postavljanje klastera; vidi opis klase.
     *
     * @throws ValidationException 422: neispravan ulaz, {@code REPO_AUTH}, {@code REMOTE_UNREACHABLE},
     *     {@code REPO_HAS_CLUSTER}, {@code NODE_UNREACHABLE}, {@code SETUP_FAILED}
     * @throws SetupBusyException drugi zahtjev postavljanja je u tijeku
     */
    public SetupDone run(SetupRequest req) {
        Valid v = validate(req);
        if (!running.compareAndSet(false, true)) throw new SetupBusyException();
        try {
            // zahtjev koji je prošao provjeru dok je prethodni završavao: ništa (ni lozinka admina) se ne mijenja
            if (!state.required()) throw new SetupNotRequiredException();
            Path sshKey = ensureKey();
            GitRemoteCheck.Result r = remoteCheck.check(workDir(), v.repo(), sshKey, v.repoHostKey(), allowFileRemote);
            if (!r.reachable()) {
                throw violation(r.authFailed() ? REPO_AUTH : "REMOTE_UNREACHABLE", "Repo " + v.repo()
                        + (r.authFailed() ? " odbija deploy ključ kontrolera: dodaj ga u repo kao deploy key s pravom"
                                + " pisanja" : " nije dostupan") + ": " + r.error());
            }

            // edge je host ovog kontejnera (host.docker.internal): ključ koji ponudi mora biti jedan od ključeva iz
            // /etc/ssh hosta (install.sh, SPAAS_SETUP_EDGE_HOSTKEYS; bez TOFU-a); isti otisak ide u nodes/edge.yml
            HostKey edgeKey;
            try {
                edgeKey = hostKeys.lookup(state.edgeAddress(), state.edgePort());
            } catch (RuntimeException e) {
                throw violation("NODE_UNREACHABLE", "SSH na gateway (" + state.edgeAddress() + ":" + state.edgePort()
                        + ") nije dostupan: provjeri da sshd prima veze s Docker mreže");
            }
            if (!state.edgeHostKeys().contains(edgeKey.fingerprint())) {
                throw violation(HOST_KEY_MISMATCH, state.edgeHostKeys().isEmpty()
                        ? "Otisci host ključeva gatewaya nisu poznati (SPAAS_SETUP_EDGE_HOSTKEYS u /apps/spaas/.env upisuje"
                                + " install.sh): ključ " + edgeKey.fingerprint() + " se ne prihvaća bez provjere"
                        : "Gateway (" + state.edgeAddress() + ":" + state.edgePort() + ") je ponudio host ključ "
                                + edgeKey.fingerprint() + " koji nije među ključevima hosta ("
                                + String.join(", ", state.edgeHostKeys()) + ")");
            }
            NodeConfig edge = new NodeConfig(net.slavus.spaas.init.ClusterInit.EDGE, state.edgeAddress(), state.edgePort(), "root",
                    edgeKey.fingerprint(), null, null, null, NodeConfig.Mode.SSH, state.basePath());
            String caddyRoot = state.basePath() + "/caddy";
            boolean caddyOurs;
            try (NodeExecutor ex = executors.forConfig(edge)) {
                ExecResult ok = ex.exec("true", TIMEOUT);
                if (!ok.ok()) {
                    throw violation("NODE_UNREACHABLE", "SSH na gateway kao root ne radi: " + ok.stderr().strip()
                            + " (install.sh dodaje ključ kontrolera u /root/.ssh/authorized_keys)");
                }
                caddyOurs = caddyPrepared(ex, caddyRoot);
            } catch (ValidationException e) {
                throw e;
            } catch (RuntimeException e) {
                throw violation("NODE_UNREACHABLE", "SSH na gateway kao root ne radi: " + e.getMessage());
            }

            setAdminPassword(v.adminPassword());

            InitOptions opts = new InitOptions(v.baseDomain(), v.acmeEmail(), v.dnsProvider(), v.repo(),
                    state.edgeAddress(), state.edgePort(), v.internal(), state.basePath(), v.language(),
                    v.repoHostKey(), edgeKey.fingerprint(), state.edgeHostKeys(), null, v.publicAddress());
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            ClusterInit.Result init = ClusterInit.run(opts, keysDir, state.stateDir(), (h, p) -> {
                throw new IllegalStateException("host ključ " + h + ":" + p + " je već provjeren");
            }, new PrintStream(text, true, StandardCharsets.UTF_8));
            LOG.debugf("postavljanje: init: %s", text.toString(StandardCharsets.UTF_8));
            if (init.exit() != ClusterInit.EXIT_OK) {
                String code = switch (init.exit()) {
                    case ClusterInit.EXIT_REPO -> REPO_AUTH;
                    // i vlastiti klaster: postavljanje ne nastavlja na repou s klasterom (početni Caddyfile i ostalo
                    // bi falili); oporavak je ručni, poruka kaže zašto
                    case ClusterInit.EXIT_HAS_CLUSTER, ClusterInit.EXIT_OWN_CLUSTER -> REPO_HAS_CLUSTER;
                    default -> SETUP_FAILED;
                };
                throw violation(code, "Inicijalizacija klastera nije uspjela: " + init.error());
            }

            // repo je pushan: odavde postavljanje uvijek završava
            String caddy = "skipped";
            String caddyError = null;
            if (caddyOurs) {
                caddyError = startCaddy(edge, caddyRoot, v, init.caddyfile());
                caddy = caddyError == null ? "started" : "failed";
            }
            writeRepoUrl(v.repo());
            state.markDone();
            removeToken(edge);
            audit.record(ADMIN, AUDIT, v.baseDomain(), "repo " + v.repo() + ", commit " + init.commit() + ", tls "
                    + (v.internal() ? "internal" : "dns " + v.dnsProvider()) + ", caddy " + caddy, null);
            LOG.infof("Postavljanje klastera %s je gotovo (repo %s, caddy %s); kontroler se ponovno pokreće.",
                    v.baseDomain(), v.repo(), caddy);
            if (exitAfter) scheduleExit();
            return new SetupDone(true, caddy, caddyError);
        } finally {
            running.set(false);
        }
    }

    private record Valid(String baseDomain, String acmeEmail, boolean internal, String dnsProvider,
            Map<String, String> dnsValues, String repo, String repoHostKey, String adminPassword, String language,
            String publicAddress) {}

    private Valid validate(SetupRequest req) {
        if (req == null) throw new IllegalArgumentException("Nedostaje zahtjev postavljanja");
        List<Violation> v = new ArrayList<>();
        String base = req.baseDomain() == null ? "" : req.baseDomain().strip().toLowerCase(Locale.ROOT);
        if (!ComposeValidator.isValidDomain(base) || base.startsWith("*.")) {
            v.add(new Violation("BASE_DOMAIN_INVALID", null, "Bazna domena nije ispravno ime hosta"));
        }
        String email = req.acmeEmail() == null ? "" : req.acmeEmail().strip();
        if (!EMAIL.matcher(email).matches()) {
            v.add(new Violation("ACME_EMAIL_INVALID", null, "E-mail za ACME nije ispravan"));
        }
        String tls = req.tls() == null ? "dns" : req.tls();
        if (!tls.equals("dns") && !tls.equals("internal")) {
            throw new IllegalArgumentException("tls mora biti dns ili internal");
        }
        boolean internal = tls.equals("internal");
        String provider = null;
        Map<String, String> values = Map.of();
        if (!internal) {
            Optional<DnsProviders.Provider> p = DnsProviders.find(req.dnsProvider());
            if (p.isEmpty()) {
                v.add(new Violation("DNS_PROVIDER_UNSUPPORTED", null, "DNS provider nije podržan"));
            } else {
                provider = p.get().id();
                values = req.dnsValues() == null ? Map.of() : Map.copyOf(req.dnsValues());
                if (!values.keySet().equals(new HashSet<>(p.get().envKeys()))) {
                    v.add(new Violation("DNS_VALUES_INVALID", null, "Provider " + provider
                            + " traži točno varijable " + String.join(", ", p.get().envKeys())));
                } else {
                    for (String k : p.get().envKeys()) {
                        if (!ENV_VALUE.matcher(values.get(k)).matches()) {
                            // ime varijable, nikad vrijednost
                            v.add(new Violation("DNS_VALUES_INVALID", null, k + ": vrijednost je prazna,"
                                    + " preduga ili ima razmake, navodnike ili obrnutu kosu crtu"));
                        }
                    }
                }
            }
        }
        String repo = req.repo() == null ? "" : req.repo().strip();
        String hostKey = null;
        try {
            URIish u = parseRepo(repo);
            if (GitRemoteCheck.isSsh(u)) {
                hostKey = PublicKeyEntry.toString(parseHostKey(req.repoHostKey()));
            }
        } catch (ValidationException e) {
            v.addAll(e.violations());
        }
        String password = req.adminPassword();
        if (password == null || password.length() < LoginService.MIN_PASSWORD) {
            v.add(new Violation("PASSWORD_TOO_SHORT", null,
                    "Lozinka mora imati najmanje " + LoginService.MIN_PASSWORD + " znakova"));
        } else if (password.length() > LoginService.MAX_PASSWORD) {
            v.add(new Violation("PASSWORD_TOO_LONG", null, "Lozinka je predugačka"));
        }
        if (!Languages.isSupported(req.language())) {
            v.add(new Violation("LANG_UNKNOWN", null, "Nepoznat jezik (podržani: "
                    + String.join(", ", Languages.SUPPORTED) + ")"));
        }
        String publicAddress = req.publicAddress() == null ? "" : req.publicAddress().strip();
        if (!NodeConfig.isValidPublicAddress(publicAddress)) {
            v.add(new Violation("PUBLIC_ADDRESS_INVALID", null, "Javna adresa gatewaya mora biti IPv4 adresa ili ime hosta"
                    + " na kojem ga ostali nodeovi dosežu (ne host.docker.internal ni localhost)"));
        }
        if (!v.isEmpty()) throw new ValidationException(v);
        return new Valid(base, email, internal, provider, values, repo, hostKey, password, req.language(),
                publicAddress);
    }

    private URIish parseRepo(String url) {
        try {
            return GitRemoteCheck.parse(url, allowFileRemote);
        } catch (IllegalArgumentException e) {
            throw violation("REMOTE_URL_INVALID", e.getMessage());
        }
    }

    private static PublicKey parseHostKey(String hostKey) {
        if (hostKey != null && !hostKey.isBlank()) {
            try {
                return InitOptions.parseHostKey(hostKey);
            } catch (IllegalArgumentException e) {
                // ispod
            }
        }
        throw violation("REMOTE_HOST_KEY_INVALID", "Za SSH repo potreban je potvrđeni host ključ iz provjere");
    }

    /**
     * Je li {@code <base>/caddy} spaas Caddy koji je pripremio install.sh i koji još ne radi. Postojeći Caddy (drugi
     * image), Caddy koji već radi ili direktorij bez composea se ne diraju (put „Existing server“).
     */
    private static boolean caddyPrepared(NodeExecutor ex, String root) {
        Optional<byte[]> compose = ex.read(root + "/compose.yml");
        if (compose.isEmpty() || !CaddyApplier.isSpaasCaddy(compose.get())) return false;
        ExecResult ps = ex.exec("docker compose -f " + ComposeCmd.quote(root + "/compose.yml") + " ps -q", TIMEOUT);
        return ps.ok() && ps.stdout().isBlank();
    }

    /** {@code .env} (0600) s DNS varijablama, početni Caddyfile i {@code up -d}; vraća grešku ili null. */
    private static String startCaddy(NodeExecutor ex, String root, Valid v, String caddyfile) {
        // prefiks registryja za image Caddyja (${SPAAS_IMAGES_PREFIX:-…} u compose.yml), isti kao za kontroler i node
        StringBuilder env = new StringBuilder("SPAAS_IMAGES_PREFIX=" + SpaasImages.prefix() + "\n");
        for (Map.Entry<String, String> e : new java.util.TreeMap<>(v.dnsValues()).entrySet()) {
            env.append(e.getKey()).append("='").append(e.getValue()).append("'\n");
        }
        ex.write(root + "/.env", env.toString().getBytes(StandardCharsets.UTF_8), "0600");
        ex.write(root + "/conf/Caddyfile", caddyfile.getBytes(StandardCharsets.UTF_8), "0644");
        ExecResult up = ex.exec("docker compose -f " + ComposeCmd.quote(root + "/compose.yml") + " up -d",
                CADDY_TIMEOUT);
        if (up.ok()) return null;
        String why = (up.stderr() + " " + up.stdout()).strip();
        // greška Caddyja može citirati token (npr. cloudflare): vrijednosti se brišu iz poruke
        return CaddyApplier.redact(why.isEmpty() ? "docker compose up nije uspio (izlaz " + up.exitCode() + ")" : why,
                List.copyOf(v.dnsValues().values()));
    }

    private String startCaddy(NodeConfig edge, String root, Valid v, String caddyfile) {
        try (NodeExecutor ex = executors.forConfig(edge)) {
            String err = startCaddy(ex, root, v, caddyfile);
            if (err != null) LOG.warnf("Postavljanje: Caddy na gatewayu nije pokrenut: %s", err);
            return err;
        } catch (RuntimeException e) {
            String err = CaddyApplier.redact(String.valueOf(e.getMessage()), List.copyOf(v.dnsValues().values()));
            LOG.warnf("Postavljanje: Caddy na gatewayu nije pokrenut: %s", err);
            return err;
        }
    }

    /** Token postavljanja iz {@code /apps/spaas/.env} (po imenu varijable); neuspjeh samo u log (setup.done ga gasi). */
    private void removeToken(NodeConfig edge) {
        try (NodeExecutor ex = executors.forConfig(edge)) {
            ExecResult r = ex.exec("for f in " + INSTALL_ENV + " " + LEGACY_INSTALL_ENV
                    + "; do if [ -f \"$f\" ]; then sed -i '/^SPAAS_SETUP_TOKEN=/d' \"$f\"; fi; done", TIMEOUT);
            if (!r.ok()) LOG.warnf("Token postavljanja nije obrisan iz %s: %s", INSTALL_ENV, r.stderr().strip());
        } catch (RuntimeException e) {
            LOG.warnf("Token postavljanja nije obrisan iz %s: %s", INSTALL_ENV, e.getMessage());
        }
    }

    private void setAdminPassword(String password) {
        if (users.exists(ADMIN)) {
            users.setPassword(ADMIN, password.toCharArray());
        } else {
            users.create(ADMIN, password.toCharArray());
        }
    }

    private void writeRepoUrl(String url) {
        Path dir = state.stateDir();
        Path f = dir.resolve(GitStoreProducer.REPO_URL_FILE);
        try {
            Files.createDirectories(dir);
            Path tmp = Files.createTempFile(dir, "repo-url", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(tmp, url + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Zapis " + f + " nije uspio", e);
        }
    }

    private String publicKey() {
        // iz datoteke, bez kripto providera
        return SshKeys.publicOpenSsh(ensureKey());
    }

    /** SSH ključ kontrolera (install.sh ga stvara kroz {@code spaas keygen}; inače ovdje). */
    private Path ensureKey() {
        Path f = keysDir.resolve("id_ed25519");
        synchronized (this) {
            if (!Files.exists(f)) {
                try {
                    Files.createDirectories(keysDir);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                SshKeys.save(f, SshKeys.generateEd25519());
            }
        }
        return f;
    }

    private Path workDir() {
        return state.stateDir().resolve("repo");
    }

    /** Izlaz nakon odgovora: {@code restart: unless-stopped} ga podiže u normalnom načinu. */
    private static void scheduleExit() {
        Thread.ofVirtual().name("spaas-setup-restart").start(() -> {
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            Quarkus.asyncExit(0);
        });
    }

    private static ValidationException violation(String code, String message) {
        return new ValidationException(List.of(new Violation(code, null, message)));
    }

    /** Drugi zahtjev postavljanja dok prvi radi (409 {@code SETUP_RUNNING}). */
    public static final class SetupBusyException extends RuntimeException {
        public SetupBusyException() {
            super("Postavljanje je već u tijeku");
        }
    }

    /** Postavljanje je u međuvremenu završilo (404, kao da ruta ne postoji). */
    public static final class SetupNotRequiredException extends RuntimeException {
        public SetupNotRequiredException() {
            super("Postavljanje nije potrebno");
        }
    }
}
