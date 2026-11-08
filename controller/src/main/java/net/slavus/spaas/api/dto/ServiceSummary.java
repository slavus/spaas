package net.slavus.spaas.api.dto;

import java.util.List;

/** {@code state}: ok | drift | apply-failed. */
public record ServiceSummary(String name, String node, String domain, String state, List<ContainerInfo> containers) {}
