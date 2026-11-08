package net.slavus.spaas.api.dto;

import java.util.Map;

public record AddNodeRequest(String name, String address, Integer port, String user, String hostKey,
        String basePath, Map<String, String> labels) {}
