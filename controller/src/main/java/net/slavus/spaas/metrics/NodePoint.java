package net.slavus.spaas.metrics;

/** Točka noda: {@code cpu} u % svih jezgri, memorija i disk u bajtovima, mreža u bajtovima u sekundi. */
public record NodePoint(String node, long ts, double cpu, long memUsed, long memTotal, long diskUsed, long diskTotal,
        double rxBps, double txBps, double load1) {}
