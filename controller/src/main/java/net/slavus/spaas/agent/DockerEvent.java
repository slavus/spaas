package net.slavus.spaas.agent;

/**
 * Događaj kontejnera s noda u agent načinu ({@code docker events}, sužen u kolektoru {@code spaas-metrics}).
 * {@code ts} je sat noda (epoch s). {@code action} je {@code start}, {@code die}, {@code oom} ili
 * {@code health_status}; uz {@code health_status} je {@code health} ({@code healthy}, {@code unhealthy},
 * {@code starting}), inače null. {@code containerId} je puni ID, {@code project} i {@code service} su oznake compose
 * projekta (null za kontejner bez njih).
 */
public record DockerEvent(long ts, String action, String containerId, String name, String project, String service,
        String health) {}
