package net.slavus.spaas.templates;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ServiceName;

/**
 * Izvor kataloga predložaka u {@code cluster.yml} ({@code catalogs: [{name, url, ref}]}). {@code url} je javni HTTPS
 * git repozitorij bez vjerodajnica; {@code ref} je tag (dohvaća se isključivo kao {@code refs/tags/<ref>}) ili puni
 * commit (40 heks znakova), nikad grana. Pri čitanju {@code cluster.yml} izvor se ne provjerava, da ručno pokvaren
 * unos ne sruši učitavanje klastera; {@link #validate} se zove pri izmjeni i pri svakom dohvatu.
 */
public record CatalogSource(String name, String url, String ref) {

    public static final String INVALID = "CATALOG_SOURCE_INVALID";

    private static final Pattern COMMIT = Pattern.compile("^[0-9a-f]{40}$");
    /** Ime taga bez {@code /}: ne može se zamijeniti s {@code refs/heads/...}, {@code HEAD~1} i sl. */
    private static final Pattern TAG = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._+-]{0,99}$");
    /** Skraćeni commit (heks sa slovom a-f): dvosmislen, pa nije dopušten ni kao ime taga. */
    private static final Pattern SHORT_COMMIT = Pattern.compile("^(?=.*[a-f])[0-9a-f]{6,39}$");
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9.-]+$");
    private static final int MAX_URL = 512;

    @JsonIgnore
    public boolean isCommit() {
        return ref != null && COMMIT.matcher(ref).matches();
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
        return new CatalogSource(name, url, ref);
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
}
