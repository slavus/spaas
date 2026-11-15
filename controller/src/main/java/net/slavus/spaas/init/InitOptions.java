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
 * edge); null = init ga dohvaća sam. {@code edgeHostKeysAllowed}: otisci koje dohvaćeni ključ edgea mora imati (install.sh
 * ih čita iz {@code /etc/ssh}, {@code --edge-host-keys}); prazno = bez provjere (ručni CLI). {@code caddyfileOut}: putanja
 * na koju {@code spaas init} zapisuje početni Caddyfile (install.sh ga kopira Caddyju). {@code publicAddress}: javna
 * adresa edgea ({@code publicAddress} u {@code nodes/edge.yml}, WireGuard endpoint ostalih nodeova); null = vrijedi
 * {@code edgeAddress} (ručni CLI s javnom adresom edgea).
 */
public record InitOptions(String baseDomain, String acmeEmail, String dnsProvider, String repo, String edgeAddress,
        int edgePort, boolean tlsInternal, String basePath, String language, String repoHostKey, String edgeHostKey,
        List<String> edgeHostKeysAllowed, String caddyfileOut, String publicAddress) {

    static final String DEFAULT_EDGE_ADDRESS = "host.docker.internal";
    static final int SSH_PORT = 22;
    private static final Set<String> FLAGS = Set.of(
            "--base-domain", "--acme-email", "--dns-provider", "--repo", "--edge-address", "--edge-port", "--tls",
            "--base-path", "--write-caddyfile", "--repo-host-key", "--edge-host-keys", "--public-address");
    static final String USAGE = "Upotreba: spaas init --base-domain <domena> --acme-email <e-mail>"
            + " --dns-provider <provider> --repo <url> [--edge-address <host>] [--edge-port <port>] [--tls internal]"
            + " [--base-path <putanja servisa na gatewayu, zadano /apps>] [--write-caddyfile <datoteka>]"
            + " [--repo-host-key \"<vrsta> <base64>\"] [--edge-host-keys SHA256:…,SHA256:…]"
            + " [--public-address <javna adresa gatewaya>]";

    public InitOptions {
        edgeHostKeysAllowed = edgeHostKeysAllowed == null ? List.of() : List.copyOf(edgeHostKeysAllowed);
    }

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
        String repoHostKey = opts.get("--repo-host-key");
        if (repoHostKey != null) parseHostKey(repoHostKey);
        List<String> edgeKeys = List.of();
        if (opts.containsKey("--edge-host-keys")) {
            edgeKeys = java.util.Arrays.stream(opts.get("--edge-host-keys").split(",")).map(String::strip)
                    .filter(k -> !k.isEmpty()).toList();
            if (edgeKeys.isEmpty() || !edgeKeys.stream().allMatch(k -> k.startsWith("SHA256:"))) {
                throw new IllegalArgumentException("--edge-host-keys traži otiske SHA256:… odvojene zarezom");
            }
        }
        String publicAddress = opts.get("--public-address");
        if (publicAddress != null && !net.slavus.spaas.repo.NodeConfig.isValidPublicAddress(publicAddress)) {
            throw new IllegalArgumentException("--public-address mora biti javna IPv4 adresa ili ime hosta gatewaya"
                    + " (ne host.docker.internal ni localhost)");
        }
        String edgeAddress = opts.getOrDefault("--edge-address", DEFAULT_EDGE_ADDRESS);
        if (publicAddress == null && edgeAddress.equalsIgnoreCase(DEFAULT_EDGE_ADDRESS)) {
            // ostali nodeovi bi dobili nedostižan WireGuard endpoint (install.sh odbija isto)
            throw new IllegalArgumentException("nedostaje --public-address: gateway je na " + DEFAULT_EDGE_ADDRESS
                    + ", pa ostali nodeovi trebaju javnu IPv4 adresu ili ime hosta gatewaya (WireGuard endpoint)");
        }
        return new InitOptions(opts.get("--base-domain"), opts.get("--acme-email"), opts.get("--dns-provider"),
                opts.get("--repo"), edgeAddress,
                edgePort == null ? SSH_PORT : Integer.parseInt(edgePort), tls != null,
                basePath == null ? null : trimSlash(basePath), null, repoHostKey, null, edgeKeys,
                opts.get("--write-caddyfile"), publicAddress);
    }

    public InitOptions withLanguage(String lang) {
        return new InitOptions(baseDomain, acmeEmail, dnsProvider, repo, edgeAddress, edgePort, tlsInternal, basePath,
                lang, repoHostKey, edgeHostKey, edgeHostKeysAllowed, caddyfileOut, publicAddress);
    }

    public InitOptions withRepoHostKey(String hostKey) {
        return new InitOptions(baseDomain, acmeEmail, dnsProvider, repo, edgeAddress, edgePort, tlsInternal, basePath,
                language, hostKey, edgeHostKey, edgeHostKeysAllowed, caddyfileOut, publicAddress);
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
