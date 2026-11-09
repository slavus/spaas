package net.slavus.spaas.dev;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.node.ExecResult;

/**
 * Samo za {@code quarkus:dev}: odgovori na naredbe čarobnjaka za novi node (probe, root, sshd -T nakon ojačavanja,
 * WireGuard ključ i handshake), da priprema noda u dev načinu prođe do kraja. Javni WireGuard ključ izveden je iz
 * imena noda, a edge prijavljuje svjež handshake za svaki node koji je dev izvršitelj vidio.
 */
final class DevProvisionFakes {

    private DevProvisionFakes() {}

    static Optional<ExecResult> respond(String node, String command, Map<String, byte[]> files,
            Collection<String> nodes) {
        String out = null;
        if (command.equals("id -u")) {
            out = "0\n";
        } else if (command.equals("nproc")) {
            out = "4\n";
        } else if (command.equals("cat /proc/meminfo")) {
            out = "MemTotal:        8000000 kB\nMemAvailable:    6000000 kB\n";
        } else if (command.contains("df -Pk")) {
            out = "Filesystem 1024-blocks Used Available Capacity Mounted on\n/dev/sda1 83886080 1048576 82837504 2% /\n";
        } else if (command.contains("docker version --format '{{.Server.Version}}'")) {
            out = "27.3.1\n";
        } else if (command.startsWith("sshd -T") && files.containsKey("/etc/spaas/bootstrap.sh")) {
            // node koji je pripremio spaas: vrijednosti iz profila base
            out = "port 22\npermitrootlogin without-password\npasswordauthentication no\n"
                    + "kbdinteractiveauthentication no\nmaxauthtries 3\n";
        } else if (command.contains("wg pubkey")) {
            out = publicKey(node) + "\n";
        } else if (command.equals("wg show wg0 latest-handshakes")) {
            StringBuilder sb = new StringBuilder();
            long now = Instant.now().getEpochSecond();
            nodes.stream().filter(n -> !n.equals(node)).forEach(n -> sb.append(publicKey(n)).append('\t')
                    .append(now).append('\n'));
            out = sb.toString();
        }
        return Optional.ofNullable(out).map(o -> new ExecResult(0, o, ""));
    }

    /** Izmišljen, ali ispravan javni WireGuard ključ (32 bajta, base64) iz imena noda. */
    static String publicKey(String node) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(("wg:" + node).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
