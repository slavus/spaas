package net.slavus.spaas.repo;

import com.fasterxml.jackson.annotation.JsonValue;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code nodes/<ime>.yml}. hostKey je u formatu {@code SHA256:...}. {@code profiles} su profili noda redom (uz
 * obavezni {@code base}), {@code extraPackages} dodatni paketi samo za taj node, a {@code hook} vlastita skripta noda
 * ispod {@code profiles/hooks/} (vidi {@code provision.ProfileStore#forNode}). {@code os} je distribucija noda
 * prepoznata pri dodavanju ({@code os: {id, version, family}}); null za nodeove dodane prije plana 4.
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
        String hook,
        Os os) {

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, null, null);
    }

    public NodeConfig(String name, String address, int sshPort, String sshUser, String hostKey, String wgIp,
            Map<String, String> labels, List<String> profiles, Mode mode, String basePath,
            List<String> extraPackages, String hook) {
        this(name, address, sshPort, sshUser, hostKey, wgIp, labels, profiles, mode, basePath, extraPackages, hook,
                null);
    }

    /**
     * Distribucija noda ({@code /etc/os-release}): {@code id} ({@code ID}), {@code version} ({@code VERSION_ID}) i
     * {@code family} ({@code rhel} ili {@code debian}), vidi {@code provision.Distro}.
     */
    public record Os(String id, String version, String family) {

        public static final List<String> FAMILIES = List.of("rhel", "debian");

        public Os {
            if (family != null && !FAMILIES.contains(family)) {
                throw new IllegalArgumentException("os.family mora biti rhel ili debian: " + family);
            }
        }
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
