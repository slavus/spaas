package net.slavus.spaas.adopt;

import java.util.List;

/** Compose projekt na nodeu; {@code configFiles} su apsolutne putanje (labela config_files). */
public record ComposeProjectInfo(
        String name, String workingDir, List<String> configFiles, List<ContainerInfo> containers) {}
