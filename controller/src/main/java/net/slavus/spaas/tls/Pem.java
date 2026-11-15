package net.slavus.spaas.tls;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.sec.ECPrivateKey;
import org.bouncycastle.asn1.x509.AlgorithmIdentifier;
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers;
import org.bouncycastle.asn1.DERNull;

/**
 * PEM certifikata i privatnih ključeva iz Caddyjevog storagea ({@code PRIVATE KEY}, {@code EC PRIVATE KEY},
 * {@code RSA PRIVATE KEY}). Poruke grešaka nikad ne sadrže sadržaj ključa.
 */
final class Pem {

    private static final Pattern BLOCK =
            Pattern.compile("-----BEGIN ([A-Z ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

    private Pem() {}

    /** Vlastita greška (poruka bez sadržaja ključa); sve ostale iznimke parsera se zamjenjuju općom porukom. */
    private static final class KeyProblem extends IllegalArgumentException {
        KeyProblem(String message) {
            super(message);
        }
    }

    /** Svi certifikati redom (prvi je list); prazno kad ih nema ili su neispravni. */
    static List<X509Certificate> certificates(byte[] pem) {
        List<X509Certificate> out = new ArrayList<>();
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            for (var c : cf.generateCertificates(new ByteArrayInputStream(pem))) {
                out.add((X509Certificate) c);
            }
            return out;
        } catch (GeneralSecurityException | RuntimeException e) {
            return List.of();
        }
    }

    /** Privatni ključ iz prvog PEM bloka ključa. */
    static PrivateKey privateKey(byte[] pem) {
        Matcher m = BLOCK.matcher(new String(pem, StandardCharsets.US_ASCII));
        while (m.find()) {
            String type = m.group(1);
            if (!type.endsWith("PRIVATE KEY")) continue;
            byte[] der = null;
            try {
                der = Base64.getMimeDecoder().decode(m.group(2));
                PrivateKeyInfo pki = switch (type) {
                    case "PRIVATE KEY" -> PrivateKeyInfo.getInstance(der);
                    case "EC PRIVATE KEY" -> {
                        ECPrivateKey ec = ECPrivateKey.getInstance(der);
                        if (ec.getParametersObject() == null) {
                            throw new KeyProblem("EC ključ bez parametara krivulje");
                        }
                        yield new PrivateKeyInfo(new AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey,
                                ec.getParametersObject()), ec);
                    }
                    case "RSA PRIVATE KEY" -> new PrivateKeyInfo(
                            new AlgorithmIdentifier(PKCSObjectIdentifiers.rsaEncryption, DERNull.INSTANCE),
                            org.bouncycastle.asn1.pkcs.RSAPrivateKey.getInstance(der));
                    default -> throw new KeyProblem("nepodržana vrsta ključa " + type);
                };
                var oid = pki.getPrivateKeyAlgorithm().getAlgorithm();
                String alg = oid.equals(X9ObjectIdentifiers.id_ecPublicKey) ? "EC"
                        : oid.equals(PKCSObjectIdentifiers.rsaEncryption) ? "RSA"
                        : "1.3.101.112".equals(oid.getId()) ? "Ed25519"
                        : null;
                if (alg == null) throw new KeyProblem("nepodržan algoritam ključa " + oid);
                return KeyFactory.getInstance(alg).generatePrivate(new PKCS8EncodedKeySpec(pki.getEncoded()));
            } catch (KeyProblem e) {
                throw e;
            } catch (Exception e) {
                // bez uzroka: iznimka parsera može nositi dijelove ključa
                throw new IllegalArgumentException("neispravan privatni ključ (" + type + ")");
            } finally {
                if (der != null) Arrays.fill(der, (byte) 0);
            }
        }
        throw new IllegalArgumentException("nema privatnog ključa u PEM-u");
    }

    /** Pripadaju li ključ i javni ključ certifikata istom paru (potpis i provjera). */
    static boolean matches(PrivateKey key, PublicKey pub) {
        String alg = switch (key.getAlgorithm()) {
            case "EC" -> "SHA256withECDSA";
            case "RSA" -> "SHA256withRSA";
            case "Ed25519", "EdDSA" -> "Ed25519";
            default -> null;
        };
        if (alg == null) return false;
        try {
            byte[] probe = "spaas-tls-par".getBytes(StandardCharsets.US_ASCII);
            Signature s = Signature.getInstance(alg);
            s.initSign(key);
            s.update(probe);
            byte[] sig = s.sign();
            s.initVerify(pub);
            s.update(probe);
            return s.verify(sig);
        } catch (GeneralSecurityException | RuntimeException e) {
            return false;
        }
    }

    /** SHA-256 (hex) dijelova, svaki s prefiksom duljine (bez dvoznačnosti spajanja). */
    static String sha256(byte[]... parts) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (byte[] p : parts) {
                md.update(java.nio.ByteBuffer.allocate(8).putLong(p.length).array());
                md.update(p);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
