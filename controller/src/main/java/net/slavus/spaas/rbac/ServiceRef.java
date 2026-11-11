package net.slavus.spaas.rbac;

import java.util.Map;
import net.slavus.spaas.repo.ServiceSpec;

/** Servis kako ga vidi provjera prava: ime i oznake iz {@code app.yml}. */
public record ServiceRef(String name, Map<String, String> labels) {

    public ServiceRef {
        labels = labels == null ? Map.of() : Map.copyOf(labels);
    }

    public static ServiceRef of(ServiceSpec spec) {
        return new ServiceRef(spec.name(), spec.labels());
    }
}
