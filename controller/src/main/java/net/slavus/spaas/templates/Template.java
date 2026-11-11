package net.slavus.spaas.templates;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.slavus.spaas.compose.ComposeFile;
import net.slavus.spaas.compose.ComposeValidator;
import net.slavus.spaas.repo.ServiceName;
import net.slavus.spaas.secrets.EnvFile;

/**
 * Predložak servisa: {@code template.yml} (metapodaci, tajne, {@code .env}) i {@code compose.yml} po pravilima iz
 * spec 7. {@code id} je ime direktorija predloška, a ne dio YAML-a.
 *
 * <p>{@code secrets} su ključevi tajni koje kontroler generira pri stvaranju servisa; {@code KEY:hex} traži 64 heks
 * znaka (npr. Garage {@code rpc_secret}), ostale su 32 znaka {@code [A-Za-z0-9]}. U {@code env} i {@code compose}
 * smiju biti oznake {@code ${name}} i {@code ${domain}}; tajna se u {@code env} navodi samo kao {@code ${secret:KEY}}
 * i nikad nije u compose datoteci, jer ona ide u git u čistom tekstu.
 *
 * <p>{@code credentials} su env ključevi s generiranom tajnom koje čarobnjak jednom prikaže (npr. lozinka
 * administratora); ostale tajne se nikad ne prikazuju.
 */
