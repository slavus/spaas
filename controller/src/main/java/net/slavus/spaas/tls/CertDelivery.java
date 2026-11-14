package net.slavus.spaas.tls;

import static net.slavus.spaas.deploy.ComposeCmd.quote;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Isporuka certifikata na node servisa u {@code <servis>/_data/certs/<ime>/} (kontejner ga montira samo za čitanje,
 * {@code :ro}, što provjerava {@link TlsRequests#check}). Formati: {@code pem} ({@code fullchain.pem} 0644,
 * {@code privkey.pem} 0600), {@code combined} ({@code combined.pem} 0600, ključ pa lanac), {@code pkcs12}
 * ({@code cert.p12} 0600, gradi ga kontroler s lozinkom iz tajne {@code TLS_P12_PASSWORD}; JDK zadano PBES2
 * AES-256-CBC + HMAC-SHA256 — čitaju ga OpenSSL ≥ 1.1.1 i Java ≥ 8u301).
 *
 * <p>Raspored (uzorak {@code ..data} iz Kubernetesa), direktorij je u vlasništvu korisnika SSH-a (root) i 0755:
 * <pre>
 *   .gen-&lt;sažetak&gt;-&lt;slučajno&gt;/  cijela generacija: datoteke formata + oznaka {@value #DELIVERED_FILE}
 *   .live -&gt; .gen-…                relativni link; njegova zamjena (jedan rename) je trenutak isporuke
 *   fullchain.pem -&gt; .live/fullchain.pem   stabilni linkovi, aplikacija čita ove putanje
 * </pre>
 * Generacija se priprema izvan montiranog direktorija ({@code _data/certs/.staging/<ime>}, 0700, isti datotečni
 * sustav), sadržaj ide samo kroz stdin ({@link NodeExecutor#write}), vlasnik se postavlja s {@code chown -h} samo na
 * datoteke u pripremi. U montiranom direktoriju se samo preimenuje ({@code mv -T}) i stvaraju linkovi
 * ({@code ln -sfn} pa {@code mv -fT}), pa podmetnuti linkovi nikad nisu praćeni; isporuka odbija rad kad je
 * direktorij certifikata ili pripreme link. Prekid u bilo kojem koraku ostavlja cijeli stari ili cijeli novi par.
 * Nakon zamjene brišu se stare generacije i datoteke drugih formata.
 */
public class CertDelivery {

    /** {@code <sažetak izvora> <sažetak datoteka generacije>}. */
    static final String DELIVERED_FILE = ".spaas-delivered";
    static final String STAGING = ".staging";
    static final Duration TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern OWNER = Pattern.compile("^\\d+(:\\d+)?$");
    private static final List<String> ALL_FILES = List.of("fullchain.pem", "privkey.pem", "combined.pem", "cert.p12");

    /** Direktorij isporuke za zahtjev (prvo ime). */
    public static String certDir(Path serviceDir, TlsRequest r) {
        return certsRoot(serviceDir) + "/" + TlsRequests.dirName(r.names().getFirst());
    }

    private static String certsRoot(Path serviceDir) {
        return serviceDir + "/_data/" + TlsRequests.CERTS_DIR;
    }

    /**
     * Isporučuje par i vraća sažetak izvora ({@link CertPair#sha256()}). Polje lozinke PKCS12 se ne mijenja; isporuka
     * briše samo svoju kopiju.
     */
    public String deliver(NodeExecutor node, Path serviceDir, TlsRequest r, CertPair c, Optional<char[]> p12Password) {
        Prepared p = prepare(node, serviceDir, r, c, p12Password);
        run(node, String.join(" && ", p.commit().stream().map(s -> "( " + s + " )").toList()), "zamjena certifikata");
        return c.sha256();
    }

    /**
     * Sažetak izvora isporuke koju aplikacija trenutno vidi, samo ako datoteke odgovaraju oznaci generacije; prazno
     * kad isporuke nema ili je sadržaj promijenjen izvana.
     */
    public Optional<String> deliveredHash(NodeExecutor node, Path serviceDir, TlsRequest r) {
        String dir = certDir(serviceDir, r);
        Optional<byte[]> marker = node.read(dir + "/.live/" + DELIVERED_FILE);
        if (marker.isEmpty()) return Optional.empty();
        String[] m = new String(marker.get(), StandardCharsets.US_ASCII).strip().split(" ");
        if (m.length != 2) return Optional.empty();
        List<byte[]> contents = new ArrayList<>();
        for (String f : names(r.format())) {
            Optional<byte[]> b = node.read(dir + "/" + f);
            if (b.isEmpty()) return Optional.empty();
            contents.add(b.get());
        }
        String sha = Pem.sha256(contents.toArray(byte[][]::new));
        contents.forEach(b -> Arrays.fill(b, (byte) 0));
        return sha.equals(m[1]) ? Optional.of(m[0]) : Optional.empty();
    }

    /** Pripremljena generacija i koraci commita (svaki zaseban izraz ljuske, redom; testovi ih izvode jedan po jedan). */
    record Prepared(String dir, String gen, List<String> commit) {}

    /** Priprema generaciju izvan montiranog direktorija; montirani direktorij ostaje netaknut. */
    Prepared prepare(NodeExecutor node, Path serviceDir, TlsRequest r, CertPair c, Optional<char[]> p12Password) {
        String owner = r.owner();
        if (owner != null && !OWNER.matcher(owner).matches()) {
            throw new IllegalArgumentException("spaas.owner mora biti uid ili uid:gid");
        }
        Map<String, File> files = files(r, c, p12Password);
        String root = certsRoot(serviceDir);
        String name = TlsRequests.dirName(r.names().getFirst());
        String dir = root + "/" + name;
        String stagingRoot = root + "/" + STAGING;
        String staging = stagingRoot + "/" + name;
        String filesSha = Pem.sha256(files.values().stream().map(File::content).toArray(byte[][]::new));
        byte[] rnd = new byte[3];
        new SecureRandom().nextBytes(rnd);
        String gen = ".gen-" + filesSha.substring(0, 16) + "-" + HexFormat.of().formatHex(rnd);
        String sg = staging + "/" + gen;

        StringBuilder pre = new StringBuilder("for p in");
        for (String p : List.of(root, stagingRoot, staging, dir)) pre.append(' ').append(quote(p));
        pre.append("; do if [ -L \"$p\" ]; then echo \"link umjesto direktorija: $p\" >&2; exit 1; fi; done")
                .append(" && umask 022 && mkdir -p -- ").append(quote(dir)).append(' ').append(quote(stagingRoot))
                // direktorij certifikata pripada korisniku SSH-a (root), ne vlasniku aplikacije
                .append(" && chown -h \"$(id -u):$(id -g)\" -- ").append(quote(dir)).append(' ').append(quote(stagingRoot))
                .append(" && chmod 755 -- ").append(quote(dir)).append(" && chmod 700 -- ").append(quote(stagingRoot))
                .append(" && rm -rf -- ").append(quote(staging)).append(" && mkdir -m 700 -- ").append(quote(staging))
                .append(" && mkdir -m 755 -- ").append(quote(sg));
        run(node, pre.toString(), "priprema direktorija certifikata");

        List<String> staged = new ArrayList<>();
        try {
            for (var e : files.entrySet()) {
                node.write(sg + "/" + e.getKey(), e.getValue().content(), e.getValue().mode());
                staged.add(quote(sg + "/" + e.getKey()));
            }
        } finally {
            files.values().forEach(f -> {
                if (f.owned()) Arrays.fill(f.content(), (byte) 0);
            });
        }
        node.write(sg + "/" + DELIVERED_FILE, (c.sha256() + " " + filesSha + "\n").getBytes(StandardCharsets.US_ASCII),
                "644");
        if (owner != null) {
            run(node, "chown -h " + owner + " -- " + String.join(" ", staged), "chown certifikata");
        }

        String cd = "cd " + quote(dir) + " && ";
        List<String> steps = new ArrayList<>();
        steps.add(cd + "rm -rf -- " + gen + " && mv -T -- " + quote(sg) + " " + gen);
        steps.add(cd + "ln -sfn -- " + gen + " .live.tmp && mv -fT -- .live.tmp .live");
        for (String f : files.keySet()) {
            steps.add(cd + "if [ \"$(readlink -- " + f + ")\" != .live/" + f + " ]; then ln -sfn -- .live/" + f + " "
                    + f + ".spaas-link && mv -fT -- " + f + ".spaas-link " + f + "; fi");
        }
        StringBuilder clean = new StringBuilder(cd + "rm -f --");
        ALL_FILES.stream().filter(f -> !files.containsKey(f)).forEach(f -> clean.append(' ').append(f));
        clean.append(" .live.tmp .spaas-commit ").append(DELIVERED_FILE)
                .append(" && for g in .gen-* *.spaas-link *.spaas-new *.spaas-tmp; do [ \"$g\" = ").append(gen)
                .append(" ] || rm -rf -- \"$g\"; done && rm -rf -- ").append(quote(staging));
        steps.add(clean.toString());
        return new Prepared(dir, gen, steps);
    }

    /** {@code owned}: međuspremnik koji je napravila isporuka (briše se nakon zapisa). */
    private record File(byte[] content, String mode, boolean owned) {}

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
                out.put("fullchain.pem", new File(c.chainPem(), "644", false));
                out.put("privkey.pem", new File(c.keyPem(), "600", false));
            }
            case COMBINED -> {
                byte[] b = new byte[c.keyPem().length + c.chainPem().length];
                System.arraycopy(c.keyPem(), 0, b, 0, c.keyPem().length);
                System.arraycopy(c.chainPem(), 0, b, c.keyPem().length, c.chainPem().length);
                out.put("combined.pem", new File(b, "600", true));
            }
            case PKCS12 -> {
                // kopija: briše se samo vlastita, polje pozivatelja ostaje upotrebljivo
                char[] pw = p12Password.orElseThrow(
                        () -> new IllegalArgumentException("pkcs12 traži lozinku TLS_P12_PASSWORD")).clone();
                try {
                    out.put("cert.p12", new File(pkcs12(r.names().getFirst(), c, pw), "600", true));
                } finally {
                    Arrays.fill(pw, '\0');
                }
            }
        }
        return out;
    }

    private static byte[] pkcs12(String alias, CertPair c, char[] password) {
        boolean blank = true;
        for (char ch : password) blank &= ch == '\0';
        // prazna ili same NUL (npr. već obrisano polje): aplikacija ne bi otvorila datoteku
        if (blank) throw new IllegalArgumentException("pkcs12 traži nepraznu lozinku");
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

    private static void run(NodeExecutor node, String cmd, String what) {
        ExecResult r = node.exec(cmd, TIMEOUT);
        if (!r.ok()) {
            String err = r.stderr().strip();
            throw new IllegalStateException(what + " nije uspio: " + (err.length() > 200 ? err.substring(0, 200) : err));
        }
    }
}
