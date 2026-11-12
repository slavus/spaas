package net.slavus.spaas.metrics;

/**
 * Točka kontejnera: {@code container} je compose servis unutar spaas servisa (npr. {@code web}), {@code name} ime
 * Docker kontejnera (ključ serije {@code <node>/<name>}). {@code cpu} je % jedne jezgre (kao {@code docker stats}),
 * {@code mem} u bajtovima. {@code service} je null za kontejnere koji nisu spaas servis; oni se ne pohranjuju.
 */
public record CtrPoint(String node, String service, String container, String name, long ts, double cpu, long mem) {}
