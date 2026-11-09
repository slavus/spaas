package net.slavus.spaas.api.dto;

import java.util.List;

/**
 * {@code state}: ok | drift | apply-failed. {@code attention}: upozorenja za GUI (backup nije uspio, kasni,
 * instalacija backupa nije uspjela).
 */
public record ServiceSummary(String name, String node, String domain, String state, List<ContainerInfo> containers,
        List<String> attention) {}
