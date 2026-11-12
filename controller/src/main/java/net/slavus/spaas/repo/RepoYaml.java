package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import java.io.IOException;
import java.io.UncheckedIOException;

/** Čitanje i pisanje YAML datoteka repoa (camelCase ključevi, enumi malim slovima). */
public final class RepoYaml {

    private static final ObjectMapper MAPPER = new ObjectMapper(
                    new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER)
                            .enable(YAMLGenerator.Feature.MINIMIZE_QUOTES))
            .setSerializationInclusion(JsonInclude.Include.NON_NULL);

    private RepoYaml() {}

    public static <T> T read(byte[] yaml, Class<T> type) {
        try {
            return MAPPER.readValue(yaml, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Kao {@link #read}, ali dvostruki ključ u istom objektu je greška (inače bi pobijedio zadnji, npr. drugi
     * {@code assignments:} koji tiho briše prvi).
     */
    public static <T> T readStrict(byte[] yaml, Class<T> type) {
        try {
            return MAPPER.readerFor(type).with(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .readValue(yaml);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Kao {@link #readStrict}, uz isključene značajke čitanja (npr. {@code ACCEPT_FLOAT_AS_INT}: 75.5 nije 75). */
    public static <T> T readStrict(byte[] yaml, Class<T> type,
            com.fasterxml.jackson.databind.DeserializationFeature... disabled) {
        try {
            com.fasterxml.jackson.databind.ObjectReader r = MAPPER.readerFor(type)
                    .with(com.fasterxml.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION);
            for (com.fasterxml.jackson.databind.DeserializationFeature f : disabled) r = r.without(f);
            return r.readValue(yaml);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static byte[] write(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
