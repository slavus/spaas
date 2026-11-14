package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.slavus.spaas.node.ExecResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Isporuka na pravom lokalnom datotečnom sustavu (sh, ln, mv), bez roota: vlasnik je trenutni korisnik. */
class CertDeliveryTest {

    @TempDir
    Path tmp;
    Path svc;
    Path dir;
    Path outside;
    Path victim;
    String me;
    final LocalShellExecutor node = new LocalShellExecutor();
    final CertDelivery delivery = new CertDelivery();

    @BeforeEach
    void setUp() throws Exception {
        svc = tmp.resolve("srv/mail");
        dir = svc.resolve("_data/certs/mail.example.com");
        outside = Files.createDirectories(tmp.resolve("etc"));
        victim = Files.writeString(outside.resolve("shadow"), "tajno");
        Files.setPosixFilePermissions(victim, PosixFilePermissions.fromString("rw-r-----"));
        me = node.exec("echo $(id -u):$(id -g)", Duration.ofSeconds(5)).stdout().strip();
    }

    private TlsRequest req(TlsRequest.Format f, String owner) {
        return new TlsRequest("mail", List.of("mail.example.com"), f, "/certs", List.of(), owner);
    }

    private static CertPair pair(TestCerts.Generated g) {
        return CertPair.of(g.chainPem(), g.keyPem(), g.cert().getNotAfter().toInstant(), "acme");
    }

