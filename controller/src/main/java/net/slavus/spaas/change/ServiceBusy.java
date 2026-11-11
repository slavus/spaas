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
    /** Raste pri svakom zauzimanju; {@link #claimedAt} pamti zadnje po servisu (provjera drifta usred posla). */
    private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, Long> claimedAt = new ConcurrentHashMap<>();

    /**
     * Trajni čuvar (izvan memorije, npr. nedovršena nova glavna verzija Postgresa u {@code kept_dir}): razlog kad je
     * servis zauzet, inače null. Vrijedi i kad kontroler nakon pada nije uspio zauzeti servis u memoriji.
     */
    private volatile java.util.function.Function<String, String> persistent = s -> null;

    /** Postavlja trajnog čuvara (vidi {@link #persistent}); greška čuvara mora vratiti razlog (zauzeto). */
    public void persistentGuard(java.util.function.Function<String, String> guard) {
        this.persistent = guard;
    }

    private String persistentReason(String svc) {
        try {
            return persistent.apply(svc);
        } catch (RuntimeException e) {
            return "stanje nedovršenih poslova nije pročitano (" + e.getMessage() + ")";
        }
    }

    /** False ako je servis već zauzet (i kad ga drži trajni čuvar). */
    public boolean claim(String svc, String reason) {
        if (busy.containsKey(svc) || persistentReason(svc) != null) return false;
        if (busy.putIfAbsent(svc, reason) != null) return false;
        claimedAt.put(svc, generation.incrementAndGet());
        return true;
    }

    /** Trenutna generacija zauzimanja (za {@link #claimedSince}). */
    public long generation() {
        return generation.get();
    }

    /** Je li servis zauzet nakon generacije {@code since} (i možda već pušten). */
    public boolean claimedSince(String svc, long since) {
        return claimedAt.getOrDefault(svc, 0L) > since;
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

    /** Trenutno zauzeti servisi (kopija). */
    public java.util.Set<String> claimed() {
        return java.util.Set.copyOf(busy.keySet());
    }

    /** Razlog zauzeća (posao u memoriji, inače trajni čuvar) ili prazno. */
    public Optional<String> reason(String svc) {
        String r = busy.get(svc);
        return Optional.ofNullable(r != null ? r : persistentReason(svc));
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
        if (OWNED.get().contains(svc)) return;
        String reason = busy.get(svc);
        if (reason == null) reason = persistentReason(svc);
        if (reason != null) {
            throw new ServiceBusyException(svc, reason);
        }
    }
}
