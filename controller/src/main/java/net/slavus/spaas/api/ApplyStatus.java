package net.slavus.spaas.api;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Servisi čija je zadnja primjena (spremanje s apply ili ponovna primjena) pala; samo u memoriji. */
@ApplicationScoped
public class ApplyStatus {

    private final Set<String> failed = ConcurrentHashMap.newKeySet();

    public void record(String service, boolean ok) {
        if (ok) {
            failed.remove(service);
        } else {
            failed.add(service);
        }
    }

    public boolean failed(String service) {
        return failed.contains(service);
    }
}
