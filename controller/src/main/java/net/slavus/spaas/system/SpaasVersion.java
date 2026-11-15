package net.slavus.spaas.system;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Verzija kontrolera i image kojim radi. Verzija je {@code spaas.version} (zadano {@code quarkus.application.version},
 * koju native build dobiva iz {@code SPAAS_VERSION}; varijabla okoline {@code SPAAS_VERSION} je nadjačava, npr. JVM
 * image za E2E). Image je {@code SPAAS_CONTROLLER_IMAGE} iz {@code /apps/spaas/.env} (upisuju ga instalacija i
 * nadogradnja); bez njega (razvoj, ručna instalacija) nadogradnja spaasa nije moguća.
 */
@ApplicationScoped
public class SpaasVersion {

    private final String current;
    private final String image;

    @Inject
    public SpaasVersion(@ConfigProperty(name = "spaas.version") String current,
            @ConfigProperty(name = "spaas.controller-image") Optional<String> image) {
        this(current, image.map(String::strip).filter(s -> !s.isEmpty()).orElse(null));
    }

    public SpaasVersion(String current, String image) {
        this.current = current;
        this.image = image;
    }

    /** Verzija ovog kontrolera, npr. {@code 0.9.0}. */
    public String current() {
        return current;
    }

    /** {@code SPAAS_CONTROLLER_IMAGE} ili null. */
    public String image() {
        return image;
    }
}
