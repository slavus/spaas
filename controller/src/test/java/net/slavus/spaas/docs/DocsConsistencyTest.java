package net.slavus.spaas.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.NodeConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

/**
 * Dokumentacija ({@code docs/guide/*.md}, {@code README.md}) prati kod (plan 9, Task 14): svako polje
 * {@code cluster.yml}, {@code nodes/<n>.yml} i {@code app.yml} ima redak u {@code repo-format.md}, svaka zastavica iz
 * {@code install.sh --help} je u {@code install.md}, a relativne poveznice (i sidra) i poveznice na vodiče iz koda
 * postoje.
 */
class DocsConsistencyTest {

    static final Path ROOT = Path.of("..").toAbsolutePath().normalize();
    static final Path GUIDE = ROOT.resolve("docs/guide");

    /** Redak tablice: prva ćelija s imenima polja u backtickovima. */
    private static final Pattern CODE = Pattern.compile("`([^`]+)`");
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)\\s]+)\\)");
    private static final Pattern FLAG = Pattern.compile("(?<![\\w-])--[a-z][a-z0-9-]+");
    private static final Pattern GUIDE_REF = Pattern.compile("docs/guide/([a-z-]+\\.md)(#[a-z0-9-]+)?");

    @Test
    void everyClusterYmlFieldDocumented() throws IOException {
        assertDocumented("cluster.yml", ClusterConfig.class);
    }

    @Test
    void everyNodeAndAppYmlFieldDocumented() throws IOException {
        assertDocumented("nodes/<node>.yml", NodeConfig.class);
        assertDocumented("app.yml", ServiceSpec.class);
    }

    @Test
    void everyInstallFlagDocumented() throws Exception {
        Process p = new ProcessBuilder("sh", ROOT.resolve("deploy/install/install.sh").toString(), "--help")
                .redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")))
                .start();
        String help = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), help);
        Set<String> flags = new TreeSet<>();
        Matcher m = FLAG.matcher(help);
        while (m.find()) flags.add(m.group());
        assertTrue(flags.size() >= 10, "premalo zastavica u --help: " + flags);
        String install = read(GUIDE.resolve("install.md"));
        List<String> missing = flags.stream().filter(f -> !install.contains("`" + f)).toList();
        assertTrue(missing.isEmpty(), "zastavice install.sh bez opisa u install.md: " + missing);
    }

    @Test
    void relativeLinksResolve() throws IOException {
        List<Path> docs = new ArrayList<>();
        docs.add(ROOT.resolve("README.md"));
        docs.add(ROOT.resolve("deploy/README.md"));
        try (Stream<Path> s = Files.list(GUIDE)) {
            s.filter(f -> f.toString().endsWith(".md")).sorted().forEach(docs::add);
        }
        assertTrue(docs.size() >= 12, "vodiči nedostaju: " + docs);
        List<String> broken = new ArrayList<>();
        for (Path doc : docs) {
            Matcher m = LINK.matcher(read(doc));
            while (m.find()) {
                String target = m.group(1);
                if (target.matches("^[a-z]+:.*")) continue; // http(s), mailto
                String file = target.contains("#") ? target.substring(0, target.indexOf('#')) : target;
                String anchor = target.contains("#") ? target.substring(target.indexOf('#') + 1) : null;
                Path resolved = file.isEmpty() ? doc : doc.getParent().resolve(file).normalize();
                if (!Files.exists(resolved)) {
                    broken.add(ROOT.relativize(doc) + ": " + target);
                } else if (anchor != null && resolved.toString().endsWith(".md")
                        && !anchors(resolved).contains(anchor)) {
                    broken.add(ROOT.relativize(doc) + ": " + target + " (nema sidra)");
                }
            }
        }
        assertTrue(broken.isEmpty(), "neispravne poveznice: " + broken);
    }

    /** Poveznice na vodiče iz koda i skripti (install.sh, poruke kontrolera, GUI) vode na postojeći vodič i sidro. */
    @Test
    void guideReferencesInCodeResolve() throws IOException {
        List<Path> roots = List.of(ROOT.resolve("deploy"), ROOT.resolve("controller/src/main"));
        Set<String> refs = new LinkedHashSet<>();
        for (Path r : roots) {
            try (Stream<Path> s = Files.walk(r)) {
                for (Path f : s.filter(Files::isRegularFile)
                        .filter(f -> !f.toString().contains("node_modules"))
                        .filter(f -> f.toString().matches(".*\\.(java|ts|svelte|sh|json|yml|properties)$")).toList()) {
                    Matcher m = GUIDE_REF.matcher(read(f));
                    while (m.find()) refs.add(m.group());
                }
            }
        }
        assertTrue(refs.stream().anyMatch(r -> r.contains("#existing-server")), "install.sh: " + refs);
        List<String> broken = new ArrayList<>();
        for (String ref : refs) {
            Matcher m = GUIDE_REF.matcher(ref);
            assertTrue(m.matches());
            Path f = GUIDE.resolve(m.group(1));
            if (!Files.exists(f)) broken.add(ref);
            else if (m.group(2) != null && !anchors(f).contains(m.group(2).substring(1))) broken.add(ref);
        }
        assertTrue(broken.isEmpty(), "vodiči na koje kod upućuje ne postoje: " + broken);
    }

    /** Svaki vodič iz {@code docs/guide} ima mjesto u sidebaru stranice ({@code site/astro.config.mjs}, plan 10). */
    @Test
    void everyGuideInSidebar() throws IOException {
        String config = read(ROOT.resolve("site/astro.config.mjs"));
        List<String> missing = new ArrayList<>();
        try (Stream<Path> s = Files.list(GUIDE)) {
            s.map(f -> f.getFileName().toString()).filter(n -> n.endsWith(".md")).sorted()
                    .map(n -> n.substring(0, n.length() - 3))
                    .filter(n -> !config.contains("'docs/guide/" + n + "'")).forEach(missing::add);
        }
        assertTrue(missing.isEmpty(), "vodiči bez mjesta u sidebaru (site/astro.config.mjs): " + missing);
    }

    // ------------------------------------------------------------------

    private static void assertDocumented(String file, Class<?> record) throws IOException {
        Set<String> want = new LinkedHashSet<>();
        fields(record, "", want, new HashSet<>());
        Set<String> have = rows(read(GUIDE.resolve("repo-format.md"))).getOrDefault(file, Set.of());
        List<String> missing = want.stream().filter(f -> !have.contains(f)).toList();
        assertTrue(missing.isEmpty(), "polja " + file + " bez retka u repo-format.md: " + missing);
    }

    /** Imena komponenti s točkama; liste recorda dobivaju {@code []}. */
    private static void fields(Class<?> record, String prefix, Set<String> out, Set<Class<?>> seen) {
        if (!seen.add(record)) return;
        for (RecordComponent rc : record.getRecordComponents()) {
            String name = prefix + rc.getName();
            out.add(name);
            Class<?> type = rc.getType();
            if (type.isRecord()) {
                fields(type, name + ".", out, new HashSet<>(seen));
            } else if (List.class.isAssignableFrom(type)) {
                Type g = rc.getGenericType();
                if (g instanceof ParameterizedType pt && pt.getActualTypeArguments()[0] instanceof Class<?> el
                        && el.isRecord()) {
                    fields(el, name + "[].", out, new HashSet<>(seen));
                }
            }
        }
    }

    /**
     * Prva ćelija redaka tablica po odjeljku: odjeljak je zadnji naslov {@code ##}/{@code ###} koji u backtickovima
     * navodi datoteku ({@code `cluster.yml`}, {@code `nodes/<node>.yml`}, {@code `app.yml`}).
     */
    static Map<String, Set<String>> rows(String md) {
        Map<String, Set<String>> out = new HashMap<>();
        String section = null;
        for (String line : md.split("\n")) {
            if (line.startsWith("## ") || line.startsWith("### ")) {
                Matcher m = CODE.matcher(line);
                section = m.find() ? m.group(1) : null;
            } else if (section != null && line.startsWith("|")) {
                String[] cells = line.split("\\|");
                if (cells.length < 2) continue;
                Matcher m = CODE.matcher(cells[1]);
                while (m.find()) out.computeIfAbsent(section, k -> new HashSet<>()).add(m.group(1));
            }
        }
        return out;
    }

    /** Sidra naslova kao na GitHubu (mala slova, bez interpunkcije, razmaci u crtice). */
    static Set<String> anchors(Path md) throws IOException {
        Set<String> out = new HashSet<>();
        boolean fence = false;
        for (String line : read(md).split("\n")) {
            if (line.startsWith("```")) fence = !fence;
            if (fence || !line.startsWith("#")) continue;
            String text = line.replaceFirst("^#+\\s*", "").strip().toLowerCase(Locale.ROOT);
            out.add(text.replaceAll("[^\\p{L}\\p{N} _-]", "").replace(' ', '-'));
        }
        return out;
    }

    private static final Pattern IMAGE_TAG = Pattern.compile("spaas-(node|caddy):([^\\s`\"'|)]+)");

    /**
     * Naredbe koje operater kopira ne smiju zastarjeti s idućim tagom: tag {@code spaas-node}/{@code spaas-caddy} u
     * dokumentaciji je placeholder ({@code <NODE_TAG>}, {@code <CADDY_TAG>}) ili jednak {@link
     * net.slavus.spaas.SpaasImages}.
     */
    @Test
    void imageTagsInDocsMatchSpaasImages() throws IOException {
        List<Path> docs = new ArrayList<>();
        docs.add(ROOT.resolve("README.md"));
        docs.add(ROOT.resolve("deploy/README.md"));
        try (Stream<Path> s = Files.list(GUIDE)) {
            s.filter(f -> f.toString().endsWith(".md")).forEach(docs::add);
        }
        Map<String, Set<String>> allowed = Map.of(
                "node", Set.of("<NODE_TAG>", net.slavus.spaas.SpaasImages.NODE_TAG),
                "caddy", Set.of("<CADDY_TAG>", net.slavus.spaas.SpaasImages.CADDY_TAG));
        List<String> bad = new ArrayList<>();
        for (Path d : docs) {
            if (!Files.exists(d)) continue;
            Matcher m = IMAGE_TAG.matcher(read(d));
            while (m.find()) {
                if (!allowed.get(m.group(1)).contains(m.group(2))) bad.add(ROOT.relativize(d) + ": " + m.group());
            }
        }
        assertTrue(bad.isEmpty(), "tagovi imageova u dokumentaciji (placeholder ili SpaasImages): " + bad);
    }

    private static String read(Path f) throws IOException {
        return Files.readString(f, StandardCharsets.UTF_8);
    }
}
