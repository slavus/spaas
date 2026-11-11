package net.slavus.spaas.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

class ProxySecretTest {

    @TempDir
    Path tmp;

    private static HttpServerRequest request(String peer, String secret, String clientIp, String xff) {
        HttpServerRequest r = Mockito.mock(HttpServerRequest.class);
        Mockito.when(r.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(41000, peer));
        Mockito.when(r.getHeader(ProxySecret.SECRET_HEADER)).thenReturn(secret);
        Mockito.when(r.getHeader(ProxySecret.CLIENT_IP_HEADER)).thenReturn(clientIp);
        Mockito.when(r.getHeader("X-Forwarded-For")).thenReturn(xff);
        return r;
    }

    @Test
    void clientIpOnlyWithSecret() {
        ProxySecret p = new ProxySecret(tmp.resolve("proxy.secret"));
        String secret = new String(p.secret(), StandardCharsets.US_ASCII);

        assertEquals("203.0.113.7", p.clientIp(request("172.18.0.5", secret, "203.0.113.7", null)));
        assertEquals("2001:db8::1", p.clientIp(request("172.18.0.5", secret, "2001:db8::1", null)));
        // kontejner na mreži edge bez tajne, s krivom tajnom ili samo s X-Forwarded-For: adresa veze
        assertEquals("172.18.0.9", p.clientIp(request("172.18.0.9", null, "203.0.113.7", "203.0.113.8")));
        assertEquals("172.18.0.9", p.clientIp(request("172.18.0.9", "krivo", "203.0.113.7", null)));
        assertEquals("172.18.0.9", p.clientIp(request("172.18.0.9", secret.substring(1), "203.0.113.7", null)));
        assertEquals("172.18.0.9", p.clientIp(request("172.18.0.9", "", "203.0.113.7", null)));
        // ispravna tajna, a adresa nije IP literal
        assertEquals("172.18.0.5", p.clientIp(request("172.18.0.5", secret, "evil.example.com", null)));
        assertEquals("172.18.0.5", p.clientIp(request("172.18.0.5", secret, "999.1.1.1", null)));
        assertEquals("172.18.0.5", p.clientIp(request("172.18.0.5", secret, "cafe", null)));
    }

    @Test
    void secretFileIs0600AndStable() throws Exception {
        Path f = tmp.resolve("keys").resolve("proxy.secret");
        ProxySecret p = new ProxySecret(f);
        byte[] s = p.secret();
        assertEquals(64, s.length);
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(f)));
        assertTrue(java.util.Arrays.equals(s, new ProxySecret(f).secret()), "ista tajna nakon ponovnog pokretanja");
        assertFalse(java.util.Arrays.equals(s, new ProxySecret(tmp.resolve("drugi.secret")).secret()));
    }

    @Test
    void ipLiteral() {
        assertTrue(ProxySecret.isIpLiteral("10.0.0.1"));
        assertTrue(ProxySecret.isIpLiteral("::1"));
        assertFalse(ProxySecret.isIpLiteral("256.0.0.1"));
        assertFalse(ProxySecret.isIpLiteral("localhost"));
        assertFalse(ProxySecret.isIpLiteral("1.2.3"));
        assertFalse(ProxySecret.isIpLiteral("::g"));
    }
}
