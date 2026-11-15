package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import net.slavus.spaas.repo.ClusterConfig;
import net.slavus.spaas.repo.ServiceSpec;
import org.junit.jupiter.api.Test;

class CaddyCertNamesTest {

    static final ClusterConfig CLUSTER = new ClusterConfig("c", "example.com", "a@example.com", null, null,
            ClusterConfig.Network.WIREGUARD, "edge1", null, false, null, null, 0);

    static ServiceSpec svc(String name, String domain) {
        return new ServiceSpec(name, "edge1", Map.of(), domain, new ServiceSpec.Expose("app", 80), null, null,
                List.of());
    }

    static byte[] compose(String names) {
        return ("""
                services:
                  app:
                    image: x:1
                    volumes: ["./_data/certs/%s:/certs"]
                    labels:
                      spaas.tls.name: "%s"
                      spaas.tls.dir: /certs
                """.formatted(names.split(",")[0].strip().replace("*.", "_wildcard."), names))
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void unionAcrossServices() {
        Map<String, byte[]> composes = new HashMap<>();
        composes.put("mail", compose("mail.example.org, smtp.mail.example.org"));
        composes.put("ldap", compose("ldap.example.com"));
        composes.put("web", "services:\n  app:\n    image: x:1\n".getBytes(StandardCharsets.UTF_8));
        // tuđe ime (bank.example.net) se ne traži, ostala imena istog servisa da
        composes.put("evil", compose("evil.example.com, bank.example.net"));
        var names = CaddyCertNames.required(CLUSTER, List.of(svc("mail", "mail.example.org"),
                svc("ldap", "ldap.example.com"), svc("web", "web.example.com"), svc("evil", "evil.example.com")),
                composes::get);
        assertEquals(new TreeSet<>(List.of("evil.example.com", "ldap.example.com", "mail.example.org",
                "smtp.mail.example.org")), names);
        // wildcard bez DNS providera se ne traži
        composes.put("ldap", compose("*.ldap.example.com, ldap.example.com"));
        assertEquals(new TreeSet<>(List.of("ldap.example.com")), CaddyCertNames.required(CLUSTER,
                List.of(svc("ldap", "ldap.example.com")), composes::get));
    }

    @Test
    void sharedNameStaysWhileOneServiceNeedsIt() {
        Map<String, byte[]> composes = Map.of("smtp", compose("mail.example.org"),
                "imap", compose("mail.example.org"));
        ServiceSpec smtp = svc("smtp", "mail.example.org");
        ServiceSpec imap = svc("imap", "mail.example.org");
        assertEquals(new TreeSet<>(List.of("mail.example.org")),
                CaddyCertNames.required(CLUSTER, List.of(smtp, imap), composes::get));
        // smtp obrisan: ime ostaje dok ga treba imap
        assertEquals(new TreeSet<>(List.of("mail.example.org")),
                CaddyCertNames.required(CLUSTER, List.of(imap), composes::get));
        assertEquals(new TreeSet<>(), CaddyCertNames.required(CLUSTER, List.of(), composes::get));
    }
}
