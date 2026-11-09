package net.slavus.spaas.api.dto;

import java.util.List;

/** {@code memTotalMb} i {@code memAvailableMb} su iz {@code /proc/meminfo} (keš 5 min); null kad node nije dostupan. */
public record NodeSummary(String name, String address, boolean edge, String basePath, List<String> services,
        Long memTotalMb, Long memAvailableMb) {}
