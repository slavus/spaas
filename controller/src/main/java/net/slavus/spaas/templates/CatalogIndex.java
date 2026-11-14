package net.slavus.spaas.templates;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.RepoYaml;
import net.slavus.spaas.repo.ServiceName;

/**
 * {@code index.yml} kataloga predložaka:
 *
 * <pre>
 * name: spaas-catalog
 * version: 1            # verzija formata
 * entries:
 *   - id: nextcloud
 *     version: 35.0.2
 *     status: draft      # stable | draft
 *     path: templates/nextcloud
 *     sha256: {template.yml: &lt;heks&gt;, compose.yml: &lt;heks&gt;}
 *     license: AGPL-3.0-or-later                   # opcionalno: SPDX izraz licence aplikacije
 *     source: https://github.com/nextcloud/server  # opcionalno: repo izvornog koda (https)
 *     homepage: https://nextcloud.com              # opcionalno: početna stranica (https)
 * </pre>
 *
 * Index je strog. Greška na razini indexa (nepoznat ključ, verzija formata, previše unosa) odbija cijeli katalog;
 * greška pojedinog unosa ostaje uz taj unos ({@link Entry#problems()}) i prikazuje se, nikad se tiho ne preskače.
 */
public record CatalogIndex(String name, List<CatalogIndex.Entry> entries) {

    public static final int FORMAT_VERSION = 1;
    /** Datoteke predloška koje katalog daje i koje se vendoraju; sve ostalo u direktoriju predloška se ignorira. */
    public static final List<String> FILES = List.of("template.yml", "compose.yml");
    public static final String STABLE = "stable";
    public static final String DRAFT = "draft";

