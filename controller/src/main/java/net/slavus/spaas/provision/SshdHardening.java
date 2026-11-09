package net.slavus.spaas.provision;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Ojačavanje sshd-a bez gubitka pristupa (Review Focus 1). Kroz postojeću sesiju ({@code old}, ostaje otvorena do
 * kraja):
 * <ol>
 *   <li>korak SSHD skripte pripreme (drop-in {@value #DROPIN} i {@code sshd -t}; skripta nikad ne radi reload)</li>
 *   <li>{@code systemctl reload} jedinice {@code sshd} (RHEL) ili {@code ssh} (Debian/Ubuntu); postojeće sesije
 *       prežive</li>
 *   <li>kontroler otvara <b>novu</b> SSH sesiju ključem</li>
 *   <li>ako nova sesija ne uspije, kroz staru se drop-in vraća na prethodni sadržaj (ili briše ako ga prije nije
 *       bilo), ponovno se radi reload, a ojačavanje završava greškom</li>
 *   <li>nakon uspjeha {@code sshd -T} mora pokazati vrijednosti iz profila (inače greška bez povratka, jer pristup
 *       radi: neka druga datoteka nadjačava drop-in)</li>
 * </ol>
 */
public final class SshdHardening {

    static final String DROPIN = "/etc/ssh/sshd_config.d/00-spaas.conf";
    /** Reload aktivne jedinice: {@code sshd} na RHEL-u, {@code ssh} na Debianu i Ubuntuu. */
    static final String RELOAD = "if systemctl is-active --quiet sshd; then systemctl reload sshd; "
            + "elif systemctl is-active --quiet ssh; then systemctl reload ssh; "
            + "else echo 'jedinica sshd ni ssh nije aktivna' >&2; exit 1; fi";
    static final String EFFECTIVE = "sshd -T";
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Duration STEP_TIMEOUT = Duration.ofMinutes(10);

    private SshdHardening() {}

    /**
     * @param old otvorena sesija ključem; kroz nju ide i povratak
     * @param newSession otvara novu SSH sesiju ključem (nova TCP veza i prijava)
     * @param stepCommand naredba koraka SSHD, npr. {@code bash /etc/spaas/bootstrap.sh --step sshd}
     * @param expected sshd direktive spojenog profila (ključ → vrijednost)
     * @param log redak u log posla
     * @throws IllegalStateException kad ojačavanje ne uspije (poruka kaže je li konfiguracija vraćena)
     */
    public static void apply(NodeExecutor old, Supplier<NodeExecutor> newSession, String stepCommand,
            Map<String, String> expected, Consumer<String> log) {
        Optional<byte[]> previous = old.read(DROPIN);
        ExecResult step = old.exec(stepCommand, STEP_TIMEOUT);
        if (!step.ok()) {
            // skripta je drop-in već vratila ako sshd -t nije prošao
            throw new IllegalStateException("Korak SSHD nije uspio: " + tail(step));
        }
        ExecResult reload = old.exec(RELOAD, TIMEOUT);
        if (!reload.ok()) {
            revert(old, previous, log);
            throw new IllegalStateException("Reload sshd-a nije uspio (" + reload.stderr().strip() + "); "
                    + DROPIN + " je vraćen");
        }
        log.accept("sshd ponovno učitan; provjera nove SSH sesije");
        NodeExecutor fresh;
        try {
            fresh = newSession.get();
            ExecResult t = fresh.exec("true", TIMEOUT);
            if (!t.ok()) {
                fresh.close();
                throw new IllegalStateException("naredba u novoj sesiji vratila je " + t.exitCode());
            }
        } catch (RuntimeException e) {
            revert(old, previous, log);
            throw new IllegalStateException("Nova SSH sesija nakon ojačavanja sshd-a nije uspjela (" + e.getMessage()
                    + "); " + DROPIN + " je vraćen kroz postojeću sesiju i sshd je ponovno učitan", e);
        }
        try (fresh) {
            ExecResult t = fresh.exec(EFFECTIVE, TIMEOUT);
            if (!t.ok()) {
                throw new IllegalStateException("sshd -T nakon ojačavanja nije uspio: " + t.stderr().strip());
            }
            List<String> wrong = mismatches(t.stdout(), expected);
            if (!wrong.isEmpty()) {
                throw new IllegalStateException("Nova sesija radi, ali sshd -T ne pokazuje vrijednosti iz profila: "
                        + String.join("; ", wrong) + " (nadjačava ih druga datoteka u /etc/ssh)");
            }
        }
        log.accept("nova SSH sesija radi; sshd -T pokazuje vrijednosti iz profila");
    }

    /** Drop-in na prethodno stanje, {@code sshd -t} i reload, kroz staru sesiju. */
    private static void revert(NodeExecutor old, Optional<byte[]> previous, Consumer<String> log) {
        try {
            if (previous.isPresent()) {
                old.write(DROPIN, previous.get(), "600");
            } else {
                must(old, "rm -f " + DROPIN);
            }
            must(old, "sshd -t");
            must(old, RELOAD);
            log.accept(DROPIN + " vraćen na prethodno stanje i sshd ponovno učitan");
        } catch (RuntimeException e) {
            throw new IllegalStateException("Ojačavanje sshd-a nije uspjelo, a ni vraćanje " + DROPIN
                    + " kroz postojeću sesiju (" + e.getMessage() + "); provjeri sshd na nodeu ručno", e);
        }
    }

    /**
     * Direktive čija učinkovita vrijednost ({@code sshd -T}) nije ona iz profila. Kao u skripti: ključevi i
     * vrijednosti bez obzira na velika slova, vremena ({@code 30s}, {@code 1m}) se ne uspoređuju, a
     * {@code without-password} je {@code prohibit-password}.
     */
    static List<String> mismatches(String effective, Map<String, String> expected) {
        List<String> out = new ArrayList<>();
        for (var e : expected.entrySet()) {
            String key = e.getKey().toLowerCase(Locale.ROOT);
            String want = e.getValue().toLowerCase(Locale.ROOT);
            if (want.matches(".*[0-9][smhdw]")) continue;
            String have = null;
            for (String line : effective.split("\n")) {
                String l = line.strip();
                int sp = l.indexOf(' ');
                if (sp > 0 && l.substring(0, sp).equalsIgnoreCase(key)) {
                    have = l.substring(sp + 1).strip().toLowerCase(Locale.ROOT);
                    break;
                }
            }
            if ("without-password".equals(have)) have = "prohibit-password";
            if (!want.equals(have)) {
                out.add(key + " je '" + (have == null ? "nije postavljeno" : have) + "', profil traži '" + want + "'");
            }
        }
        return out;
    }

    private static void must(NodeExecutor ex, String command) {
        ExecResult r = ex.exec(command, TIMEOUT);
        if (!r.ok()) {
            throw new IllegalStateException("'" + command + "' nije uspjelo: " + r.stderr().strip());
        }
    }

    static String tail(ExecResult r) {
        String text = (r.stderr() + "\n" + r.stdout()).strip();
        String[] lines = text.split("\n");
        int from = Math.max(0, lines.length - 5);
        return String.join(" | ", java.util.Arrays.copyOfRange(lines, from, lines.length));
    }
}
