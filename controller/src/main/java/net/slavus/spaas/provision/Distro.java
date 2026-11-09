package net.slavus.spaas.provision;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Distribucija noda prepoznata iz {@code /etc/os-release}. {@code id} je vrijednost {@code ID}, a {@code version}
 * vrijednost {@code VERSION_ID} (npr. {@code 24.04}, {@code 12}, {@code 9.4}).
 */
public record Distro(String id, String version, Family family) {

    /** Obitelj distribucije određuje upravitelja paketa, imena paketa i vatrozid. */
    public enum Family {
        RHEL,
        DEBIAN
    }

    private static final Pattern RHEL_9 = Pattern.compile("^9(\\.[0-9]+)?$");
    private static final int MAX_ECHO = 32;

    static final String SUPPORTED = "Ubuntu 22.04 i 24.04, Debian 12, Rocky Linux 9, AlmaLinux 9, RHEL 9";

    /** Distribucija izvan popisa podržanih (spec 13). */
    public static final class UnsupportedDistroException extends IllegalArgumentException {

        public UnsupportedDistroException(String message) {
            super(message);
        }
    }

    /** Parsira sadržaj {@code /etc/os-release}; baca {@link UnsupportedDistroException} za nepodržanu distribuciju. */
    public static Distro parse(String osRelease) {
        Map<String, String> v = new HashMap<>();
        for (String line : osRelease.split("\n")) {
            String l = line.strip();
            int eq = l.indexOf('=');
            if (l.isEmpty() || l.startsWith("#") || eq <= 0) continue;
            v.put(l.substring(0, eq), unquote(l.substring(eq + 1).strip()));
        }
        String id = v.getOrDefault("ID", "");
        String version = v.getOrDefault("VERSION_ID", "");
        Family family = switch (id) {
            case "ubuntu" -> version.equals("22.04") || version.equals("24.04") ? Family.DEBIAN : null;
            case "debian" -> version.equals("12") ? Family.DEBIAN : null;
            case "rocky", "almalinux", "rhel" -> RHEL_9.matcher(version).matches() ? Family.RHEL : null;
            default -> null;
        };
        if (family == null) {
            String what = id.isEmpty() ? "nepoznata"
                    : sanitize(id) + (version.isEmpty() ? "" : " " + sanitize(version));
            throw new UnsupportedDistroException("Distribucija nije podržana: " + what + ". Podržane su "
                    + SUPPORTED + ".");
        }
        return new Distro(id, version, family);
    }

    /** Zapis za {@code nodes/<n>.yml} ({@code os: {id, version, family}}). */
    public NodeConfig.Os toOs() {
        return new NodeConfig.Os(id, version, family.name().toLowerCase(Locale.ROOT));
    }

    /** Obitelj iz {@code os} noda; baca {@link IllegalStateException} ako distribucija nije zapisana. */
    public static Family family(NodeConfig node) {
        NodeConfig.Os os = node.os();
        if (os == null || os.family() == null) {
            throw new IllegalStateException("Node " + node.name() + " nema zapisanu distribuciju (os.family u nodes/"
                    + node.name() + ".yml)");
        }
        return Family.valueOf(os.family().toUpperCase(Locale.ROOT));
    }

    /** Vrijednost iz os-release noda za poruku: samo sigurni znakovi, skraćeno. */
    private static String sanitize(String s) {
        String clean = s.replaceAll("[^A-Za-z0-9._-]", "");
        return clean.length() > MAX_ECHO ? clean.substring(0, MAX_ECHO) + "..." : clean;
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
