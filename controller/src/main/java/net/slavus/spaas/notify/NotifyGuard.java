package net.slavus.spaas.notify;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import net.slavus.spaas.change.ValidationException;
import net.slavus.spaas.compose.Violation;
import net.slavus.spaas.net.PublicAddress;

/**
 * Smije li kontroler poslati obavijest na zadani host (SSRF). Webhook i SMTP host upisuje korisnik s
 * {@code cluster.settings}, pa se ne smiju koristiti za pristup unutarnjoj mreži, metapodacima oblaka ni wg mreži
 * klastera:
 * <ul>
 *   <li>host s popisa {@code notify.allowHosts} iz {@code monitoring.yml} prolazi (interni primatelj), osim na
 *       loopback, {@code 0.0.0.0/8} i link-local adrese (metapodaci oblaka), koje nisu dopuštene nikad;</li>
 *   <li>inače webhook samo preko {@code https}, a SMTP samo na portove 25, 465, 587 i 2525;</li>
 *   <li>i sve razriješene adrese moraju biti javne ({@link PublicAddress}).</li>
 * </ul>
 * Vraća adresu na koju se veza otvara: pozivatelj se spaja na nju (ne ponovno na ime), pa drugo razrješavanje (DNS
 * rebinding) ne može promijeniti cilj. Poruka greške imenuje host, nikad URL (put webhooka može nositi token).
 */
public final class NotifyGuard {

    public static final String CODE = "NOTIFY_TARGET_NOT_ALLOWED";
    public static final String HTTPS = "https";
    public static final String HTTP = "http";
    public static final String SMTP = "smtp";
    static final Set<Integer> SMTP_PORTS = Set.of(25, 465, 587, 2525);

    /** Razrješavanje imena (u testu zamjenjivo). */
    @FunctionalInterface
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public static final Resolver DNS = InetAddress::getAllByName;

    private NotifyGuard() {}

    /**
     * @param scheme {@code https} ili {@code http} (webhook), {@code smtp} (e-pošta)
     * @return adresa na koju se smije spojiti
     * @throws ValidationException 422 {@value #CODE}
     */
    public static InetAddress check(String host, int port, String scheme, List<String> allowHosts, String wgSubnet) {
        return check(host, port, scheme, allowHosts, wgSubnet, DNS);
    }

    public static InetAddress check(String host, int port, String scheme, List<String> allowHosts, String wgSubnet,
            Resolver resolver) {
        return check(host, port, scheme, allowHosts, wgSubnet, resolver, false);
    }

    /**
     * @param allowLoopback loopback za host iz {@code allowHosts} (samo testovi, {@code spaas.notify.allow-loopback});
     *     neodređene i link-local adrese (metapodaci) nisu dopuštene nikad
     */
    public static InetAddress check(String host, int port, String scheme, List<String> allowHosts, String wgSubnet,
            Resolver resolver, boolean allowLoopback) {
        if (host == null || host.isBlank()) {
            throw refused("Primatelj obavijesti nema host");
        }
        if (port < 1 || port > 65535) {
            throw refused("Neispravan port primatelja obavijesti");
        }
        String h = normalize(host);
        boolean allowed = allowHosts != null && allowHosts.stream().filter(a -> a != null)
                .map(NotifyGuard::normalize).anyMatch(h::equals);
        String shown = shown(h);
        if (!allowed) {
            if (SMTP.equals(scheme)) {
                if (!SMTP_PORTS.contains(port)) {
                    throw refused("SMTP je dopušten samo na port 25, 465, 587 ili 2525, osim za host iz"
                            + " notify.allowHosts");
                }
            } else if (!HTTPS.equals(scheme)) {
                throw refused("Webhook mora biti https, osim za host iz notify.allowHosts (" + shown + ")");
            }
            if (h.equals("host.docker.internal") || h.equals("localhost") || h.endsWith(".localhost")) {
                throw refused("Obavijesti na unutarnje adrese nisu dopuštene: " + shown
                        + "; interni primatelj ide u notify.allowHosts");
            }
        }
        InetAddress[] all;
        try {
            all = resolver.resolve(h);
        } catch (UnknownHostException e) {
            throw refused("Host primatelja se ne može razriješiti: " + shown);
        }
        if (all == null || all.length == 0) {
            throw refused("Host primatelja se ne može razriješiti: " + shown);
        }
        for (InetAddress a : all) {
            // ni host iz allowHosts ne smije na loopback, 0.0.0.0/8 ni link-local (metapodaci oblaka)
            if (PublicAddress.neverAllowed(a) && !(allowLoopback && a.isLoopbackAddress())) {
                throw refused("Obavijesti na lokalne i link-local adrese nisu dopuštene: " + shown + " ("
                        + a.getHostAddress() + ")");
            }
        }
        if (!allowed) {
            for (InetAddress a : all) {
                if (!PublicAddress.isPublic(a, wgSubnet)) {
                    throw refused("Obavijesti na unutarnje adrese nisu dopuštene: " + shown + " ("
                            + a.getHostAddress() + "); interni primatelj ide u notify.allowHosts");
                }
            }
        }
        return all[0];
    }

    /** Je li host na popisu {@code notify.allowHosts} (isto uspoređivanje kao u {@link #check}). */
    public static boolean allowed(String host, List<String> allowHosts) {
        if (host == null || allowHosts == null) return false;
        String h = normalize(host);
        return allowHosts.stream().filter(a -> a != null).map(NotifyGuard::normalize).anyMatch(h::equals);
    }

    static String normalize(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) {
            h = h.substring(1, h.length() - 1);
        }
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /** Host za poruku: samo dopušteni znakovi imena, skraćen. */
    private static String shown(String h) {
        String clean = h.replaceAll("[^a-z0-9.:\\-]", "?");
        return clean.length() > 80 ? clean.substring(0, 80) + "…" : clean;
    }

    static ValidationException refused(String message) {
        return new ValidationException(List.of(new Violation(CODE, null, message)));
    }
}
