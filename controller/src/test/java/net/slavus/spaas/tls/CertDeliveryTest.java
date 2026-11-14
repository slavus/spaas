package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;
import org.junit.jupiter.api.Test;

class CertDeliveryTest {

    static final Path SVC = Path.of("/srv/spaas/mail");
    static final String D = "/srv/spaas/mail/_data/certs/mail.example.com";

    /** Datotečni sustav noda u memoriji: zapis, chown i commit (premještanje {@code .spaas-new}) s prekidom. */
    static class FakeNode implements NodeExecutor {
        final Map<String, byte[]> files = new HashMap<>();
        final Map<String, String> modes = new HashMap<>();
        final Map<String, String> owners = new HashMap<>();
        final List<String> commands = new ArrayList<>();
        final List<byte[]> stdins = new ArrayList<>();
        /** Prekid veze nakon toliko premještanja u commitu (-1: bez prekida). */
        int failAfterMoves = -1;
        /** Prekid veze pri zapisu datoteke čija putanja sadrži ovo. */
        String failOnWrite;

        @Override
        public ExecResult exec(String command, Duration timeout) {
            return exec(command, new byte[0], timeout);
        }

        @Override
        public ExecResult exec(String command, byte[] stdin, Duration timeout) {
            commands.add(command);
            if (stdin != null && stdin.length > 0) stdins.add(stdin);
            List<String> t = Arrays.stream(command.split(" ")).map(s -> s.replace("'", "")).toList();
            if (command.startsWith("mkdir")) return new ExecResult(0, "", "");
            if (command.startsWith("chown")) {
                for (String p : t.subList(3, t.size())) owners.put(p, t.get(1));
                return new ExecResult(0, "", "");
            }
            if (command.startsWith("cd ") && command.contains(CertDelivery.COMMIT_FILE)) {
                String dir = t.get(1);
                byte[] marker = files.get(dir + "/" + CertDelivery.COMMIT_FILE);
                if (marker == null) return new ExecResult(0, "", "");
                int moves = 0;
                for (String f : new String(marker, StandardCharsets.UTF_8).lines().toList()) {
                    String src = dir + "/" + f + CertDelivery.NEW_SUFFIX;
                    if (!files.containsKey(src)) continue;
                    if (moves == failAfterMoves) {
                        failAfterMoves = -1;
                        throw new IllegalStateException("veza s nodeom prekinuta");
                    }
                    String dst = dir + "/" + f;
                    files.put(dst, files.remove(src));
                    modes.put(dst, modes.remove(src));
                    String o = owners.remove(src);
                    if (o == null) owners.remove(dst);
                    else owners.put(dst, o);
                    moves++;
                }
                files.remove(dir + "/" + CertDelivery.COMMIT_FILE);
                return new ExecResult(0, "", "");
            }
            return new ExecResult(127, "", "nepoznata naredba");
        }

        @Override
        public void write(String path, byte[] content, String mode) {
            stdins.add(content);
            if (failOnWrite != null && path.contains(failOnWrite)) {
                failOnWrite = null;
                throw new IllegalStateException("veza s nodeom prekinuta");
            }
            files.put(path, content.clone());
            modes.put(path, mode);
            owners.remove(path);
        }

        @Override
        public Optional<byte[]> read(String path) {
            return Optional.ofNullable(files.get(path)).map(byte[]::clone);
        }

        @Override
        public void close() {}

        String text(String name) {
            return new String(files.get(D + "/" + name), StandardCharsets.UTF_8);
        }
    }

    private static TlsRequest req(TlsRequest.Format f, String owner) {
        return new TlsRequest("mail", List.of("mail.example.com"), f, "/certs", List.of(), owner);
    }

    private static CertPair pair(TestCerts.Generated g) {
        return CertPair.of(g.chainPem(), g.keyPem(), g.cert().getNotAfter().toInstant(), "acme");
    }

