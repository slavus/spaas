package net.slavus.spaas.metrics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.unboundid.util.ssl.cert.ManageCertificates;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.repo.GitStore;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CertExpiryTest {

    @TempDir
    static Path tmp;

    final Map<String, byte[]> files = new HashMap<>();
    RecordingExecutor edge;
    RuntimeException edgeDown;
    CertExpiry certs;

    @BeforeEach
    void setUp() {
        files.put("cluster.yml", ("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n")
                .getBytes(StandardCharsets.UTF_8));
        files.put("nodes/edge.yml", "name: edge\naddress: 10.0.0.1\nhostKey: SHA256:x\nbasePath: /srv\n"
                .getBytes(StandardCharsets.UTF_8));
        GitStore git = mock(GitStore.class);
        when(git.read(anyString())).thenAnswer(i -> Optional.ofNullable(files.get(i.<String>getArgument(0))));
        when(git.list(anyString())).thenAnswer(i -> {
            String prefix = i.<String>getArgument(0) + "/";
            return files.keySet().stream().filter(k -> k.startsWith(prefix))
                    .map(k -> k.substring(prefix.length()).split("/")[0]).distinct().sorted().toList();
        });
        edge = new RecordingExecutor().spaasCaddy("/srv/caddy");
        certs = new CertExpiry(git, n -> {
            if (edgeDown != null) throw edgeDown;
            return edge;
        }, true);
        // sat sat vremena nakon izrade certifikata: istek za N dana daje N − 1 punih dana bez obzira na zaokruživanje
        certs.clock = Clock.fixed(Instant.now().plusSeconds(3600), ZoneOffset.UTC);
    }

    /** PEM samopotpisanog certifikata s DNS imenima koji vrijedi {@code days} dana. */
    static String pem(int days, String... dns) throws Exception {
        Path ks = tmp.resolve("c-" + System.nanoTime() + ".p12");
        List<String> args = new ArrayList<>(List.of("generate-self-signed-certificate", "--keystore", ks.toString(),
                "--keystore-password", "pin-pin-pin", "--keystore-type", "PKCS12", "--alias", "c", "--subject-dn",
                "CN=" + dns[0], "--days-valid", String.valueOf(days), "--key-algorithm", "EC", "--key-size-bits",
                "256", "--signature-algorithm", "SHA256withECDSA"));
        for (String d : dns) args.addAll(List.of("--subject-alternative-name-dns", d));
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        var rc = ManageCertificates.main(InputStream.nullInputStream(), log, log, args.toArray(String[]::new));
        assertEquals(com.unboundid.ldap.sdk.ResultCode.SUCCESS, rc, log.toString());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks.toFile())) {
            store.load(in, "pin-pin-pin".toCharArray());
        }
        X509Certificate c = (X509Certificate) store.getCertificate("c");
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(c.getEncoded())
                + "\n-----END CERTIFICATE-----\n";
    }

    private void output(String out) {
        edge.when("exec -T caddy", new ExecResult(0, out, ""));
    }

    @Test
    void wildcardAndExactDomain() throws Exception {
        output("@cert /data/caddy/certificates/acme/wild/wild.crt\n" + pem(30, "*.example.com", "example.com")
                + "@cert /data/caddy/certificates/acme/shop/shop.crt\n" + pem(10, "shop.example.com")
                // stariji certifikat iste domene (drugi izdavatelj): vrijedi najkasniji istek
                + "@cert /data/caddy/certificates/other/shop/shop.crt\n" + pem(5, "SHOP.example.com"));

        certs.refresh();

        assertNull(certs.error());
        assertEquals(java.util.Set.of("*.example.com", "example.com", "shop.example.com"), certs.notAfter().keySet());
        // točno ime ima prednost pred wildcardom
        assertEquals(OptionalLong.of(9), certs.daysLeft("shop.example.com"));
        assertEquals(OptionalLong.of(29), certs.daysLeft("Blog.Example.com"));
        assertEquals(OptionalLong.of(29), certs.daysLeft("example.com"));
        // wildcard pokriva samo jednu oznaku
        assertTrue(certs.daysLeft("a.b.example.com").isEmpty());
        assertTrue(certs.daysLeft("other.hr").isEmpty());
        String cmd = edge.commands().getFirst();
        assertTrue(cmd.startsWith("docker compose -f /srv/caddy/compose.yml exec -T caddy sh -c "), cmd);
        assertTrue(cmd.contains("head -n 500"), cmd);
    }

    @Test
    void garbageFileSkipped() throws Exception {
        output("@cert /data/caddy/certificates/a/bad.crt\n-----BEGIN CERTIFICATE-----\nnije base64 !!!\n"
                + "-----END CERTIFICATE-----\n"
                + "@cert /data/caddy/certificates/a/empty.crt\n"
                + "@cert /data/caddy/certificates/a/text.crt\nneki tekst bez certifikata\n"
                + "@cert /data/caddy/certificates/a/good.crt\n" + pem(20, "good.example.com"));

        certs.refresh();

        assertEquals(java.util.Set.of("good.example.com"), certs.notAfter().keySet());
        assertEquals(OptionalLong.of(19), certs.daysLeft("good.example.com"));
    }

    @Test
    void localIssuerIgnored() throws Exception {
        // tls internal: Caddyjev lokalni CA izdaje certifikate od ~12 h i sam ih obnavlja; to nije istek za pažnju
        output("@cert /data/caddy/certificates/local/shop.example.com/shop.example.com.crt\n"
                + pem(1, "shop.example.com")
                + "@cert /data/caddy/certificates/acme-v02.api.letsencrypt.org-directory/good.example.com/"
                + "good.example.com.crt\n" + pem(20, "good.example.com"));

        certs.refresh();

        assertEquals(java.util.Set.of("good.example.com"), certs.notAfter().keySet());
    }

    @Test
    void edgeUnavailableKeepsLastKnown() throws Exception {
        output("@cert /data/caddy/certificates/a/good.crt\n" + pem(20, "good.example.com"));
        certs.refresh();
        Map<String, Instant> known = certs.notAfter();

        edgeDown = new IllegalStateException("Connection refused");
        certs.refresh();

        assertEquals(known, certs.notAfter());
        assertNotNull(certs.error());
        assertTrue(certs.error().contains("Connection refused"), certs.error());

        // edge odgovara, ali naredba ne uspije: također zadnje poznato
        edgeDown = null;
        edge = new RecordingExecutor().spaasCaddy("/srv/caddy")
                .when("exec -T caddy", new ExecResult(1, "", "service \"caddy\" is not running"));
        certs.refresh();
        assertEquals(known, certs.notAfter());
        assertTrue(certs.error().contains("not running"), certs.error());
    }

    @Test
    void foreignCaddyIsNeverExecuted() {
        edge = new RecordingExecutor().seed("/srv/caddy/compose.yml",
                "services:\n  caddy:\n    image: caddy:2\n".getBytes(StandardCharsets.UTF_8));

        certs.refresh();

        assertTrue(edge.commands().isEmpty(), edge.commands().toString());
        assertTrue(certs.notAfter().isEmpty());
        assertFalse(certs.error() == null);
    }

    @Test
    void certExpiryReportsUnsupportedWithoutExec() {
        files.put("cluster.yml", ("name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                + "caddy:\n  takenOver: false\n  mode: external\n  container: moj-caddy\n").getBytes(StandardCharsets.UTF_8));
        certs.refresh();
        assertEquals(java.util.List.of(), edge.commands());
        assertTrue(certs.error().contains("nije dostupan"), certs.error());
        assertTrue(certs.notAfter().isEmpty());
    }
}
