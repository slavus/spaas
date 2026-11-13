package net.slavus.spaas.caddy;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.SpaasImages;

/**
 * Compose datoteka spaas Caddyja na edgeu ({@code <basePath>/<dir>/compose.yml}): L4 portove kontroler drži u
 * označenom bloku unutar {@code ports} servisa {@code caddy} ({@value #BEGIN} … {@value #END}), a sve ostalo (portovi,
 * mreže i mountovi starog Caddyja nakon preuzimanja, komentari) ostaje bajt po bajt kakvo jest. Compose bez bloka
 * (zapisan prije plana 5) dobiva ga na kraju popisa {@code ports:}. Popis mora biti blok redak po redak (stavke
 * uvučene ili u istoj uvlaci kao ključ, kratka ili duga sintaksa); {@code ports: [..]} se odbija.
 */
public final class CaddyCompose {

    public static final String BEGIN = "# spaas-l4: početak (portovi L4 ruta, generira kontroler)";
    public static final String END = "# spaas-l4: kraj";
    private static final Pattern PORTS = Pattern.compile("^(\\s*)ports:\\s*(#.*)?$");
    private static final Pattern ITEM = Pattern.compile("^(\\s*)-\\s*[\"']?([^\"'#\\s]+)[\"']?\\s*(#.*)?$");
    private static final Pattern DASH = Pattern.compile("^(\\s*)-(\\s+|$)(.*)$");
    private static final Pattern FIELD = Pattern.compile("^\\s*(?:-\\s+)?([a-z_]+):\\s*[\"']?([^\"'#\\s]*)[\"']?.*$");
    private static final Pattern IMAGE = Pattern.compile(
            "(?m)^(\\s*image:\\s*)[\"']?([^\\s\"'#]*/)?spaas/caddy([:@][^\\s\"'#]*)?[\"']?(\\s*(#.*)?)$");
    private static final Pattern PUBLISH = Pattern.compile("^[0-9]{1,5}:[0-9]{1,5}/(tcp|udp)$");

    private CaddyCompose() {}

    /** Blok {@code ports:}: redak ključa, uvlaka stavki ({@code -}), zadnji redak s sadržajem. */
    private record Block(int key, int keyIndent, String itemIndent, int last) {}

    private static Block block(String[] lines) {
        for (int i = 0; i < lines.length; i++) {
            Matcher m = PORTS.matcher(lines[i]);
            if (!m.matches()) continue;
            int k = m.group(1).length();
            String itemIndent = null;
            int last = i;
            for (int j = i + 1; j < lines.length; j++) {
                String l = lines[j];
                String t = l.strip();
                if (t.isEmpty() || t.startsWith("#")) continue;
                int indent = l.length() - l.stripLeading().length();
                Matcher d = DASH.matcher(l);
                boolean item = d.matches();
                if (indent < k || (indent == k && !item)) break;
                if (item && itemIndent == null) itemIndent = d.group(1);
                last = j;
            }
            return new Block(i, k, itemIndent == null ? " ".repeat(k + 2) : itemIndent, last);
        }
        return null;
    }

    /**
     * Sve objave u {@code ports:} (kratka sintaksa kakva jest; duga kao {@code published:target[/udp]}), i one u
     * L4 bloku. Prazno bez bloka {@code ports:}.
     */
    public static List<String> ports(String compose) {
        String[] lines = compose.split("\n", -1);
        Block b = block(lines);
        List<String> out = new ArrayList<>();
        if (b == null) return out;
        String published = null;
        String target = null;
        String protocol = null;
        boolean inLong = false;
        for (int j = b.key() + 1; j <= b.last(); j++) {
            String l = lines[j];
            String t = l.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            Matcher d = DASH.matcher(l);
            boolean item = d.matches() && d.group(1).equals(b.itemIndent());
            if (item) {
                if (inLong) out.add(longEntry(published, target, protocol));
                inLong = false;
                published = target = protocol = null;
                String rest = d.group(3).strip();
                if (rest.matches("^[a-z_]+:.*")) {
                    inLong = true;
                } else {
                    Matcher s = ITEM.matcher(l);
                    if (s.matches()) out.add(s.group(2));
                    continue;
                }
            }
            if (inLong) {
                Matcher f = FIELD.matcher(l);
                if (f.matches()) {
                    switch (f.group(1)) {
                        case "published" -> published = f.group(2);
                        case "target" -> target = f.group(2);
                        case "protocol" -> protocol = f.group(2);
                        default -> { }
                    }
                }
            }
        }
        if (inLong) out.add(longEntry(published, target, protocol));
        return out;
    }

    private static String longEntry(String published, String target, String protocol) {
        return (published == null ? "" : published) + ":" + (target == null ? "" : target)
                + ("udp".equals(protocol) ? "/udp" : "");
    }