    private String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }

    private Set<String> listing(Path d) throws Exception {
        try (Stream<Path> s = Files.list(d)) {
            return new TreeSet<>(s.map(p -> p.getFileName().toString()).toList());
        }
    }

    private void assertVictimUntouched() throws Exception {
        assertEquals("tajno", Files.readString(victim));
        assertEquals("rw-r-----", perms(victim));
        assertEquals(Set.of("shadow"), listing(outside));
    }

    @Test
    void pemFilesAndModes() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        CertPair p = pair(g);
        var r = req(TlsRequest.Format.PEM, me);

        assertEquals(Optional.empty(), delivery.deliveredHash(node, svc, r));
        String hash = delivery.deliver(node, svc, r, p, Optional.empty());
        assertEquals(p.sha256(), hash);

        assertEquals(Path.of(".live/fullchain.pem"), Files.readSymbolicLink(dir.resolve("fullchain.pem")));
        assertEquals(Path.of(".live/privkey.pem"), Files.readSymbolicLink(dir.resolve("privkey.pem")));
        assertArrayEquals(g.chainPem(), Files.readAllBytes(dir.resolve("fullchain.pem")));
        assertArrayEquals(g.keyPem(), Files.readAllBytes(dir.resolve("privkey.pem")));
        assertEquals("rw-r--r--", perms(dir.resolve("fullchain.pem")));
        assertEquals("rw-------", perms(dir.resolve("privkey.pem")));
        assertEquals("rwxr-xr-x", perms(dir));
        assertEquals(me.split(":")[0], String.valueOf(Files.getAttribute(dir.resolve("privkey.pem"), "unix:uid")));
        assertTrue(node.commands.stream().anyMatch(c -> c.contains("chown -h " + me + " -- ")), node.commands.toString());
        // u montiranom direktoriju nema priprema ni popisa: samo generacija, .live i stabilni linkovi
        Set<String> names = listing(dir);
        assertEquals(4, names.size(), names.toString());
        assertTrue(names.containsAll(Set.of(".live", "fullchain.pem", "privkey.pem")), names.toString());
        assertEquals(Optional.of(hash), delivery.deliveredHash(node, svc, r));
        // ista isporuka ponovno: ništa se ne mijenja
        assertEquals(hash, delivery.deliver(node, svc, r, p, Optional.empty()));
        assertEquals(4, listing(dir).size(), listing(dir).toString());

        // datoteka promijenjena izvana: isporuka se više ne priznaje
        Path real = dir.resolve("privkey.pem").toRealPath();
        Files.writeString(real, "x");
        assertEquals(Optional.empty(), delivery.deliveredHash(node, svc, r));

        // vlasnik ide u ljusku: samo uid ili uid:gid
        assertThrows(IllegalArgumentException.class,
                () -> delivery.deliver(node, svc, req(TlsRequest.Format.PEM, "0; rm -rf /"), p, Optional.empty()));
    }

    @Test
    void combinedOrderKeyThenChain() throws Exception {
        var g = TestCerts.generate(30, false, "mail.example.com");
        delivery.deliver(node, svc, req(TlsRequest.Format.PEM, null), pair(g), Optional.empty());
        var r = req(TlsRequest.Format.COMBINED, null);
        String hash = delivery.deliver(node, svc, r, pair(g), Optional.empty());

        assertEquals(new String(g.keyPem(), StandardCharsets.UTF_8) + new String(g.chainPem(), StandardCharsets.UTF_8),
                Files.readString(dir.resolve("combined.pem")));
        assertEquals("rw-------", perms(dir.resolve("combined.pem")));
        // promjena formata: stari ključ i lanac nestaju, ostaje jedna generacija
        Set<String> names = listing(dir);
        assertFalse(names.contains("privkey.pem") || names.contains("fullchain.pem"), names.toString());
        assertEquals(1, names.stream().filter(n -> n.startsWith(".gen-")).count(), names.toString());
        assertTrue(node.commands.stream().noneMatch(c -> c.startsWith("chown -h")), node.commands.toString());
        assertEquals(Optional.of(hash), delivery.deliveredHash(node, svc, r));
    }

    @Test
    void pkcs12OpensWithPassword() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        var r = req(TlsRequest.Format.PKCS12, me);
        char[] pw = "tajna-lozinka-123".toCharArray();
        String hash = delivery.deliver(node, svc, r, pair(g), Optional.of(pw.clone()));

        assertEquals("rw-------", perms(dir.resolve("cert.p12")));
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(new ByteArrayInputStream(Files.readAllBytes(dir.resolve("cert.p12"))), pw);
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
                .load(new ByteArrayInputStream(Files.readAllBytes(dir.resolve("cert.p12"))), "kriva".toCharArray()));
        // p12 je svaki put drugačiji (sol), sažetak isporuke ipak prati izvor
        assertEquals(Optional.of(hash), delivery.deliveredHash(node, svc, r));

        assertThrows(IllegalArgumentException.class, () -> delivery.deliver(node, svc, r, pair(g), Optional.empty()));

        // lozinka pozivatelja ostaje netaknuta (ponovna uporaba istog polja daje istu lozinku)
        char[] reused = "tajna-lozinka-123".toCharArray();
        delivery.deliver(node, svc, r, pair(g), Optional.of(reused));
        assertEquals("tajna-lozinka-123", new String(reused));
        delivery.deliver(node, svc, r, pair(g), Optional.of(reused));
        KeyStore.getInstance("PKCS12").load(new ByteArrayInputStream(Files.readAllBytes(dir.resolve("cert.p12"))), pw);
        // prazna lozinka i lozinka od samih NUL znakova (npr. već obrisano polje) se odbijaju
        assertThrows(IllegalArgumentException.class,
                () -> delivery.deliver(node, svc, r, pair(g), Optional.of(new char[0])));
        assertThrows(IllegalArgumentException.class,
                () -> delivery.deliver(node, svc, r, pair(g), Optional.of(new char[8])));
    }

    /** Pročitani par kroz stabilne putanje: lanac i ključ jednog od dvaju izvora, nikad pomiješano. */
    private CertPair readPair(TestCerts.Generated... options) throws Exception {
        byte[] chain = Files.readAllBytes(dir.resolve("fullchain.pem"));
        byte[] key = Files.readAllBytes(dir.resolve("privkey.pem"));
        for (var o : options) {
            if (java.util.Arrays.equals(o.chainPem(), chain) && java.util.Arrays.equals(o.keyPem(), key)) return pair(o);
        }
        throw new AssertionError("pomiješan par u " + listing(dir));
    }

    @Test
    void atomicWriteNeverMixesPair() throws Exception {
        var r = req(TlsRequest.Format.PEM, me);
        var old = TestCerts.generate(30, true, "mail.example.com");
        var neu = TestCerts.generate(60, true, "mail.example.com");
        delivery.deliver(node, svc, r, pair(old), Optional.empty());

        // priprema (izvan montiranog direktorija) ne dira ono što aplikacija čita
        CertDelivery.Prepared prep = delivery.prepare(node, svc, r, pair(neu), Optional.empty());
        assertEquals(pair(old).sha256(), readPair(old).sha256());
        assertTrue(prep.commit().size() > 3, prep.commit().toString());
        // svaki korak commita zasebno (prekid nakon bilo kojeg): čitatelj uvijek vidi cijeli stari ili cijeli novi par,
        // a deliveredHash odgovara onome što se čita
        for (String step : prep.commit()) {
            ExecResult res = node.exec(step, Duration.ofSeconds(10));
            assertTrue(res.ok(), step + ": " + res.stderr());
            CertPair seen = readPair(old, neu);
            assertEquals(Optional.of(seen.sha256()), delivery.deliveredHash(node, svc, r), step);
        }
        assertEquals(pair(neu).sha256(), readPair(neu).sha256());
        assertEquals(1, listing(dir).stream().filter(n -> n.startsWith(".gen-")).count(), listing(dir).toString());

        // prekinuta priprema bez commita: sljedeća isporuka svejedno uspijeva
        delivery.prepare(node, svc, r, pair(old), Optional.empty());
        delivery.deliver(node, svc, r, pair(old), Optional.empty());
        readPair(old);
    }

    @Test
    void symlinksPlantedInCertDirDoNotEscape() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        var r = req(TlsRequest.Format.PEM, me);
        Files.createDirectories(dir);
        // ciljna datoteka, stara generacija, .live i ostaci starog načina zapisa kao linkovi van direktorija
        Files.createSymbolicLink(dir.resolve("fullchain.pem"), victim);
        Files.createSymbolicLink(dir.resolve("privkey.pem"), victim);
        Files.createSymbolicLink(dir.resolve(".live"), outside);
        Files.createSymbolicLink(dir.resolve(".gen-0000"), outside);
        Files.createSymbolicLink(dir.resolve("privkey.pem.spaas-new.spaas-tmp"), victim);
        Files.createSymbolicLink(dir.resolve(".live.tmp"), outside);

        delivery.deliver(node, svc, r, pair(g), Optional.empty());

        assertVictimUntouched();
        assertArrayEquals(g.keyPem(), Files.readAllBytes(dir.resolve("privkey.pem")));
        assertEquals(Path.of(".live/privkey.pem"), Files.readSymbolicLink(dir.resolve("privkey.pem")));
        assertFalse(Files.exists(dir.resolve(".gen-0000"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(dir.resolve(".live").toRealPath().startsWith(dir.toRealPath()));
        assertEquals(Optional.of(pair(g).sha256()), delivery.deliveredHash(node, svc, r));
    }

    @Test
    void refusesWhenCertDirOrStagingIsSymlink() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        var r = req(TlsRequest.Format.PEM, me);
        Files.createDirectories(dir.getParent());
        Files.createSymbolicLink(dir, outside);
        assertThrows(IllegalStateException.class, () -> delivery.deliver(node, svc, r, pair(g), Optional.empty()));
        assertVictimUntouched();

        Files.delete(dir);
        Files.createSymbolicLink(dir.getParent().resolve(".staging"), outside);
        assertThrows(IllegalStateException.class, () -> delivery.deliver(node, svc, r, pair(g), Optional.empty()));
        assertVictimUntouched();
    }

    @Test
    void keyNeverInArgvOrLog() throws Exception {
        var g = TestCerts.generate(30, true, "mail.example.com");
        CertPair p = pair(g);
        for (TlsRequest.Format f : TlsRequest.Format.values()) {
            delivery.deliver(node, svc, req(f, me), p, Optional.of("p12-tajna-lozinka".toCharArray()));
            delivery.deliveredHash(node, svc, req(f, me));
        }
        String keyBody = new String(g.keyPem(), StandardCharsets.US_ASCII).lines()
                .filter(l -> !l.startsWith("-----")).findFirst().orElseThrow();
        for (String c : node.commands) {
            assertFalse(c.contains("PRIVATE") || c.contains(keyBody) || c.contains("p12-tajna-lozinka"), c);
        }
        assertFalse(p.toString().contains(keyBody) || p.toString().contains("PRIVATE"), p.toString());

        // greška isporuke ne nosi ključ u poruci
        var failing = new LocalShellExecutor() {
            @Override
            public ExecResult exec(String command, byte[] stdin, Duration timeout) {
                if (command.contains("chown -h")) return new ExecResult(1, "", "chown: invalid user");
                return super.exec(command, stdin, timeout);
            }
        };
        var e = assertThrows(IllegalStateException.class,
                () -> delivery.deliver(failing, svc, req(TlsRequest.Format.PEM, me), p, Optional.empty()));
        assertFalse(e.getMessage().contains(keyBody), e.getMessage());
        assertTrue(e.getMessage().contains("chown"), e.getMessage());
    }
}
