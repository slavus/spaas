package net.slavus.spaas.repo;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.OptionalInt;

/**
 * Verzija formata repoa ({@code formatVersion} u {@code cluster.yml}). Bez polja vrijedi 1. Kontroler podržava formate
 * do {@link #CURRENT}: stariji repo migrira ({@link RepoMigrator}), a noviji samo čita ({@link RepoFormatGuard}).
 * Isti broj je labela {@code net.slavus.spaas.repo-format} imagea kontrolera ({@code Dockerfile.native}).
 */
public final class RepoFormat {

    public static final int CURRENT = 2;
    /** Ključ u {@code cluster.yml}. */
    public static final String FIELD = "formatVersion";

    private RepoFormat() {}

    /** Format učitanog {@code cluster.yml}; null ili bez polja: 1. */
    public static int of(ClusterConfig c) {
        return c == null || c.formatVersion() == null ? 1 : c.formatVersion();
    }

    /**
     * Format iz sirovog {@code cluster.yml}, bez učitavanja u {@link ClusterConfig} (noviji format može imati polja
     * koja ovaj kontroler ne poznaje). Bez polja (ili {@code null}): 1.
     *
     * @throws IllegalArgumentException kad YAML nije mapa ili {@code formatVersion} nije pozitivan cijeli broj
     */
    public static int read(byte[] clusterYml) {
        JsonNode root;
        try {
            root = RepoYaml.read(clusterYml, JsonNode.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("cluster.yml se ne može pročitati: " + e.getMessage(), e);
        }
        if (root == null || root.isMissingNode() || root.isNull()) return 1;
        if (!root.isObject()) throw new IllegalArgumentException("cluster.yml nije YAML mapa");
        JsonNode v = root.get(FIELD);
        if (v == null || v.isNull()) return 1;
        int n;
        if (v.isIntegralNumber() && v.canConvertToInt()) {
            n = v.intValue();
        } else if (v.isTextual() && v.asText().matches("\\d{1,9}")) {
            n = Integer.parseInt(v.asText());
        } else {
            throw new IllegalArgumentException("cluster.yml: neispravan " + FIELD + ": " + v);
        }
        if (n < 1) throw new IllegalArgumentException("cluster.yml: neispravan " + FIELD + ": " + n);
        return n;
    }

    /** Format repoa na HEAD-u; prazno kad repo nema {@code cluster.yml} (klaster nije inicijaliziran). */
    public static OptionalInt at(GitStore git) {
        return git.read(RepoPaths.clusterYml()).map(b -> OptionalInt.of(read(b))).orElse(OptionalInt.empty());
    }
}
