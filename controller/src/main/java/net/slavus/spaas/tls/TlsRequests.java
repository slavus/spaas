package net.slavus.spaas.tls;

import net.slavus.spaas.Mappers;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ServiceSpec;

/**
 * Labele {@code spaas.tls.*} kontejnera (plan 12): {@code spaas.tls.name} (imena odvojena zarezom),
 * {@code spaas.tls.format} ({@code pem} | {@code combined} | {@code pkcs12}, zadano {@code pem}),
 * {@code spaas.tls.dir} (putanja u kontejneru na koju je montiran {@code ./_data/certs/<prvo ime>}) i
 * {@code spaas.tls.reload} (argv kao JSON lista za {@code docker compose exec -T <kontejner>}).
 *
 * <p>Dopuštena imena: domena servisa, njezine poddomene i SNI imena L4 ruta servisa; {@code *.<domena servisa>}
 * samo uz DNS providera (wildcard traži DNS-01).
 */
public final class TlsRequests {

    public static final String NAME = "spaas.tls.name";
    public static final String FORMAT = "spaas.tls.format";
    public static final String DIR = "spaas.tls.dir";
    public static final String RELOAD = "spaas.tls.reload";
    static final String OWNER = "spaas.owner";

    static final String NAME_FOREIGN = "TLS_NAME_FOREIGN";
    static final String WILDCARD_NEEDS_DNS = "TLS_WILDCARD_NEEDS_DNS";
    static final String CERTS_EXPOSED = "TLS_CERTS_EXPOSED";

    /** Direktorij certifikata pod {@code _data} (isključen iz backupa). */
    public static final String CERTS_DIR = "certs";

    private static final ObjectMapper JSON = Mappers.json();
    /** Riječ reload naredbe: bez znakova koje ljuska tumači (isto kao riječi hooka u {@code CatalogPolicy}). */
    private static final Pattern WORD = Pattern.compile("[A-Za-z0-9._:/=@%+,-]+");
    private static final Pattern CONTAINER_PATH = Pattern.compile("^/[A-Za-z0-9._/-]*$");

    private TlsRequests() {}

    /**
     * Zahtjevi kontejnera s labelom {@code spaas.tls.name}; neispravan format je {@code null}, a neispravan reload
     * prazan popis (pravila provjerava {@link #check}).
     */
    public static List<TlsRequest> parse(ComposeFile c) {
        List<TlsRequest> out = new ArrayList<>();
        for (String k : c.containers()) {
            Map<String, String> l = c.labels(k);
            if (l.get(NAME) == null) continue;
            List<String> reload = reload(l.get(RELOAD));
            out.add(new TlsRequest(k, names(l.get(NAME)), format(l.get(FORMAT)), l.get(DIR),
                    reload == null ? List.of() : reload, l.get(OWNER)));
        }
        return out;
    }

    /** Kršenja pravila labela {@code spaas.tls.*} servisa. */
    public static List<Violation> check(ComposeFile f, ServiceSpec spec, boolean dnsProvider) {
        List<Violation> out = new ArrayList<>();
        Set<String> l4Names = new LinkedHashSet<>();
        spec.l4Entries().stream().map(ServiceSpec.L4::sni).filter(s -> s != null && !s.isBlank())
                .forEach(s -> l4Names.add(s.toLowerCase(Locale.ROOT)));
        for (String k : f.containers()) {
            Map<String, String> l = f.labels(k);
            String rawNames = l.get(NAME);
            if (rawNames == null) {
                for (String other : List.of(FORMAT, DIR, RELOAD)) {
                    if (l.containsKey(other)) {
                        out.add(new Violation("TLS_NAME_MISSING", k, "Labela " + other + " traži i " + NAME));
                        break;
                    }
                }
                continue;
            }
            List<String> names = names(rawNames);
            if (names.isEmpty()) {
                out.add(new Violation("TLS_NAME_INVALID", k, NAME + " je prazan"));
            }
            for (String n : names) {
                String why = nameProblem(n, spec.domain(), l4Names, dnsProvider);
                if (why != null) {
                    out.add(new Violation(why, k, switch (why) {
                        case "TLS_NAME_INVALID" -> "Ime certifikata nije ispravno ime hosta: " + n;
                        case WILDCARD_NEEDS_DNS -> "Wildcard " + n
                                + " traži DNS providera (DNS-01) u postavkama klastera";
                        default -> "Servis smije tražiti certifikat samo za svoju domenu, njezine poddomene i imena"
                                + " svojih L4 ruta: " + n;
                    }));
                }
            }
            if (l.get(FORMAT) != null && format(l.get(FORMAT)) == null) {
                out.add(new Violation("TLS_FORMAT_INVALID", k, FORMAT + " mora biti pem, combined ili pkcs12: "
                        + l.get(FORMAT)));
            }
            String dir = l.get(DIR);
            if (dir == null || !CONTAINER_PATH.matcher(dir).matches() || dir.contains("/../") || dir.endsWith("/..")) {
                out.add(new Violation("TLS_DIR_INVALID", k, DIR + " mora biti apsolutna putanja u kontejneru: " + dir));
            } else if (!names.isEmpty() && !mounts(f, k, names.getFirst(), dir)) {
                out.add(new Violation("TLS_MOUNT_MISSING", k, "Kontejner mora montirati ./_data/" + CERTS_DIR + "/"
                        + dirName(names.getFirst()) + ":" + dir + ":ro"));
            }
            if (l.get(RELOAD) != null && reload(l.get(RELOAD)) == null) {
                out.add(new Violation("TLS_RELOAD_INVALID", k, RELOAD + " mora biti JSON lista riječi bez znakova"
                        + " ljuske, npr. [\"nginx\", \"-s\", \"reload\"]"));
            }
        }
        if (f.containers().stream().anyMatch(k -> f.labels(k).get(NAME) != null)) {
            for (String k : f.containers()) {
                if (exposesCerts(f, k)) {
                    out.add(new Violation(CERTS_EXPOSED, k, "Uz " + NAME + " nijedan kontejner ne smije montirati ./_data,"
                            + " ./_data/" + CERTS_DIR + " ni ništa ispod osim vlastitog TLS mounta samo za čitanje"));
                }
            }
        }
        return out;
    }

