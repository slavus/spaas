package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code nodes/<ime>.yml}. hostKey je u formatu {@code SHA256:...}. {@code profiles} su profili noda redom (uz
 * obavezni {@code base}), {@code extraPackages} dodatni paketi samo za taj node, a {@code hook} vlastita skripta noda
 * ispod {@code profiles/hooks/} (vidi {@code provision.ProfileStore#forNode}).
 */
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
        String basePath,
        List<String> extraPackages,
        String hook) {

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, null, null);
    }

    public enum Mode {
        SSH,
        AGENT;

        @JsonValue
        public String yamlValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }
}
