package net.slavus.spaas.wg;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Problemi edgea koji traže pažnju, a ne ruše posao: preskočen vanjski peer ili ruta za podmrežu iza njega,
 * neuspjela sinkronizacija WireGuarda, vanjska ruta izostavljena iz Caddyfilea ili s promijenjenom DNS adresom.
 * Ključ je tema ({@code wg-peer:<ime>}, {@code wg-route:<cidr>}, {@code wg-sync}, {@code route:<ime>}…), vrijednost
 * poruka na hrvatskom. Prikazuje se kao pažnja edge noda ({@code NodeAttention}). Samo u memoriji: svaka
 * sinkronizacija ga ponovno izračuna.
 */
@ApplicationScoped
public class EdgeProblems {

    private final Map<String, String> problems = new ConcurrentSkipListMap<>();

    public void set(String key, String message) {
        problems.put(key, message);
    }

    public void clear(String key) {
        problems.remove(key);
    }

    /** Briše sve teme s prefiksom (npr. {@code wg-route:} prije novog izračuna ruta). */
    public void clearPrefix(String prefix) {
        problems.keySet().removeIf(k -> k.startsWith(prefix));
    }

    public Map<String, String> all() {
        return new TreeMap<>(problems);
    }
}
