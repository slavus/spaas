package net.slavus.spaas.init;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.sshd.common.config.keys.PublicKeyEntry;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;

/**
 * Ulaz za {@link ClusterInit}: zastavice {@code spaas init} ({@link #parse}) ili čarobnjak postavljanja.
 *
 * <p>{@code language}: zadani jezik klastera ({@code defaultLanguage}); null = zadani ({@code hr}, CLI).
 * {@code repoHostKey}: potvrđeni host ključ SSH git poslužitelja ({@code <vrsta> <base64>}); kad je zadan, upisuje se u
 * {@code known_hosts} i ništa se ne proba (čarobnjak, bez TOFU-a). Bez njega CLI kao dosad jednom dohvati ključ i
 * ispiše otisak. {@code edgeHostKey}: već provjeren otisak host ključa edgea (čarobnjak se njime prije inita spojio na
 * edge); null = init ga dohvaća sam. {@code caddyfileOut}: putanja na koju {@code spaas init} zapisuje početni Caddyfile
 * (install.sh ga kopira Caddyju).
 */
public record InitOptions(String baseDomain, String acmeEmail, String dnsProvider, String repo, String edgeAddress,
        int edgePort, boolean tlsInternal, String basePath, String language, String repoHostKey, String edgeHostKey,
        String caddyfileOut) {

    static final String DEFAULT_EDGE_ADDRESS = "host.docker.internal";
    static final int SSH_PORT = 22;
    private static final Set<String> FLAGS = Set.of(
            "--base-domain", "--acme-email", "--dns-provider", "--repo", "--edge-address", "--edge-port", "--tls",
            "--base-path", "--write-caddyfile");
    static final String USAGE = "Upotreba: spaas init --base-domain <domena> --acme-email <e-mail>"
            + " --dns-provider <provider> --repo <url> [--edge-address <host>] [--edge-port <port>] [--tls internal]"
            + " [--base-path <putanja servisa na edge nodeu, zadano /services>] [--write-caddyfile <datoteka>]";

    /** Zastavice {@code spaas init} (bez same riječi {@code init}). */
    public static InitOptions parse(List<String> args) {
        Map<String, String> opts = new LinkedHashMap<>();
        for (int i = 0; i < args.size(); i++) {
            String flag = args.get(i);
            if (!FLAGS.contains(flag)) throw new IllegalArgumentException("nepoznat argument " + flag);
            if (i + 1 >= args.size() || args.get(i + 1).isBlank()) {
                throw new IllegalArgumentException(flag + " traži vrijednost");
            }
            opts.put(flag, args.get(++i));
        }
        for (String required : List.of("--base-domain", "--acme-email", "--repo")) {
            if (!opts.containsKey(required)) throw new IllegalArgumentException("nedostaje " + required);
        }
        String edgePort = opts.get("--edge-port");
        if (edgePort != null && !validPort(edgePort)) {
            throw new IllegalArgumentException("--edge-port mora biti broj od 1 do 65535");
        }
        String basePath = opts.get("--base-path");
        if (basePath != null && !isValidBasePath(basePath)) {
            throw new IllegalArgumentException("--base-path mora biti apsolutna putanja bez '..' (npr. /apps)");
        }
        String tls = opts.get("--tls");
        if (tls != null && !tls.equals("internal")) {
            throw new IllegalArgumentException("--tls podržava samo vrijednost internal");
        }
        if (tls == null && !opts.containsKey("--dns-provider")) {
            throw new IllegalArgumentException("nedostaje --dns-provider (ili --tls internal)");
        }
        return new InitOptions(opts.get("--base-domain"), opts.get("--acme-email"), opts.get("--dns-provider"),
                opts.get("--repo"), opts.getOrDefault("--edge-address", DEFAULT_EDGE_ADDRESS),
                edgePort == null ? SSH_PORT : Integer.parseInt(edgePort), tls != null,
                basePath == null ? null : trimSlash(basePath), null, null, null, opts.get("--write-caddyfile"));
    }

    public InitOptions withLanguage(String lang) {
        return new InitOptions(baseDomain, acmeEmail, dnsProvider, repo, edgeAddress, edgePort, tlsInternal, basePath,
                lang, repoHostKey, edgeHostKey, caddyfileOut);
    }

    public InitOptions withRepoHostKey(String hostKey) {
        return new InitOptions(baseDomain, acmeEmail, dnsProvider, repo, edgeAddress, edgePort, tlsInternal, basePath,
                language, hostKey, edgeHostKey, caddyfileOut);
    }

    /** Potvrđeni host ključ git poslužitelja ili null. */
    public PublicKey parsedRepoHostKey() {
        return repoHostKey == null || repoHostKey.isBlank() ? null : parseHostKey(repoHostKey);
    }

    /**
     * Javni SSH ključ iz retka {@code <vrsta> <base64> [komentar]}.
     *
     * @throws IllegalArgumentException neispravan ključ
     */
    public static PublicKey parseHostKey(String line) {
        try {
            return PublicKeyEntry.parsePublicKeyEntry(line.strip()).resolvePublicKey(null, Map.of(),
                    PublicKeyEntryResolver.FAILING);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            throw new IllegalArgumentException("host ključ nije ispravan javni SSH ključ", e);
        }
    }

    /** Apsolutna putanja bez {@code ..} i bez praznih ili {@code .} dijelova; sam {@code /} nije dopušten. */
    public static boolean isValidBasePath(String p) {
        if (p == null || !p.startsWith("/")) return false;
        String t = trimSlash(p);
        if (t.equals("/") || t.isEmpty()) return false;
        List<String> parts = List.of(t.substring(1).split("/"));
        return !parts.contains("..") && !parts.contains(".") && !parts.contains("") && !t.contains("\\");
    }

    static String trimSlash(String p) {
        String t = p;
        while (t.length() > 1 && t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }

    static boolean validPort(String s) {
        if (!s.matches("^[0-9]{1,5}$")) return false;
        int port = Integer.parseInt(s);
        return port >= 1 && port <= 65535;
    }
}
