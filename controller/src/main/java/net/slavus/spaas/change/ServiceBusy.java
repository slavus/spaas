package net.slavus.spaas.change;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Servisi zauzeti dugotrajnim poslom (vraćanje backupa) u memoriji kontrolera. Dok je servis zauzet,
 * {@link ChangeService} odbija spremanje ({@link ServiceBusyException}, 409), a watcher odgađa primjenu s remotea.
 * Posao koji je zauzeo servis mijenja ga kroz {@link #asOwner}.
 */
@ApplicationScoped
public class ServiceBusy {

    private static final ThreadLocal<Set<String>> OWNED = ThreadLocal.withInitial(HashSet::new);

    private final Map<String, String> busy = new ConcurrentHashMap<>();

    /** False ako je servis već zauzet. */
    public boolean claim(String svc, String reason) {
        return busy.putIfAbsent(svc, reason) == null;
    }

    public void release(String svc) {
        busy.remove(svc);
    }

    /**
     * Zauzeti servis ostaje zauzet s novim razlogom (posao ga predaje čuvaru, bez trenutka u kojem je slobodan); false
     * kad servis nije zauzet.
     */
    public boolean replace(String svc, String reason) {
        return busy.replace(svc, reason) != null;
    }

    /** Razlog zauzeća ili prazno. */
    public Optional<String> reason(String svc) {
        return Optional.ofNullable(busy.get(svc));
    }

    /** {@code body} u trenutnoj niti smije mijenjati zauzeti servis (posao koji ga je zauzeo). */
    public <T> T asOwner(String svc, Supplier<T> body) {
        boolean added = OWNED.get().add(svc);
        try {
            return body.get();
        } finally {
            if (added) {
                OWNED.get().remove(svc);
            }
        }
    }

    /** Baca {@link ServiceBusyException} ako je servis zauzet, osim unutar {@link #asOwner} za taj servis. */
    public void checkFree(String svc) {
        String reason = busy.get(svc);
        if (reason != null && !OWNED.get().contains(svc)) {
            throw new ServiceBusyException(svc, reason);
        }
    }
}
