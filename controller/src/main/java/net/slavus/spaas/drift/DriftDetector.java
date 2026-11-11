package net.slavus.spaas.drift;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.change.NodeExecutors;
import net.slavus.spaas.deploy.ComposeCmd;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import net.slavus.spaas.secrets.AgeCrypto;
import net.slavus.spaas.secrets.EnvEntry;
import net.slavus.spaas.secrets.EnvFile;

/** Uspoređuje datoteke servisa na nodeovima s onima u gitu (jedan {@code sha256sum} po servisu). */
public final class DriftDetector {

    static final String MISSING = "datoteka nedostaje na nodeu";
    static final String ENCRYPTED_DIFFERS = "datoteka se razlikuje; sadrži tajne pa se razlika ne prikazuje";
    static final String LINE_ENDINGS_ONLY = "~ (samo prijelomi redaka)";
    static final String SECRET = " (tajna)";
    static final String QUOTING_CHANGES_MEANING = " (navodnici mijenjaju tumačenje)";
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private DriftDetector() {}

    /** Rezultat provjere: pronađeni driftovi i greške po servisu (hrvatski tekst) za servise koji se nisu mogli provjeriti. */
    public record Result(List<Drift> drifts, Map<String, String> errors) {}

    /** Kao {@link #checkAll}, ali baca prvu grešku umjesto da je vrati. */
    public static List<Drift> check(ClusterState s, NodeExecutors ex, AgeCrypto age, String identity) {
        Result r = checkAll(s, ex, age, identity);
        if (!r.errors().isEmpty()) {
            throw new IllegalStateException(String.join("; ", r.errors().values()));
        }
        return r.drifts();
    }

    /** Servisi bez compose.yml se preskaču. Greška na jednom servisu/nodeu ne prekida provjeru ostalih. */
    public static Result checkAll(ClusterState s, NodeExecutors ex, AgeCrypto age, String identity) {
        return checkAll(s, ex, age, identity, svc -> false);
    }

    /** Kao {@link #checkAll(ClusterState, NodeExecutors, AgeCrypto, String)}; servisi iz {@code skip} se ne čitaju. */
    public static Result checkAll(ClusterState s, NodeExecutors ex, AgeCrypto age, String identity,
            Predicate<String> skip) {
        List<Drift> out = new ArrayList<>();
        Map<String, String> errors = new LinkedHashMap<>();
        // node na koji se u ovoj provjeri nije moglo spojiti: ostali njegovi servisi se ne pokušavaju (timeout po
        // servisu bi provjeru produljio za svaki servis nedostupnog noda)
        Map<String, String> unreachable = new LinkedHashMap<>();
        for (Map.Entry<String, ServiceSpec> e : s.services().entrySet()) {
            String svc = e.getKey();
            ServiceSpec spec = e.getValue();
            byte[] compose = s.compose(svc);
            NodeConfig node = s.nodes().get(spec.node());
            boolean adopted = ComposeCmd.isAdopted(spec);
            if ((compose == null && !adopted) || node == null || skip.test(svc)) {
                continue;
            }
            if (unreachable.containsKey(spec.node())) {
                errors.put(svc, "Provjera servisa " + svc + " preskočena: node " + spec.node() + " nedostupan ("
                        + unreachable.get(spec.node()) + ")");
                continue;
            }
            NodeExecutor opened;
            try {
                opened = ex.forNode(spec.node());
            } catch (RuntimeException ex2) {
                unreachable.put(spec.node(), String.valueOf(ex2.getMessage()));
                errors.put(svc, "Provjera servisa " + svc + " na nodeu " + spec.node() + " nije uspjela: "
                        + ex2.getMessage());
                continue;
            }
            try {
                try (NodeExecutor nx = opened) {
                    String diff = adopted
                            ? adoptedDiff(nx, s, svc, spec.adoption(), age, identity)
                            : diff(nx, node.basePath() + "/" + svc + "/",
                                    new Expected(compose, s.appYml(svc), s.env(svc, age, identity)));
                    if (!diff.isEmpty()) {
                        out.add(new Drift(svc, spec.node(), Instant.now(), diff));
                    }
                }
            } catch (RuntimeException ex2) {
                errors.put(svc, "Provjera servisa " + svc + " na nodeu " + spec.node() + " nije uspjela: "
                        + ex2.getMessage());
            }
        }
        return new Result(out, errors);
    }

