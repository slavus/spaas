package net.slavus.spaas.repo;

import net.slavus.spaas.Mappers;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/**
 * Čitanje i pisanje YAML datoteka repoa (camelCase ključevi, enumi malim slovima). Neispravan YAML baca
 * {@link tools.jackson.core.JacksonException} (u Jacksonu 3 je neprovjerena iznimka).
 */
public final class RepoYaml {

    private static final ObjectMapper MAPPER = Mappers.yamlBuilder()
            .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
            .enable(YAMLWriteFeature.MINIMIZE_QUOTES)
            .changeDefaultPropertyInclusion(i -> i.withValueInclusion(JsonInclude.Include.NON_NULL))
            .build();

    private RepoYaml() {}

    public static <T> T read(byte[] yaml, Class<T> type) {
        return MAPPER.readValue(yaml, type);
    }

    /**
     * Popustljivo čitanje repoa u formatu novijem od {@link RepoFormat#CURRENT}: nepoznata polja se preskaču, a
     * nepoznata vrijednost enuma postaje null (pa vrijedi zadana). Za podržane formate ostaje stroga {@link #read}, da
     * tipfeleri u ručno gurnutom YAML-u ne prođu tiho; pisanje noviji format ionako blokira {@link RepoFormatGuard}.
     */
    public static <T> T readLenient(byte[] yaml, Class<T> type) {
        return MAPPER.readerFor(type)
                .without(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .with(tools.jackson.databind.cfg.EnumFeature.READ_UNKNOWN_ENUM_VALUES_AS_NULL)
                .readValue(yaml);
    }

    /**
     * Kao {@link #read}, ali dvostruki ključ u istom objektu je greška (inače bi pobijedio zadnji, npr. drugi
     * {@code assignments:} koji tiho briše prvi).
     */
    public static <T> T readStrict(byte[] yaml, Class<T> type) {
        return MAPPER.readerFor(type).with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .readValue(yaml);
    }

    /** Kao {@link #readStrict}, uz isključene značajke čitanja (npr. {@code ACCEPT_FLOAT_AS_INT}: 75.5 nije 75). */
    public static <T> T readStrict(byte[] yaml, Class<T> type,
            tools.jackson.databind.DeserializationFeature... disabled) {
        tools.jackson.databind.ObjectReader r = MAPPER.readerFor(type)
                .with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
        for (tools.jackson.databind.DeserializationFeature f : disabled) r = r.without(f);
        return r.readValue(yaml);
    }

    public static byte[] write(Object value) {
        return MAPPER.writeValueAsBytes(value);
    }
}
