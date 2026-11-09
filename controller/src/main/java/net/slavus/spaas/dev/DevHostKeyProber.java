package net.slavus.spaas.dev;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import net.slavus.spaas.adopt.HostKeyProber;

/** Samo za {@code quarkus:dev}: umjesto SSH-a vraća stalan izmišljen otisak za adresu i port. */
@Alternative
@Priority(1)
@IfBuildProfile("dev")
@ApplicationScoped
public class DevHostKeyProber implements HostKeyProber {

    @Override
    public String probe(String address, int port) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256")
                    .digest((address + ":" + port).getBytes(StandardCharsets.UTF_8));
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