public record Template(
        String id,
        String name,
        String description,
        Expose expose,
        Backup backup,
        List<String> secrets,
        Map<String, String> env,
        int minMemoryMb,
        boolean firstRunWarning,
        String notes,
        List<PostInstall> postInstall,
        List<String> credentials,
        String compose,
        boolean internal) {

    /**
     * Izloženi kontejner; bez njega (npr. samostalna baza) servis nema domenu ni mrežu edge. Uz {@code internal: true}
     * izloženi kontejner nema domenu, a dostupan je samo unutar klastera (wg IP noda ili mreža edge, vidi
     * {@code ServiceSpec#internalOnly}).
     */
    public record Expose(String container, int port) {}

    /** Način backupa i hookovi (format iz plana 3: shell naredbe u direktoriju servisa). */
    public record Backup(String mode, List<String> pre, List<String> post) {}

    /**
     * Naredba koju Task 4 izvodi nakon što je servis healthy ({@code docker compose exec [-u user] container argv...}).
     * {@code command} je argv lista, nikad shell tekst; oznake {@code ${secret:KEY}}, {@code ${domain}} i
     * {@code ${name}} zamjenjuju se pri iscrtavanju. Prvi element ne smije biti shell.
     */
    public record PostInstall(String container, String user, List<String> command) {}

    /** Oblik {@code template.yml}; nepoznat ključ je greška. */
    private record Doc(
            String name,
            String description,
            Expose expose,
            Backup backup,
            List<String> secrets,
            Map<String, String> env,
            Integer minMemoryMb,
            Boolean firstRunWarning,
            String notes,
            List<PostInstall> postInstall,
            List<String> credentials,
            Boolean internal) {}

    private static final ObjectMapper MAPPER = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    static final Pattern SECRET_REF = Pattern.compile("\\$\\{secret:([A-Za-z0-9_]*)}");
    private static final Pattern SECRET_KEY = Pattern.compile("^[A-Z][A-Z0-9_]*(:hex)?$");
    private static final Pattern ENV_KEY = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern USER = Pattern.compile("^([a-z_][a-z0-9_-]*|[0-9]+)(:([a-z_][a-z0-9_-]*|[0-9]+))?$");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cntrl}");
    private static final Set<String> SHELLS = Set.of("sh", "bash", "ash", "dash", "zsh", "ksh", "fish");
    private static final Set<String> MODES = Set.of("online", "app-stop", "full-stop");
    private static final String DOMAIN = "${domain}";

    /** Imena tajni bez sufiksa {@code :hex}. */
    @JsonIgnore
    public List<String> secretKeys() {
        return secrets.stream().map(s -> s.endsWith(":hex") ? s.substring(0, s.length() - 4) : s).toList();
    }

    /**
     * Tajna → prvi env ključ čija je vrijednost točno {@code ${secret:KEY}}; preko njega naredbe nakon instalacije
     * čitaju tajnu iz okoline kontejnera ({@code env_file: .env}), pa vrijednost nije u naredbenom retku.
     */
    public static Map<String, String> secretEnvKeys(Map<String, String> env) {
        Map<String, String> out = new LinkedHashMap<>();
        env.forEach((k, v) -> {
            Matcher m = v == null ? null : SECRET_REF.matcher(v);
            if (m != null && m.matches()) {
                out.putIfAbsent(m.group(1), k);
            }
        });
        return out;
    }

    /**
     * Predložak koristi {@code ${domain}} (env, compose ili naredbe nakon instalacije), pa se ne može stvoriti bez
     * domene: čarobnjak ne dopušta isključiti „Izloži“.
     */
    @JsonProperty("requiresDomain")
    public boolean requiresDomain() {
        if (compose.contains(DOMAIN) || env.values().stream().anyMatch(v -> v != null && v.contains(DOMAIN))) {
            return true;
        }
        return postInstall.stream().filter(p -> p != null && p.command() != null)
                .anyMatch(p -> p.command().stream().anyMatch(a -> a != null && a.contains(DOMAIN)));
    }

    public boolean isHex(String secretKey) {
        return secrets.contains(secretKey + ":hex");
    }

    /**
     * Parsira i strogo provjerava predložak; baca {@link IllegalArgumentException} (poruka na hrvatskom) za nepoznat
     * ključ, neispravnu vrijednost, nedeklariranu ili neiskorištenu tajnu i doslovnu tajnu u {@code env}.
     */
    public static Template parse(String id, byte[] templateYml, byte[] composeYml) {
        if (!ServiceName.isValid(id)) {
            throw new IllegalArgumentException("Neispravan id predloška: " + id);
        }
        Doc d;
        try {
            d = MAPPER.readValue(templateYml, Doc.class);
        } catch (IOException e) {
            String m = e.getMessage();
            throw new IllegalArgumentException("Neispravan template.yml: " + (m == null ? "" : m.split("\n")[0]), e);
        }
        if (d == null) {
            throw new IllegalArgumentException("template.yml je prazan");
        }
        String compose = new String(composeYml, StandardCharsets.UTF_8);
        List<String> secrets = d.secrets() == null ? List.of() : List.copyOf(d.secrets());
        Map<String, String> env = d.env() == null ? Map.of() : new LinkedHashMap<>(d.env());
        Backup backup = d.backup() == null ? null : new Backup(d.backup().mode(),
                d.backup().pre() == null ? List.of() : List.copyOf(d.backup().pre()),
                d.backup().post() == null ? List.of() : List.copyOf(d.backup().post()));
        int minMemory = d.minMemoryMb() == null ? 0 : d.minMemoryMb();
        List<PostInstall> post = new ArrayList<>();
        if (d.postInstall() != null) {
            for (PostInstall p : d.postInstall()) {
                post.add(p == null ? null
                        : new PostInstall(p.container(), p.user(), p.command() == null ? null : List.copyOf(p.command())));
            }
        }
        Template t = new Template(id, d.name(), d.description(), d.expose(), backup, secrets,
                Collections.unmodifiableMap(env), minMemory, Boolean.TRUE.equals(d.firstRunWarning()), d.notes(),
                Collections.unmodifiableList(post),
                d.credentials() == null ? List.of() : Collections.unmodifiableList(new ArrayList<>(d.credentials())),
                compose, Boolean.TRUE.equals(d.internal()));
        t.validate();
        return t;
    }

    private void validate() {
        List<String> problems = new ArrayList<>();
        if (name == null || name.isBlank()) problems.add("name je obavezan");
        if (description == null || description.isBlank()) problems.add("description je obavezan");
        if (minMemoryMb < 0) problems.add("minMemoryMb ne smije biti negativan");
        if (backup != null && !MODES.contains(backup.mode())) {
            problems.add("backup.mode mora biti online, app-stop ili full-stop: " + backup.mode());
        }

        ComposeFile parsed = null;
        try {
            parsed = ComposeFile.parse(compose.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            problems.add("compose.yml nije ispravan YAML");
        }
        if (internal && expose == null) {
            problems.add("internal: true traži expose (kontejner i port koji su dostupni unutar klastera)");
        }
        if (internal && requiresDomain()) {
            problems.add("Interni predložak (internal: true) ne smije koristiti ${domain}");
        }
        if (expose != null) {
            if (expose.port() < 1 || expose.port() > 65535) {
                problems.add("expose.port mora biti između 1 i 65535: " + expose.port());
            }
            if (!ComposeValidator.isValidContainerName(expose.container())
                    || parsed != null && !parsed.containers().contains(expose.container())) {
                problems.add("expose.container ne postoji u compose.yml: " + expose.container());
            }
        }

        Set<String> declared = new HashSet<>();
        for (String s : secrets) {
            if (s == null || !SECRET_KEY.matcher(s).matches()) {
                problems.add("Neispravan ključ tajne (velika slova, brojke i _): " + s);
            } else if (!declared.add(s.endsWith(":hex") ? s.substring(0, s.length() - 4) : s)) {
                problems.add("Tajna je navedena dvaput: " + s);
            }
        }
        if (compose.contains("${secret:")) {
            problems.add("compose.yml ne smije sadržavati ${secret:...}: tajne idu samo kroz env (.env)");
        }
        Set<String> used = new HashSet<>();
        env.forEach((k, v) -> {
            if (!ENV_KEY.matcher(k).matches()) {
                problems.add("Neispravan ključ u env: " + k);
                return;
            }
            if (v == null) {
                problems.add("env." + k + " nema vrijednost");
                return;
            }
            Matcher m = SECRET_REF.matcher(v);
            boolean holdsSecret = false;
            while (m.find()) {
                holdsSecret = true;
                if (declared.contains(m.group(1))) {
                    used.add(m.group(1));
                } else {
                    problems.add("env." + k + " referencira nedeklariranu tajnu " + m.group(1));
                }
            }
            if (holdsSecret && !EnvFile.isSecretKey(k)) {
                problems.add("env." + k + " sadrži tajnu, pa ime mora sadržavati PASS, SECRET, KEY, TOKEN ili"
                        + " završavati s _PW (inače bi se vrijednost prikazivala u GUI-ju)");
            }
            // ključ koji izgleda kao tajna nosi generiranu tajnu (npr. ${secret:KEY} ili URL s njom), nikad doslovnu
            if (EnvFile.isSecretKey(k) && !holdsSecret) {
                problems.add("env." + k + " izgleda kao tajna, pa mora sadržavati ${secret:KEY}, ne doslovnu vrijednost");
            }
        });
        Set<String> direct = new HashSet<>(secretEnvKeys(env).keySet());
        for (int i = 0; i < postInstall.size(); i++) {
            PostInstall p = postInstall.get(i);
            String at = "postInstall[" + i + "]";
            if (p == null || p.command() == null || p.command().isEmpty()) {
                problems.add(at + ".command mora biti neprazna argv lista");
                continue;
            }
            if (p.container() == null || parsed != null && !parsed.containers().contains(p.container())) {
                problems.add(at + ".container ne postoji u compose.yml: " + (p == null ? null : p.container()));
            }
            if (p.user() != null && !USER.matcher(p.user()).matches()) {
                problems.add(at + ".user nije ispravan (ime ili uid[:gid]): " + p.user());
            }
            String first = p.command().get(0) == null ? "" : p.command().get(0);
            String base = first.substring(first.lastIndexOf('/') + 1);
            if (SHELLS.contains(base)) {
                problems.add(at + ".command ne smije pokretati shell (" + base + "): argv lista, ne shell tekst");
            }
            for (String arg : p.command()) {
                if (arg == null || CONTROL.matcher(arg).find()) {
                    problems.add(at + ".command sadrži nedopušten znak (novi red ili kontrolni znak)");
                    break;
                }
                Matcher m = SECRET_REF.matcher(arg);
                while (m.find()) {
                    if (!declared.contains(m.group(1))) {
                        problems.add(at + " referencira nedeklariranu tajnu " + m.group(1));
                        continue;
                    }
                    used.add(m.group(1));
                    if (!direct.contains(m.group(1))) {
                        problems.add(at + " koristi tajnu " + m.group(1) + ", pa ona mora biti i zaseban env ključ"
                                + " (KLJUČ: ${secret:" + m.group(1) + "}): naredba je čita iz okoline kontejnera");
                    }
                }
            }
        }
        for (String c : credentials) {
            String v = c == null ? null : env.get(c);
            if (v == null || !SECRET_REF.matcher(v).find()) {
                problems.add("credentials: " + c + " mora biti env ključ s generiranom tajnom (${secret:KEY})");
            }
        }
        for (String s : declared) {
            if (!used.contains(s)) {
                problems.add("Tajna " + s + " je deklarirana, ali je nijedan env ključ ne koristi");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
    }
}
