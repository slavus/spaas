package net.slavus.spaas.secrets;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Doslovne tajne u tuđoj compose datoteci: ključ koji izgleda kao tajna ({@link EnvFile#isSecretKey}) s vrijednošću
 * od barem 6 znakova nakon uklanjanja referenci {@code ${X}} i {@code $X}. Traži se u obliku mape
 * ({@code KEY: value}) i liste ({@code - KEY=value}) bilo gdje u datoteci, pa i u {@code x-*} blokovima i sidrima.
 */
public final class ComposeSecrets {

    static final int MIN_LENGTH = 6;
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    /** {@code KEY: value}, {@code - KEY=value}, uz navodnike oko ključa ili cijelog zapisa. */
    private static final Pattern LINE = Pattern.compile(
            "^\\s*(?:-\\s*)?[\"']?([A-Za-z_][A-Za-z0-9_.-]*)[\"']?\\s*(?::(?:\\s+|$)|=)(.*)$");
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{[A-Za-z_][A-Za-z0-9_]*}|\\$[A-Za-z_][A-Za-z0-9_]*");

    private ComposeSecrets() {}

    /** Imena ključeva s doslovnom tajnom (nikad vrijednosti), abecedno. */
    public static Set<String> literalSecretKeys(byte[] compose) {
        Set<String> out = new TreeSet<>();
        String text = new String(compose, StandardCharsets.UTF_8);
        for (String line : text.split("\n")) {
            Matcher m = LINE.matcher(line.endsWith("\r") ? line.substring(0, line.length() - 1) : line);
            if (m.matches() && isLiteralSecret(m.group(1), lineValue(m.group(2)))) {
                out.add(m.group(1));
            }
        }
        try {
            walk(YAML.readTree(compose), out);
        } catch (java.io.IOException | RuntimeException e) {
            // neispravan YAML ili sidra koja parser ne razrješava: dovoljno je čitanje po linijama
        }
        return out;
    }

    private static void walk(JsonNode n, Set<String> out) {
        if (n == null) return;
        if (n.isObject()) {
            for (Map.Entry<String, JsonNode> e : n.properties()) {
                JsonNode v = e.getValue();
                if (v.isValueNode() && isLiteralSecret(e.getKey(), v.asText())) {
                    out.add(e.getKey());
                }
                walk(v, out);
            }
        } else if (n.isArray()) {
            for (JsonNode item : n) {
                if (item.isTextual()) {
                    String s = item.asText();
                    int eq = s.indexOf('=');
                    if (eq > 0 && isLiteralSecret(s.substring(0, eq).strip(), s.substring(eq + 1))) {
                        out.add(s.substring(0, eq).strip());
                    }
                }
                walk(item, out);
            }
        }
    }

    /** Vrijednost iz linije: bez navodnika, komentara i završnog navodnika cijelog zapisa liste. */
    private static String lineValue(String raw) {
        String v = raw.strip();
        if (v.startsWith("\"") || v.startsWith("'")) {
            char q = v.charAt(0);
            int end = v.indexOf(q, 1);
            return end < 0 ? v.substring(1) : v.substring(1, end);
        }
        int comment = v.indexOf(" #");
        if (comment >= 0) v = v.substring(0, comment);
        if (v.endsWith("\"") || v.endsWith("'")) v = v.substring(0, v.length() - 1);
        if (v.startsWith("&") || v.startsWith("*") || v.equals("|") || v.equals(">")) return "";
        return v.strip();
    }

    private static final Pattern FILE_PATH = Pattern.compile("/[A-Za-z0-9._/-]+");

    private static boolean isLiteralSecret(String key, String value) {
        if (key == null || value == null || !EnvFile.isSecretKey(key)) return false;
        String literal = REFERENCE.matcher(value).replaceAll("").replace("$$", "$").strip();
        // *_FILE s apsolutnom putanjom je putanja datoteke (npr. ključ koji isporučuje spaas.tls), ne tajna
        if (key.toUpperCase(java.util.Locale.ROOT).endsWith("_FILE") && FILE_PATH.matcher(literal).matches()) {
            return false;
        }
        return literal.length() >= MIN_LENGTH;
    }
}
