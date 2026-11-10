package net.slavus.spaas.caddy;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.SpaasImages;

/**
 * Compose datoteka spaas Caddyja na edgeu ({@code <basePath>/<dir>/compose.yml}): L4 portove kontroler drži u
 * označenom bloku unutar {@code ports} servisa {@code caddy} ({@value #BEGIN} … {@value #END}), a sve ostalo (portovi,
 * mreže i mountovi starog Caddyja nakon preuzimanja, komentari) ostaje redak po redak kakvo jest. Compose bez bloka
 * (zapisan prije plana 5) dobiva ga odmah ispod {@code ports:}.
 */
public final class CaddyCompose {

    public static final String BEGIN = "# spaas-l4: početak (portovi L4 ruta, generira kontroler)";
    public static final String END = "# spaas-l4: kraj";
    private static final Pattern PORTS = Pattern.compile("^(\\s*)ports:\\s*(#.*)?$");
    private static final Pattern ITEM = Pattern.compile("^(\\s*)-\\s*[\"']?([^\"'#\\s]+)[\"']?\\s*(#.*)?$");
    private static final Pattern IMAGE = Pattern.compile(
            "(?m)^(\\s*image:\\s*)[\"']?([^\\s\"'#]*/)?spaas/caddy([:@][^\\s\"'#]*)?[\"']?(\\s*(#.*)?)$");
    private static final Pattern PUBLISH = Pattern.compile("^[0-9]{1,5}:[0-9]{1,5}/(tcp|udp)$");

    private CaddyCompose() {}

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
     * Compose s točno {@code ports} u L4 bloku.
     *
     * @throws IllegalArgumentException kad compose nema {@code ports:} kao popis redaka (npr. {@code ports: [..]})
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
        for (int i = 0; i < lines.length; i++) {
            Matcher m = PORTS.matcher(lines[i]);
            if (!m.matches()) continue;
            // uvlaka stavki: iz prve stavke popisa, inače dva razmaka više od ključa
            String indent = m.group(1) + "  ";
            int last = i;
            for (int j = i + 1; j < lines.length; j++) {
                Matcher item = ITEM.matcher(lines[j]);
                if (!item.matches() || item.group(1).length() <= m.group(1).length()) break;
                if (last == i) indent = item.group(1);
                last = j;
            }
            for (int j = 0; j <= last; j++) out.add(lines[j]);
            out.addAll(block(indent, ports));
            for (int j = last + 1; j < lines.length; j++) out.add(lines[j]);
            return String.join("\n", out);
        }
        throw new IllegalArgumentException("Compose spaas Caddyja nema popis ports: redak po redak; L4 portovi se ne "
                + "mogu upisati");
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

    /** Pokreće li compose trenutni image ({@link SpaasImages#CADDY}, s L4 modulom). */
    public static boolean currentImage(String compose) {
        String i = image(compose);
        return i != null && i.equals(SpaasImages.CADDY);
    }

    /** Compose s imageom {@code image} umjesto dosadašnjeg {@code spaas/caddy[:tag]}. */
    public static String withImage(String compose, String image) {
        Matcher m = IMAGE.matcher(compose);
        if (!m.find()) throw new IllegalArgumentException("Compose ne pokreće spaas/caddy");
        return compose.substring(0, m.start()) + m.group(1) + image + m.group(4) + compose.substring(m.end());
    }
}
