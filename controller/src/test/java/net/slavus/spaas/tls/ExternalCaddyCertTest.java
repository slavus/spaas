package net.slavus.spaas.tls;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.slavus.spaas.caddy.CaddyExternalException;
import net.slavus.spaas.testsupport.MemGit;
import org.junit.jupiter.api.Test;

/** Uz korisnikov Caddy nema isporuke certifikata: provjera nema ciljeva, a deploy koji je traži se odbija. */
class ExternalCaddyCertTest {

    @Test
    void noDeliveryFromUserCaddy() {
        var git = new MemGit()
                .put("cluster.yml", "name: test\nbaseDomain: test.local\nacmeEmail: a@test.local\nedgeNode: edge\n"
                        + "caddy:\n  takenOver: false\n  mode: external\n  container: moj-caddy\n")
                .put("nodes/edge.yml", "name: edge\naddress: 127.0.0.1\nhostKey: SHA256:x\n")
                .put("services/mail/app.yml", "name: mail\nnode: edge\n")
                .put("services/mail/compose.yml", "services:\n  web:\n    image: nginx:1.27\n    labels:\n"
                        + "      spaas.tls.name: mail.test.local\n");
        var loader = new CertDeliveryService.RepoLoader(git, null, null);
        assertTrue(loader.load().targets().isEmpty());
        assertThrows(CaddyExternalException.class, loader::edge);
    }
}
