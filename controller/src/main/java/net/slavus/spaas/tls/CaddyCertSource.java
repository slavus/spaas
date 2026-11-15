package net.slavus.spaas.tls;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.security.PrivateKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Certifikat i ključ za ime iz Caddyjevog storagea na edgeu (datotečni sustav hosta, preko {@link NodeExecutor}a).
 * Raspored (certmagic): {@code <certificates>/<issuer>/<ključ>/<ključ>.crt|.key|.json}, gdje je ključ ime malim
 * slovima, a {@code *} postaje {@code wildcard_}. Među issuerima se bira važeći certifikat (list pokriva ime,
 * {@code notBefore ≤ sada < notAfter}, ključ pripada certifikatu): ACME ispred internal ({@code local}), pa
 * najkasniji {@code notAfter}. Internal se uzima samo kad je klaster na {@code tls internal}. Ključ se čita kroz
 * stdout ({@link NodeExecutor#read}), nikad kroz argv. SSH korisnik edgea mora moći čitati storage (root); inače
 * jasna greška. {@link #storageKey} preslikava samo znakove koji prolaze validaciju imena ({@code *} → {@code wildcard_}).
 */
public class CaddyCertSource {

    /** Issuer Caddyjevog lokalnog CA ({@code tls internal}). */
    static final String INTERNAL_ISSUER = "local";
    static final Duration TIMEOUT = Duration.ofSeconds(30);
    static final int NO_ACCESS = 3;
    static final String ACCESS_HINT = "SSH korisnik gatewaya ne može čitati Caddyjev storage "
            + "(ključevi su root 0600): isporuka certifikata traži root na gatewayu";
    private static final Pattern STORAGE_KEY = Pattern.compile("[a-z0-9][a-z0-9._-]*");
    private static final Pattern ISSUER = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    private final String certificatesDir;
    private final boolean internalAllowed;
    Clock clock = Clock.systemUTC();

    /** {@code certificatesDir}: npr. {@link #certificatesDir(String, String)}. */
    public CaddyCertSource(String certificatesDir, boolean internalAllowed) {
        this.certificatesDir = certificatesDir;
        this.internalAllowed = internalAllowed;
    }

    /** Direktorij certifikata spaas Caddyja na edgeu: {@code /data} kontejnera je {@code ./_data/data}. */
    public static String certificatesDir(String basePath, String caddyDir) {
        return basePath + "/" + caddyDir + "/_data/data/caddy/certificates";
    }

    /** Ključ imena u storageu (certmagic {@code StorageKeys.Safe}); null za ime koje ne može biti ključ. */
    static String storageKey(String name) {
        String k = name.strip().toLowerCase(Locale.ROOT).replace("*", "wildcard_");
        return STORAGE_KEY.matcher(k).matches() && !k.contains("..") ? k : null;
    }

    private record Candidate(String issuer, byte[] chain, X509Certificate leaf) {
        boolean internal() {
            return INTERNAL_ISSUER.equals(issuer);
        }
    }

    public Optional<CertPair> read(NodeExecutor edge, String name) {
        String key = storageKey(name);
        if (key == null) return Optional.empty();
        String d = quote(certificatesDir);
        ExecResult r = edge.exec("[ -e " + d + " ] || exit 0; cd " + d + " 2>/dev/null && [ -r . ] || exit "
                + NO_ACCESS + "; for i in *; do [ -f \"$i\"/"
                + quote(key + "/" + key + ".crt") + " ] && printf '%s\\n' \"$i\"; done; exit 0", TIMEOUT);
        if (r.exitCode() == NO_ACCESS) {
            throw new IllegalStateException(ACCESS_HINT);
        }
        if (!r.ok()) {
            throw new IllegalStateException("Popis certifikata na gatewayu nije uspio: " + r.stderr().strip());
        }
        Instant now = clock.instant();
        List<Candidate> found = new ArrayList<>();
        for (String issuer : r.stdout().lines().map(String::strip).toList()) {
            if (!ISSUER.matcher(issuer).matches()) continue;
            if (INTERNAL_ISSUER.equals(issuer) && !internalAllowed) continue;
            byte[] chain = edge.read(base(issuer, key) + ".crt").orElse(null);
            if (chain == null) continue;
            List<X509Certificate> certs = Pem.certificates(chain);
            if (certs.isEmpty()) continue;
            X509Certificate leaf = certs.getFirst();
            if (now.isBefore(leaf.getNotBefore().toInstant()) || !now.isBefore(leaf.getNotAfter().toInstant())) continue;
            if (!covers(leaf, name)) continue;
            found.add(new Candidate(issuer, chain, leaf));
        }
        found.sort(Comparator.comparing(Candidate::internal)
                .thenComparing(c -> c.leaf().getNotAfter().toInstant(), Comparator.reverseOrder()));
        for (Candidate c : found) {
            byte[] keyPem;
            try {
                keyPem = edge.read(base(c.issuer(), key) + ".key").orElse(null);
            } catch (IllegalStateException e) {
                throw new IllegalStateException(ACCESS_HINT + " (" + e.getMessage() + ")");
            }
            if (keyPem == null) continue;
            PrivateKey pk;
            try {
                pk = Pem.privateKey(keyPem);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (!Pem.matches(pk, c.leaf().getPublicKey())) continue;
            return Optional.of(CertPair.of(c.chain(), keyPem, c.leaf().getNotAfter().toInstant(), c.issuer()));
        }
        return Optional.empty();
    }

    private String base(String issuer, String key) {
        return certificatesDir + "/" + issuer + "/" + key + "/" + key;
    }

    /** DNS ime iz SAN-a lista jednako traženom (bez razlike u velikim slovima). */
    private static boolean covers(X509Certificate leaf, String name) {
        try {
            var sans = leaf.getSubjectAlternativeNames();
            if (sans == null) return false;
            for (List<?> san : sans) {
                if (Integer.valueOf(2).equals(san.get(0)) && name.equalsIgnoreCase(String.valueOf(san.get(1)))) {
                    return true;
                }
            }
            return false;
        } catch (CertificateParsingException e) {
            return false;
        }
    }
}
