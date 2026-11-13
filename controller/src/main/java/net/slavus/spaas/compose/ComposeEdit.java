package net.slavus.spaas.compose;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Izmjene compose teksta redak po redak: komentari, redoslijed, navodnici i prazni retci ostaju kakvi jesu (isti
 * pristup kao {@code setBackupLabel} u GUI-ju). Jackson YAML ne čuva komentare, a SnakeYAML-ov round-trip komentara
 * preslaguje zapis (uvlake, stil popisa), pa se ovdje dira samo redak s vrijednošću.
 *
 * <p>Svaka izmjena primjenjuje se i na model (compose kakav ga čita {@link ComposeFile}); {@link #matchesModel()}
 * provjerava da novi tekst znači točno to i da se i dalje može učitati kao YAML (npr. nijedan alias ne pokazuje na
 * obrisano sidro), pa neobičan zapis koji ova klasa ne razumije ne može tiho promijeniti nešto drugo. Redak sa sidrom
 * ({@code &x}), aliasom ({@code *x}) ili spajanjem ({@code <<}) se nikad ne mijenja ni briše. Metode vraćaju false kad
 * zapis ne prepoznaju (npr. {@code deploy: {...}} u jednom retku); pozivatelj tada upućuje na karticu Compose.
 */
public final class ComposeEdit {

    private static final Pattern FLOW = Pattern.compile("^\\{(.*)}$");
    private static final Pattern FLOW_LIST = Pattern.compile("^\\[(.*)]$");
    private static final Pattern FLOW_ENTRY = Pattern.compile("^(\\s*)([\"']?)([A-Za-z_]+)\\2(\\s*:\\s*)(.*?)(\\s*)$");
    /** Ključ mape u bloku: {@code edge:} ili {@code edge: {}} (bez komentara). */
    private static final Pattern MAP_KEY = Pattern.compile("^([\"']?)(.+?)\\1\\s*:(\\s.*)?$");
    /**
     * Stari ključevi limita na kontejneru (compose v2): kad se mijenjaju {@code deploy.resources.limits}, uklanjaju
     * se, jer docker compose odbija {@code mem_limit} različit od {@code deploy...memory}.
     */
    private static final List<String> LEGACY_LIMITS = List.of("mem_limit", "cpus", "memswap_limit");

    private final List<String> lines;
    private final Map<String, Object> model;
    /** datoteka s {@code \r\n}: uređuje se bez {@code \r}, a zapisuje s njim */
    private final boolean crlf;

    private ComposeEdit(String text, Map<String, Object> model) {
        this.crlf = text.contains("\r\n");
        this.lines = new ArrayList<>(List.of(text.replace("\r\n", "\n").split("\n", -1)));
        this.model = model;
    }

    public static ComposeEdit of(byte[] compose) {
        return new ComposeEdit(new String(compose, StandardCharsets.UTF_8), ComposeFile.parse(compose).root());
    }

    public byte[] bytes() {
        return String.join(crlf ? "\r\n" : "\n", lines).getBytes(StandardCharsets.UTF_8);
    }

    /** Novi tekst je YAML koji se učitava i čita se kao model nakon svih izmjena (ništa drugo nije promijenjeno). */
    public boolean matchesModel() {
        try {
            byte[] out = bytes();
            return composes(new String(out, StandardCharsets.UTF_8)) && ComposeFile.parse(out).root().equals(model);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Tekst se učitava kao YAML s razriješenim sidrima i aliasima (kao {@code docker compose config}). */
    static boolean composes(String text) {
        try {
            new Yaml(new SafeConstructor(new LoaderOptions())).load(text);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * {@code deploy.resources.limits} kontejnera: {@code cpus} (zapisuje se pod navodnicima) i {@code memory}; stari
     * {@code mem_limit}, {@code cpus} i {@code memswap_limit} na kontejneru se uklanjaju.
     */
    public boolean setLimits(String container, String cpus, String memory) {
        Block c = container(container);
        Block deploy = c == null ? null : child(c, "deploy");
        Block resources = deploy == null ? null : child(deploy, "resources");
        Block limits = resources == null ? null : child(resources, "limits");
        Map<String, Object> m = modelMap(model, "services", container, "deploy", "resources", "limits");
        if (limits == null || m == null) {
            return false;
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put("cpus", '"' + cpus + '"');
        values.put("memory", memory);
        String[] vc = splitComment(limits.rest());
        if (!vc[0].isBlank()) {
            String flow = anchored(lines.get(limits.line())) ? null : flowMap(vc[0].strip(), values);
            if (flow == null) {
                return false;
            }
            lines.set(limits.line(), limits.head() + lead(vc[0]) + flow + vc[1]);
        } else if (!setBlockValues(limits, values)) {
            return false;
        }
        m.put("cpus", cpus);
        m.put("memory", memory);
        for (String key : LEGACY_LIMITS) {
            if (!removeScalarKey(container, key)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Vrijednost {@code image:} kontejnera (u istom retku); navodnici i komentar retka ostaju. Image u bloku, sa
     * sidrom ili aliasom, ili kontejner bez {@code image:} vraća false.
     */
    public boolean setImage(String container, String image) {
        Block c = container(container);
        Block k = c == null ? null : child(c, "image");
        Map<String, Object> m = modelMap(model, "services", container);
        if (k == null || m == null || image == null || image.isBlank() || anchored(lines.get(k.line()))
                || firstContent(k.line() + 1, k.end()) >= 0) {
            return false;
        }
        String[] vc = splitComment(k.rest());
        String value = vc[0].strip();
        if (value.isEmpty() || value.startsWith("[") || value.startsWith("{")) {
            return false;
        }
        char q = value.charAt(0);
        String quoted = (q == '"' || q == '\'') && value.length() >= 2 && value.charAt(value.length() - 1) == q
                ? q + image + q : image;
        String trail = vc[0].substring(vc[0].stripTrailing().length());
        lines.set(k.line(), k.head() + lead(vc[0]) + quoted + trail + vc[1]);
        m.put("image", image);
        return true;
    }

    /**
     * Zapis {@code from} u {@code volumes} kontejnera (kratka sintaksa, popis u jednom retku ili u bloku) postaje
     * {@code to}; navodnici zapisa, ostali zapisi i komentari ostaju bajt po bajt. Duga sintaksa, sidro, alias ili
     * zapis koji ne postoji (ili postoji više puta) vraća false.
     */
    public boolean setVolume(String container, String from, String to) {
        Block c = container(container);
        Block vols = c == null ? null : child(c, "volumes");
        Map<String, Object> svc = modelMap(model, "services", container);
        if (vols == null || svc == null || !(svc.get("volumes") instanceof List<?> current) || to == null
                || to.isBlank() || current.stream().filter(v -> from.equals(v)).count() != 1) {
            return false;
        }
        String[] vc = splitComment(vols.rest());
        boolean done = false;
        if (!vc[0].isBlank()) {
            String line = lines.get(vols.line());
            if (anchored(line) || flowList(vc[0].strip()) == null) return false;
            int open = line.indexOf('[', vols.head().length());
            int close = line.lastIndexOf(']', vols.head().length() + vc[0].length());
            int start = open + 1;
            for (int i = open + 1; i <= close && !done; i++) {
                if (i == close || line.charAt(i) == ',') {
                    String item = line.substring(start, i);
                    if (unquote(item).equals(from)) {
                        int at = start + item.indexOf(item.strip());
                        lines.set(vols.line(), line.substring(0, at) + requote(item.strip(), to)
                                + line.substring(at + item.strip().length()));
                        done = true;
                    }
                    start = i + 1;
                }
            }
        } else {
            List<Integer> items = blockItems(vols);
            if (items == null) return false;
            for (int i : items) {
                String line = lines.get(i);
                String value = itemValue(line);
                if (unquote(value).equals(from)) {
                    int at = line.indexOf(value, line.indexOf('-') + 1);
                    lines.set(i, line.substring(0, at) + requote(value, to) + line.substring(at + value.length()));
                    done = true;
                    break;
                }
            }
        }
        if (!done) return false;
        List<Object> out = new ArrayList<>(current);
        out.replaceAll(v -> from.equals(v) ? to : v);
        svc.put("volumes", out);
        return true;
    }

    /** {@code value} u navodnicima kao {@code original} (ili bez njih). */
    private static String requote(String original, String value) {
        char q = original.isEmpty() ? 0 : original.charAt(0);
        return (q == '"' || q == '\'') && original.length() >= 2 && original.charAt(original.length() - 1) == q
                ? q + value + q : value;
    }

    /** Mreža iz {@code networks} kontejnera (popis u jednom retku, popis u bloku ili mapa). */
    public boolean removeNetwork(String container, String network) {
        Block nets = networksOf(container);
        if (nets == null) {
            return false;
        }
        String[] vc = splitComment(nets.rest());
        if (!vc[0].isBlank()) {
            List<String> items = flowList(vc[0].strip());
            if (items == null || anchored(lines.get(nets.line()))) {
                return false;
            }
            items.removeIf(i -> unquote(i).equals(network));
            lines.set(nets.line(), nets.head() + lead(vc[0]) + "[" + String.join(", ", items) + "]" + vc[1]);
        } else {
            int entry = firstContent(nets.line() + 1, nets.end());
            if (entry < 0) {
                return false;
            }
            int indent = indentOf(lines.get(entry));
            for (int i = entry; i < nets.end(); i++) {
                String l = lines.get(i);
                if (!isContent(l) || indentOf(l) != indent) {
                    continue;
                }
                String t = splitComment(l.strip())[0].strip();
                if (t.startsWith("-")) {
                    if (unquote(t.substring(1).strip()).equals(network)) {
                        if (!removeLines(i, i + 1)) {
                            return false;
                        }
                        break;
                    }
                    if (anchored(l)) {
                        return false; // npr. "- &e edge": ime se ne vidi bez razrješavanja sidra
                    }
                    continue;
                }
                Matcher key = MAP_KEY.matcher(t);
                if (key.matches() && key.group(2).equals(network)) {
                    // ključ s njegovim podblokom (npr. aliases)
                    if (!removeLines(i, lastContent(i, blockEnd(i + 1, indent)) + 1)) {
                        return false;
                    }
                    break;
                }
            }
        }
        Object v = modelMap(model, "services", container).get("networks");
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l);
            out.removeIf(n -> network.equals(String.valueOf(n)));
            modelMap(model, "services", container).put("networks", out);
        } else if (v instanceof Map<?, ?> m) {
            m.remove(network);
        }
        return true;
    }

    /** Dodaje mrežu na kraj {@code networks} kontejnera ({@code - edge} ili {@code edge: {}} u bloku). */
    public boolean addNetwork(String container, String network) {
        Block nets = networksOf(container);
        if (nets == null) {
            return false;
        }
        Map<String, Object> svc = modelMap(model, "services", container);
        String[] vc = splitComment(nets.rest());
        boolean listForm;
        if (!vc[0].isBlank()) {
            List<String> items = flowList(vc[0].strip());
            if (items == null || anchored(lines.get(nets.line()))) {
                return false;
            }
            items.add(network);
            lines.set(nets.line(), nets.head() + lead(vc[0]) + "[" + String.join(", ", items) + "]" + vc[1]);
            listForm = true;
        } else {
            int entry = firstContent(nets.line() + 1, nets.end());
            if (entry < 0) {
                return false;
            }
            String first = lines.get(entry);
            int indent = indentOf(first);
            listForm = first.strip().startsWith("-");
            int last = lastContent(nets.line(), nets.end());
            lines.add(last + 1, " ".repeat(indent) + (listForm ? "- " + network : network + ": {}"));
        }
        Object v = svc.get("networks");
        if (listForm && v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l);
            out.add(network);
            svc.put("networks", out);
        } else if (!listForm && v instanceof Map<?, ?>) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) v;
            m.put(network, new LinkedHashMap<>());
        } else {
            return false;
        }
        return true;
    }

    /** Mreža najviše razine s {@code external: true}; postojeća definicija se ne dira. */
    public boolean ensureExternalNetwork(String network) {
        if (model.get("networks") instanceof Map<?, ?> m && m.containsKey(network)) {
            return true;
        }
        Block top = topLevel("networks");
        if (top == null || !splitComment(top.rest())[0].isBlank()) {
            return false;
        }
        int entry = firstContent(top.line() + 1, top.end());
        if (entry < 0) {
            return false;
        }
        String ind = " ".repeat(indentOf(lines.get(entry)));
        int last = lastContent(top.line(), top.end());
        lines.add(last + 1, ind + network + ":");
        lines.add(last + 2, ind + ind + "external: true");
        @SuppressWarnings("unchecked")
        Map<String, Object> m = (Map<String, Object>) model.get("networks");
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("external", true);
        m.put(network, def);
        return true;
    }

    /**
     * Uklanja mrežu najviše razine (ključ s cijelim podblokom); mreže koje nema je u redu. Kad bi {@code networks}
     * ostao prazan, ili zapis nije blok redak po redak, vraća false.
     */
    public boolean removeTopLevelNetwork(String network) {
        if (!(model.get("networks") instanceof Map<?, ?> m) || !m.containsKey(network)) {
            return true;
        }
        if (m.size() == 1) {
            return false;
        }
        Block top = topLevel("networks");
        Block k = top == null ? null : child(top, network);
        if (k == null || !removeLines(k.line(), lastContent(k.line(), k.end()) + 1)) {
            return false;
        }
        m.remove(network);
        return true;
    }

    /**
     * Uklanja {@code ports} zapise kontejnera koji počinju s {@code prefix} (objava {@code <wgIp>:<hostPort>:}); bez
     * preostalih zapisa nestaje i {@code ports}. Kontejner bez {@code ports} ostaje kakav jest.
     */
    public boolean removePublishes(String container, String prefix) {
        Block c = container(container);
        if (c == null) {
            return false;
        }
        Block ports = child(c, "ports");
        if (ports == null) {
            return true;
        }
        String[] vc = splitComment(ports.rest());
        if (!vc[0].isBlank()) {
            List<String> items = flowList(vc[0].strip());
            if (items == null || anchored(lines.get(ports.line()))) {
                return false;
            }
            List<String> kept = new ArrayList<>(items);
            kept.removeIf(i -> unquote(i).startsWith(prefix));
            if (kept.size() != items.size()) {
                if (kept.isEmpty()) {
                    if (!removeLines(ports.line(), lastContent(ports.line(), ports.end()) + 1)) return false;
                } else {
                    lines.set(ports.line(), ports.head() + lead(vc[0]) + "[" + String.join(", ", kept) + "]" + vc[1]);
                }
            }
        } else {
            List<Integer> items = blockItems(ports);
            if (items == null) {
                return false;
            }
            List<Integer> matching = items.stream()
                    .filter(i -> unquote(itemValue(lines.get(i))).startsWith(prefix)).toList();
            if (matching.size() == items.size() && !matching.isEmpty()) {
                if (!removeLines(ports.line(), lastContent(ports.line(), ports.end()) + 1)) return false;
            } else {
                for (int k = matching.size() - 1; k >= 0; k--) {
                    if (!removeLines(matching.get(k), matching.get(k) + 1)) return false;
                }
            }
        }
        Map<String, Object> svc = modelMap(model, "services", container);
        if (svc.get("ports") instanceof List<?> l) {
            List<Object> kept = new ArrayList<>(l);
            kept.removeIf(p -> String.valueOf(p).startsWith(prefix));
            if (kept.isEmpty()) svc.remove("ports");
            else svc.put("ports", kept);
        }
        return true;
    }

    /**
     * Kontejner objavljuje točno {@code entry}. Postojeći zapisi smiju biti samo objave s {@code prefix} (stara wg
     * objava istog servisa); bilo koji drugi port vraća false, da se tuđa objava ne prepiše.
     */
    public boolean publishOnly(String container, String entry, String prefix) {
        Block c = container(container);
        Map<String, Object> svc = modelMap(model, "services", container);
        if (c == null || svc == null) {
            return false;
        }
        Object current = svc.get("ports");
        if (current != null && !(current instanceof List<?> l
                && l.stream().allMatch(p -> p instanceof String s && s.startsWith(prefix)))) {
            return false;
        }
        String quoted = '"' + entry + '"';
        Block ports = child(c, "ports");
        if (ports == null) {
            int first = firstContent(c.line() + 1, c.end());
            if (first < 0 || !splitComment(c.rest())[0].isBlank()) {
                return false;
            }
            int last = lastContent(c.line(), c.end());
            lines.add(last + 1, " ".repeat(indentOf(lines.get(first))) + "ports: [" + quoted + "]");
        } else {
            String[] vc = splitComment(ports.rest());
            if (!vc[0].isBlank()) {
                if (flowList(vc[0].strip()) == null || anchored(lines.get(ports.line()))) {
                    return false;
                }
                lines.set(ports.line(), ports.head() + lead(vc[0]) + "[" + quoted + "]" + vc[1]);
            } else {
                List<Integer> items = blockItems(ports);
                if (items == null || items.isEmpty() || items.stream().anyMatch(i -> anchored(lines.get(i)))) {
                    return false;
                }
                for (int k = items.size() - 1; k >= 1; k--) {
                    lines.remove((int) items.get(k));
                }
                String l = lines.get(items.get(0));
                String comment = splitComment(l)[1];
                lines.set(items.get(0), l.substring(0, l.indexOf('-')) + "- " + quoted + comment);
            }
        }
        svc.put("ports", new ArrayList<>(List.of(entry)));
        return true;
    }

    // ---- pretraga po retcima ----

    /** Ključ u retku {@code line}; {@code head} je dio do dvotočke, {@code rest} ostatak retka, {@code end} kraj bloka. */
    private record Block(int line, String head, String rest, int end) {}

    private Block topLevel(String key) {
        Pattern p = keyPattern(0, key);
        for (int i = 0; i < lines.size(); i++) {
            Matcher m = p.matcher(lines.get(i));
            if (m.matches()) {
                return new Block(i, m.group(1), m.group(3), blockEnd(i + 1, 0));
            }
        }
        return null;
    }

    private Block container(String name) {
        Block services = topLevel("services");
        if (services == null || !splitComment(services.rest())[0].isBlank()) {
            return null;
        }
        return child(services, name);
    }

    /** Izravno dijete bloka (uvlaka prvog sadržajnog retka bloka). */
    private Block child(Block parent, String key) {
        if (!splitComment(parent.rest())[0].isBlank()) {
            return null;
        }
        int first = firstContent(parent.line() + 1, parent.end());
        if (first < 0) {
            return null;
        }
        int indent = indentOf(lines.get(first));
        Pattern p = keyPattern(indent, key);
        for (int i = first; i < parent.end(); i++) {
            Matcher m = p.matcher(lines.get(i));
            if (m.matches()) {
                return new Block(i, m.group(1), m.group(3), valueEnd(i, indent));
            }
        }
        return null;
    }

    /**
     * Kraj vrijednosti ključa u retku {@code keyLine}: dublji retci, a i popis na istoj uvlaci ({@code ports:} pa
     * {@code - x} bez dodatne uvlake, kako piše Jackson).
     */
    private int valueEnd(int keyLine, int indent) {
        int end = blockEnd(keyLine + 1, indent);
        while (end < lines.size() && indentOf(lines.get(end)) == indent && lines.get(end).strip().startsWith("-")) {
            end = blockEnd(end + 1, indent);
        }
        return end;
    }

    private Block networksOf(String container) {
        Block c = container(container);
        return c == null ? null : child(c, "networks");
    }

    /**
     * Uklanja ključ kontejnera s jednostavnom vrijednošću u istom retku; ključ s vrijednošću u bloku ili sa sidrom
     * vraća false. Ključ kojeg nema je u redu.
     */
    private boolean removeScalarKey(String container, String key) {
        Block c = container(container);
        Block k = c == null ? null : child(c, key);
        if (k == null) {
            return c != null;
        }
        String[] vc = splitComment(k.rest());
        if (vc[0].isBlank() || vc[0].strip().startsWith("[") || vc[0].strip().startsWith("{")
                || firstContent(k.line() + 1, k.end()) >= 0) {
            return false;
        }
        if (!removeLines(k.line(), k.line() + 1)) {
            return false;
        }
        modelMap(model, "services", container).remove(key);
        return true;
    }

    /** Retci stavki popisa u bloku ({@code - x}); stavka koja je mapa ili sidro vraća null. */
    private List<Integer> blockItems(Block block) {
        int first = firstContent(block.line() + 1, block.end());
        if (first < 0) {
            return List.of();
        }
        int indent = indentOf(lines.get(first));
        List<Integer> out = new ArrayList<>();
        for (int i = first; i < block.end(); i++) {
            String l = lines.get(i);
            if (!isContent(l)) continue;
            String v = splitComment(l.strip())[0].strip();
            if (indentOf(l) != indent || !v.startsWith("-") || MAP_KEY.matcher(v.substring(1).strip()).matches()
                    || anchored(l)) {
                return null; // duga sintaksa (target/published) ili sidro: ne dira se
            }
            out.add(i);
        }
        return out;
    }

    private static String itemValue(String line) {
        return splitComment(line.strip())[0].strip().substring(1).strip();
    }

    /** Briše retke [from, to); false ako je među njima sidro ili alias (alias drugdje ostao bi bez sidra). */
    private boolean removeLines(int from, int to) {
        for (int i = from; i < to; i++) {
            if (anchored(lines.get(i))) {
                return false;
            }
        }
        lines.subList(from, to).clear();
        return true;
    }

    /** Vrijednosti u bloku mape; ključ koji nedostaje dodaje se iza zadnjeg retka bloka. */
    private boolean setBlockValues(Block block, Map<String, String> values) {
        int first = firstContent(block.line() + 1, block.end());
        if (first < 0) {
            return false;
        }
        int indent = indentOf(lines.get(first));
        List<String> missing = new ArrayList<>();
        for (var e : values.entrySet()) {
            Pattern p = keyPattern(indent, e.getKey());
            boolean found = false;
            for (int i = first; i < block.end(); i++) {
                Matcher m = p.matcher(lines.get(i));
                if (m.matches()) {
                    String[] vc = splitComment(m.group(3));
                    if (vc[0].isBlank() || anchored(lines.get(i))) {
                        return false; // vrijednost u idućem retku ili sidro
                    }
                    String trail = vc[0].substring(vc[0].stripTrailing().length());
                    lines.set(i, m.group(1) + lead(vc[0]) + e.getValue() + trail + vc[1]);
                    found = true;
                    break;
                }
            }
            if (!found) {
                missing.add(" ".repeat(indent) + e.getKey() + ": " + e.getValue());
            }
        }
        int last = lastContent(block.line(), block.end());
        lines.addAll(last + 1, missing);
        return true;
    }

    /**
     * Mapa u jednom retku ({@code {cpus: "1", memory: 512M}}) s novim vrijednostima; ugniježđene zagrade vraćaju
     * null.
     */
    private static String flowMap(String value, Map<String, String> values) {
        Matcher fm = FLOW.matcher(value);
        if (!fm.matches()) {
            return null;
        }
        String inner = fm.group(1);
        if (inner.contains("{") || inner.contains("[")) {
            return null;
        }
        List<String> items = new ArrayList<>(List.of(inner.split(",", -1)));
        Map<String, String> left = new LinkedHashMap<>(values);
        for (int i = 0; i < items.size(); i++) {
            Matcher m = FLOW_ENTRY.matcher(items.get(i));
            if (!m.matches()) {
                if (items.get(i).isBlank() && items.size() == 1) {
                    items.clear();
                    break;
                }
                return null;
            }
            String nv = left.remove(m.group(3));
            if (nv != null) {
                items.set(i, m.group(1) + m.group(2) + m.group(3) + m.group(2) + m.group(4) + nv + m.group(6));
            }
        }
        boolean spaced = !inner.isEmpty() && Character.isWhitespace(inner.charAt(0));
        left.forEach((k, v) -> items.add((items.isEmpty() && !spaced ? "" : " ") + k + ": " + v));
        return "{" + String.join(",", items) + "}";
    }

    /** Popis u jednom retku ({@code [internal, edge]}); null za ugniježđeno. */
    private static List<String> flowList(String value) {
        Matcher m = FLOW_LIST.matcher(value);
        if (!m.matches() || m.group(1).contains("[") || m.group(1).contains("{")) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String s : m.group(1).split(",")) {
            if (!s.isBlank()) {
                out.add(s.strip());
            }
        }
        return out;
    }

    /**
     * Redak (bez komentara, izvan navodnika) ima sidro {@code &x}, alias {@code *x} ili spajanje {@code <<}: takav
     * se redak ne mijenja ni ne briše.
     */
    static boolean anchored(String line) {
        String s = splitComment(line)[0];
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
                continue;
            }
            if (ch == '"' || ch == '\'') {
                quote = ch;
                continue;
            }
            boolean tokenStart = i == 0 || " \t[{,:-".indexOf(s.charAt(i - 1)) >= 0;
            if (tokenStart && (ch == '&' || ch == '*') && i + 1 < s.length() && !Character.isWhitespace(s.charAt(i + 1))) {
                return true;
            }
            if (ch == '<' && i + 1 < s.length() && s.charAt(i + 1) == '<') {
                return true;
            }
        }
        return false;
    }

    /** {@code ^(<uvlaka><ključ>:)(<ostatak>)}: ključ smije biti pod navodnicima. */
    private static Pattern keyPattern(int indent, String key) {
        return Pattern.compile("^( {" + indent + "}([\"']?)" + Pattern.quote(key) + "\\2\\s*:)(.*)$");
    }

    /** [vrijednost, komentar s razmakom ispred]; {@code #} unutar navodnika nije komentar. */
    private static String[] splitComment(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
            } else if (ch == '"' || ch == '\'') {
                quote = ch;
            } else if (ch == '#' && (i == 0 || Character.isWhitespace(s.charAt(i - 1)))) {
                int start = i;
                while (start > 0 && Character.isWhitespace(s.charAt(start - 1))) start--;
                return new String[] {s.substring(0, start), s.substring(start)};
            }
        }
        return new String[] {s, ""};
    }

    /** Razmak ispred vrijednosti (iza dvotočke); bez razmaka jedan razmak. */
    private static String lead(String value) {
        String l = value.substring(0, value.length() - value.stripLeading().length());
        return l.isEmpty() ? " " : l;
    }

    private static String unquote(String s) {
        String t = s.strip();
        if (t.length() >= 2 && (t.charAt(0) == '"' || t.charAt(0) == '\'') && t.charAt(t.length() - 1) == t.charAt(0)) {
            return t.substring(1, t.length() - 1);
        }
        return t;
    }

    private static int indentOf(String l) {
        return l.length() - l.stripLeading().length();
    }

    private static boolean isContent(String l) {
        return !l.isBlank() && !l.stripLeading().startsWith("#");
    }

    /** Prvi redak od {@code from} koji je sadržaj s uvlakom najviše {@code indent} (kraj bloka). */
    private int blockEnd(int from, int indent) {
        int i = from;
        while (i < lines.size() && !(isContent(lines.get(i)) && indentOf(lines.get(i)) <= indent)) i++;
        return i;
    }

    private int firstContent(int from, int to) {
        for (int i = from; i < to; i++) {
            if (isContent(lines.get(i))) return i;
        }
        return -1;
    }

    /** Zadnji sadržajni redak u [{@code from}, {@code to}); komentari i prazni retci iza njega pripadaju dalje. */
    private int lastContent(int from, int to) {
        int last = from;
        for (int i = from; i < to; i++) {
            if (isContent(lines.get(i))) last = i;
        }
        return last;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> modelMap(Map<String, Object> root, String... keys) {
        Object cur = root;
        for (String k : keys) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = m.get(k);
        }
        return cur instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }
}
