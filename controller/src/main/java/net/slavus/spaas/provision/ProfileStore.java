package net.slavus.spaas.provision;

import net.slavus.spaas.Mappers;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import net.slavus.spaas.change.ClusterState;
import net.slavus.spaas.repo.IpCidr;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.RepoPaths;
import net.slavus.spaas.repo.ServiceName;

/**
 * Profili iz repoa ({@code profiles/<ime>.yml}) s ugrađenima kao zamjenom: ako profila nema u repou (npr. repo
 * stvoren prije plana 4), koristi se ugrađeni klasni resurs {@code profiles/<ime>.yml}. Shema je opisana u
 * {@link Profile}; svaki profil se prije upotrebe strogo provjerava ({@link #validate}).
 */
public final class ProfileStore {

    public static final String BASE = "base";
    public static final String EDGE = "edge";
    /** Ugrađeni profili (spec 13), redom kojim ih init upisuje. */
    public static final List<String> BUILTIN = List.of(BASE, "tools", EDGE, "db", "small");
    /** Direktorij profila u repou. */
    public static final String DIR = RepoPaths.profilesDir();
    /** Prefiks putanje hookova u repou. */
    public static final String HOOKS_PREFIX = DIR + "/hooks/";

    private static final ObjectMapper MAPPER = Mappers.yamlBuilder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    static final Pattern PACKAGE = Pattern.compile("^[a-z0-9][a-z0-9.+_-]*$");
    static final Pattern PORT_PROTO = Pattern.compile("^([0-9]{1,5})/(tcp|udp)$");
    static final Pattern CONF_KEY = Pattern.compile("^[A-Za-z][A-Za-z0-9]*$");
    static final Pattern SYSCTL_KEY = Pattern.compile("^[a-z0-9_]+(\\.[A-Za-z0-9_-]+)+$");
    static final Pattern SAFE_VALUE = Pattern.compile("^[A-Za-z0-9 ._:/,@+=-]+$");
    static final Pattern F2B_TIME = Pattern.compile("^-?[0-9]+[smhdw]?$");
    static final Pattern MODE = Pattern.compile("^[0-7]{3,4}$");
    static final Pattern WORD = Pattern.compile("^[A-Za-z0-9_+/-]+$");
    static final Pattern MOUNT_OPTION = Pattern.compile("^[a-z][a-z0-9_]*(=[A-Za-z0-9_]+)?$");
    private static final Pattern HOOK = Pattern.compile("^" + HOOKS_PREFIX + "[A-Za-z0-9_-][A-Za-z0-9._-]*$");
    static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([^}]*)}}");
    private static final Set<String> PLACEHOLDERS = Set.of(Profile.NODE, Profile.BASE_PATH, Profile.WG_SUBNET);
    /**
     * sshd direktive koje profil ne smije postaviti (mijenjaju opseg drop-ina ili način prijave, ili port i adresu
     * na kojima sshd sluša, pa bi vatrozid mogao zaključati pristup), malim slovima.
     */
    static final Set<String> FORBIDDEN_SSHD = Set.of("match", "include", "authorizedkeyscommand",
            "authorizedkeyscommanduser", "forcecommand", "port", "listenaddress");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final List<String> FILE_ROOTS = List.of("/etc/", "/usr/local/", "/root/");

    private ProfileStore() {}

    /** Kršenje sheme; {@code path} je putanja ključa (npr. {@code firewall.allow[1]}), prazna za cijeli YAML. */
    public record Violation(String path, String message) {}

    /** Repo putanja profila. */
    public static String repoPath(String name) {
        if (!ServiceName.isValid(name)) throw new IllegalArgumentException("Neispravno ime profila: " + name);
        return DIR + "/" + name + ".yml";
    }

    /** Doslovni YAML ugrađenog profila. */
    public static byte[] builtinYaml(String name) {
        if (!BUILTIN.contains(name)) throw new IllegalArgumentException("Nije ugrađeni profil: " + name);
        try (InputStream in = ProfileStore.class.getResourceAsStream("/" + repoPath(name))) {
            if (in == null) throw new IllegalStateException("Nedostaje ugrađeni profil " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Profile builtin(String name) {
        return parse(name, builtinYaml(name));
    }

    /** Ugrađeni profili po repo putanji, za upis u repo pri initu. */
    public static Map<String, byte[]> builtinRepoFiles() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        for (String name : BUILTIN) files.put(repoPath(name), builtinYaml(name));
        return files;
    }

    /**
     * Profil iz repoa ili, ako ga u repou nema, ugrađeni. Baca {@link IllegalArgumentException} za nepoznat profil i
     * {@link IllegalStateException} ako profil u repou ne odgovara shemi.
     */
    public static Profile load(ClusterState state, String name) {
        String path = repoPath(name);
        byte[] yaml = state.profileYaml(name);
        if (yaml == null) {
            if (!BUILTIN.contains(name)) throw new IllegalArgumentException("Nepoznat profil: " + name);
            return builtin(name);
        }
        try {
            return parse(name, yaml);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Neispravan profil " + path + ": " + e.getMessage(), e);
        }
    }

    /**
     * Spojeni profil noda: {@code base} prvi, zatim {@code edge} za edge node, zatim profili iz
     * {@code nodes/<n>.yml} redom (bez ponavljanja), a na kraju {@code extraPackages} i {@code hook} noda.
     */
    public static Profile forNode(ClusterState state, NodeConfig node) {
        List<String> names = new ArrayList<>();
        names.add(BASE);
        if (node.name() != null && node.name().equals(state.cluster().edgeNode())) names.add(EDGE);
        if (node.profiles() != null) {
            for (String n : node.profiles()) {
                if (!names.contains(n)) names.add(n);
            }
        }
        List<Profile> profiles = new ArrayList<>();
        for (String n : names) profiles.add(load(state, n));

        List<String> extra = node.extraPackages() == null ? List.of() : node.extraPackages();
        for (String pkg : extra) {
            if (pkg == null || !PACKAGE.matcher(pkg).matches()) {
                throw new IllegalStateException("Neispravan paket u extraPackages noda " + node.name() + ": " + pkg);
            }
        }
        if (node.hook() != null && !validHook(node.hook())) {
            throw new IllegalStateException("Hook noda " + node.name() + " mora biti datoteka ispod "
                    + HOOKS_PREFIX + ": " + node.hook());
        }
        if (!extra.isEmpty() || node.hook() != null) {
            profiles.add(new Profile(null, new Profile.Packages(extra, null, null), null, null, null, null, null,
                    null, null, null, null, node.hook() == null ? null : List.of(node.hook()), null, null, null, null,
                    null, null, null));
        }
        return ProfileMerger.merge(profiles);
    }

    /** Parsira i provjerava profil; baca {@link IllegalArgumentException} s popisom kršenja. */
    public static Profile parse(String name, byte[] yaml) {
        List<Violation> violations = validate(yaml);
        if (!violations.isEmpty()) {
            throw new IllegalArgumentException(violations.stream()
                    .map(v -> v.path().isEmpty() ? v.message() : v.path() + ": " + v.message())
                    .collect(Collectors.joining("; ")));
        }
        Profile p;
        try {
            JsonNode tree = MAPPER.readTree(yaml);
            p = tree == null || tree.isMissingNode() || tree.isNull()
                    ? MAPPER.readValue("{}", Profile.class)
                    : MAPPER.treeToValue(tree, Profile.class);
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalArgumentException(firstLine(e.getMessage()), e);
        }
        if (p.name() != null && !p.name().equals(name)) {
            throw new IllegalArgumentException("name (" + p.name() + ") nije jednak imenu datoteke (" + name + ")");
        }
        return p.withName(name);
    }

    /** Provjera YAML-a profila prema shemi iz {@link Profile}; prazan popis znači da je profil ispravan. */
    public static List<Violation> validate(byte[] yaml) {
        List<Violation> out = new ArrayList<>();
        JsonNode root;
        try {
            root = MAPPER.readTree(yaml);
        } catch (tools.jackson.core.JacksonException e) {
            out.add(new Violation("", "Neispravan YAML: " + firstLine(e.getMessage())));
            return out;
        }
        if (root == null || root.isMissingNode() || root.isNull()) return out;
        if (!root.isObject()) {
            out.add(new Violation("", "Profil mora biti YAML mapa"));
            return out;
        }
        new Validator(out).profile(root);
        return out;
    }

    /** Putanja datoteke profila ({@code files[].path}): apsolutna, ispod /etc, /usr/local ili /root, bez '..'. */
    static boolean validFilePath(String path) {
        return path != null && Validator.validFilePath(path);
    }

    static boolean validHook(String path) {
        return path != null && HOOK.matcher(path).matches();
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int nl = s.indexOf('\n');
        return nl < 0 ? s : s.substring(0, nl);
    }

    /** Obilazak stabla YAML-a: svaki ključ mora biti poznat, a vrijednost odgovarajuća. */
    private static final class Validator {

        private final List<Violation> out;

        Validator(List<Violation> out) {
            this.out = out;
        }

        private void add(String path, String message) {
            out.add(new Violation(path, message));
        }

        void profile(JsonNode root) {
            Map<String, BiConsumer<String, JsonNode>> keys = new LinkedHashMap<>();
            keys.put("name", (p, n) -> {
                if (text(p, n) && !ServiceName.isValid(n.asString(""))) add(p, "Neispravno ime profila");
            });
            keys.put("description", (p, n) -> {
                if (text(p, n) && CONTROL.matcher(n.asString("")).find()) {
                    add(p, "Mora biti jedan redak bez kontrolnih znakova");
                }
            });
            keys.put("packages", (p, n) -> object(p, n, Map.of(
                    "common", this::packages, "rhel", this::packages, "debian", this::packages)));
            keys.put("dockerDaemon", (p, n) -> {
                if (!n.isObject()) add(p, "Mora biti mapa (sadržaj daemon.json)");
            });
            keys.put("sshd", this::sshd);
            keys.put("fail2ban", (p, n) -> object(p, n, Map.of(
                    "backend", (p2, n2) -> oneOf(p2, n2, "systemd", "auto"),
                    "sshd", this::jail,
                    "recidive", this::bool,
                    "ignoreip", (p2, n2) -> eachText(p2, n2, (p3, s) -> {
                        if (!s.equals(Profile.WG_SUBNET) && !s.equals(Profile.ADMIN_IPS) && !IpCidr.isValid(s)) {
                            add(p3, "Mora biti IP adresa, CIDR, " + Profile.WG_SUBNET + " ili " + Profile.ADMIN_IPS
                                    + ": " + s);
                        }
                    }))));
            keys.put("firewall", (p, n) -> object(p, n, Map.of(
                    "policy", (p2, n2) -> oneOf(p2, n2, "deny", "allow"),
                    "allow", (p2, n2) -> eachText(p2, n2, this::portProto))));
            keys.put("sysctl", (p, n) -> flatMap(p, n, SYSCTL_KEY));
            keys.put("journald", (p, n) -> flatMap(p, n, CONF_KEY));
            keys.put("autoUpdates", (p, n) -> oneOf(p, n, "security", "off"));
            keys.put("zram", (p, n) -> object(p, n, Map.of("percent", (p2, n2) -> {
                if (!n2.isInt() || n2.asInt(0) < 1 || n2.asInt(0) > 100) add(p2, "Mora biti cijeli broj od 1 do 100");
            })));
            keys.put("timezone", (p, n) -> pattern(p, n, WORD));
            keys.put("timeSync", (p, n) -> oneOf(p, n, "chrony"));
            keys.put("selinux", (p, n) -> oneOf(p, n, "enforcing", "permissive"));
            keys.put("rootShell", (p, n) -> pattern(p, n, PACKAGE));
            keys.put("transparentHugepages", (p, n) -> oneOf(p, n, "always", "madvise", "never"));
            keys.put("basePathMountOptions", (p, n) -> eachText(p, n, (p2, s) -> {
                if (!MOUNT_OPTION.matcher(s).matches()) add(p2, "Neispravna opcija mounta: " + s);
            }));
            keys.put("files", this::files);
            keys.put("hooks", (p, n) -> eachText(p, n, (p2, s) -> {
                if (!validHook(s)) add(p2, "Hook mora biti datoteka ispod " + HOOKS_PREFIX + ": " + s);
            }));
            object("", root, keys);
        }

        /** Mapa s poznatim ključevima; nepoznati ključ je kršenje. */
        private void object(String path, JsonNode n, Map<String, BiConsumer<String, JsonNode>> keys) {
            if (!n.isObject()) {
                add(path, "Mora biti mapa");
                return;
            }
            for (var e : n.properties()) {
                String p = path.isEmpty() ? e.getKey() : path + "." + e.getKey();
                var check = keys.get(e.getKey());
                if (check == null) {
                    add(p, "Nepoznat ključ (dopušteni: " + String.join(", ", new TreeSet<>(keys.keySet())) + ")");
                } else if (!e.getValue().isNull()) {
                    check.accept(p, e.getValue());
                }
            }
        }

        /** Mapa ključ: vrijednost koja ide u konfiguracijsku datoteku (sshd, sysctl, journald). */
        private void flatMap(String path, JsonNode n, Pattern key) {
            if (!n.isObject()) {
                add(path, "Mora biti mapa");
                return;
            }
            for (var e : n.properties()) {
                String p = path + "." + e.getKey();
                JsonNode v = e.getValue();
                if (!key.matcher(e.getKey()).matches()) add(p, "Neispravan ključ");
                if (v.isBoolean()) {
                    add(p, "Vrijednost mora biti tekst ili broj (stavi je u navodnike, npr. \"no\")");
                } else if (!(v.isTextual() || v.isNumber()) || !SAFE_VALUE.matcher(v.asString("")).matches()) {
                    add(p, "Neispravna vrijednost (dopuštena su slova, brojke, razmak i ._:/,@+=-)");
                }
            }
        }

        /** sshd: ključevi bez obzira na velika slova (kao sshd), bez opasnih direktiva i bez ponavljanja. */
        private void sshd(String path, JsonNode n) {
            flatMap(path, n, CONF_KEY);
            if (!n.isObject()) return;
            Set<String> seen = new HashSet<>();
            for (var e : n.properties()) {
                String lower = e.getKey().toLowerCase(Locale.ROOT);
                String p = path + "." + e.getKey();
                if (FORBIDDEN_SSHD.contains(lower)) {
                    add(p, "Direktiva nije dopuštena u profilu");
                } else if (!seen.add(lower)) {
                    add(p, "Ponovljena direktiva (sshd ne razlikuje velika i mala slova)");
                }
            }
        }

        private void jail(String path, JsonNode n) {
            object(path, n, Map.of(
                    "maxretry", (p, v) -> {
                        if (!v.isInt() || v.asInt(0) < 1) add(p, "Mora biti pozitivan cijeli broj");
                    },
                    "findtime", (p, v) -> pattern(p, v, F2B_TIME),
                    "bantime", (p, v) -> pattern(p, v, F2B_TIME),
                    "bantimeIncrement", this::bool,
                    "maxtime", (p, v) -> pattern(p, v, F2B_TIME)));
        }

        private void files(String path, JsonNode n) {
            if (!n.isArray()) {
                add(path, "Mora biti popis");
                return;
            }
            for (int i = 0; i < n.size(); i++) {
                String p = path + "[" + i + "]";
                JsonNode f = n.get(i);
                object(p, f, Map.of(
                        "path", (p2, v) -> {
                            if (text(p2, v) && !validFilePath(v.asString(""))) {
                                add(p2, "Putanja mora biti apsolutna, bez '..', ispod /etc, /usr/local ili /root: "
                                        + v.asString(""));
                            }
                        },
                        "mode", (p2, v) -> pattern(p2, v, MODE),
                        "content", (p2, v) -> {
                            if (text(p2, v)) placeholders(p2, v.asString(""));
                        }));
                if (f.isObject()) {
                    for (String required : List.of("path", "content")) {
                        if (!f.hasNonNull(required)) add(p + "." + required, "Obavezno");
                    }
                }
            }
        }

        static boolean validFilePath(String s) {
            if (FILE_ROOTS.stream().noneMatch(s::startsWith)) return false;
            if (!s.matches("^[A-Za-z0-9._/@+-]+$") || s.endsWith("/")) return false;
            for (String part : s.substring(1).split("/")) {
                if (part.isEmpty() || part.equals(".") || part.equals("..")) return false;
            }
            return true;
        }

        private void placeholders(String path, String s) {
            Matcher m = PLACEHOLDER.matcher(s);
            while (m.find()) {
                if (!PLACEHOLDERS.contains(m.group())) {
                    add(path, "Nepoznata oznaka " + m.group() + " (dopuštene: " + Profile.NODE + ", "
                            + Profile.BASE_PATH + ", " + Profile.WG_SUBNET + ")");
                }
            }
        }

        private void packages(String path, JsonNode n) {
            eachText(path, n, (p, s) -> {
                if (!PACKAGE.matcher(s).matches()) add(p, "Neispravno ime paketa: " + s);
            });
        }

        private void portProto(String path, String s) {
            Matcher m = PORT_PROTO.matcher(s);
            if (!m.matches()) {
                add(path, "Mora biti port/protokol (tcp ili udp), npr. 443/tcp: " + s);
                return;
            }
            int port = Integer.parseInt(m.group(1));
            if (port < 1 || port > 65535) add(path, "Port mora biti od 1 do 65535: " + s);
        }

        private void eachText(String path, JsonNode n, BiConsumer<String, String> check) {
            if (!n.isArray()) {
                add(path, "Mora biti popis");
                return;
            }
            for (int i = 0; i < n.size(); i++) {
                String p = path + "[" + i + "]";
                if (text(p, n.get(i))) check.accept(p, n.get(i).asString(""));
            }
        }

        private boolean text(String path, JsonNode n) {
            if (n.isTextual()) return true;
            add(path, "Mora biti tekst");
            return false;
        }

        private void bool(String path, JsonNode n) {
            if (!n.isBoolean()) add(path, "Mora biti true ili false");
        }

        private void pattern(String path, JsonNode n, Pattern p) {
            if (text(path, n) && !p.matcher(n.asString("")).matches()) add(path, "Neispravna vrijednost: " + n.asString(""));
        }

        private void oneOf(String path, JsonNode n, String... allowed) {
            if (!n.isTextual() || !List.of(allowed).contains(n.asString(""))) {
                add(path, "Dopušteno: " + String.join(", ", allowed)
                        + (n.isBoolean() ? " (stavi vrijednost u navodnike)" : ""));
            }
        }
    }
}
