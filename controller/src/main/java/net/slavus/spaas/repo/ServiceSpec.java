package net.slavus.spaas.repo;

import java.util.List;
import java.util.Map;

public record ServiceSpec(
        String name,
        String node,
        Map<String, String> labels,
        String domain,
        Expose expose,
        Integer hostPort,
        Backup backup,
        List<String> admins) {

    public record Expose(String container, int port) {}

    public record Backup(
            String mode,
            String schedule,
            Keep keep,
            String verify,
            List<String> pre,
            List<String> post) {}

    public record Keep(int local, int daily, int weekly, int monthly) {}
}