    private record Expected(byte[] compose, byte[] app, EnvFile env) {}

    private static String diff(NodeExecutor nx, String dir, Expected expected) {
        String compose = dir + "compose.yml";
        String app = dir + "app.yml";
        String env = dir + ".env";
        ExecResult r = nx.exec("sha256sum " + quote(compose) + " " + quote(app) + " " + quote(env), TIMEOUT);
        Map<String, String> actual = parseSums(r.stdout());

        byte[] expectedEnv = expected.env().serialize();
        StringBuilder out = new StringBuilder();
        if (differs(actual, compose, expected.compose())) {
            section(out, "compose.yml", textDiff(nx, compose, "compose.yml", expected.compose()));
        }
        if (differs(actual, app, expected.app())) {
            section(out, "app.yml", textDiff(nx, app, "app.yml", expected.app()));
        }
        if (differs(actual, env, expectedEnv)) {
            // drugačiji bajtovi s istim ključevima i vrijednostima (redoslijed, navodnici, CRLF) nisu drift
            String body = envDiff(nx, env, expected.env());
            if (!body.isEmpty()) {
                section(out, ".env", body);
            }
        }
        return out.toString();
    }

    /**
     * Preuzeti servis: {@code sourceDir/<svaka compose datoteka>} prema {@code services/<svc>/source/<ime>} i
     * {@code sourceDir/.env} prema dešifriranom {@code source/.env.age}. .env se uspoređuje po ključevima i
     * vrijednostima (oba tolerantno parsirana), pa sam oblik zapisa nije drift; nema ga ni kad .env nema nigdje.
     */
    private static String adoptedDiff(NodeExecutor nx, ClusterState s, String svc, ServiceSpec.Adoption a,
            AgeCrypto age, String identity) {
        String dir = a.sourceDir();
        List<String> files = a.composeFiles() == null ? List.of() : a.composeFiles();
        StringBuilder out = new StringBuilder();
        if (!files.isEmpty()) {
            String args = files.stream().map(f -> quote(dir + "/" + f)).collect(Collectors.joining(" "));
            Map<String, String> actual = parseSums(nx.exec("sha256sum " + args, TIMEOUT).stdout());
            for (String f : files) {
                String path = dir + "/" + f;
                byte[] expected = s.adoptedSource(svc, f, age, identity);
                if (differs(actual, path, expected)) {
                    // datoteka s tajnama: razlika bi otkrila vrijednosti (drift se sprema i prikazuje)
                    section(out, f, !s.adoptedSourceEncrypted(svc, f) ? textDiff(nx, path, f, expected)
                            : (actual.containsKey(path) ? ENCRYPTED_DIFFERS : MISSING) + "\n");
                }
            }
        }
        Optional<EnvFile> gitEnv = s.adoptedEnv(svc, age, identity);
        Optional<byte[]> nodeEnv = nx.read(dir + "/.env");
        if (nodeEnv.isEmpty()) {
            if (gitEnv.isPresent()) {
                section(out, ".env", MISSING + "\n");
            }
        } else {
            String keys = keyLines(EnvFile.parseLenient(nodeEnv.get(), true), gitEnv.orElse(new EnvFile(List.of())));
            if (!keys.isEmpty()) {
                section(out, ".env", keys);
            }
        }
        return out.toString();
    }

    static void section(StringBuilder out, String name, String body) {
        out.append("=== ").append(name).append(" ===\n").append(body);
        if (!body.endsWith("\n")) {
            out.append('\n');
        }
    }

    private static boolean differs(Map<String, String> actual, String path, byte[] expected) {
        if (expected == null) {
            return actual.containsKey(path);
        }
        return !sha256(expected).equals(actual.get(path));
    }

