package net.slavus.spaas.dev;

import io.quarkus.arc.profile.IfBuildProfile;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import net.slavus.spaas.provision.PasswordBootstrap;

/** Samo za {@code quarkus:dev}: "prijava lozinkom" ide na dev izvršitelj noda umjesto pravog SSH-a. */
@Alternative
@Priority(1)
@IfBuildProfile("dev")
@ApplicationScoped
public class DevPasswordBootstrap extends PasswordBootstrap {

    @Inject
    public DevPasswordBootstrap(DevNodeExecutors executors) {
        super((node, password) -> executors.forNode(node.name()));
    }
}