    /**
     * Mount (osim točnog vlastitog TLS mounta s {@code :ro}) koji daje pristup {@code _data/certs}: sam {@code _data},
     * {@code _data/certs} ili išta ispod. Duga sintaksa prema {@code _data} se odbija u cijelosti.
     */
    private static boolean exposesCerts(ComposeFile f, String k) {
        Map<String, String> l = f.labels(k);
        List<String> own = l.get(NAME) == null ? List.of() : names(l.get(NAME));
        for (String v : f.volumes(k)) {
            if (v.startsWith("{")) {
                if (v.contains("_data")) return true;
                continue;
            }
            String src = v.split(":")[0];
            if (!src.startsWith("./_data") && !src.startsWith("_data")) continue;
            String n = java.nio.file.Path.of(src).normalize().toString();
            if (!n.equals("_data") && !n.equals("_data/" + CERTS_DIR) && !n.startsWith("_data/" + CERTS_DIR + "/")) {
                continue;
            }
            boolean ownMount = !own.isEmpty() && l.get(DIR) != null
                    && n.equals("_data/" + CERTS_DIR + "/" + dirName(own.getFirst()))
                    && mountsOne(v, "./_data/" + CERTS_DIR + "/" + dirName(own.getFirst()), l.get(DIR));
            if (!ownMount) return true;
        }
        return false;
    }

    /** Direktorij imena pod {@code _data/certs}: wildcard {@code *.x} je {@code _wildcard.x} (bez zvjezdice). */
    public static String dirName(String name) {
        return name.startsWith("*.") ? "_wildcard." + name.substring(2) : name;
    }

    /** Null kad je ime dopušteno, inače kod kršenja. */
    static String nameProblem(String n, String domain, Set<String> l4Names, boolean dnsProvider) {
        boolean wildcard = n.startsWith("*.");
        String host = wildcard ? n.substring(2) : n;
        if (!ComposeValidator.isValidDomain(host)) return "TLS_NAME_INVALID";
        String d = domain == null ? null : domain.toLowerCase(Locale.ROOT);
        if (wildcard) {
            if (!host.equals(d)) return NAME_FOREIGN;
            return dnsProvider ? null : WILDCARD_NEEDS_DNS;
        }
        if (d != null && (host.equals(d) || host.endsWith("." + d))) return null;
        return l4Names.contains(host) ? null : NAME_FOREIGN;
    }

    private static boolean mounts(ComposeFile f, String k, String first, String dir) {
        String src = "./_data/" + CERTS_DIR + "/" + dirName(first);
        for (String v : f.volumes(k)) {
            if (mountsOne(v, src, dir)) return true;
        }
        return false;
    }

    /** Točno {@code src:dir:ro} (samo za čitanje: root na nodeu puni direktorij, kontejner u njega ne smije pisati). */
    private static boolean mountsOne(String v, String src, String dir) {
        String target = dir.length() > 1 ? dir.replaceAll("/+$", "") : dir;
        String[] p = v.split(":");
        return p.length == 3 && p[0].replaceAll("/+$", "").equals(src)
                && (p[1].length() > 1 ? p[1].replaceAll("/+$", "") : p[1]).equals(target)
                && List.of(p[2].split(",")).contains("ro");
    }

    private static List<String> names(String raw) {
        List<String> out = new ArrayList<>();
        for (String s : raw.split(",")) {
            String t = s.strip().toLowerCase(Locale.ROOT); // DNS imena ne razlikuju velika slova
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return List.copyOf(out);
    }

    private static TlsRequest.Format format(String raw) {
        if (raw == null || raw.isBlank()) return TlsRequest.Format.PEM;
        return switch (raw.strip()) {
            case "pem" -> TlsRequest.Format.PEM;
            case "combined" -> TlsRequest.Format.COMBINED;
            case "pkcs12" -> TlsRequest.Format.PKCS12;
            default -> null;
        };
    }

    /** Argv iz JSON liste; null kad nije neprazna lista riječi bez znakova ljuske. */
    private static List<String> reload(String raw) {
        if (raw == null) return List.of();
        List<String> argv;
        try {
            argv = JSON.readValue(raw, new TypeReference<List<String>>() {});
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException e) {
            return null;
        }
        if (argv == null || argv.isEmpty()) return null;
        for (String w : argv) {
            if (w == null || !WORD.matcher(w).matches()) return null;
        }
        return List.copyOf(argv);
    }
}
