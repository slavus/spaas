package net.slavus.spaas.ldap;

import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.util.ssl.KeyStoreKeyManager;
import com.unboundid.util.ssl.SSLUtil;
import com.unboundid.util.ssl.TrustAllTrustManager;
import com.unboundid.util.ssl.cert.ManageCertificates;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import net.slavus.spaas.rbac.LdapSettings;

/**
 * Ugrađeni LDAP poslužitelj za testove (UnboundID {@link InMemoryDirectoryServer}, bez Dockera): baza
 * {@value #BASE}, servisni račun {@value #BIND_DN}, korisnici ana i marko i grupe office i admins (i kao
 * {@code member} grupe i kao {@code memberOf} korisnika). Slušatelji: {@code ldap} (sa StartTLS-om) i {@code ldaps},
 * s certifikatom za {@code 127.0.0.1}.
 */
public final class LdapTestServer implements AutoCloseable {

    public static final String BASE = "dc=example,dc=hr";
    public static final String BIND_DN = "cn=spaas,dc=example,dc=hr";
    public static final String BIND_PASSWORD = "servis-lozinka-1";
    public static final String PEOPLE = "ou=people,dc=example,dc=hr";
    public static final String GROUPS = "ou=groups,dc=example,dc=hr";
    public static final String ANA_DN = "uid=ana,ou=people,dc=example,dc=hr";
    public static final String OFFICE = "cn=office,ou=groups,dc=example,dc=hr";
    public static final String ADMINS = "cn=admins,ou=groups,dc=example,dc=hr";
    public static final String ANA_PASSWORD = "ana-lozinka-1";
    public static final String MARKO_PASSWORD = "marko-lozinka-1";

    public final InMemoryDirectoryServer server;
    /** PEM certifikata poslužitelja (samopotpisan, vrijedi kao vlastiti CA). */
    public final String caPem;

    private LdapTestServer(InMemoryDirectoryServer server, String caPem) {
        this.server = server;
        this.caPem = caPem;
    }

    /** Poslužitelj s certifikatom za 127.0.0.1. */
    public static LdapTestServer start(Path dir) throws Exception {
        return start(dir, "127.0.0.1", null);
    }

    /**
     * Poslužitelj s certifikatom koji vrijedi samo za {@code dnsName} (null) ili {@code ip}: drugo ime hosta ne
     * prolazi provjeru.
     */
    public static LdapTestServer start(Path dir, String ip, String dnsName) throws Exception {
        Path ks = dir.resolve("server-" + System.nanoTime() + ".p12");
        String pin = "keystore-pin";
        List<String> args = new ArrayList<>(List.of("generate-self-signed-certificate", "--keystore", ks.toString(),
                "--keystore-password", pin, "--keystore-type", "PKCS12", "--alias", "server", "--subject-dn",
                "CN=" + (dnsName != null ? dnsName : ip), "--days-valid", "30", "--key-algorithm", "EC",
                "--key-size-bits", "256", "--signature-algorithm", "SHA256withECDSA"));
        if (dnsName != null) {
            args.addAll(List.of("--subject-alternative-name-dns", dnsName));
        }
        if (ip != null) {
            args.addAll(List.of("--subject-alternative-name-ip-address", ip));
        }
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        var rc = ManageCertificates.main(InputStream.nullInputStream(), log, log, args.toArray(String[]::new));
        if (rc != com.unboundid.ldap.sdk.ResultCode.SUCCESS) {
            throw new IllegalStateException("certifikat: " + log);
        }
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks.toFile())) {
            store.load(in, pin.toCharArray());
        }
        Certificate cert = store.getCertificate("server");
        String pem = "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(cert.getEncoded())
                + "\n-----END CERTIFICATE-----\n";

        SSLUtil serverSsl = new SSLUtil(new KeyStoreKeyManager(ks.toFile(), pin.toCharArray(), "PKCS12", "server"),
                new TrustAllTrustManager());
        InMemoryDirectoryServerConfig cfg = new InMemoryDirectoryServerConfig(BASE);
        cfg.setSchema(null);
        cfg.addAdditionalBindCredentials(BIND_DN, BIND_PASSWORD);
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        cfg.setListenerConfigs(
                InMemoryListenerConfig.createLDAPConfig("ldap", lo, 0, serverSsl.createSSLSocketFactory()),
                InMemoryListenerConfig.createLDAPSConfig("ldaps", lo, 0, serverSsl.createSSLServerSocketFactory(),
                        null));
        InMemoryDirectoryServer s = new InMemoryDirectoryServer(cfg);
        s.add("dn: " + BASE, "objectClass: top", "objectClass: domain", "dc: example");
        s.add("dn: " + PEOPLE, "objectClass: organizationalUnit", "ou: people");
        s.add("dn: " + GROUPS, "objectClass: organizationalUnit", "ou: groups");
        s.add("dn: " + ANA_DN, "objectClass: inetOrgPerson", "uid: ana", "cn: Ana", "sn: Anić",
                "displayName: Ana Anić", "mail: ana@example.hr", "userPassword: " + ANA_PASSWORD,
                "memberOf: " + OFFICE, "memberOf: " + ADMINS);
        s.add("dn: uid=marko," + PEOPLE, "objectClass: inetOrgPerson", "uid: marko", "cn: Marko", "sn: Markić",
                "userPassword: " + MARKO_PASSWORD);
        s.add("dn: " + OFFICE, "objectClass: groupOfNames", "cn: office", "member: " + ANA_DN);
        s.add("dn: " + ADMINS, "objectClass: groupOfNames", "cn: admins", "member: " + ANA_DN);
        s.startListening();
        return new LdapTestServer(s, pem);
    }

    public int ldapPort() {
        return server.getListenPort("ldap");
    }

    public int ldapsPort() {
        return server.getListenPort("ldaps");
    }

    public void addUser(String uid, String ou, String password, String... memberOf) throws Exception {
        List<String> lines = new ArrayList<>(List.of("dn: uid=" + uid + ",ou=" + ou + "," + BASE,
                "objectClass: inetOrgPerson", "uid: " + uid, "cn: " + uid, "sn: " + uid,
                "userPassword: " + password));
        for (String g : memberOf) {
            lines.add("memberOf: " + g);
        }
        server.add(lines.toArray(String[]::new));
    }

    public void addOu(String ou) throws Exception {
        server.add("dn: ou=" + ou + "," + BASE, "objectClass: organizationalUnit", "ou: " + ou);
    }

    /** Postavke za {@code memberOf} (bez groupBase) preko {@code url}. */
    public LdapSettings memberOfSettings(String url, boolean startTls) {
        return new LdapSettings(true, url, startTls, BIND_DN, PEOPLE, LdapSettings.DEFAULT_USER_FILTER, "uid",
                "mail", "displayName", null, "memberOf", 15, caPem, null, List.of());
    }

    /** Postavke s pretragom grupa ispod {@value #GROUPS} po atributu {@code member}. */
    public LdapSettings groupSearchSettings(String url, boolean startTls) {
        return new LdapSettings(true, url, startTls, BIND_DN, PEOPLE, LdapSettings.DEFAULT_USER_FILTER, "uid",
                "mail", "displayName", GROUPS, "member", 15, caPem, null, List.of());
    }

    public String startTlsUrl() {
        return "ldap://127.0.0.1:" + ldapPort();
    }

    public String ldapsUrl() {
        return "ldaps://127.0.0.1:" + ldapsPort();
    }

    @Override
    public void close() {
        server.shutDown(true);
    }
}