    /** Redovi {@code <hex>  <putanja>}; ostalo (greške) se ignorira, jer nedostajuća datoteka nema redak. */
    static Map<String, String> parseSums(String stdout) {
        Map<String, String> out = new HashMap<>();
        for (String line : stdout.split("\n")) {
            int sep = line.indexOf("  ");
            if (sep > 0) {
                out.put(line.substring(sep + 2).strip(), line.substring(0, sep).strip());
            }
        }
        return out;
    }

    private static String textDiff(NodeExecutor nx, String path, String label, byte[] expected) {
        Optional<byte[]> actual = nx.read(path);
        if (actual.isEmpty()) {
            return MISSING + "\n";
        }
        return unified(label, expected, actual.get());
    }

    /** Unified diff gita ({@code expected}) prema nodeu ({@code actual}) s 3 retka konteksta. */
    static String unified(String label, byte[] expected, byte[] actual) {
        List<String> a = lines(expected == null ? new byte[0] : expected);
        List<String> b = lines(actual);
        List<String> unified = UnifiedDiffUtils.generateUnifiedDiff(label, label, a, DiffUtils.diff(a, b), 3);
        if (unified.isEmpty()) {
            // isti redovi, a bajtovi se razlikuju: CRLF ili (ne)postojeći zadnji prijelom retka
            return LINE_ENDINGS_ONLY + "\n";
        }
        return String.join("\n", unified) + "\n";
    }

    private static List<String> lines(byte[] bytes) {
        return new String(bytes, StandardCharsets.UTF_8).lines().toList();
    }

    /** Samo ključevi, nikad vrijednosti: {@code ~} promijenjen, {@code +} samo na nodeu, {@code -} samo u gitu. */
    private static String envDiff(NodeExecutor nx, String path, EnvFile expected) {
        Optional<byte[]> actual = nx.read(path);
        if (actual.isEmpty()) {
            return MISSING + "\n";
        }
        EnvFile.LenientResult parsed;
        try {
            parsed = EnvFile.parseLenient(actual.get(), true);
        } catch (RuntimeException e) {
            return ".env nije moguće parsirati\n";
        }
        StringBuilder out = new StringBuilder(keyLines(parsed, expected));
        parsed.skipped().forEach(msg -> out.append("! ").append(msg).append('\n'));
        return out.toString();
    }

    /**
     * Jedan redak po promijenjenom ključu; prazno ako su ključevi i vrijednosti isti, a navodnici na nodeu znače isto
     * kao oni koje spaas zapisuje u git ({@link EnvFile#sameMeaning}). Inače (npr. {@code A='${X}'} prema
     * {@code A="${X}"}) ključ dobiva {@code (navodnici mijenjaju tumačenje)}. Tajni ključ (iz imena ili oznake
     * {@code # spaas:secret} u gitu ili na nodeu) dobiva {@code (tajna)}.
     */
    private static String keyLines(EnvFile.LenientResult parsedNode, EnvFile expected) {
        EnvFile node = parsedNode.env();
        Set<String> changed = new java.util.TreeSet<>(node.changedKeys(expected));
        for (EnvEntry e : node.entries()) {
            String q = parsedNode.quoting().get(e.key());
            if (q != null && !changed.contains(e.key())
                    && !EnvFile.sameMeaning(e.value(), q, EnvFile.storedQuoting(e.value()))) {
                changed.add(e.key());
            }
        }
        Map<String, String> mine = new HashMap<>();
        node.entries().forEach((EnvEntry e) -> mine.put(e.key(), e.value()));
        Map<String, String> git = new HashMap<>();
        expected.entries().forEach((EnvEntry e) -> git.put(e.key(), e.value()));

        StringBuilder out = new StringBuilder();
        for (String key : changed) {
            String mark = !git.containsKey(key) ? "+" : !mine.containsKey(key) ? "-" : "~";
            out.append(mark).append(' ').append(key);
            if (expected.isSecret(key) || node.isSecret(key)) {
                out.append(SECRET);
            }
            if (Objects.equals(mine.get(key), git.get(key))) {
                out.append(QUOTING_CHANGES_MEANING);
            }
            out.append('\n');
        }
        return out.toString();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
