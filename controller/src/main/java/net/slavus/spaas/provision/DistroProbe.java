package net.slavus.spaas.provision;

import java.time.Duration;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import net.slavus.spaas.repo.NodeConfig;

/**
 * Prepoznavanje noda samo čitanjem (prije bilo kakve promjene): distribucija iz {@code /etc/os-release}, broj jezgri
 * ({@code nproc}), RAM ({@code /proc/meminfo}), veličina diska na kojem će biti osnovna putanja ({@code df} najbližeg
 * postojećeg roditelja) i verzija Dockera ako je instaliran.
 */
public final class DistroProbe {

    private static final Duration TIMEOUT = Duration.ofSeconds(30);
    private static final Pattern DOCKER_VERSION = Pattern.compile("^[0-9][0-9A-Za-z.+~-]{0,63}$");
    private static final Pattern SAFE_PATH = Pattern.compile("^/[A-Za-z0-9._/-]*$");

    private DistroProbe() {}

    /**
     * Rezultat proba. {@code supported} je false za distribuciju izvan popisa (tada je {@code message} razlog, a
     * {@code family} null). {@code cpu}, {@code memMb}, {@code diskGb} i {@code dockerVersion} su null kad se ne
     * mogu pročitati ({@code dockerVersion} i kad Docker nije instaliran).
     */
    public record Result(String os, String version, String family, boolean supported, String message, Integer cpu,
            Long memMb, Long diskGb, String dockerVersion) {

        /** Distribucija za {@code nodes/<n>.yml}; baca {@link Distro.UnsupportedDistroException} ako nije podržana. */
        public Distro distro() {
            if (!supported) throw new Distro.UnsupportedDistroException(message);
            return new Distro(os, version, Distro.Family.valueOf(family.toUpperCase(java.util.Locale.ROOT)));
        }

        public NodeConfig.Hw hw() {
            return new NodeConfig.Hw(cpu, memMb, diskGb);
        }
    }

    /** Probe noda; {@code basePath} može biti null (disk korijena). */
    public static Result probe(NodeExecutor ex, String basePath) {
        ExecResult os = ex.exec("cat /etc/os-release", TIMEOUT);
        if (!os.ok()) {
            throw new IllegalStateException("/etc/os-release nije pročitan: " + os.stderr().strip());
        }
        String id = null;
        String version = null;
        String family = null;
        boolean supported;
        String message = null;
        try {
            Distro d = Distro.parse(os.stdout());
            id = d.id();
            version = d.version();
            family = d.toOs().family();
            supported = true;
        } catch (Distro.UnsupportedDistroException e) {
            supported = false;
            message = e.getMessage();
        }
        return new Result(id, version, family, supported, message, cores(ex), memMb(ex), diskGb(ex, basePath),
                dockerVersion(ex));
    }

    private static Integer cores(NodeExecutor ex) {
        ExecResult r = ex.exec("nproc", TIMEOUT);
        if (!r.ok()) return null;
        try {
            int n = Integer.parseInt(r.stdout().strip());
            return n > 0 ? n : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long memMb(NodeExecutor ex) {
        ExecResult r = ex.exec("cat /proc/meminfo", TIMEOUT);
        if (!r.ok()) return null;
        for (String line : r.stdout().split("\n")) {
            String[] parts = line.strip().split("\\s+");
            if (parts.length >= 2 && parts[0].equals("MemTotal:")) {
                try {
                    return Long.parseLong(parts[1]) / 1024;
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Veličina datotečnog sustava najbližeg postojećeg roditelja osnovne putanje, u GB (1024³). */
    static String diskCommand(String basePath) {
        String p = basePath == null || !SAFE_PATH.matcher(basePath).matches() ? "/" : basePath;
        return "p='" + p + "'; while [ ! -e \"$p\" ]; do p=\"$(dirname \"$p\")\"; done; df -Pk \"$p\"";
    }

    private static Long diskGb(NodeExecutor ex, String basePath) {
        ExecResult r = ex.exec(diskCommand(basePath), TIMEOUT);
        if (!r.ok()) return null;
        String[] lines = r.stdout().strip().split("\n");
        if (lines.length < 2) return null;
        String[] parts = lines[lines.length - 1].strip().split("\\s+");
        if (parts.length < 2) return null;
        try {
            return Math.round(Long.parseLong(parts[1]) / (1024.0 * 1024.0));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String dockerVersion(NodeExecutor ex) {
        ExecResult r = ex.exec("command -v docker >/dev/null 2>&1 && docker version --format '{{.Server.Version}}'",
                TIMEOUT);
        if (!r.ok()) return null;
        String v = r.stdout().strip();
        return DOCKER_VERSION.matcher(v).matches() ? v : null;
    }
}
