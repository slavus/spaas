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
        if (host == null || host.isBlank()) {
            throw refused("Proba nema host");
        }
        String h = normalize(host);
        if (isCurrent(h, port, current)) {
            return host;
        }
        if (allow != null && allow.stream().filter(a -> a != null).map(ProbeGuard::normalize).anyMatch(h::equals)) {
            return host;
        }
        if (!PUBLIC_PORTS.contains(port)) {
            throw refused("Proba je dopuštena samo na port 22 ili 23, osim za trenutni cilj ili host iz"
                    + " backup.probeAllow u cluster.yml");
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
                        + " za cilj u vlastitoj mreži dodaj host u backup.probeAllow u cluster.yml");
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