    @Test
    void pemFilesAndModes() throws Exception {
        var node = new FakeNode();
        var g = TestCerts.generate(30, true, "mail.example.com");
        CertPair p = pair(g);
        var r = req(TlsRequest.Format.PEM, "999:999");

        assertEquals(Optional.empty(), new CertDelivery().deliveredHash(node, SVC, r));
        String hash = new CertDelivery().deliver(node, SVC, r, p, Optional.empty());

        assertEquals(p.sha256(), hash);
        assertArrayEquals(g.chainPem(), node.files.get(D + "/fullchain.pem"));
        assertArrayEquals(g.keyPem(), node.files.get(D + "/privkey.pem"));
        assertEquals("644", node.modes.get(D + "/fullchain.pem"));
        assertEquals("600", node.modes.get(D + "/privkey.pem"));
        assertEquals("999:999", node.owners.get(D + "/fullchain.pem"));
        assertEquals("999:999", node.owners.get(D + "/privkey.pem"));
        assertTrue(node.files.keySet().stream().noneMatch(k -> k.endsWith(CertDelivery.NEW_SUFFIX)
                || k.endsWith(CertDelivery.COMMIT_FILE)), node.files.keySet().toString());
        assertEquals(Optional.of(hash), new CertDelivery().deliveredHash(node, SVC, r));

        // datoteka na nodeu promijenjena izvana: isporuka se više ne priznaje
        node.files.put(D + "/privkey.pem", "x".getBytes(StandardCharsets.UTF_8));
        assertEquals(Optional.empty(), new CertDelivery().deliveredHash(node, SVC, r));

        // vlasnik ide u ljusku: samo uid ili uid:gid
        assertThrows(IllegalArgumentException.class, () -> new CertDelivery().deliver(new FakeNode(), SVC,
                req(TlsRequest.Format.PEM, "0; rm -rf /"), p, Optional.empty()));
    }

    @Test
    void combinedOrderKeyThenChain() throws Exception {
        var node = new FakeNode();
        var g = TestCerts.generate(30, false, "mail.example.com");
        var r = req(TlsRequest.Format.COMBINED, null);
        String hash = new CertDelivery().deliver(node, SVC, r, pair(g), Optional.empty());

        assertEquals(new String(g.keyPem(), StandardCharsets.UTF_8) + new String(g.chainPem(), StandardCharsets.UTF_8),
                node.text("combined.pem"));
        assertEquals("600", node.modes.get(D + "/combined.pem"));
        assertFalse(node.files.containsKey(D + "/privkey.pem"));
        assertTrue(node.commands.stream().noneMatch(c -> c.startsWith("chown")), node.commands.toString());
        assertEquals(Optional.of(hash), new CertDelivery().deliveredHash(node, SVC, r));
    }

    @Test
    void pkcs12OpensWithPassword() throws Exception {
        var node = new FakeNode();
        var g = TestCerts.generate(30, true, "mail.example.com");
        var r = req(TlsRequest.Format.PKCS12, "1000");
        char[] pw = "tajna-lozinka-123".toCharArray();
        String hash = new CertDelivery().deliver(node, SVC, r, pair(g), Optional.of(pw));

        assertEquals("600", node.modes.get(D + "/cert.p12"));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(node.files.get(D + "/cert.p12")), pw);
        String alias = ks.aliases().nextElement();
        X509Certificate c = (X509Certificate) ks.getCertificate(alias);
        assertEquals(g.cert(), c);
        PrivateKey k = (PrivateKey) ks.getKey(alias, pw);
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(k);
        s.update(new byte[] {1, 2, 3});
        byte[] sig = s.sign();
        s.initVerify(c.getPublicKey());
        s.update(new byte[] {1, 2, 3});
        assertTrue(s.verify(sig));
        assertThrows(Exception.class, () -> KeyStore.getInstance("PKCS12")
                .load(new ByteArrayInputStream(node.files.get(D + "/cert.p12")), "kriva".toCharArray()));
        // p12 je svaki put drugačiji (sol), sažetak isporuke ipak prati izvor
        assertEquals(Optional.of(hash), new CertDelivery().deliveredHash(node, SVC, r));

