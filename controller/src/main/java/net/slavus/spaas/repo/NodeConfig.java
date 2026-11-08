package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** hostKey je u formatu {@code SHA256:...}. */
public record NodeConfig(
        String name,
        String address,
        int sshPort,
        String sshUser,
        String hostKey,
        String wgIp,
        Map<String, String> labels,
        List<String> profiles,
        Mode mode,
        String basePath) {

    public enum Mode {
        SSH,
        AGENT;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
