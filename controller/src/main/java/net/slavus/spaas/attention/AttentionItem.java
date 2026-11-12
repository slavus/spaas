package net.slavus.spaas.attention;

import java.time.Instant;

/**
 * Stavka popisa „treba pažnju“ ({@code GET /api/attention}, obavijesti).
 *
 * @param key stabilan ključ {@code source:kind:subject} (drift i {@code :driftKind}; više stavki iste vrste na istom
 *     predmetu i {@code :ref}, npr. mount, domena, putanja ili vrsta održavanja); na njemu stoje deduplikacija
 *     obavijesti i {@code since}
 * @param source {@code drift}, {@code apply}, {@code service}, {@code node}, {@code cluster} ili {@code upgrade}
 * @param severity {@code error}, {@code warn} ili {@code info}
 * @param subject servis, node (drift Caddyja: edge) ili prazno za klaster i nadogradnje
 * @param node node servisa ili drifta, inače null
 * @param driftKind {@code service}, {@code caddy} ili {@code node} za drift, inače null
 * @param ref što razlikuje stavke iste vrste na istom predmetu (za {@code cert-expiring} domena), inače null
 * @param since kad je popis prvi put vidio ključ (u heapu; nakon pokretanja kontrolera vrijeme pokretanja)
 */
public record AttentionItem(String key, String source, String kind, String severity, String subject, String node,
        String driftKind, String ref, String message, Instant since) {

    public static final String DRIFT = "drift";
    public static final String APPLY = "apply";
    public static final String SERVICE = "service";
    public static final String NODE = "node";
    public static final String CLUSTER = "cluster";
    public static final String UPGRADE = "upgrade";
}
