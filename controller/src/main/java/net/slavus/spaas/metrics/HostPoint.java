package net.slavus.spaas.metrics;

/** Točka domene (Caddy): zahtjevi i 5xx u sekundi, p95 u ms (null kad u intervalu nije bilo zahtjeva). */
public record HostPoint(String host, long ts, double rps, double e5, Double p95Ms) {}
