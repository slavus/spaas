package net.slavus.spaas.compose;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.ClusterConfig;

/**
 * Ime mreže gatewaya u composeu predloška. Predlošci (ugrađeni i katalog) pišu {@code spaas-network}; klaster
 * postavljen prije plana 13 radi na staroj mreži {@code edge} ({@link ClusterConfig#gatewayNetworkName()}), a stari
 * katalog može još pisati {@code edge}. {@link #rename} zamjenjuje drugu mrežu gatewaya imenom klastera, tekstualno (da
 * komentari ostanu) i samo unutar blokova {@code networks:}: servis ili volumen istog imena se ne dira.
 */
public final class GatewayNetwork {

    private static final Pattern BLOCK = Pattern.compile("^(\\s*)networks:\\s*(#.*)?$");
    private static final Pattern FLOW = Pattern.compile("^(\\s*networks:\\s*\\[)([^\\]]*)(\\].*)$");

    private GatewayNetwork() {}

    /** Compose s mrežom gatewaya {@code gw}; bez promjene vraća isti niz. */
    public static byte[] rename(byte[] compose, String gw) {
        String other = ClusterConfig.GATEWAY_NETWORKS.stream().filter(n -> !n.equals(gw)).findFirst().orElse(null);
        if (other == null || !ClusterConfig.GATEWAY_NETWORKS.contains(gw)) return compose;
        String text = new String(compose, StandardCharsets.UTF_8);
        if (!text.contains(other)) return compose;
        String[] lines = text.split("\n", -1);
        List<String> out = new ArrayList<>(lines.length);
        int blockIndent = -1;
        Pattern item = Pattern.compile("^(\\s*-\\s*[\"']?)" + Pattern.quote(other) + "([\"']?\\s*(#.*)?)$");
        // vanjsko ime mreže ({@code name: edge} pod ključem u gornjem bloku networks:)
        Pattern name = Pattern.compile("^(\\s+name:\\s*[\"']?)" + Pattern.quote(other) + "([\"']?\\s*(#.*)?)$");
        Pattern key = Pattern.compile("^(\\s*)" + Pattern.quote(other) + "(:.*)$");
        boolean changed = false;
        for (String line : lines) {
            String l = line;
            int indent = indentOf(line);
            boolean blank = line.isBlank() || line.strip().startsWith("#");
            if (blockIndent >= 0 && !blank && indent <= blockIndent) blockIndent = -1;
            Matcher flow = FLOW.matcher(line);
            Matcher block = BLOCK.matcher(line);
            if (flow.matches()) {
                List<String> parts = new ArrayList<>();
                for (String p : flow.group(2).split(",", -1)) {
                    String v = p.strip();
                    boolean quoted = v.length() > 2 && (v.charAt(0) == '"' || v.charAt(0) == '\'')
                            && v.charAt(v.length() - 1) == v.charAt(0);
                    parts.add((quoted ? v.substring(1, v.length() - 1) : v).equals(other) ? p.replace(other, gw) : p);
                }
                l = flow.group(1) + String.join(",", parts) + flow.group(3);
            } else if (block.matches()) {
                blockIndent = block.group(1).length();
            } else if (blockIndent >= 0 && !blank) {
                Matcher m = item.matcher(line);
                Matcher k = key.matcher(line);
                Matcher n = name.matcher(line);
                if (m.matches()) {
                    l = m.group(1) + gw + m.group(2);
                } else if (blockIndent == 0 && n.matches()) {
                    l = n.group(1) + gw + n.group(2);
                } else if (k.matches() && isDirectChild(lines, out.size(), indent, blockIndent)) {
                    l = k.group(1) + gw + k.group(2);
                }
            }
            changed |= !l.equals(line);
            out.add(l);
        }
        return changed ? String.join("\n", out).getBytes(StandardCharsets.UTF_8) : compose;
    }

    /** Ključ je izravno dijete bloka {@code networks:} (prvi ne-prazni redak bloka određuje uvlaku djece). */
    private static boolean isDirectChild(String[] lines, int index, int indent, int blockIndent) {
        for (int i = index - 1; i >= 0; i--) {
            String l = lines[i];
            if (l.isBlank() || l.strip().startsWith("#")) continue;
            int in = indentOf(l);
            if (BLOCK.matcher(l).matches() && in == blockIndent) return indent > blockIndent;
            if (in <= blockIndent) return false;
            if (in < indent) return false;
        }
        return false;
    }

    private static int indentOf(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        return i;
    }
}
