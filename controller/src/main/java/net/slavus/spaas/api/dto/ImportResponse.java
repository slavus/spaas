package net.slavus.spaas.api.dto;

import java.util.List;
import net.slavus.spaas.secrets.EnvEntry;

public record ImportResponse(
        String compose, List<EnvEntry> env, String exposedContainer, Integer exposedPort, List<String> notes) {}
