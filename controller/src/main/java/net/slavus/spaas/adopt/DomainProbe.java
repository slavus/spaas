package net.slavus.spaas.adopt;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.time.Duration;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Provjera domene curlom na edge nodeu: {@code https://<domena>[:port]/} preko 127.0.0.1, uz ponavljanje dok
 * odgovor nije prihvatljiv (bilo koji HTTP kod osim {@code 000} i {@code 5xx}).
 */
public final class DomainProbe {

    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    /**
     * Rok jednog curla: servis koji prihvati vezu, a ne odgovori, daje {@code 000} (ne odgovara) umjesto da naredba
     * istekne na kontroleru.
     */
    static final int MAX_TIME_SECONDS = 20;

    private DomainProbe() {}

    /** Zadnji dobiveni HTTP kod ({@code 000} kad curl ne dobije odgovor). */
    public static String probe(NodeExecutor ex, String domain, int port, int attempts, Duration retryDelay) {
        String hostPort = port == 443 ? domain : domain + ":" + port;
        String cmd = "curl -sk -o /dev/null -w '%{http_code}' --resolve "
                + quote(domain + ":" + port + ":127.0.0.1") + " " + quote("https://" + hostPort + "/") + " --max-time "
                + MAX_TIME_SECONDS;
        String code = "000";
        for (int i = 0; i < attempts; i++) {
            if (i > 0) {
                sleep(retryDelay);
            }
            ExecResult r = ex.exec(cmd, TIMEOUT);
            code = r.stdout() == null || r.stdout().isBlank() ? "000" : r.stdout().strip();
            if (accepted(code)) {
                break;
            }
        }
        return code;
    }

    public static boolean accepted(String code) {
        return code.matches("\\d{3}") && !code.equals("000") && !code.startsWith("5");
    }

    private static void sleep(Duration d) {
        if (d.isZero()) return;
        try {
            Thread.sleep(d.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Prekinuto", e);
        }
    }
}
