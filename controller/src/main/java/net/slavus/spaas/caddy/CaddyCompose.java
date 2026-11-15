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
    /**
     * Ime repozitorija spaas Caddyja: lokalno {@code spaas/caddy} (prije registryja) ili {@code spaas-caddy}
     * ({@code <prefiks>/spaas-caddy}, {@link SpaasImages#caddy()}). Isti uzorak koriste {@code CaddyApplier} i kolektor
     * ({@code images/node/spaas-metrics}).
     */
    public static final String NAME = "spaas[/-]caddy";
    private static final Pattern IMAGE = Pattern.compile(
            "(?m)^(\\s*image:\\s*)[\"']?((?:[^\\s\"'#]*/)?" + NAME + "(?:[:@][^\\s\"'#]*)?)[\"']?(\\s*(#.*)?)$");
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

    /**
     * Treba li Caddy biti na overlayu ({@code swarm.overlay}): u Swarm načinu i za vrijeme svakog prijelaza mreže (prema
     * Swarmu ga trebaju upstreami prebačenih nodeova, a prema WireGuardu se overlay uklanja tek na kraju, kad na njemu
     * više nema kontejnera).
     */
    public static boolean onOverlay(net.slavus.spaas.repo.ClusterConfig c) {
        return c.network() == net.slavus.spaas.repo.ClusterConfig.Network.SWARM || c.networkMigration() != null;
    }

    /**
     * Compose s vanjskom mrežom {@code network} na kontejneru {@code caddy} ({@code on}) ili bez nje. Dodaje se kao
     * dodatne mreže preuzetog Caddyja ({@code - "<mreža>"} na kraju popisa {@code networks:} servisa i
     * {@code "<mreža>": external: true} na kraju mreža na vrhu), a uklanjaju se točno ti retci, pa povratak daje iste
     * bajtove; sve ostalo ostaje kakvo jest. Mreža koja je već tu (ili je nema) ne mijenja ništa.
     *
     * @throws IllegalArgumentException kad compose nema mreže kao popis redak po redak
     */
    public static String withNetwork(String compose, String network, boolean on) {
        List<String> lines = new ArrayList<>(List.of(compose.split("\n", -1)));
        int svcNets = -1;
        int topNets = -1;
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            if (l.equals("networks:")) {
                topNets = i;
            } else if (svcNets < 0 && topNets < 0 && l.matches("^\\s+networks:\\s*(#.*)?$")) {
                svcNets = i;
            }
        }
        if (svcNets < 0 || topNets < 0) {
            throw new IllegalArgumentException("Compose spaas Caddyja nema mreže redak po redak; mreža " + network
                    + " se ne može upisati");
        }
        String item = "- \"" + network + "\"";
        String def = "  \"" + network + "\":";
        int svcIndent = lines.get(svcNets).length() - lines.get(svcNets).stripLeading().length();
        int svcLast = svcNets;
        int itemAt = -1;
        String itemIndent = null;
        for (int j = svcNets + 1; j < lines.size(); j++) {
            String l = lines.get(j);
            String t = l.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int indent = l.length() - l.stripLeading().length();
            if (indent < svcIndent || (indent == svcIndent && !t.startsWith("-"))) break;
            if (!t.startsWith("-")) {
                throw new IllegalArgumentException("Mreže spaas Caddyja nisu popis; mreža " + network
                        + " se ne može upisati");
            }
            if (itemIndent == null) itemIndent = l.substring(0, indent);
            if (t.equals(item) || t.equals("- " + network)) itemAt = j;
            svcLast = j;
        }
        int defAt = -1;
        int defEnd = -1;
        for (int j = topNets + 1; j < lines.size(); j++) {
            String l = lines.get(j);
            if (!l.isEmpty() && !Character.isWhitespace(l.charAt(0)) && !l.startsWith("#")) break;
            if (l.equals(def) || l.equals("  " + network + ":")) {
                defAt = j;
                defEnd = j + 1;
                while (defEnd < lines.size() && lines.get(defEnd).startsWith("    ")) defEnd++;
            }
        }
        if (on) {
            if (defAt < 0) {
                int last = topNets;
                for (int j = topNets + 1; j < lines.size(); j++) {
                    String l = lines.get(j);
                    if (!l.isEmpty() && !Character.isWhitespace(l.charAt(0)) && !l.startsWith("#")) break;
                    if (!l.isBlank() && !l.strip().startsWith("#")) last = j;
                }
                lines.add(last + 1, def);
                lines.add(last + 2, "    external: true");
            }
            if (itemAt < 0) {
                lines.add(svcLast + 1, (itemIndent == null ? " ".repeat(svcIndent + 2) : itemIndent) + item);
            }
        } else {
            // od kraja prema početku, da indeksi ostanu točni
            if (defAt >= 0) lines.subList(defAt, defEnd).clear();
            if (itemAt >= 0) lines.remove(itemAt);
        }
        return String.join("\n", lines);
    }

    /**
     * Image spaas Caddyja iz composea ({@code ghcr.io/slavus/spaas-caddy:0.6.0}, starije {@code spaas/caddy:0.5.0}),
     * ili null kad ga nema.
     */
    public static String image(String compose) {
        Matcher m = IMAGE.matcher(compose);
        return m.find() ? DEFAULT_VAR.matcher(m.group(2)).replaceAll("$1") : null;
    }

    /**
     * {@code ${VAR:-zadano}} u imenu imagea (predložak {@code deploy/gateway/caddy/compose.yml}:
     * {@code ${SPAAS_IMAGES_PREFIX:-ghcr.io/slavus}/spaas-caddy:<tag>}): zadana vrijednost, kao docker compose kad
     * varijabla nije postavljena.
     */
    private static final Pattern DEFAULT_VAR = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*:-([^}]*)}");

    /**
     * Pokreće li compose trenutni image: {@link SpaasImages#caddy()} ili isti tag pod lokalnim imenom
     * {@code spaas/caddy:<CADDY_TAG>} (samo preimenovanje, isti build kontekst; nadogradnja nije potrebna).
     */
    public static boolean currentImage(String compose) {
        return isCurrent(image(compose));
    }

    /** {@link #currentImage(String)} za ime imagea. */
    public static boolean isCurrent(String image) {
        return image != null && (image.equals(SpaasImages.caddy())
                || image.equals("spaas/caddy:" + SpaasImages.CADDY_TAG));
    }

    /** Prvi tag spaas Caddyja ({@link #NAME}) s modulom {@code layer4} (plan 5). */
    public static final String L4_SINCE = "0.5.0";
    private static final Pattern TAG = Pattern.compile(
            "^(?:[^\\s/]+/)*" + NAME + ":v?([0-9]+)\\.([0-9]+)(?:\\.([0-9]+))?([-+][^\\s]*)?$");

    /** Ima li Caddy iz composea modul {@code layer4} ({@link #imageHasL4}). */
    public static boolean hasL4(String compose) {
        return imageHasL4(image(compose));
    }

    /**
     * Ima li image modul {@code layer4}: {@link SpaasImages#caddy()} ili spaas Caddy ({@link #NAME}) s tagom
     * {@value #L4_SINCE} ili novijim (i nakon budućeg povećanja taga stariji image s L4 i dalje radi). Bez taga
     * (image prije plana 5), s digestom ili nepoznatim tagom: ne.
     */
    public static boolean imageHasL4(String image) {
        return imageAtLeast(image, L4_SINCE);
    }

    /**
     * Je li {@code image} {@link SpaasImages#caddy()} ili spaas Caddy ({@link #NAME}) s tagom {@code since}
     * ({@code x.y.z}) ili novijim; bez taga, s digestom ili nepoznatim tagom: ne.
     */
    public static boolean imageAtLeast(String image, String sinceTag) {
        if (image == null) return false;
        if (image.equals(SpaasImages.caddy())) return true;
        Matcher m = TAG.matcher(image);
        if (!m.matches()) return false;
        int[] v = {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                m.group(3) == null ? 0 : Integer.parseInt(m.group(3))};
        String[] since = sinceTag.split("\\.");
        for (int i = 0; i < 3; i++) {
            int s = Integer.parseInt(since[i]);
            if (v[i] != s) return v[i] > s;
        }
        return true;
    }

    /** Compose s imageom {@code image} umjesto dosadašnjeg spaas Caddyja ({@link #NAME}). */
    public static String withImage(String compose, String image) {
        Matcher m = IMAGE.matcher(compose);
        if (!m.find()) throw new IllegalArgumentException("Compose ne pokreće spaas/caddy");
        return compose.substring(0, m.start()) + m.group(1) + image + m.group(3) + compose.substring(m.end());
    }
}
