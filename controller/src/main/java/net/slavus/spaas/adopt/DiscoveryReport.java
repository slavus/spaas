package net.slavus.spaas.adopt;

import java.util.List;
import java.util.Map;

/**
 * Rezultat otkrivanja noda. {@code diskFreeBytes} je -1 kad se slobodan prostor nije mogao pročitati;
 * {@code firewall} je {@code ufw}, {@code firewalld}, {@code nftables} ili {@code none}.
 */
public record DiscoveryReport(
        String os,
        String dockerVersion,
        List<ComposeProjectInfo> projects,
        List<ContainerInfo> standalone,
        List<String> volumes,
        List<ProxyInfo> proxies,
        Map<String, String> sshd,
        int authorizedKeys,
        long diskFreeBytes,
        String firewall,
        List<Risk> risks,
        List<String> warnings) {}
