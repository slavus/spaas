package net.slavus.spaas.adopt;

import java.util.List;

/** Postojeći reverzni proxy; {@code configHostPath} je poznat samo za Caddy s bind mountom konfiguracije. */
public record ProxyInfo(String container, String project, String image, String configHostPath, List<String> networks) {}
