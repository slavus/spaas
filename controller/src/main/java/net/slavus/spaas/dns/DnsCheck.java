package net.slavus.spaas.dns;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Provjera prije spremanja vlastite domene: pokazuju li njezini A/AAAA zapisi na javnu adresu edge noda (Caddy za
 * domenu izvan bazne traži certifikat preko HTTP-01/TLS-ALPN, pa ACME mora doći do edgea). Razrješava se resolverom
 * sustava (bez vanjskog servisa), s kratkim rokom; rezultat je samo upozorenje.
 */
public final class DnsCheck {

    /** Adrese hosta (IPv4 i IPv6 kao tekst); baca {@link UnknownHostException} kad ime ne postoji. */
    public interface Resolver {
        List<String> resolve(String host) throws Exception;
    }

    /**
     * {@code pointsToEdge}: domena ima barem jednu adresu i sve su adrese edge noda. {@code error}: zašto adrese nema
     * (ime ne postoji, resolver nije odgovorio), inače null.
     */
    public record Result(String domain, List<String> addresses, List<String> edgeAddresses, boolean pointsToEdge,
            String error) {}

    public static final Duration TIMEOUT = Duration.ofSeconds(3);

    /** Resolver sustava (InetAddress): A i AAAA. */
    public static final Resolver SYSTEM = host -> Arrays.stream(InetAddress.getAllByName(host))
            .map(InetAddress::getHostAddress).toList();

    private static final ExecutorService RUNNER = Executors.newVirtualThreadPerTaskExecutor();

    private final Resolver resolver;
    private final Duration timeout;

    public DnsCheck(Resolver resolver, Duration timeout) {
        this.resolver = resolver;
        this.timeout = timeout;
    }

    /** {@code edgeAddress}: adresa edge noda iz {@code nodes/<edge>.yml} (IP ili ime, koje se također razrješava). */
    public Result check(String domain, String edgeAddress) {
        List<String> edge = new ArrayList<>();
        if (edgeAddress != null && !edgeAddress.isBlank()) {
            String a = edgeAddress.strip();
            if (isLiteral(a)) {
                edge.add(a); // IP adresa se ne razrješava
            } else {
                try {
                    edge.addAll(resolve(a));
                } catch (Exception e) {
                    // edge bez razrješive adrese: domena se ne može potvrditi
                }
            }
        }
        List<String> addresses;
        try {
            addresses = resolve(domain);
        } catch (TimeoutException e) {
            return new Result(domain, List.of(), edge, false,
                    "DNS resolver nije odgovorio u " + timeout.toMillis() + " ms");
        } catch (UnknownHostException e) {
            return new Result(domain, List.of(), edge, false, "Domena " + domain + " nema A ni AAAA zapis");
        } catch (Exception e) {
            return new Result(domain, List.of(), edge, false, "Razrješavanje nije uspjelo: " + e.getMessage());
        }
        boolean ok = !addresses.isEmpty()
                && edge.stream().map(DnsCheck::canonical).toList()
                        .containsAll(addresses.stream().map(DnsCheck::canonical).toList());
        return new Result(domain, addresses, edge, ok, null);
    }

    /** Isti zapis IP adrese ({@code 2001:db8::5} i {@code 2001:db8:0:0:0:0:0:5}); literal se ne razrješava. */
    private static String canonical(String ip) {
        if (!isLiteral(ip)) {
            return ip;
        }
        try {
            return InetAddress.getByName(ip).getHostAddress();
        } catch (UnknownHostException e) {
            return ip;
        }
    }

    private static boolean isLiteral(String a) {
        return a.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}") || a.matches("[0-9A-Fa-f:.]+") && a.contains(":");
    }

    private List<String> resolve(String host) throws Exception {
        Future<List<String>> f = RUNNER.submit(() -> resolver.resolve(host));
        try {
            return List.copyOf(new LinkedHashSet<>(f.get(timeout.toMillis(), TimeUnit.MILLISECONDS)));
        } catch (TimeoutException e) {
            f.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            throw e.getCause() instanceof Exception ex ? ex : e;
        }
    }
}
