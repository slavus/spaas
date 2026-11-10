package net.slavus.spaas.templates;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ServiceName;

/**
 * Izvor kataloga predložaka u {@code cluster.yml} ({@code catalogs: [{name, url, ref, commit}]}). {@code url} je javni
 * HTTPS git repozitorij bez vjerodajnica; {@code ref} je tag (dohvaća se isključivo kao {@code refs/tags/<ref>}) ili
 * puni commit (40 heks znakova), nikad grana.
 *
 * <p>{@code commit} je sidro povjerenja: za tag ga zapisuje prvi uspješan dohvat (commit uz audit), a tag koji se
 * poslije pomakne je greška dok admin izričito ne prihvati novi commit. Za commit ref je jednak samom refu.
 *
 * <p>Čitanje {@code cluster.yml} je tolerantno po unosu: pokvaren unos (nepoznat ključ, pogrešan tip, nije mapa)
 * dobiva {@code problem} i prikazuje se uz katalog, a ne ruši učitavanje klastera. {@link #validate} se zove pri
 * izmjeni i pri svakom dohvatu.
 */
@JsonDeserialize(using = CatalogSource.Lenient.class)
public record CatalogSource(String name, String url, String ref,
        @JsonInclude(JsonInclude.Include.NON_NULL) String commit,
        @JsonInclude(JsonInclude.Include.NON_NULL) String problem) {

    public static final String INVALID = "CATALOG_SOURCE_INVALID";

    private static final Pattern COMMIT = Pattern.compile("^[0-9a-f]{40}$");
    /** Ime taga bez {@code /}: ne može se zamijeniti s {@code refs/heads/...}, {@code HEAD~1} i sl. */
    private static final Pattern TAG = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+-]{0,99}$");
    /** Skraćeni commit (heks sa slovom a-f): dvosmislen, pa nije dopušten ni kao ime taga. */
    private static final Pattern SHORT_COMMIT = Pattern.compile("^(?=.*[a-f])[0-9a-f]{6,39}$");
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9.-]+$");
    private static final Set<String> KEYS = Set.of("name", "url", "ref", "commit");
    private static final int MAX_URL = 512;

    public CatalogSource(String name, String url, String ref) {
        this(name, url, ref, null, null);
    }

    @JsonIgnore
    public boolean isCommit() {
        return ref != null && COMMIT.matcher(ref).matches();
    }

    public static boolean isCommitId(String s) {
        return s != null && COMMIT.matcher(s).matches();
    }

    /** Isti izvor s drugim pinom. */
    public CatalogSource withCommit(String c) {
        return new CatalogSource(name, url, ref, c, problem);
    }

    /** Unos za {@code cluster.yml} (bez {@code problem}). */
    ObjectNode toNode() {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("name", name);
        n.put("url", url);
        n.put("ref", ref);
        if (commit != null) {
            n.put("commit", commit);
        }
        return n;
    }

    /**
     * Normaliziran izvor (bez razmaka oko vrijednosti).
     *
     * @param allowFileForTests samo testna kuka: dopušta {@code file:} URL lokalnog repoa; produkcija uvijek false
     * @throws ValidationException {@value #INVALID} s porukom na hrvatskom
     */
    public static CatalogSource validate(CatalogSource s, boolean allowFileForTests) {
        if (s == null) {
            throw invalid("Nedostaje izvor kataloga");
        }
        if (s.problem() != null) {
            throw invalid(s.problem());
        }
        String name = s.name() == null ? "" : s.name().strip();
        if (!ServiceName.isValid(name)) {
            throw invalid("Ime kataloga: mala slova, brojke i crtice (npr. spaas): " + s.name());
        }
        String url = s.url() == null ? "" : s.url().strip();
        String ref = s.ref() == null ? "" : s.ref().strip();
        checkUrl(url, allowFileForTests);
        if (!COMMIT.matcher(ref).matches() && (!TAG.matcher(ref).matches() || ref.contains("..")
                || ref.endsWith(".lock") || ref.equals("HEAD") || SHORT_COMMIT.matcher(ref).matches())) {
            throw invalid("Ref kataloga mora biti tag (npr. v1.2.0) ili puni commit (40 heks znakova), nikad grana: "
                    + ref);
        }
        String commit = s.commit() == null ? null : s.commit().strip();
        if (commit != null && !COMMIT.matcher(commit).matches()) {
            throw invalid("Pinani commit kataloga mora imati 40 heks znakova: " + commit);
        }
        if (commit != null && COMMIT.matcher(ref).matches() && !commit.equals(ref)) {
            throw invalid("Za izvor pinan na commit, commit mora biti jednak refu");
        }
        return new CatalogSource(name, url, ref, commit, null);
    }

    private static void checkUrl(String url, boolean allowFile) {
        if (url.isEmpty() || url.length() > MAX_URL || url.chars().anyMatch(c -> c <= ' ' || c == 0x7f)) {
            throw invalid("Adresa kataloga mora biti HTTPS adresa git repozitorija (npr. "
                    + "https://github.com/org/katalog.git)");
        }
        URI u;
        try {
            u = new URI(url);
        } catch (URISyntaxException e) {
            throw invalid("Adresa kataloga nije ispravna: " + url);
        }
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (allowFile && scheme.equals("file")) {
            return;
        }
        if (!scheme.equals("https")) {
            throw invalid("Katalog se dohvaća samo preko https (ne http, ssh, git ni file): " + url);
        }
        if (u.getRawUserInfo() != null) {
            throw invalid("Adresa kataloga ne smije sadržavati korisnika ni lozinku (katalog mora biti javan)");
        }
        if (u.getHost() == null || !HOST.matcher(u.getHost()).matches()) {
            throw invalid("Adresa kataloga nema ispravan host: " + url);
        }
        if (u.getRawQuery() != null || u.getRawFragment() != null) {
            throw invalid("Adresa kataloga ne smije imati upit (?) ni fragment (#)");
        }
    }

    static ValidationException invalid(String message) {
        return new ValidationException(List.of(new Violation(INVALID, null, message)));
    }

    /** Unos iz {@code cluster.yml}; nikad ne baca, nego pokvaren unos opisuje u {@code problem}. */
    static CatalogSource fromNode(JsonNode n) {
        if (n == null || !n.isObject()) {
            return new CatalogSource(null, null, null, null, "Unos u catalogs mora biti mapa (name, url, ref)");
        }
        List<String> problems = new ArrayList<>();
        for (Iterator<String> it = n.fieldNames(); it.hasNext();) {
            String k = it.next();
            if (!KEYS.contains(k)) {
                problems.add("nepoznat ključ " + k);
            }
        }
        String name = text(n, "name", problems);
        String url = text(n, "url", problems);
        String ref = text(n, "ref", problems);
        String commit = text(n, "commit", problems);
        return new CatalogSource(name, url, ref, commit,
                problems.isEmpty() ? null : "Neispravan unos kataloga u cluster.yml: " + String.join("; ", problems));
    }

    private static String text(JsonNode n, String key, List<String> problems) {
        JsonNode v = n.get(key);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            problems.add(key + " mora biti tekst");
            return null;
        }
        return v.asText();
    }

    /** Tolerantno čitanje unosa (vidi {@link #fromNode}). */
    public static final class Lenient extends JsonDeserializer<CatalogSource> {
        @Override
        public CatalogSource deserialize(JsonParser p, DeserializationContext ctx) throws IOException {
            return fromNode(p.readValueAsTree());
        }
    }
}
