package net.slavus.spaas.api.dto;

/**
 * Probe noda ({@code POST /api/nodes/probe}). Bez {@code hostKey} vraća samo otisak host ključa (bez prijave). S
 * potvrđenim otiskom {@code hostKey} pokušava i prijavu ključem {@code spaas-control} (strogo prema otisku) i vraća
 * distribuciju i hardver; {@code basePath} određuje disk za {@code diskGb}.
 */
public record ProbeRequest(String address, Integer port, String hostKey, String basePath) {

    public ProbeRequest(String address, Integer port) {
        this(address, port, null, null);
    }
}
