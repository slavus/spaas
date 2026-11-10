package net.slavus.spaas.node;

import jakarta.enterprise.context.ApplicationScoped;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import net.slavus.spaas.change.RepoLock;

/**
 * Jedina brava razine noda: na jednom nodeu radi najviše jedna operacija koja zaustavlja kontejnere ili restarta node.
 * Drže je priprema čarobnjakom, postupno ojačavanje, provjera i primjena profila, ključevi klastera, ažuriranje i
 * restart OS-a, vraćanje backupa (cijelo vrijeme posla, i preko postojećeg), usklađivanje preuzetog servisa, primjena
 * servisa (spremanje s primjenom i primjena s remotea), ručni backup te stop, start i restart servisa.
 *
 * <p><b>Redoslijed brava:</b> NodeOps → RepoLock. Node se zauzima prije RepoLocka; pod RepoLockom se na NodeOps nikad
 * ne čeka (samo {@link #tryClaim} bez čekanja, npr. watcher koji primjenu na zauzetom nodeu odgađa), jer operacija
 * koja drži node može trebati RepoLock za svoj commit. {@link #claim(String, String, Duration)} zato pod RepoLockom
 * baca.
 *
 * <p>Posao koji je zauzeo node izvodi svoj rad kroz {@link #asOwner}; unutar toga {@link #hold} za isti node ne čeka
 * ni ne zauzima ponovno (npr. vraćanje backupa sprema konfiguraciju kroz ChangeService s primjenom).
 */
@ApplicationScoped
public class NodeOps {

    /** Koliko zahtjev (API) čeka zauzeti node prije 409 NODE_BUSY. */
    public static final Duration REQUEST_WAIT = Duration.ofSeconds(5);

    private final Map<String, String> busy = new ConcurrentHashMap<>();
    private final ThreadLocal<Set<String>> owned = ThreadLocal.withInitial(HashSet::new);
    /** Čekanje za {@link #claimWaiting}; testovi ga skraćuju. */
    public volatile Duration requestWait = REQUEST_WAIT;

    /**
     * Zauzima node za operaciju {@code what} (opis za poruku, npr. "priprema noda"), bez čekanja.
     *
     * @throws NodeBusyException ako na nodeu već radi druga operacija (poruka je kaže)
     */
    public void claim(String node, String what) {
        String current = take(node, what);
        if (current != null) throw new NodeBusyException(node, current);
    }

    /** Kao {@link #claim(String, String)}, bez iznimke: false ako je node zauzet. Smije se zvati i pod RepoLockom. */
    public boolean tryClaim(String node, String what) {
        return take(node, what) == null;
    }

    /** Raste pri svakom zauzimanju; {@link #claimedAt} pamti zadnje po nodeu (provjera drifta usred operacije). */
    private final java.util.concurrent.atomic.AtomicLong generation = new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, Long> claimedAt = new ConcurrentHashMap<>();

    /** Null kad je node zauzet ovim pozivom, inače operacija koja ga drži. */
    private String take(String node, String what) {
        String current = busy.putIfAbsent(node, what);
        if (current == null) claimedAt.put(node, generation.incrementAndGet());
        return current;
    }

    /** Trenutna generacija zauzimanja (za {@link #claimedSince}). */
    public long generation() {
        return generation.get();
    }

    /** Je li node zauzet nakon generacije {@code since} (i možda već pušten). */
    public boolean claimedSince(String node, long since) {
        return claimedAt.getOrDefault(node, 0L) > since;
    }

    /**
     * Zauzima node; na zauzeti node čeka do {@code wait}.
     *
     * @throws NodeBusyException ako je node i nakon čekanja zauzet
     * @throws IllegalStateException ako trenutna nit drži RepoLock (redoslijed brava NodeOps → RepoLock)
     */
    public void claim(String node, String what, Duration wait) {
        if (RepoLock.heldByCurrentThread()) {
            throw new IllegalStateException("Čekanje na node " + node + " pod RepoLockom (redoslijed je NodeOps → "
                    + "RepoLock)");
        }
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            String current = take(node, what);
            if (current == null) return;
            if (System.nanoTime() >= deadline) throw new NodeBusyException(node, current);
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new NodeBusyException(node, current);
            }
        }
    }

    /** Zauzimanje iz zahtjeva: čeka do {@link #requestWait}. */
    public void claimWaiting(String node, String what) {
        claim(node, what, requestWait);
    }

    public void release(String node) {
        busy.remove(node);
    }

    /** Operacija koja trenutno radi na nodeu. */
    public Optional<String> busy(String node) {
        return Optional.ofNullable(busy.get(node));
    }

    /** Svi zauzeti nodeovi (node → opis operacije). */
    public Map<String, String> all() {
        return new TreeMap<>(busy);
    }

    /** Drži li trenutna nit node kroz {@link #asOwner}. */
    public boolean owns(String node) {
        return owned.get().contains(node);
    }

    /** {@code body} u trenutnoj niti radi kao vlasnik noda (posao koji ga je zauzeo). */
    public <T> T asOwner(String node, Supplier<T> body) {
        boolean added = owned.get().add(node);
        try {
            return body.get();
        } finally {
            if (added) owned.get().remove(node);
        }
    }

    public void asOwner(String node, Runnable body) {
        asOwner(node, () -> {
            body.run();
            return null;
        });
    }

    /**
     * Kratka operacija na nodeu: zauzima ga za {@code body} (čeka do {@link #requestWait}) i otpušta nakon toga; ako
     * nit node već drži ({@link #asOwner}), samo izvodi {@code body}.
     *
     * @throws NodeBusyException ako je node zauzet
     */
    public <T> T hold(String node, String what, Supplier<T> body) {
        if (owns(node)) return body.get();
        claimWaiting(node, what);
        try {
            return asOwner(node, body);
        } finally {
            release(node);
        }
    }
}
