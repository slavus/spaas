package net.slavus.spaas.secrets;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Nepromjenjiv .env sadržaj; čuva redoslijed unosa, komentare (uz varijablu koju prethode, {@code footer} iza zadnje)
 * i ručnu oznaku tajne.
 *
 * <p>Ručna oznaka tajne zapisuje se samo kad se razlikuje od zadane iz imena, kao red {@code # spaas:secret KLJUČ}
 * ili {@code # spaas:plain KLJUČ} neposredno prije varijable. Tako živi u šifriranom {@code .env.age} uz vrijednost
 * (jedan izvor, isti commit, ključevi ostaju šifrirani), a docker compose taj red čita kao komentar.
 */
public record EnvFile(List<EnvEntry> entries, String footer) {

    private static final Pattern RAW = Pattern.compile("^[A-Za-z0-9_./:@+-]*$");
    private static final Pattern KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern DIRECTIVE = Pattern.compile("^# spaas:(secret|plain) ([A-Za-z_][A-Za-z0-9_]*)$");
    /** {@code KLJUČ=vrijednost} bilo gdje u komentaru; vrijednost do razmaka ili u navodnicima */
    private static final Pattern COMMENT_ASSIGNMENT =
            Pattern.compile("([A-Za-z_][A-Za-z0-9_]*)([ \\t]*=[ \\t]*)('[^'\\r\\n]*'?|\"[^\"\\r\\n]*\"?|\\S+)");
    /** zamjena za vrijednost tajne u komentaru koji ide u preglednik */
    public static final String MASK = "••••";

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
            checkComment(e.key(), e.comment());
        }
        checkComment(null, footer);
    }

    public EnvFile(List<EnvEntry> entries) {
        this(entries, null);
    }

    /**
     * Komentar smije imati samo prazne redove i redove s {@code #}: inače bi se kroz komentar mogla podmetnuti
     * varijabla. Ni direktiva {@code # spaas:...} ne smije doći kroz komentar (oznaka tajne ide kroz {@code secret}).
     */
    private static void checkComment(String key, String comment) {
        if (comment == null) {
            return;
        }
        String where = key == null ? "na kraju .env-a" : "uz varijablu " + key;
        if (comment.indexOf('\r') >= 0) {
            throw new InvalidEntryException(key, "Komentar " + where + " ne smije sadržavati znak \\r");
        }
        for (String line : comment.split("\n", -1)) {
            if (!line.isBlank() && !line.stripLeading().startsWith("#")) {
                throw new InvalidEntryException(key, "Komentar " + where + " smije imati samo redove koji počinju s #");
            }
            if (DIRECTIVE.matcher(line.strip()).matches()) {
                throw new InvalidEntryException(key, "Komentar " + where + " ne smije sadržavati red # spaas:");
            }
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
        Map<String, Boolean> flags = new HashMap<>();
        List<String> pending = new ArrayList<>();
        String text = new String(content, StandardCharsets.UTF_8);
        if (text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        for (String line : text.isEmpty() ? new String[0] : text.split("\n", -1)) {
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            Matcher directive = DIRECTIVE.matcher(line.strip());
            if (directive.matches()) {
                flags.put(directive.group(2), directive.group(1).equals("secret"));
                continue;
            }
            if (line.isBlank()) {
                pending.add("");
                continue;
            }
            if (line.stripLeading().startsWith("#")) {
                pending.add(line);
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
            out.add(new EnvEntry(key, value, isSecretKey(key), joined(pending)));
            pending.clear();
        }
        List<EnvEntry> flagged = out.stream()
                .map(e -> flags.containsKey(e.key())
                        ? new EnvEntry(e.key(), e.value(), flags.get(e.key()), e.comment())
                        : e)
                .toList();
        return new EnvFile(flagged, joined(pending));
    }

    /**
     * Kao Docker Compose: komentar u retku počinje s {@code #} ispred kojeg je razmak ili tabulator. Za vrijednost bez
     * navodnika sve od tog mjesta (i razmaci prije) nije dio vrijednosti; za vrijednost u navodnicima samo ono iza
     * zatvarajućeg navodnika. {@code #} bez razmaka ispred ({@code A=x#y}) ili unutar navodnika ostaje u vrijednosti.
     */
    static String withoutInlineComment(String value) {
        if (value.startsWith("'") || value.startsWith("\"")) {
            int close = value.indexOf(value.charAt(0), 1);
            if (close > 0 && close < value.length() - 1
                    && value.substring(close + 1).matches("[ \\t]+#.*")) {
                return value.substring(0, close + 1);
            }
            return value;
        }
        java.util.regex.Matcher m = INLINE_COMMENT.matcher(value);
        return m.find() ? value.substring(0, m.start()) : value;
    }

    private static final Pattern INLINE_COMMENT = Pattern.compile("[ \\t]+#");

    private static String joined(List<String> lines) {
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    /** Vrijednost bez navodnika, u jednostrukim ili u dvostrukim navodnicima ({@link LenientResult#quoting()}). */
    public static final String RAW_QUOTING = "raw";
    public static final String SINGLE_QUOTING = "single";
    public static final String DOUBLE_QUOTING = "double";

    /**
     * Rezultat tolerantnog parsiranja: ono što se moglo prenijeti, poruke o preskočenim redovima i način navođenja
     * vrijednosti po ključu ({@link #RAW_QUOTING}, {@link #SINGLE_QUOTING}, {@link #DOUBLE_QUOTING}).
     */
    public record LenientResult(EnvFile env, List<String> skipped, Map<String, String> quoting) {
        public LenientResult(EnvFile env, List<String> skipped) {
            this(env, skipped, Map.of());
        }
    }

    /**
     * Navodnici kakve {@link #serialize()} zapisuje za vrijednost: bez njih kad je vrijednost „sirova“, inače
     * jednostruki (docker compose tada ne interpolira {@code $} i ne obrađuje {@code \}).
     */
    public static String storedQuoting(String value) {
        return RAW.matcher(value).matches() ? RAW_QUOTING : SINGLE_QUOTING;
    }

    /**
     * Znači li ista vrijednost isto u oba načina navođenja za docker compose: {@code $} se interpolira bez navodnika i
     * u dvostrukim navodnicima, a {@code \} se obrađuje samo u dvostrukim.
     */
    public static boolean sameMeaning(String value, String quoting, String other) {
        boolean interp = !SINGLE_QUOTING.equals(quoting);
        boolean interpOther = !SINGLE_QUOTING.equals(other);
        boolean esc = DOUBLE_QUOTING.equals(quoting);
        boolean escOther = DOUBLE_QUOTING.equals(other);
        return !(value.indexOf('$') >= 0 && interp != interpOther) && !(value.indexOf('\\') >= 0 && esc != escOther);
    }

    /**
     * Tolerantno čitanje tuđeg .env-a: prihvaća {@code export KEY=...} i vrijednosti u dvostrukim navodnicima
     * (bez obrade escapeova). Što se ne može prenijeti (neispravan red, jednostruki navodnik u vrijednosti)
     * ide u {@code skipped}; poruke imenuju ključ, nikad vrijednost.
     */
    public static LenientResult parseLenient(byte[] content) {
        return parseLenient(content, false);
    }

    /**
     * Kao {@link #parseLenient(byte[])}; uz {@code keepComments} komentari ostaju uz sljedeću varijablu (ili na kraju)
     * i vrijede oznake {@code # spaas:secret|plain KLJUČ}, kao kod {@link #parse(byte[])}.
     */
    public static LenientResult parseLenient(byte[] content, boolean keepComments) {
        List<EnvEntry> out = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Map<String, String> quoting = new LinkedHashMap<>();
        Map<String, Boolean> flags = new HashMap<>();
        List<String> pending = new ArrayList<>();
        String text = new String(content, StandardCharsets.UTF_8);
        if (keepComments && text.endsWith("\n")) {
            text = text.substring(0, text.length() - 1);
        }
        int lineNo = 0;
        for (String line : keepComments && text.isEmpty() ? new String[0] : text.split("\n", -1)) {
            lineNo++;
            if (line.endsWith("\r")) {
                line = line.substring(0, line.length() - 1);
            }
            String t = line.strip();
            if (keepComments) {
                Matcher directive = DIRECTIVE.matcher(t);
                if (directive.matches()) {
                    flags.put(directive.group(2), directive.group(1).equals("secret"));
                    continue;
                }
                if (t.isEmpty()) {
                    pending.add("");
                    continue;
                }
                if (t.startsWith("#")) {
                    pending.add(line);
                    continue;
                }
            }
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
            String value = withoutInlineComment(t.substring(eq + 1));
            String q = RAW_QUOTING;
            if (value.length() >= 2 && value.startsWith("'") && value.endsWith("'")) {
                value = value.substring(1, value.length() - 1);
                q = SINGLE_QUOTING;
            } else if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                value = value.substring(1, value.length() - 1);
                q = DOUBLE_QUOTING;
            }
            if (value.indexOf('\'') >= 0) {
                skipped.add("Varijabla " + key + " preskočena: vrijednost sadrži jednostruki navodnik"
                        + " i ne može se prenijeti");
                pending.clear();
                continue;
            }
            boolean secret = flags.getOrDefault(key, isSecretKey(key));
            out.add(new EnvEntry(key, value, secret, keepComments ? joined(pending) : null));
            pending.clear();
            quoting.put(key, q);
        }
        return new LenientResult(new EnvFile(out, keepComments ? joined(pending) : null), List.copyOf(skipped),
                Map.copyOf(quoting));
    }

    public byte[] serialize() {
        StringBuilder sb = new StringBuilder();
        for (EnvEntry e : entries) {
            if (e.comment() != null) {
                sb.append(e.comment()).append('\n');
            }
            if (e.secret() != isSecretKey(e.key())) {
                sb.append("# spaas:").append(e.secret() ? "secret " : "plain ").append(e.key()).append('\n');
            }
            String v = e.value();
            sb.append(e.key()).append('=');
            sb.append(RAW.matcher(v).matches() ? v : "'" + v + "'");
            sb.append('\n');
        }
        if (footer != null) {
            sb.append(footer).append('\n');
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** Nova vrijednost; postojeća varijabla zadržava mjesto, komentar i ručnu oznaku tajne. */
    public EnvFile with(String key, String value) {
        check(key, value);
        List<EnvEntry> out = new ArrayList<>(entries);
        for (int i = 0; i < out.size(); i++) {
            EnvEntry e = out.get(i);
            if (e.key().equals(key)) {
                out.set(i, new EnvEntry(key, value, e.secret(), e.comment()));
                return new EnvFile(out, footer);
            }
        }
        out.add(new EnvEntry(key, value, isSecretKey(key)));
        return new EnvFile(out, footer);
    }

    public EnvFile without(String key) {
        return new EnvFile(entries.stream().filter(e -> !e.key().equals(key)).toList(), footer);
    }

    /** Je li ključ tajna u ovom .env-u: ručna oznaka postojeće varijable, inače zadana iz imena. */
    public boolean isSecret(String key) {
        return entries.stream().filter(e -> e.key().equals(key)).findFirst()
                .map(EnvEntry::secret).orElseGet(() -> isSecretKey(key));
    }

    /** Najkraća vrijednost tajne koja se u komentarima maskira i doslovno (kraće bi maskiralo obične riječi). */
    public static final int MIN_MASKED_VALUE = 6;

    /**
     * Komentar za preglednik: vrijednost svake dodjele tajne u komentaru ({@code #DB_PASSWORD=stara}) zamijenjena je s
     * {@link #MASK}, jer GUI nikad ne dobiva vrijednosti tajni. Tajna je po {@link #isSecret} ovog .env-a.
     */
    public static String maskComment(String comment, EnvFile file) {
        return maskComment(comment, file, false);
    }

    /**
     * Kao {@link #maskComment(String, EnvFile)}; uz {@code maskValues} (korisnik bez prava čitanja tajni) i svaka
     * doslovna pojava trenutne vrijednosti tajne od barem {@value #MIN_MASKED_VALUE} znakova postaje {@link #MASK}.
     */
    public static String maskComment(String comment, EnvFile file, boolean maskValues) {
        if (comment == null) {
            return null;
        }
        List<String> lines = new ArrayList<>();
        for (String line : comment.split("\n", -1)) {
            lines.add(maskLine(line, file, maskValues, null));
        }
        return String.join("\n", lines);
    }

    /**
     * Jedan red: dodjele tajni i (uz {@code maskValues}) doslovne vrijednosti tajni postaju {@link #MASK}. U
     * {@code deps} (ako nije null) idu ključevi o kojima maska ovisi: dodjela {@code "a:"+ključ}, vrijednost
     * {@code "v:"+ključ}.
     */
    private static String maskLine(String line, EnvFile file, boolean maskValues, Set<String> deps) {
        Matcher m = COMMENT_ASSIGNMENT.matcher(line);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            boolean secret = file.isSecret(m.group(1));
            if (secret && deps != null) {
                deps.add("a:" + m.group(1));
            }
            String replacement = secret ? m.group(1) + m.group(2) + MASK : m.group();
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        String masked = out.toString();
        if (maskValues) {
            List<EnvEntry> secrets = new ArrayList<>(file.entries().stream()
                    .filter(e -> e.secret() && e.value() != null && e.value().length() >= MIN_MASKED_VALUE).toList());
            secrets.sort((a, b) -> Integer.compare(b.value().length(), a.value().length()));
            for (EnvEntry e : secrets) {
                if (masked.contains(e.value())) {
                    masked = masked.replace(e.value(), MASK);
                    if (deps != null) {
                        deps.add("v:" + e.key());
                    }
                }
            }
        }
        return masked;
    }

    /**
     * Obrnuto od {@link #maskComment}: red komentara iz preglednika koji je jednak maskiranom redu starog .env-a vraća
     * se u izvorni oblik, pa spremanje ne briše zakomentirane tajne. Ostali redovi ostaju kako su poslani.
     */
    public static String unmaskComment(String comment, EnvFile old) {
        return unmaskComment(comment, old, old);
    }

    /**
     * Kao {@link #unmaskComment(String, EnvFile)}, ali izvorni red vraća se samo ako bi u {@code result} (novi .env)
     * ostao jednako skriven: svaki ključ čija je dodjela bila maskirana i dalje je tajna, a svaka maskirana doslovna
     * vrijednost i dalje je vrijednost iste tajne. Inače red ostaje s {@link #MASK} (stara vrijednost se ne otkriva,
     * npr. kad je tajna obrisana ili joj je skinuta oznaka).
     */
    public static String unmaskComment(String comment, EnvFile old, EnvFile result) {
        if (comment == null) {
            return null;
        }
        Map<String, String> originals = new HashMap<>();
        Map<String, Set<String>> depsOf = new HashMap<>();
        List<String> oldComments = new ArrayList<>();
        old.entries().forEach(e -> oldComments.add(e.comment()));
        oldComments.add(old.footer());
        for (String c : oldComments) {
            if (c == null) {
                continue;
            }
            for (String line : c.split("\n", -1)) {
                for (boolean values : new boolean[] {false, true}) {
                    Set<String> deps = new java.util.HashSet<>();
                    String masked = maskLine(line, old, values, deps);
                    if (!masked.equals(line) && !originals.containsKey(masked)) {
                        originals.put(masked, line);
                        depsOf.put(masked, deps);
                    }
                }
            }
        }
        List<String> out = new ArrayList<>();
        for (String line : comment.split("\n", -1)) {
            String original = originals.get(line);
            out.add(original != null && stillHidden(depsOf.get(line), old, result) ? original : line);
        }
        return String.join("\n", out);
    }

    private static boolean stillHidden(Set<String> deps, EnvFile old, EnvFile result) {
        for (String d : deps) {
            String key = d.substring(2);
            if (d.startsWith("a:") && !result.isSecret(key)) {
                return false;
            }
            if (d.startsWith("v:")) {
                String before = old.entries().stream().filter(e -> e.key().equals(key)).map(EnvEntry::value)
                        .findFirst().orElse(null);
                EnvEntry now = result.entries().stream().filter(e -> e.key().equals(key)).findFirst().orElse(null);
                if (now == null || !now.secret() || !java.util.Objects.equals(before, now.value())) {
                    return false;
                }
            }
        }
        return true;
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
