package net.slavus.spaas.repo.migrations;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.RepoYaml;

/**
 * Postavljanje ključa na vrhu YAML mape uz što manju izmjenu teksta: redak {@code ključ: vrijednost} se zamijeni ili
 * doda na kraj, pa komentari i oblik ostatka datoteke ostaju (ručno uređen {@code cluster.yml}). Rezultat se provjerava
 * čitanjem: mora biti točno stara mapa s novom vrijednošću. Kad nije (npr. ključ s vrijednošću u više redaka), datoteka
 * se zapisuje iz stabla (polja ostaju sva, komentari ne).
 */
public final class TopLevelYaml {

    private TopLevelYaml() {}

    /** Vrijednost na vrhu mape; prazno kad ključa nema ili je {@code null}. */
    public static JsonNode get(byte[] yaml, String key) {
        JsonNode v = map(yaml).get(key);
        return v == null || v.isNull() ? null : v;
    }

    /**
     * {@code yaml} s ključem {@code key} postavljenim na {@code value} (cijeli broj ili jednostavan tekst bez znakova
     * koje YAML tumači). Isti sadržaj kad vrijednost već jest takva.
     *
     * @throws IllegalArgumentException kad datoteka nije YAML mapa
     */
    public static byte[] set(byte[] yaml, String key, Object value) {
        if (!(value instanceof Integer) && !(value instanceof String s && s.matches("[a-z][a-z0-9-]*"))) {
            throw new IllegalArgumentException("Nepodržana vrijednost za " + key + ": " + value);
        }
        ObjectNode before = map(yaml);
        ObjectNode expected = before.deepCopy();
        if (value instanceof Integer i) {
            expected.put(key, i);
        } else {
            expected.put(key, (String) value);
        }
        if (expected.equals(before)) return yaml;

        String text = new String(yaml, StandardCharsets.UTF_8);
        String line = key + ": " + value;
        Matcher m = Pattern.compile("(?m)^" + Pattern.quote(key) + ":[^\\r\\n]*$").matcher(text);
        String edited;
        if (before.has(key)) {
            edited = m.find() ? text.substring(0, m.start()) + line + text.substring(m.end()) : null;
        } else {
            edited = text.isEmpty() || text.endsWith("\n") ? text + line + "\n" : text + "\n" + line + "\n";
        }
        if (edited != null) {
            byte[] out = edited.getBytes(StandardCharsets.UTF_8);
            try {
                if (expected.equals(map(out))) return out;
            } catch (IllegalArgumentException e) {
                // tekstualna izmjena nije ispravan YAML: zapis iz stabla
            }
        }
        return RepoYaml.write(expected);
    }

    private static ObjectNode map(byte[] yaml) {
        JsonNode root;
        try {
            root = RepoYaml.read(yaml, JsonNode.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("YAML se ne može pročitati: " + e.getMessage(), e);
        }
        if (root instanceof ObjectNode o) return o;
        throw new IllegalArgumentException("YAML nije mapa");
    }
}
