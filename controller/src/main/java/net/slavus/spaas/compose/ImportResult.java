package net.slavus.spaas.compose;

import java.util.List;
import net.slavus.spaas.secrets.EnvFile;

public record ImportResult(
        byte[] compose, EnvFile env, String exposedContainer, Integer exposedPort, List<String> notes) {}