        assertThrows(IllegalArgumentException.class,
                () -> new CertDelivery().deliver(new FakeNode(), SVC, r, pair(g), Optional.empty()));
    }

    @Test
    void atomicWriteNeverMixesPair() throws Exception {
        var node = new FakeNode();
        var r = req(TlsRequest.Format.PEM, "999:999");
        var old = TestCerts.generate(30, true, "mail.example.com");
        var neu = TestCerts.generate(60, true, "mail.example.com");
        String oldHash = new CertDelivery().deliver(node, SVC, r, pair(old), Optional.empty());

        // prekid usred pripreme (prije commita): ostaje stari par
        node.failOnWrite = "privkey.pem" + CertDelivery.NEW_SUFFIX;
        assertThrows(IllegalStateException.class,
                () -> new CertDelivery().deliver(node, SVC, r, pair(neu), Optional.empty()));
        assertArrayEquals(old.chainPem(), node.files.get(D + "/fullchain.pem"));
        assertArrayEquals(old.keyPem(), node.files.get(D + "/privkey.pem"));
        assertEquals(Optional.of(oldHash), new CertDelivery().deliveredHash(node, SVC, r));

        // prekid nakon prvog mv: sljedeći dodir s nodeom dovršava commit, pa ostaje novi par
        node.failAfterMoves = 1;
        assertThrows(IllegalStateException.class,
                () -> new CertDelivery().deliver(node, SVC, r, pair(neu), Optional.empty()));
        Optional<String> after = new CertDelivery().deliveredHash(node, SVC, r);
        assertEquals(Optional.of(pair(neu).sha256()), after);
        assertArrayEquals(neu.chainPem(), node.files.get(D + "/fullchain.pem"));
        assertArrayEquals(neu.keyPem(), node.files.get(D + "/privkey.pem"));
        assertEquals("999:999", node.owners.get(D + "/privkey.pem"));
        assertFalse(node.files.containsKey(D + "/" + CertDelivery.COMMIT_FILE));
    }

    @Test
    void keyNeverInArgvOrLog() throws Exception {
        var node = new FakeNode();
        var g = TestCerts.generate(30, true, "mail.example.com");
        char[] pw = "p12-tajna-lozinka".toCharArray();
        CertPair p = pair(g);
        var d = new CertDelivery();
        for (TlsRequest.Format f : TlsRequest.Format.values()) {
            d.deliver(node, SVC, req(f, "999:999"), p, Optional.of(pw));
            d.deliveredHash(node, SVC, req(f, "999:999"));
        }
        String keyBody = new String(g.keyPem(), StandardCharsets.US_ASCII).lines()
                .filter(l -> !l.startsWith("-----")).findFirst().orElseThrow();
        for (String c : node.commands) {
            assertFalse(c.contains("PRIVATE") || c.contains(keyBody) || c.contains("p12-tajna-lozinka"), c);
        }
        assertFalse(p.toString().contains(keyBody) || p.toString().contains("PRIVATE"), p.toString());

        // greška isporuke ne nosi ključ u poruci
        var failing = new FakeNode() {
            @Override
            public ExecResult exec(String command, byte[] stdin, Duration timeout) {
                if (command.startsWith("chown")) return new ExecResult(1, "", "chown: invalid user");
                return super.exec(command, stdin, timeout);
            }
        };
        var e = assertThrows(IllegalStateException.class,
                () -> d.deliver(failing, SVC, req(TlsRequest.Format.PEM, "999:999"), p, Optional.empty()));
        assertFalse(e.getMessage().contains(keyBody), e.getMessage());
        assertTrue(e.getMessage().contains("chown"), e.getMessage());
    }
}
