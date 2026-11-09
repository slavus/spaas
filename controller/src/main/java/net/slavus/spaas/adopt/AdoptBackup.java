package net.slavus.spaas.adopt;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Kopija datoteka preuzetog servera prije promjene (spec 13: svaka promijenjena datoteka sprema se u
 * {@value #ROOT}{@code /<vrijeme>/}) i povratak iz nje.
 *
 * <p>Direktorij kopije ({@code <ROOT>/<UTC vrijeme>-<korak>}, 0700) ima datoteke {@code 0}, {@code 1}, ... (kopije,
 * 0600) i {@code manifest} koji se piše zadnji, s retcima:
 * <ul>
 *   <li>{@code file <i> <mode> <putanja>}: datoteka je postojala; kopija je {@code <i>}, izvorni mode {@code mode}</li>
 *   <li>{@code absent <putanja>}: datoteka nije postojala (povratak je briše)</li>
 *   <li>{@code meta <ključ> <vrijednost>}: stanje prije promjene koje nije datoteka (npr. je li usluga radila)</li>
 * </ul>
 * Kopija ostaje na nodeu i nakon povratka, pa admin može i ručno vidjeti što je bilo.
 */
public final class AdoptBackup {

    public static final String ROOT = "/etc/spaas/adopt-backup";
    static final String MANIFEST = "manifest";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss.SSS'Z'")
            .withZone(ZoneOffset.UTC);
    private static final Pattern PATH = Pattern.compile("^/[A-Za-z0-9._/@+-]+$");
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9._@+-]+$");
    private static final Pattern MODE = Pattern.compile("^[0-7]{3,4}$");
    private static final Pattern META = Pattern.compile("^[A-Za-z0-9._:/@+-]{1,128}$");

    /** Pročitani manifest: datoteke redom i stanje prije promjene. */
    public record Manifest(List<Entry> entries, Map<String, String> meta) {

        public String meta(String key) {
            return meta.get(key);
        }
    }

    /** Redak manifesta; {@code copy} i {@code mode} su null za datoteku koje nije bilo. */
    public record Entry(String path, String copy, String mode) {}

    private AdoptBackup() {}

    /**
     * Kopija datoteka {@code files} (one koje ne postoje bilježe se kao {@code absent}) i svih običnih datoteka u
     * direktorijima {@code dirs}, uz stanje {@code meta}. Vraća direktorij kopije. Baca ako kopija ne uspije; tada se
     * na nodeu još ništa nije promijenilo.
     */
    public static String create(NodeExecutor ex, String step, List<String> files, List<String> dirs,
            Map<String, String> meta) {
        if (!NAME.matcher(step).matches()) throw new IllegalArgumentException("Neispravno ime koraka: " + step);
        String dir = ROOT + "/" + TS.format(Instant.now()) + "-" + step;
        must(ex, "mkdir -p -m 700 " + ROOT + " && chmod 700 /etc/spaas " + ROOT + " && mkdir -m 700 " + q(dir));
        List<String> paths = new ArrayList<>();
        for (String f : files) {
            if (!paths.contains(path(f))) paths.add(f);
        }
        for (String d : dirs) {
            for (String f : list(ex, path(d))) {
                if (!paths.contains(f)) paths.add(f);
            }
        }
        StringBuilder m = new StringBuilder("# spaas: kopija prije promjene (korak " + step + ")\n");
        int i = 0;
        for (String p : paths) {
            Optional<byte[]> content = ex.read(p);
            if (content.isEmpty()) {
                m.append("absent ").append(p).append('\n');
                continue;
            }
            String mode = mode(ex, p);
            ex.write(dir + "/" + i, content.get(), "600");
            m.append("file ").append(i).append(' ').append(mode).append(' ').append(p).append('\n');
            i++;
        }
        for (var e : meta.entrySet()) {
            if (!META.matcher(e.getKey()).matches() || !META.matcher(e.getValue()).matches()) {
                throw new IllegalArgumentException("Neispravno stanje za kopiju: " + e.getKey());
            }
            m.append("meta ").append(e.getKey()).append(' ').append(e.getValue()).append('\n');
        }
        ex.write(dir + "/" + MANIFEST, m.toString().getBytes(StandardCharsets.UTF_8), "600");
        return dir;
    }

    public static Manifest read(NodeExecutor ex, String dir) {
        requireDir(dir);
        byte[] raw = ex.read(dir + "/" + MANIFEST).orElseThrow(() -> new IllegalStateException(
                "Kopija " + dir + " nema manifest; povratak nije moguć (provjeri direktorij na nodeu)"));
        List<Entry> entries = new ArrayList<>();
        Map<String, String> meta = new LinkedHashMap<>();
        for (String line : new String(raw, StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank() || line.startsWith("#")) continue;
            String[] t = line.split(" ", 4);
            switch (t[0]) {
                case "file" -> {
                    if (t.length != 4 || !t[1].matches("[0-9]+") || !MODE.matcher(t[2]).matches()) {
                        throw new IllegalStateException("Neispravan redak manifesta u " + dir + ": " + line);
                    }
                    entries.add(new Entry(path(t[3]), t[1], t[2]));
                }
                case "absent" -> entries.add(new Entry(path(line.substring("absent ".length())), null, null));
                case "meta" -> {
                    if (t.length >= 3) meta.put(t[1], line.substring(("meta " + t[1] + " ").length()));
                }
                default -> throw new IllegalStateException("Neispravan redak manifesta u " + dir + ": " + line);
            }
        }
        return new Manifest(List.copyOf(entries), meta);
    }

    /**
     * Datoteke na stanje iz kopije: postojeće se vraćaju s izvornim modeom, a one kojih nije bilo brišu se. Datoteke
     * koje nisu u manifestu (npr. nove datoteke paketa) se ne diraju. Vraća pročitani manifest.
     */
    public static Manifest restore(NodeExecutor ex, String dir, Consumer<String> log) {
        Manifest m = read(ex, dir);
        for (Entry e : m.entries()) {
            if (e.copy() == null) {
                must(ex, "rm -f -- " + q(e.path()));
                continue;
            }
            byte[] content = ex.read(dir + "/" + e.copy()).orElseThrow(() -> new IllegalStateException(
                    "Kopija " + dir + "/" + e.copy() + " (" + e.path() + ") ne postoji; povratak staje"));
            String parent = e.path().substring(0, e.path().lastIndexOf('/'));
            if (!parent.isEmpty()) must(ex, "mkdir -p -- " + q(parent));
            ex.write(e.path(), content, e.mode());
        }
        log.accept("datoteke vraćene iz " + dir + " (" + m.entries().size() + ")");
        return m;
    }

    /** Sadržaj kopije datoteke {@code path} iz kopije {@code dir}; prazno ako datoteke izvorno nije bilo. */
    public static Optional<byte[]> copy(NodeExecutor ex, String dir, String path) {
        for (Entry e : read(ex, dir).entries()) {
            if (!e.path().equals(path)) continue;
            if (e.copy() == null) return Optional.empty();
            return Optional.of(ex.read(dir + "/" + e.copy()).orElseThrow(() -> new IllegalStateException(
                    "Kopija " + dir + "/" + e.copy() + " (" + path + ") ne postoji")));
        }
        throw new IllegalStateException("Kopija " + dir + " nema " + path);
    }

    /** Obične datoteke u direktoriju (bez poddirektorija); imena s neobičnim znakovima se preskaču. */
    private static List<String> list(NodeExecutor ex, String dir) {
        ExecResult r = ex.exec("if [ -d " + q(dir) + " ]; then find " + q(dir)
                + " -mindepth 1 -maxdepth 1 -type f -printf '%f\\n'; fi", TIMEOUT);
        if (!r.ok()) throw new IllegalStateException("Popis " + dir + " nije uspio: " + r.stderr().strip());
        List<String> out = new ArrayList<>();
        for (String n : r.stdout().split("\n")) {
            String name = n.strip();
            if (!name.isEmpty() && NAME.matcher(name).matches()) out.add(dir + "/" + name);
        }
        out.sort(null);
        return out;
    }

    private static String mode(NodeExecutor ex, String path) {
        ExecResult r = ex.exec("stat -c %a -- " + q(path), TIMEOUT);
        String mode = r.stdout().strip();
        if (!r.ok() || !MODE.matcher(mode).matches()) {
            throw new IllegalStateException("Mode datoteke " + path + " nije pročitan: " + r.stderr().strip());
        }
        return mode;
    }

    private static String path(String p) {
        if (p == null || !PATH.matcher(p).matches() || p.contains("/../") || p.endsWith("/..")) {
            throw new IllegalArgumentException("Neispravna putanja za kopiju: " + p);
        }
        return p;
    }

    private static void requireDir(String dir) {
        if (dir == null || !dir.startsWith(ROOT + "/") || !NAME.matcher(dir.substring(ROOT.length() + 1)).matches()) {
            throw new IllegalStateException("Neispravan direktorij kopije: " + dir);
        }
    }

    static String q(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static void must(NodeExecutor ex, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
        if (!r.ok()) throw new IllegalStateException("'" + command + "' nije uspjelo: " + r.stderr().strip());
    }
}
