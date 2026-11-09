package net.slavus.spaas.api.dto;

/**
 * Pregled uvoza. {@code node} (neobavezno) je ciljni node: na ne-edge nodeu u WireGuard načinu pregled je bez mreže
 * {@code edge}, a uz {@code domain} izloženi kontejner objavljuje port na wg IP-u, kao što se commita.
 */
public record ImportRequest(String name, String compose, String node, String domain) {}
