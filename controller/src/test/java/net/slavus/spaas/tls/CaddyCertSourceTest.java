package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.testsupport.RecordingExecutor;
import org.junit.jupiter.api.Test;

class CaddyCertSourceTest {

    static final String ROOT = "/srv/spaas/caddy/_data/data/caddy/certificates";
    static final String LE = "acme-v02.api.letsencrypt.org-directory";
    static final String ZS = "acme.zerossl.com-v2-dv90";

    private static RecordingExecutor edge(String... issuers) {
        return new RecordingExecutor().when("for i in *",
                new ExecResult(0, issuers.length == 0 ? "" : String.join("\n", issuers) + "\n", ""));
    }

    private static void put(RecordingExecutor ex, String issuer, String stored, TestCerts.Generated g) {
        String d = ROOT + "/" + issuer + "/" + stored + "/" + stored;
        ex.seed(d + ".crt", g.chainPem()).seed(d + ".key", g.keyPem());
    }

    private static CaddyCertSource source(boolean internal) {
        var s = new CaddyCertSource(ROOT, internal);
        // dva dana unaprijed: certifikat od jednog dana je istekao
        s.clock = Clock.fixed(Instant.now().plus(2, ChronoUnit.DAYS), ZoneOffset.UTC);
        return s;
    }

    @Test
    void picksLatestValidPrefersAcme() throws Exception {
        var ex = edge("local", LE, ZS, "acme-old");
        var le = TestCerts.generate(30, true, "mail.example.com");
        var zs = TestCerts.generate(60, false, "mail.example.com");
        put(ex, LE, "mail.example.com", le);
        put(ex, ZS, "mail.example.com", zs);
        // internal s najkasnijim istekom gubi od ACME-a
        put(ex, "local", "mail.example.com", TestCerts.generate(90, true, "mail.example.com"));
        // istekao (najkasniji ne smije biti nevažeći)
        put(ex, "acme-old", "mail.example.com", TestCerts.generate(1, true, "mail.example.com"));

        CertPair p = source(true).read(ex, "mail.example.com").orElseThrow();
        assertEquals(ZS, p.issuer());
        assertArrayEquals(zs.chainPem(), p.chainPem());
        assertArrayEquals(zs.keyPem(), p.keyPem());
        assertEquals(zs.cert().getNotAfter().toInstant(), p.notAfter());
        assertEquals(64, p.sha256().length());
        // ključ i lanac se ne prenose kroz argv
        assertTrue(ex.commands().stream().noneMatch(c -> c.contains("PRIVATE")), ex.commands().toString());

        // ključ koji ne pripada certifikatu: kandidat se preskače
        var mixed = edge(LE, ZS);
        put(mixed, LE, "mail.example.com", le);
        mixed.seed(ROOT + "/" + ZS + "/mail.example.com/mail.example.com.crt", zs.chainPem())
                .seed(ROOT + "/" + ZS + "/mail.example.com/mail.example.com.key", le.keyPem());
        assertEquals(LE, source(true).read(mixed, "mail.example.com").orElseThrow().issuer());
    }

    @Test
    void internalOnlyWhenAllowed() throws Exception {
        var ex = edge("local");
        put(ex, "local", "mail.example.com", TestCerts.generate(5, true, "mail.example.com"));
        assertEquals("local", source(true).read(ex, "mail.example.com").orElseThrow().issuer());
        assertEquals(Optional.empty(), source(false).read(ex, "mail.example.com"));
    }

    @Test
    void wildcardUsesCaddyStorageKey() throws Exception {
        var ex = edge(LE);
        put(ex, LE, "wildcard_.example.com", TestCerts.generate(30, true, "*.example.com"));
        assertTrue(source(false).read(ex, "*.example.com").isPresent());
        assertTrue(ex.commands().getFirst().contains("wildcard_.example.com"), ex.commands().toString());
    }

    @Test
    void missingNameIsEmpty() throws Exception {
        assertEquals(Optional.empty(), source(true).read(edge(), "mail.example.com"));
        // ime koje ne pokriva certifikat (pogrešna datoteka) ili neispravno ime
        var ex = edge(LE);
        put(ex, LE, "mail.example.com", TestCerts.generate(30, true, "other.example.com"));
        assertEquals(Optional.empty(), source(true).read(ex, "mail.example.com"));
        var none = edge();
        assertEquals(Optional.empty(), source(true).read(none, "a b; rm -rf /"));
        assertTrue(none.commands().isEmpty());
    }

    @Test
    void unreadableStorageIsClearError() {
        var ex = new RecordingExecutor().when("for i in *", new ExecResult(3, "", "nema prava"));
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> source(true).read(ex, "mail.example.com"));
        assertTrue(e.getMessage().contains("root"), e.getMessage());
    }

    @Test
    void keyNotInJsonNorParserErrors() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        CertPair p = CertPair.of(g.chainPem(), g.keyPem(), Instant.now(), LE);
        String json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(p);
        assertTrue(!json.contains("keyPem") && !json.contains("PRIVATE"), json);
        // neispravan DER: poruka bez detalja parsera
        byte[] bad = TestCerts.pem("PRIVATE KEY", new byte[] {0x30, 0x03, 0x02, 0x01, 0x07, 0x55, 0x66});
        var e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> Pem.privateKey(bad));
        assertEquals("neispravan privatni ključ (PRIVATE KEY)", e.getMessage());
    }
}
