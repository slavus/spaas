package net.slavus.spaas.auth;

import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;

/** Bez vanjskih računa (dok LDAP iz Taska 7 ne zamijeni ovaj bean). */
@ApplicationScoped
@DefaultBean
public class NoExternalAuthenticator implements ExternalAuthenticator {

    @Override
    public Optional<ExternalUser> authenticate(String username, char[] password) {
        return Optional.empty();
    }
}
