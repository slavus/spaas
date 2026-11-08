package net.slavus.spaas.drift;

import java.time.Instant;

/** Razlika između gita i stvarnog stanja servisa na nodeu. {@code diff} nikad ne sadrži vrijednosti iz .env. */
public record Drift(String service, String node, Instant detectedAt, String diff) {}
