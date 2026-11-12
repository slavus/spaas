package net.slavus.spaas.metrics;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * Jedan redak Prometheus tekstnog formata: {@code ime{labela="vrijednost",...} vrijednost [timestamp]}. Labele
 * podržavaju escape {@code \"}, {@code \\} i {@code \n}. Komentari, prazni retci i vrijednosti {@code NaN} i
 * {@code ±Inf} se ne javljaju.
 */
public final class PromText {

    public record Metric(String name, Map<String, String> labels) {}

    private PromText() {}

    /** Javlja metriku retka; vraća false za oštećen redak (komentar i preskočena vrijednost nisu oštećeni). */
    public static boolean forEach(String line, BiConsumer<Metric, Double> out) {
        int n = line.length();
        int i = 0;
        while (i < n && isSpace(line.charAt(i))) {
            i++;
        }
        if (i == n || line.charAt(i) == '#') {
            return true;
        }
        int nameStart = i;
        while (i < n && line.charAt(i) != '{' && !isSpace(line.charAt(i))) {
            i++;
        }
        String name = line.substring(nameStart, i);
        if (name.isEmpty()) {
            return false;
        }
        Map<String, String> labels = new LinkedHashMap<>();
        if (i < n && line.charAt(i) == '{') {
            i = labels(line, i + 1, labels);
            if (i < 0) {
                return false;
            }
        }
        while (i < n && isSpace(line.charAt(i))) {
            i++;
        }
        int valueStart = i;
        while (i < n && !isSpace(line.charAt(i))) {
            i++;
        }
        String value = line.substring(valueStart, i);
        if (value.isEmpty()) {
            return false;
        }
        switch (value) {
            case "NaN", "+Inf", "-Inf", "Inf" -> {
                return true;
            }
            default -> {}
        }
        double v;
        try {
            v = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return false;
        }
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return true;
        }
        out.accept(new Metric(name, labels), v);
        return true;
    }

    /** Čita labele do {@code }}; vraća indeks iza nje ili -1 za oštećen zapis. */
    private static int labels(String line, int i, Map<String, String> labels) {
        int n = line.length();
        StringBuilder value = new StringBuilder();
        while (true) {
            while (i < n && (isSpace(line.charAt(i)) || line.charAt(i) == ',')) {
                i++;
            }
            if (i >= n) {
                return -1;
            }
            if (line.charAt(i) == '}') {
                return i + 1;
            }
            int keyStart = i;
            while (i < n && line.charAt(i) != '=' && line.charAt(i) != '}' && !isSpace(line.charAt(i))) {
                i++;
            }
            String key = line.substring(keyStart, i);
            if (key.isEmpty() || i + 1 >= n || line.charAt(i) != '=' || line.charAt(i + 1) != '"') {
                return -1;
            }
            i += 2;
            value.setLength(0);
            boolean closed = false;
            while (i < n) {
                char c = line.charAt(i++);
                if (c == '"') {
                    closed = true;
                    break;
                }
                if (c == '\\' && i < n) {
                    char e = line.charAt(i++);
                    value.append(switch (e) {
                        case 'n' -> '\n';
                        case '"' -> '"';
                        case '\\' -> '\\';
                        default -> e;
                    });
                } else {
                    value.append(c);
                }
            }
            if (!closed) {
                return -1;
            }
            labels.put(key, value.toString());
        }
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t';
    }
}
