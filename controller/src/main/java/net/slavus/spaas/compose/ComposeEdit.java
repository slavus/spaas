package net.slavus.spaas.compose;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Izmjene compose teksta redak po redak: komentari, redoslijed, navodnici i prazni retci ostaju kakvi jesu (isti
 * pristup kao {@code setBackupLabel} u GUI-ju). Jackson YAML ne čuva komentare, a SnakeYAML-ov round-trip komentara
 * preslaguje zapis (uvlake, stil popisa), pa se ovdje dira samo redak s vrijednošću.
 *
 * <p>Svaka izmjena primjenjuje se i na model (compose kakav ga čita {@link ComposeFile}); {@link #matchesModel()}
 * provjerava da novi tekst znači točno to, pa neobičan zapis koji ova klasa ne razumije ne može tiho promijeniti
 * nešto drugo. Metode vraćaju false kad zapis ne prepoznaju (npr. {@code deploy: {...}} u jednom retku); pozivatelj
 * tada upućuje na karticu Compose.
 */
public final class ComposeEdit {

    private static final Pattern FLOW = Pattern.compile("^\\{(.*)}$");
    private static final Pattern FLOW_LIST = Pattern.compile("^\\[(.*)]$");
    private static final Pattern FLOW_ENTRY = Pattern.compile("^(\\s*)([\"']?)([A-Za-z_]+)\\2(\\s*:\\s*)(.*?)(\\s*)$");
    /** Ključ mape u bloku: {@code edge:} ili {@code edge: {}} (bez komentara). */
    private static final Pattern MAP_KEY = Pattern.compile("^([\"']?)(.+?)\\1\\s*:(\\s.*)?$");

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

    /** Novi tekst čita se kao model nakon svih izmjena (i ništa drugo nije promijenjeno). */
    public boolean matchesModel() {
        try {
            return ComposeFile.parse(bytes()).root().equals(model);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** {@code deploy.resources.limits} kontejnera: {@code cpus} (zapisuje se pod navodnicima) i {@code memory}. */
    public boolean setLimits(String container, String cpus, String memory) {
        Block c = container(container);
        Block deploy = c == null ? null : child(c, "deploy");
        Block resources = deploy == null ? null : child(deploy, "resources");
        Block limits = resources == null ? null : child(resources, "limits");
        if (limits == null) {
            return false;
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put("cpus", '"' + cpus + '"');
        values.put("memory", memory);
        String[] vc = splitComment(limits.rest());
        if (!vc[0].isBlank()) {
            String flow = flowMap(vc[0].strip(), values);
            if (flow == null) {
                return false;
            }
            lines.set(limits.line(), limits.head() + " " + flow + vc[1]);
        } else if (!setBlockValues(limits, values)) {
            return false;
        }
        Map<String, Object> m = modelMap(model, "services", container, "deploy", "resources", "limits");
        if (m == null) {
            return false;
        }
        m.put("cpus", cpus);
        m.put("memory", memory);
        return true;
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
            if (items == null) {
                return false;
            }
            items.removeIf(i -> unquote(i).equals(network));
            lines.set(nets.line(), nets.head() + " [" + String.join(", ", items) + "]" + vc[1]);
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
                        lines.remove(i);
                        break;
                    }
                    continue;
                }
                Matcher key = MAP_KEY.matcher(t);
                if (key.matches() && key.group(2).equals(network)) {
                    // ključ s njegovim podblokom (npr. aliases)
                    int end = lastContent(i, blockEnd(i + 1, indent)) + 1;
                    lines.subList(i, end).clear();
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
            if (items == null) {
                return false;
            }
            items.add(network);
            lines.set(nets.line(), nets.head() + " [" + String.join(", ", items) + "]" + vc[1]);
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
        if (top == null) {
            return false;
        }
        if (!splitComment(top.rest())[0].isBlank()) {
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
                return new Block(i, m.group(1), m.group(3), blockEnd(i + 1, indent));
            }
        }
        return null;
    }

    private Block networksOf(String container) {
        Block c = container(container);
        return c == null ? null : child(c, "networks");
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
                    if (vc[0].isBlank()) {
                        return false; // vrijednost u idućem retku
                    }
                    String lead = vc[0].substring(0, vc[0].length() - vc[0].stripLeading().length());
                    String trail = vc[0].substring(vc[0].stripTrailing().length());
                    lines.set(i, m.group(1) + lead + e.getValue() + trail + vc[1]);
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
     * Mapa u jednom retku ({@code {cpus: "1", memory: 512M}}) s novim vrijednostima; ugniježđene zagrade ili
     * navodnici sa zarezom vraćaju null.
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

    /** Popis u jednom retku ({@code [internal, edge]}); null za ugniježđeno ili prazno. */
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
