package net.slavus.spaas.backup;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.repo.ClusterConfig.BackupTarget;
import net.slavus.spaas.net.PublicAddress;

/**
 * Proba host ključa SFTP cilja ({@code POST /api/backup/target/probe}) otvara TCP vezu s kontrolera, pa ne smije
 * služiti za skeniranje unutarnje mreže (SSRF). Dopušteno je:
 * <ul>
 *   <li>host i port trenutnog SFTP cilja iz {@code cluster.yml}</li>
 *   <li>host s popisa {@code backup.probeAllow} iz {@code cluster.yml}</li>
 *   <li>inače samo port 22 ili 23 na hostu koji se razrješava isključivo u javne adrese (ne loopback, privatne,
 *       link-local, CGNAT {@code 100.64/10}, wg podmrežu klastera ni {@code host.docker.internal})</li>
 * </ul>
 * Za javni host proba ide na razriješenu adresu (ne ponovno na ime), da drugo razrješavanje ne vrati unutarnju.
 */
public final class ProbeGuard {

    public static final String CODE = "PROBE_NOT_ALLOWED";
    static final List<Integer> PUBLIC_PORTS = List.of(22, 23);

    /** Razrješavanje imena (u testu zamjenjivo). */
    @FunctionalInterface
    interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private ProbeGuard() {}

    /**
     * @return adresa na koju se proba spaja (host iz konfiguracije ili razriješena javna adresa)
     * @throws ValidationException 422 {@value #CODE}
     */
    public static String check(String host, int port, BackupTarget current, List<String> allow, String wgSubnet) {
        return check(host, port, current, allow, wgSubnet, InetAddress::getAllByName);
    }

    static String check(String host, int port, BackupTarget current, List<String> allow, String wgSubnet,
            Resolver resolver) {
        if (host != null && !host.isBlank() && isCurrent(normalize(host), port, current)) {
            return host;
        }
        return check(host, port, allow, "backup.probeAllow", "trenutni cilj", PUBLIC_PORTS, wgSubnet, resolver);
    }

    /** Uobičajeni portovi SSH git poslužitelja za probu javnog hosta (22, 443 kao ssh.github.com, 2222). */
    public static final List<Integer> GIT_PUBLIC_PORTS = List.of(22, 443, 2222);

    /**
     * Proba novog git remotea: trenutni remote ({@code currentHost}/{@code currentPort}), host iz {@code git.probeAllow}
     * u {@code cluster.yml}, inače samo {@link #GIT_PUBLIC_PORTS} na javnom hostu (spaja se na razriješenu adresu).
     *
     * @return adresa na koju se proba spaja
     * @throws ValidationException 422 {@value #CODE}
     */
    public static String checkGit(String host, int port, String currentHost, int currentPort, List<String> allow,
            String wgSubnet) {
        return checkGit(host, port, currentHost, currentPort, allow, wgSubnet, InetAddress::getAllByName);
    }

    static String checkGit(String host, int port, String currentHost, int currentPort, List<String> allow,
            String wgSubnet, Resolver resolver) {
        if (host != null && currentHost != null && normalize(host).equals(normalize(currentHost))
                && port == currentPort) {
            return host;
        }
        return check(host, port, allow, "git.probeAllow", "trenutni remote", GIT_PUBLIC_PORTS, wgSubnet, resolver);
    }

    private static String check(String host, int port, List<String> allow, String allowKey, String currentName,
            List<Integer> publicPorts, String wgSubnet, Resolver resolver) {
        if (host == null || host.isBlank()) {
            throw refused("Proba nema host");
        }
        String h = normalize(host);
        if (allow != null && allow.stream().filter(a -> a != null).map(ProbeGuard::normalize).anyMatch(h::equals)) {
            return host;
        }
        if (!publicPorts.contains(port)) {
            throw refused("Proba je dopuštena samo na port " + String.join(" ili ",
                    publicPorts.stream().map(String::valueOf).toList()) + ", osim za " + currentName + " ili host iz "
                    + allowKey + " u cluster.yml");
        }
        if (h.equals("host.docker.internal") || h.equals("localhost") || h.endsWith(".localhost")) {
            throw refused("Proba unutarnjih adresa nije dopuštena: " + host);
        }
        InetAddress[] all;
        try {
            all = resolver.resolve(host);
        } catch (UnknownHostException e) {
            throw refused("Host se ne može razriješiti: " + host);
        }
        if (all == null || all.length == 0) {
            throw refused("Host se ne može razriješiti: " + host);
        }
        for (InetAddress a : all) {
            if (!PublicAddress.isPublic(a, wgSubnet)) {
                throw refused("Proba unutarnjih adresa nije dopuštena: " + host + " (" + a.getHostAddress() + ");"
                        + " za host u vlastitoj mreži dodaj ga u " + allowKey + " u cluster.yml");
            }
        }
        return all[0].getHostAddress();
    }

    private static boolean isCurrent(String host, int port, BackupTarget current) {
        if (current == null || current.url() == null || !SftpTarget.isSftp(current.url())) {
            return false;
        }
        try {
            SftpTarget t = SftpTarget.parse(current.url());
            return normalize(t.host()).equals(host) && t.port() == port;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static String normalize(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    private static ValidationException refused(String message) {
        return new ValidationException(List.of(new Violation(CODE, null, message)));
    }
}
