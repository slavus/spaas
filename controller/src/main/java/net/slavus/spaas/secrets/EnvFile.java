package net.slavus.spaas.secrets;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Nepromjenjiv .env sadržaj; čuva redoslijed unosa. */
public record EnvFile(List<EnvEntry> entries) {

    private static final Pattern RAW = Pattern.compile("^[A-Za-z0-9_./:@+-]*$");
    private static final Pattern KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    /** Neispravan ključ ili vrijednost; poruka (hrvatski) imenuje ključ. */
    public static final class InvalidEntryException extends IllegalArgumentException {
        private final String key;

        InvalidEntryException(String key, String message) {
            super(message);
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    public EnvFile {
        entries = List.copyOf(entries);
        for (EnvEntry e : entries) {
            check(e.key(), e.value());
        }
    }

    /** Ključ je ime varijable okoline; vrijednost mora stati u jedan red unutar jednostrukih navodnika. */
    private static void check(String key, String value) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw new InvalidEntryException(key, "Neispravan ključ varijable: [" + key
                    + "] (dopuštena su slova A-Z, brojke i _, bez brojke na početku)");
        }
        if (value == null) {
            throw new InvalidEntryException(key, "Varijabla " + key + " nema vrijednost");
        }
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw new InvalidEntryException(key, "Vrijednost varijable " + key + " ne smije sadržavati novi red");
        }
        if (value.indexOf('\'') >= 0) {
            throw new InvalidEntryException(key,
                    "Vrijednost varijable " + key + " ne smije sadržavati jednostruki navodnik");
        }
    }

    public static EnvFile parse(byte[] content) {
        List<EnvEntry> out = new ArrayList<>();
        for (String line : new String(content, StandardCharsets.UTF_8).split("\n", -1)) {
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            if (line.isBlank() || line.stripLeading().startsWith("#")) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            String value = line.substring(eq + 1);
            if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length() - 1);
            }
            out.add(new EnvEntry(key, value, isSecretKey(key)));
        }
        return new EnvFile(out);
    }

    /** Rezultat tolerantnog parsiranja: ono što se moglo prenijeti i poruke o preskočenim redovima. */
    public record LenientResult(EnvFile env, List<String> skipped) {}

    /**
     * Tolerantno čitanje tuđeg .env-a: prihvaća {@code export KEY=...} i vrijednosti u dvostrukim navodnicima
     * (bez obrade escapeova). Što se ne može prenijeti (neispravan red, jednostruki navodnik u vrijednosti)
     * ide u {@code skipped}; poruke imenuju ključ, nikad vrijednost.
     */
    public static LenientResult parseLenient(byte[] content) {
        List<EnvEntry> out = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        int lineNo = 0;
        for (String line : new String(content, StandardCharsets.UTF_8).split("\n", -1)) {
            lineNo++;
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) {
                continue;
            }
            if (t.startsWith("export ") || t.startsWith("export\t")) {
                t = t.substring("export".length()).stripLeading();
            }
            int eq = t.indexOf('=');
            String key = eq <= 0 ? null : t.substring(0, eq).strip();
            if (key == null || !KEY.matcher(key).matches()) {
                skipped.add("Red " + lineNo + " preskočen: nije oblika KLJUČ=vrijednost");
                continue;
            }
            String value = t.substring(eq + 1);
            if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length() - 1);
            } else if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
            }
            if (value.indexOf('\'') >= 0) {
                skipped.add("Varijabla " + key + " preskočena: vrijednost sadrži jednostruki navodnik"
                        + " i ne može se prenijeti");
                continue;
            }
            out.add(new EnvEntry(key, value, isSecretKey(key)));
        }
        return new LenientResult(new EnvFile(out), List.copyOf(skipped));
    }

    public byte[] serialize() {
        StringBuilder sb = new StringBuilder();
        for (EnvEntry e : entries) {
            String v = e.value();
            sb.append(e.key()).append('=');
            sb.append(RAW.matcher(v).matches() ? v : "'" + v + "'");
            sb.append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public EnvFile with(String key, String value) {
        check(key, value);
        List<EnvEntry> out = new ArrayList<>(entries);
        EnvEntry next = new EnvEntry(key, value, isSecretKey(key));
        for (int i = 0; i < out.size(); i++) {
            if (out.get(i).key().equals(key)) {
                out.set(i, next);
                return new EnvFile(out);
            }
        }
        out.add(next);
        return new EnvFile(out);
    }

    public EnvFile without(String key) {
        return new EnvFile(entries.stream().filter(e -> !e.key().equals(key)).toList());
    }

    /** PASS, SECRET, KEY ili TOKEN u imenu (spec 7), ili kratica PW na kraju ({@code LDAP_..._PW}, {@code MYSQL_PWD}). */
    public static boolean isSecretKey(String key) {
        String k = key.toUpperCase(Locale.ROOT);
        return k.contains("PASS") || k.contains("SECRET") || k.contains("KEY") || k.contains("TOKEN")
                || k.equals("PW") || k.endsWith("_PW") || k.endsWith("_PWD");
    }

    /** Ključevi koji su dodani, uklonjeni ili im se vrijednost razlikuje. */
    public Set<String> changedKeys(EnvFile other) {
        Map<String, String> mine = toMap();
        Map<String, String> theirs = other.toMap();
        Set<String> changed = new TreeSet<>();
        mine.forEach((k, v) -> {
            if (!v.equals(theirs.get(k))) {
                changed.add(k);
            }
        });
        theirs.keySet().stream().filter(k -> !mine.containsKey(k)).forEach(changed::add);
        return changed;
    }

    private Map<String, String> toMap() {
        Map<String, String> m = new LinkedHashMap<>();
        entries.forEach(e -> m.put(e.key(), e.value()));
        return m;
    }
}