    private static final Set<String> TOP_KEYS = Set.of("name", "version", "entries");
    private static final Pattern VERSION = Pattern.compile("^[0-9A-Za-z][0-9A-Za-z.+_-]{0,63}$");
    private static final Pattern PATH =
            Pattern.compile("^[A-Za-z0-9][A-Za-z0-9._-]*(/[A-Za-z0-9][A-Za-z0-9._-]*)*$");
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final int MAX_PATH = 200;
    private static final Pattern LICENSE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.+ ()-]{0,99}$");
    private static final Pattern HTTPS_URL = Pattern.compile("^https://[A-Za-z0-9.-]+(:[0-9]+)?(/[^\\s]*)?$");
    private static final int MAX_URL = 512;

    private static final ObjectMapper MAPPER = new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    /** Unos indexa; {@code problems} su greške samog unosa (prazno ako je unos ispravan). */
    public record Entry(String id, String version, String status, String path, Map<String, String> sha256,
            String license, String source, String homepage, List<String> problems) {

        public boolean draft() {
            return DRAFT.equals(status);
        }
    }

    private record EntryDoc(String id, String version, String status, String path, Map<String, String> sha256,
            String license, String source, String homepage) {}

    /**
     * @throws IllegalArgumentException kad index kao cjelina nije ispravan (poruka na hrvatskom)
     */
    public static CatalogIndex parse(byte[] yml, int maxEntries) {
        JsonNode root;
        try {
            root = MAPPER.readTree(yml);
        } catch (IOException e) {
            throw new IllegalArgumentException("index.yml nije ispravan YAML: " + firstLine(e));
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("index.yml mora biti mapa (name, version, entries)");
        }
        for (Iterator<String> it = root.fieldNames(); it.hasNext();) {
            String k = it.next();
            if (!TOP_KEYS.contains(k)) {
                throw new IllegalArgumentException("index.yml: nepoznat ključ " + k);
            }
        }
        JsonNode v = root.get("version");
        if (v == null || !v.isInt()) {
            throw new IllegalArgumentException("index.yml: nedostaje verzija formata (version: " + FORMAT_VERSION + ")");
        }
        if (v.intValue() != FORMAT_VERSION) {
            throw new IllegalArgumentException("index.yml: nepodržana verzija formata kataloga " + v.intValue()
                    + " (kontroler podržava " + FORMAT_VERSION + ")");
        }
        JsonNode name = root.get("name");
        if (name != null && !name.isTextual()) {
            throw new IllegalArgumentException("index.yml: name mora biti tekst");
        }
        JsonNode list = root.get("entries");
        if (list == null || list.isNull()) {
            return new CatalogIndex(name == null ? null : name.asText(), List.of());
        }
        if (!list.isArray()) {
            throw new IllegalArgumentException("index.yml: entries mora biti lista");
        }
        if (list.size() > maxEntries) {
            throw new IllegalArgumentException("index.yml: previše unosa (" + list.size() + ", najviše " + maxEntries
                    + ")");
        }
        List<Entry> entries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        int i = 0;
        for (JsonNode n : list) {
            entries.add(entry(n, i++, seen));
        }
        return new CatalogIndex(name == null ? null : name.asText(), List.copyOf(entries));
    }

    private static Entry entry(JsonNode n, int index, Set<String> seen) {
        String fallbackId = n.isObject() && n.get("id") != null && n.get("id").isTextual() ? n.get("id").asText()
                : "#" + (index + 1);
        EntryDoc d;
        try {
            d = MAPPER.treeToValue(n, EntryDoc.class);
        } catch (UnrecognizedPropertyException e) {
            return new Entry(fallbackId, null, null, null, Map.of(), null, null, null, List.of("nepoznat ključ " + e.getPropertyName()));
        } catch (IOException | IllegalArgumentException e) {
            return new Entry(fallbackId, null, null, null, Map.of(), null, null, null, List.of("neispravan unos: " + firstLine(e)));
        }
        if (d == null) {
            return new Entry(fallbackId, null, null, null, Map.of(), null, null, null, List.of("prazan unos"));
        }
        List<String> problems = new ArrayList<>();
        String id = d.id() == null ? fallbackId : d.id();
        if (!ServiceName.isValid(id)) {
            problems.add("id mora biti ime servisa (mala slova, brojke i crtice): " + id);
        } else if (!seen.add(id)) {
            problems.add("id " + id + " je u indexu dvaput");
        }
        if (d.version() == null || !VERSION.matcher(d.version()).matches()) {
            problems.add("version nije ispravna (npr. 1.2.0): " + d.version());
        }
        if (!STABLE.equals(d.status()) && !DRAFT.equals(d.status())) {
            problems.add("status mora biti stable ili draft: " + d.status());
        }
        if (d.path() == null || d.path().length() > MAX_PATH || !PATH.matcher(d.path()).matches()) {
            problems.add("path mora biti relativna putanja unutar kataloga (bez .. i /): " + d.path());
        }
        Map<String, String> sha = new LinkedHashMap<>();
        if (d.sha256() == null || !d.sha256().keySet().equals(new HashSet<>(FILES))) {
            problems.add("sha256 mora navesti točno " + String.join(" i ", FILES));
        } else {
            for (String f : FILES) {
                String h = d.sha256().get(f);
                if (h == null || !SHA256.matcher(h).matches()) {
                    problems.add("sha256 za " + f + " mora biti 64 heks znaka (mala slova)");
                } else {
                    sha.put(f, h);
                }
            }
        }
        if (d.license() != null && !LICENSE.matcher(d.license()).matches()) {
            problems.add("license mora biti SPDX izraz (npr. AGPL-3.0-or-later): " + d.license());
        }
        url("source", d.source(), problems);
        url("homepage", d.homepage(), problems);
        return new Entry(id, d.version(), d.status(), d.path(), Map.copyOf(sha), d.license(), d.source(),
                d.homepage(), List.copyOf(problems));
    }

    private static void url(String key, String value, List<String> problems) {
        if (value != null && (value.length() > MAX_URL || !HTTPS_URL.matcher(value).matches())) {
            problems.add(key + " mora biti https URL: " + value);
        }
    }

    private static String firstLine(Exception e) {
        String m = e.getMessage();
        return m == null ? e.getClass().getSimpleName() : m.split("\n")[0];
    }

    /**
     * {@code templates/<id>/.source.yml} u repou klastera: odakle je predložak vendoran (katalog, URL, ref, commit),
     * verzija, status i sha256 vendoranih datoteka (iz njih se vidi i lokalna izmjena).
     */
    public record Pin(String catalog, String url, String ref, String commit, String version, String status,
            Map<String, String> sha256) {

        public static final String FILE = ".source.yml";

        /** @throws IllegalArgumentException kad datoteka nije ispravna */
        public static Pin parse(byte[] yml) {
            try {
                Pin p = MAPPER.readValue(yml, Pin.class);
                if (p == null || p.catalog() == null || p.version() == null || p.sha256() == null) {
                    throw new IllegalArgumentException(FILE + ": nedostaju catalog, version ili sha256");
                }
                return p;
            } catch (IOException e) {
                throw new IllegalArgumentException(FILE + " nije ispravan: " + firstLine(e), e);
            }
        }

        public byte[] write() {
            return RepoYaml.write(this);
        }
    }
}
