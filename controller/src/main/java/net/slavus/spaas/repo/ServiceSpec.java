package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public record ServiceSpec(
        String name,
        String node,
        Map<String, String> labels,
        String domain,
        Expose expose,
        Integer hostPort,
        Backup backup,
        List<String> admins,
        Adoption adoption) {

    /** Servis bez preuzimanja (adoption == null), kao do plana 2. */
    public ServiceSpec(String name, String node, Map<String, String> labels, String domain, Expose expose,
            Integer hostPort, Backup backup, List<String> admins) {
        this(name, node, labels, domain, expose, hostPort, backup, admins, null);
    }

    /** Usklađen (kontroler ga u cijelosti vodi) ili nikad preuzet servis. */
    @JsonIgnore
    public boolean isManaged() {
        return adoption == null || adoption.state() == Adoption.State.MANAGED;
    }

    /**
     * Servis s rutom u Caddyju (ako ima domenu): usklađen ili u usklađivanju ({@code converting} već ima
     * {@code compose.yml} u repou i pokreće se kao projekt {@code <svc>}).
     */
    @JsonIgnore
    public boolean isRouted() {
        return isManaged() || adoption.state() == Adoption.State.CONVERTING;
    }

    /**
     * Preuzeti servis: izvorni compose datoteke ostaju u {@code sourceDir} na nodeu, a u repou su kopije u
     * {@code services/<svc>/source/}. {@code originalPorts} su {@code ports} zapisi prije usklađivanja.
     */
    public record Adoption(
            State state,
            String sourceDir,
            String project,
            List<String> composeFiles,
            List<String> originalPorts) {

        public enum State {
            UNMANAGED,
            CONVERTING,
            MANAGED;

            @JsonValue
            public String yamlValue() {
                return name().toLowerCase(Locale.ROOT);
            }
        }
    }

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