    /** L4 objave iz označenog bloka ({@code 636:636/tcp}); prazno bez bloka. */
    public static List<String> l4Ports(String compose) {
        List<String> out = new ArrayList<>();
        boolean in = false;
        for (String line : compose.split("\n", -1)) {
            String t = line.strip();
            if (t.equals(BEGIN)) {
                in = true;
            } else if (t.equals(END)) {
                in = false;
            } else if (in) {
                Matcher m = ITEM.matcher(line);
                if (m.matches()) out.add(m.group(2));
            }
        }
        return out;
    }

    /**
     * Compose s točno {@code ports} u L4 bloku; svi ostali retci ostaju bajt po bajt.
     *
     * @throws IllegalArgumentException kad compose nema {@code ports:} kao blok redak po redak (npr. {@code ports: [..]})
     */
    public static String withL4Ports(String compose, List<String> ports) {
        for (String p : ports) {
            if (!PUBLISH.matcher(p).matches()) throw new IllegalArgumentException("Neispravna L4 objava: " + p);
        }
        String[] lines = compose.split("\n", -1);
        List<String> out = new ArrayList<>();
        int begin = -1;
        int end = -1;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].strip().equals(BEGIN)) begin = i;
            else if (lines[i].strip().equals(END) && begin >= 0) {
                end = i;
                break;
            }
        }
        if (begin >= 0 && end > begin) {
            String indent = lines[begin].substring(0, lines[begin].indexOf('#'));
            for (int i = 0; i < begin; i++) out.add(lines[i]);
            out.addAll(block(indent, ports));
            for (int i = end + 1; i < lines.length; i++) out.add(lines[i]);
            return String.join("\n", out);
        }
        Block b = block(lines);
        if (b == null) {
            throw new IllegalArgumentException("Compose spaas Caddyja nema popis ports: redak po redak (npr. ports: "
                    + "[..] u jednom retku); L4 portovi se ne mogu upisati");
        }
        for (int j = 0; j <= b.last(); j++) out.add(lines[j]);
        out.addAll(block(b.itemIndent(), ports));
        for (int j = b.last() + 1; j < lines.length; j++) out.add(lines[j]);
        return String.join("\n", out);
    }

    private static List<String> block(String indent, List<String> ports) {
        List<String> b = new ArrayList<>();
        b.add(indent + BEGIN);
        for (String p : ports) b.add(indent + "- \"" + p + "\"");
        b.add(indent + END);
        return b;
    }

    /** Image spaas Caddyja iz composea ({@code spaas/caddy:0.5.0}), ili null kad ga nema. */
    public static String image(String compose) {
        Matcher m = IMAGE.matcher(compose);
        if (!m.find()) return null;
        return (m.group(2) == null ? "" : m.group(2)) + "spaas/caddy" + (m.group(3) == null ? "" : m.group(3));
    }

    /** Pokreće li compose trenutni image ({@link SpaasImages#CADDY}). */
    public static boolean currentImage(String compose) {
        String i = image(compose);
        return i != null && i.equals(SpaasImages.CADDY);
    }

    /** Prvi tag {@code spaas/caddy} s modulom {@code layer4} (plan 5). */
    public static final String L4_SINCE = "0.5.0";
    private static final Pattern TAG = Pattern.compile("spaas/caddy:v?([0-9]+)\\.([0-9]+)(?:\\.([0-9]+))?([-+][^\\s]*)?$");

    /** Ima li Caddy iz composea modul {@code layer4} ({@link #imageHasL4}). */
    public static boolean hasL4(String compose) {
        return imageHasL4(image(compose));
    }

    /**
     * Ima li image modul {@code layer4}: {@link SpaasImages#CADDY} ili {@code spaas/caddy} s tagom
     * {@value #L4_SINCE} ili novijim (i nakon budućeg povećanja taga stariji image s L4 i dalje radi). Bez taga
     * (image prije plana 5), s digestom ili nepoznatim tagom: ne.
     */
    public static boolean imageHasL4(String image) {
        return imageAtLeast(image, L4_SINCE);
    }

    /**
     * Je li {@code image} {@link SpaasImages#CADDY} ili {@code spaas/caddy} s tagom {@code since} ({@code x.y.z}) ili
     * novijim; bez taga, s digestom ili nepoznatim tagom: ne.
     */
    public static boolean imageAtLeast(String image, String sinceTag) {
        if (image == null) return false;
        if (image.equals(SpaasImages.CADDY) || image.endsWith("/" + SpaasImages.CADDY)) return true;
        Matcher m = TAG.matcher(image);
        if (!m.find()) return false;
        int[] v = {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                m.group(3) == null ? 0 : Integer.parseInt(m.group(3))};
        String[] since = sinceTag.split("\\.");
        for (int i = 0; i < 3; i++) {
            int s = Integer.parseInt(since[i]);
            if (v[i] != s) return v[i] > s;
        }
        return true;
    }

    /** Compose s imageom {@code image} umjesto dosadašnjeg {@code spaas/caddy[:tag]}. */
    public static String withImage(String compose, String image) {
        Matcher m = IMAGE.matcher(compose);
        if (!m.find()) throw new IllegalArgumentException("Compose ne pokreće spaas/caddy");
        return compose.substring(0, m.start()) + m.group(1) + image + m.group(4) + compose.substring(m.end());
    }
}
