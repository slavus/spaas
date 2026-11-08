package net.slavus.spaas.api.dto;

import java.util.List;

public record NodeSummary(String name, String address, boolean edge, String basePath, List<String> services) {}
