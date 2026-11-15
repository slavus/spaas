package net.slavus.spaas.tls;

import com.unboundid.util.ssl.cert.ManageCertificates;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;

/** Samopotpisani EC certifikati za testove: lanac i ključ u PEM-u, ključ kao PKCS#8 ili SEC1 (kao Caddy). */
final class TestCerts {

    record Generated(byte[] chainPem, byte[] keyPem, X509Certificate cert) {}

    private TestCerts() {}

    static Generated generate(int days, boolean sec1, String... dns) throws Exception {
        Path dir = Files.createTempDirectory("tls-test");
        Path ks = dir.resolve("c.p12");
        List<String> args = new ArrayList<>(List.of("generate-self-signed-certificate", "--keystore", ks.toString(),
                "--keystore-password", "pin-pin-pin", "--keystore-type", "PKCS12", "--alias", "c", "--subject-dn",
                "CN=" + dns[0].replace("*", "w"), "--days-valid", String.valueOf(days), "--key-algorithm", "EC",
                "--key-size-bits", "256", "--signature-algorithm", "SHA256withECDSA"));
        for (String d : dns) args.addAll(List.of("--subject-alternative-name-dns", d));
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        var rc = ManageCertificates.main(InputStream.nullInputStream(), log, log, args.toArray(String[]::new));
        if (rc != com.unboundid.ldap.sdk.ResultCode.SUCCESS) throw new IllegalStateException(log.toString());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks.toFile())) {
            store.load(in, "pin-pin-pin".toCharArray());
        }
        X509Certificate c = (X509Certificate) store.getCertificate("c");
        PrivateKey k = (PrivateKey) store.getKey("c", "pin-pin-pin".toCharArray());
        Files.delete(ks);
        Files.delete(dir);
        byte[] key = sec1
                ? pem("EC PRIVATE KEY", sec1(k))
                : pem("PRIVATE KEY", k.getEncoded());
        return new Generated(pem("CERTIFICATE", c.getEncoded()), key, c);
    }

    /** SEC1 s parametrima krivulje (kao {@code EC PRIVATE KEY} u Caddyjevom storageu). */
    private static byte[] sec1(PrivateKey k) throws Exception {
        PrivateKeyInfo pki = PrivateKeyInfo.getInstance(k.getEncoded());
        var inner = org.bouncycastle.asn1.sec.ECPrivateKey.getInstance(pki.parsePrivateKey());
        var withParams = new org.bouncycastle.asn1.sec.ECPrivateKey(256, inner.getKey(), inner.getPublicKey(),
                pki.getPrivateKeyAlgorithm().getParameters());
        return withParams.getEncoded();
    }

    static byte[] pem(String type, byte[] der) {
        return ("-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der)
                + "\n-----END " + type + "-----\n").getBytes(StandardCharsets.US_ASCII);
    }
}
