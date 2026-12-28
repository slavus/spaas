package net.slavus.spaas.auth;

import io.quarkus.runtime.StartupEvent;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Adresa klijenta iza Caddyja. Caddy u bloku kontrolera postavlja {@value #CLIENT_IP_HEADER} na {@code {remote_host}}
 * i {@value #SECRET_HEADER} na sadržaj {@value #CADDY_FILE} (u kontejneru Caddyja), a obje vrijednosti koje pošalje
 * klijent prepisuje. Kontroler adresu iz zaglavlja prihvaća samo uz ispravnu tajnu (usporedba u konstantnom
 * vremenu); inače vrijedi adresa TCP veze. Tako kontejner na istoj Docker mreži ne može podmetnuti tuđu adresu.
 *
 * <p>Tajna je 32 nasumična bajta (hex) u {@code <keys-dir>/}{@value #FILE} (0600, nije u gitu); stvara se pri prvom
 * pokretanju, a {@code CaddyApplier} je pri svakoj primjeni zapisuje Caddyju u {@code <root>/_data/data/} (izvan
 * {@code conf/}, pa je drift Caddyfilea ne vidi).
 */
@ApplicationScoped
public class ProxySecret {

    public static final String SECRET_HEADER = "X-Spaas-Proxy";
    public static final String CLIENT_IP_HEADER = "X-Spaas-Client-IP";
    static final String FILE = "proxy.secret";
    /** Putanja tajne unutar kontejnera Caddyja ({@code ./_data/data:/data}). */
    public static final String CADDY_FILE = "/data/spaas-proxy.secret";
    /** Ista datoteka na edge nodeu, relativno na {@code <basePath>/<dir>}. */
    public static final String EDGE_FILE = "_data/data/spaas-proxy.secret";
    /** Putanja tajne u korisnikovu Caddyju ({@code caddy.mode: external}). */
    public static final String EXTERNAL_CADDY_FILE = "/etc/caddy/spaas/proxy.secret";
    private static final Pattern IP_LITERAL = Pattern.compile("[0-9A-Fa-f:.]{2,45}");
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    /** Tajna za primjenu Caddyfilea izvan CDI-ja ({@code CaddyApplier}); postavlja je bean pri pokretanju. */
    private static volatile byte[] forCaddy;

    private final Path file;
    private volatile byte[] secret;

    @Inject
    ProxySecret(@ConfigProperty(name = "spaas.keys-dir") String keysDir) {
        this(Path.of(keysDir, FILE));
    }

    ProxySecret(Path file) {
        this.file = file;
    }

    void onStart(@Observes StartupEvent ev) {
        forCaddy = secret();
    }

    /** Tajna koju Caddy na edgeu treba poslati; prazno izvan pokrenutog kontrolera. */
    public static Optional<byte[]> forCaddy() {
        byte[] s = forCaddy;
        return s == null ? Optional.empty() : Optional.of(s.clone());
    }

    /** Adresa klijenta: iz {@value #CLIENT_IP_HEADER} samo uz ispravnu tajnu, inače adresa veze. */
    public String clientIp(HttpServerRequest http) {
        if (http == null) {
            return "";
        }
        String peer = http.remoteAddress() == null ? null : http.remoteAddress().hostAddress();
        String claimed = http.getHeader(CLIENT_IP_HEADER);
        if (claimed != null && matches(http.getHeader(SECRET_HEADER)) && isIpLiteral(claimed.strip())) {
            return claimed.strip();
        }
        return peer == null ? "" : peer;
    }

    /** Je li zaglavlje točno tajna (konstantno vrijeme). */
    boolean matches(String header) {
        if (header == null || header.isEmpty()) {
            return false;
        }
        return MessageDigest.isEqual(secret(), header.strip().getBytes(StandardCharsets.US_ASCII));
    }

    /** Samo IPv4/IPv6 literal (bez DNS upita); Caddy {@code {remote_host}} je uvijek takav. */
    static boolean isIpLiteral(String s) {
        if (IPV4.matcher(s).matches()) {
            for (String octet : s.split("\\.")) {
                if (Integer.parseInt(octet) > 255) {
                    return false;
                }
            }
            return true;
        }
        if (s.indexOf(':') < 0 || !IP_LITERAL.matcher(s).matches()) {
            return false;
        }
        try {
            // s dvotočkom InetAddress traži IPv6 literal i ne razrješava ime
            InetAddress.getByName(s);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    byte[] secret() {
        byte[] s = secret;
        if (s == null) {
            synchronized (this) {
                if (secret == null) {
                    secret = loadOrCreate();
                }
                s = secret;
            }
        }
        return s;
    }

    private byte[] loadOrCreate() {
        try {
            if (!Files.exists(file)) {
                create();
            }
            byte[] s = Files.readString(file, StandardCharsets.US_ASCII).strip().getBytes(StandardCharsets.US_ASCII);
            if (s.length < 32) {
                throw new IllegalStateException(file + " je prekratak");
            }
            return s;
        } catch (IOException e) {
            throw new UncheckedIOException("Tajna proxyja " + file + " nije dostupna", e);
        }
    }

    /** Privremena datoteka s 0600, pa link (ne prepisuje tajnu koja je u međuvremenu nastala). */
    private void create() throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Files.createDirectories(dir);
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        Path tmp = Files.createTempFile(dir, FILE, ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            Files.writeString(tmp, HexFormat.of().formatHex(raw), StandardCharsets.US_ASCII);
            try {
                Files.createLink(file, tmp);
            } catch (FileAlreadyExistsException e) {
                // drugi proces je stvorio tajnu u međuvremenu: vrijedi njegova
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
