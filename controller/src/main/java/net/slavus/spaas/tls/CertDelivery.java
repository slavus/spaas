package net.slavus.spaas.tls;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Isporuka certifikata na node servisa u {@code <servis>/_data/certs/<ime>/}. Formati: {@code pem}
 * ({@code fullchain.pem} 0644, {@code privkey.pem} 0600), {@code combined} ({@code combined.pem} 0600, ključ pa
 * lanac), {@code pkcs12} ({@code cert.p12} 0600, gradi ga kontroler s lozinkom iz tajne {@code TLS_P12_PASSWORD}).
 *
 * <p>Sadržaj ide samo kroz stdin ({@link NodeExecutor#write}: {@code umask 077}, privremena datoteka pa {@code mv}),
 * nikad kroz argv ni poruke grešaka. Par se mijenja kao cjelina: sve datoteke (i oznaka isporuke
 * {@value #DELIVERED_FILE}) najprije se zapišu kao {@code *}{@value #NEW_SUFFIX} u istom direktoriju, zatim popis
 * imena u {@value #COMMIT_FILE}, a jedna odvojena ({@code setsid}) naredba ih premješta na mjesto i briše popis.
 * Prekid prije popisa ostavlja stari par; prekid usred premještanja dovršava sljedeći dodir s direktorijem
 * ({@link #deliver} ili {@link #deliveredHash}) jer je popis još tu. Oznaka se premješta zadnja, pa
 * {@link #deliveredHash} ne priznaje isporuku dok nije cijela.
 */
public class CertDelivery {

    static final String COMMIT_FILE = ".spaas-commit";
    static final String NEW_SUFFIX = ".spaas-new";
    /** {@code <sažetak izvora> <sažetak isporučenih datoteka>}. */
    static final String DELIVERED_FILE = ".spaas-delivered";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");

    /** Direktorij isporuke za zahtjev (prvo ime). */
    public static String certDir(Path serviceDir, TlsRequest r) {
        return serviceDir + "/_data/" + TlsRequests.CERTS_DIR + "/" + TlsRequests.dirName(r.names().getFirst());
    }

    /** Isporučuje par i vraća sažetak izvora ({@link CertPair#sha256()}). */
    public String deliver(NodeExecutor node, Path serviceDir, TlsRequest r, CertPair c, Optional<char[]> p12Password) {
        String owner = r.owner();
        if (owner != null && !OWNER.matcher(owner).matches()) {
            throw new IllegalArgumentException("spaas.owner mora biti uid ili uid:gid");
        }
        Map<String, File> files = files(r, c, p12Password);
        String dir = certDir(serviceDir, r);
        run(node, "mkdir -p -m 755 -- " + quote(dir) + (owner == null ? "" : " && chown " + owner + " -- " + quote(dir)),
                "direktorij certifikata");
        commit(node, dir);

        List<byte[]> contents = files.values().stream().map(File::content).toList();
        String marker = c.sha256() + " " + Pem.sha256(contents.toArray(byte[][]::new)) + "\n";
        files.put(DELIVERED_FILE, new File(marker.getBytes(StandardCharsets.US_ASCII), "600"));
        List<String> staged = new ArrayList<>();
        for (var e : files.entrySet()) {
            String p = dir + "/" + e.getKey() + NEW_SUFFIX;
            node.write(p, e.getValue().content(), e.getValue().mode());
            staged.add(quote(p));
        }
        if (owner != null) {
            run(node, "chown " + owner + " -- " + String.join(" ", staged), "chown certifikata");
        }
        node.write(dir + "/" + COMMIT_FILE, (String.join("\n", files.keySet()) + "\n").getBytes(StandardCharsets.UTF_8),
                "600");
        commit(node, dir);
        return c.sha256();
    }

    /**
     * Sažetak izvora zadnje cijele isporuke, samo ako datoteke na nodeu odgovaraju oznaci; prazno kad isporuke nema,
     * nije dovršena ili je sadržaj promijenjen izvana. Nedovršeni commit najprije dovršava.
     */
    public Optional<String> deliveredHash(NodeExecutor node, Path serviceDir, TlsRequest r) {
        String dir = certDir(serviceDir, r);
        if (node.read(dir + "/" + COMMIT_FILE).isPresent()) {
            commit(node, dir);
        }
        Optional<byte[]> marker = node.read(dir + "/" + DELIVERED_FILE);
        if (marker.isEmpty()) return Optional.empty();
        String[] m = new String(marker.get(), StandardCharsets.US_ASCII).strip().split(" ");
        if (m.length != 2) return Optional.empty();
        List<byte[]> contents = new ArrayList<>();
        for (String f : names(r.format())) {
            Optional<byte[]> b = node.read(dir + "/" + f);
            if (b.isEmpty()) return Optional.empty();
            contents.add(b.get());
        }
        return Pem.sha256(contents.toArray(byte[][]::new)).equals(m[1]) ? Optional.of(m[0]) : Optional.empty();
    }

    private record File(byte[] content, String mode) {}

    private static List<String> names(TlsRequest.Format f) {
        return switch (f) {
            case PEM -> List.of("fullchain.pem", "privkey.pem");
            case COMBINED -> List.of("combined.pem");
            case PKCS12 -> List.of("cert.p12");
        };
    }

    private static Map<String, File> files(TlsRequest r, CertPair c, Optional<char[]> p12Password) {
        Map<String, File> out = new LinkedHashMap<>();
        switch (r.format()) {
            case PEM -> {
                out.put("fullchain.pem", new File(c.chainPem(), "644"));
                out.put("privkey.pem", new File(c.keyPem(), "600"));
            }
            case COMBINED -> {
                byte[] b = new byte[c.keyPem().length + c.chainPem().length];
                System.arraycopy(c.keyPem(), 0, b, 0, c.keyPem().length);
                System.arraycopy(c.chainPem(), 0, b, c.keyPem().length, c.chainPem().length);
                out.put("combined.pem", new File(b, "600"));
            }
            case PKCS12 -> out.put("cert.p12", new File(pkcs12(r.names().getFirst(), c,
                    p12Password.orElseThrow(() -> new IllegalArgumentException("pkcs12 traži lozinku TLS_P12_PASSWORD"))),
                    "600"));
        }
        return out;
    }

    private static byte[] pkcs12(String alias, CertPair c, char[] password) {
        if (password.length == 0) throw new IllegalArgumentException("pkcs12 traži nepraznu lozinku");
        PrivateKey key = Pem.privateKey(c.keyPem());
        List<X509Certificate> chain = Pem.certificates(c.chainPem());
        if (chain.isEmpty()) throw new IllegalArgumentException("lanac certifikata je prazan ili neispravan");
        try {
            KeyStore ks = KeyStore.getInstance("PKCS12");
            ks.load(null, null);
            ks.setKeyEntry(alias, key, password, chain.toArray(Certificate[]::new));
            var out = new ByteArrayOutputStream();
            ks.store(out, password);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("izrada PKCS12 nije uspjela: " + e.getClass().getSimpleName());
        }
    }

    /** Dovršava commit iz {@value #COMMIT_FILE} (idempotentno; bez popisa ne radi ništa). */
    private static void commit(NodeExecutor node, String dir) {
        // setsid: premještanje ne prekida gašenje SSH sesije
        run(node, "cd " + quote(dir) + " && { [ ! -e " + COMMIT_FILE + " ] || setsid -w sh -c 'while IFS= read -r f; do"
                + " [ ! -e \"$f" + NEW_SUFFIX + "\" ] || mv -f -- \"$f" + NEW_SUFFIX + "\" \"$f\" || exit 1; done < "
                + COMMIT_FILE + " && rm -f -- " + COMMIT_FILE + "'; }", "zamjena certifikata");
    }

    private static void run(NodeExecutor node, String cmd, String what) {
        ExecResult r = node.exec(cmd, TIMEOUT);
        if (!r.ok()) {
            String err = r.stderr().strip();
            throw new IllegalStateException(what + " nije uspio: " + (err.length() > 200 ? err.substring(0, 200) : err));
        }
    }
}
