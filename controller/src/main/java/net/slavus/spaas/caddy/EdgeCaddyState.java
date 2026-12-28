package net.slavus.spaas.caddy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Stanje spaas Caddyja na edgeu u memoriji kontrolera (jedan klaster po kontroleru):
 * <ul>
 *   <li>brava po direktoriju Caddyja: svaka primjena ({@link CaddyApplier}) i nadogradnja imagea
 *       ({@link CaddyImageUpgrade}) piše {@code Caddyfile.new}, {@code Caddyfile} i {@code compose.yml} samo pod njom;
 *   <li>neuspjele promjene L4 portova (sha256 Caddyfilea): automatski pokušaj (watcher) ih ne ponavlja. Ne preživljava
 *       restart kontrolera: nakon restarta watcher pokuša još jednom (jedan kratak prekid HTTP-a), pa je opet zapamćena;
 *   <li>Caddy ne radi (ni vraćanje nije uspjelo): kritična pažnja edgea i ponovno {@code up -d} uz odgodu;
 *   <li>L4 portovi koje Docker nije mogao objaviti (port zauzet na hostu): sljedeći Caddyfile se iscrtava bez njih
 *       (pažnja edgea), dok ih korisnik ponovno ne spremi.
 * </ul>
 */
public final class EdgeCaddyState {

    static final String DOWN = "caddy-down";
    static final String UNBINDABLE = "l4-unbindable:";
    /** Najdulja odgoda ponovnog pokretanja Caddyja koji ne radi. */
    static final Duration MAX_BACKOFF = Duration.ofMinutes(30);

    private static final Map<String, ReentrantLock> LOCKS = new ConcurrentHashMap<>();
    private static final Map<String, String> FAILED_PORT_CHANGES = new ConcurrentHashMap<>();
    private static final Map<String, Down> DOWN_BY_ROOT = new ConcurrentHashMap<>();
    /** {@code 636/tcp} → razlog (Docker poruka). */
    private static final Map<String, String> UNBINDABLE_KEYS = new ConcurrentHashMap<>();
    static volatile Supplier<Instant> clock = Instant::now;

    /** Caddy ne radi od {@code since}; sljedeći automatski pokušaj nakon {@code nextTry}. */
    record Down(String message, int attempts, Instant nextTry) {}

    private EdgeCaddyState() {}

    static ReentrantLock lock(String root) {
        return LOCKS.computeIfAbsent(root, r -> new ReentrantLock());
    }

    /**
     * Drži li netko bravu Caddyja u {@code <basePath>/<dir>} (primjena ili nadogradnja u tijeku): provjera drifta tada
     * ne čita edge, jer bi vidjela napola zapisane datoteke.
     */
    public static boolean busy(String basePath, String dir) {
        return busy(basePath + "/" + dir);
    }

    static boolean busy(String root) {
        ReentrantLock l = LOCKS.get(root);
        return l != null && l.isLocked();
    }

    static boolean failedBefore(String root, String sha) {
        return sha.equals(FAILED_PORT_CHANGES.get(root));
    }

    static void portChangeFailed(String root, String sha) {
        FAILED_PORT_CHANGES.put(root, sha);
    }

    static void portChangeDone(String root) {
        FAILED_PORT_CHANGES.remove(root);
    }

    static Down down(String root) {
        return DOWN_BY_ROOT.get(root);
    }

    /** Caddy ne radi: pažnja i odgoda sljedećeg pokušaja (1, 2, 4… min, najviše {@link #MAX_BACKOFF}). */
    static void markDown(String root, String message) {
        Down old = DOWN_BY_ROOT.get(root);
        int attempts = old == null ? 1 : old.attempts() + 1;
        long minutes = Math.min(MAX_BACKOFF.toMinutes(), 1L << Math.min(attempts - 1, 10));
        DOWN_BY_ROOT.put(root, new Down(message, attempts, clock.get().plus(Duration.ofMinutes(minutes))));
    }

    static void markUp(String root) {
        DOWN_BY_ROOT.remove(root);
    }

    /** L4 ključevi ({@code 636/tcp}) koji se ne iscrtavaju jer ih Docker nije mogao objaviti. */
    public static Map<String, String> unbindable() {
        return Map.copyOf(UNBINDABLE_KEYS);
    }

    /** Docker nije mogao objaviti ove L4 ključeve ({@link CaddyApplier}; javno za testove spremanja). */
    public static void markUnbindable(Set<String> keys, String reason) {
        keys.forEach(k -> UNBINDABLE_KEYS.put(k, reason));
    }

    /**
     * Korisnik ponovno sprema L4 rutu s ovim portovima: pokušava se opet objaviti. Vraća maknute zapise, da ih
     * spremanje koje se ipak odbije prije commita vrati ({@link #restore}).
     */
    public static Map<String, String> retry(Set<String> keys) {
        Map<String, String> removed = new TreeMap<>();
        keys.forEach(k -> {
            String r = UNBINDABLE_KEYS.remove(k);
            if (r != null) removed.put(k, r);
        });
        return removed;
    }

    /** Vraća zapise koje je maknuo {@link #retry} (spremanje odbijeno prije commita). */
    public static void restore(Map<String, String> removed) {
        removed.forEach(UNBINDABLE_KEYS::putIfAbsent);
    }

    /** Image Caddyja bez modula {@code layer4} po direktoriju (zadnja primjena ili čitanje composea). */
    private static final Map<String, NoL4> NO_L4 = new ConcurrentHashMap<>();
    static final String NO_L4_KEY = "caddy-no-l4";

    /** Edge pokreće {@code image} bez L4 modula; {@code keys} su L4 ključevi koji zato nisu primijenjeni. */
    record NoL4(String image, Set<String> keys) {}

    static void markNoL4(String root, String image, Set<String> keys) {
        NO_L4.put(root, new NoL4(image, Set.copyOf(keys)));
    }

    static void clearNoL4(String root) {
        NO_L4.remove(root);
    }

    /** Image pročitan iz composea (status nadogradnje): bez L4 modula se pamti, s njim se zaboravlja. */
    static void noteImage(String root, String image) {
        if (CaddyCompose.imageHasL4(image)) NO_L4.remove(root);
        else NO_L4.putIfAbsent(root, new NoL4(image, Set.of()));
    }

    /** Image edgea bez L4 modula (poznat iz zadnje primjene ili statusa nadogradnje), prazno kad nije poznat. */
    public static java.util.Optional<String> noL4Image() {
        return NO_L4.values().stream().map(NoL4::image).findFirst();
    }

    /** Domene korisnikova Caddyfilea ({@code caddy.mode: external}), mala slova; null dok nisu pročitane. */
    private static volatile Set<String> userDomains;
    static final String USER_DOMAIN = "caddy-user-domain:";
    static final String EXTERNAL = "caddy-external";
    /** Domene spaasa izostavljene u zadnjoj primjeni jer ih ima korisnikov Caddyfile. */
    private static final Map<String, Set<String>> OMITTED = new ConcurrentHashMap<>();
    /** Zadnja primjena na korisnikov Caddy koja nije uspjela. */
    private static final Map<String, String> EXTERNAL_ERROR = new ConcurrentHashMap<>();

    /** Domene koje ima korisnikov Caddyfile; prazno u načinu {@code managed} i dok nisu pročitane. */
    public static Set<String> userDomains() {
        Set<String> d = userDomains;
        return d == null ? Set.of() : d;
    }

    static boolean userDomainsKnown() {
        return userDomains != null;
    }

    public static synchronized void setUserDomains(Set<String> domains) {
        userDomains = Set.copyOf(domains);
    }

    static synchronized void addUserDomain(String domain) {
        Set<String> next = new java.util.TreeSet<>(userDomains());
        next.add(domain);
        userDomains = Set.copyOf(next);
    }

    static void externalApplied(String root, Set<String> omitted) {
        EXTERNAL_ERROR.remove(root);
        OMITTED.put(root, Set.copyOf(omitted));
    }

    static void externalFailed(String root, String error) {
        EXTERNAL_ERROR.put(root, error);
    }

    /** Domene izostavljene u zadnjoj primjeni. */
    public static Set<String> omitted() {
        Set<String> out = new java.util.TreeSet<>();
        OMITTED.values().forEach(out::addAll);
        return out;
    }

    /** Kontejneri s kojih je način {@code external} isključen (ili se isključuje): rute se na njih više ne pišu. */
    private static final Set<String> RETIRED = ConcurrentHashMap.newKeySet();

    /** Primjena koja je krenula prije isključivanja ne smije vratiti rute na korisnikov Caddy. */
    static void retire(String container) {
        RETIRED.add(container);
    }

    static void unretire(String container) {
        RETIRED.remove(container);
    }

    static boolean retired(String container) {
        return RETIRED.contains(container);
    }

    /** {@code cluster.yml} je promijenjen izvan kontrolera (način je možda opet uključen): vrijedi git. */
    public static void clearRetired() {
        RETIRED.clear();
    }

    /** Način {@code external} je isključen: ništa o korisnikovu Caddyju više ne vrijedi. */
    public static synchronized void forgetExternal() {
        userDomains = null;
        OMITTED.clear();
        EXTERNAL_ERROR.clear();
    }

    /** Broj primjena Caddyfilea (svaki pokušaj), da watcher zna kad ponovno izračunati pažnju iscrtavanja. */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION = new java.util.concurrent.atomic.AtomicLong();
    /** sha256 zadnjeg uspješno primijenjenog Caddyfilea po direktoriju (prije micanja {@code layer4}). */
    private static final Map<String, String> APPLIED = new ConcurrentHashMap<>();

    static void applied(String root, String sha) {
        if (sha == null) APPLIED.remove(root);
        else APPLIED.put(root, sha);
        GENERATION.incrementAndGet();
    }

    public static long generation() {
        return GENERATION.get();
    }

    /** Je li Caddyfile sa sha256 {@code sha} zadnji uspješno primijenjen na nekom edgeu. */
    public static boolean lastApplied(String sha) {
        return APPLIED.containsValue(sha);
    }

    /**
     * Pažnja edgea: {@code caddy-down} (kritično), {@code l4-unbindable:<ključ>}, {@code caddy-no-l4},
     * {@code caddy-user-domain:<domena>} i {@code caddy-external}.
     */
    public static Map<String, String> attention() {
        Map<String, String> out = new TreeMap<>();
        DOWN_BY_ROOT.forEach((root, d) -> out.put(DOWN, "Caddy ne radi (" + root + "): " + d.message()
                + "; kontroler ga ponovno pokreće (pokušaj " + d.attempts() + ")"));
        UNBINDABLE_KEYS.forEach((k, r) -> out.put(UNBINDABLE + k, "L4 port " + k + " nije objavljen (" + r
                + "), pa nije u Caddyfileu; oslobodi port na gatewayu i ponovno spremi rutu"));
        NO_L4.forEach((root, n) -> {
            if (!n.keys().isEmpty()) {
                out.put(NO_L4_KEY, "Caddy na gatewayu (" + n.image() + ") nema L4 modul: L4 slušatelji "
                        + String.join(", ", new java.util.TreeSet<>(n.keys())) + " nisu primijenjeni (HTTP rute "
                        + "jesu); pokreni nadogradnju Caddyja na stranici Rute");
            }
        });
        omitted().forEach(d -> out.put(USER_DOMAIN + d, "Domenu " + d + " ima tvoj Caddyfile, pa je spaas ne "
                + "poslužuje; ukloni svoj blok ili promijeni domenu u spaasu"));
        EXTERNAL_ERROR.values().forEach(e -> out.put(EXTERNAL, "Promjene čekaju primjenu na tvoj Caddy: " + e));
        return out;
    }

    /** Testovi: sat za odgodu ponovnog pokretanja. */
    public static void useClock(Supplier<Instant> c) {
        clock = c;
    }

    /** Je li vrijeme za sljedeći automatski pokušaj pokretanja Caddyja koji ne radi. */
    static boolean retryDue(Down d) {
        return !clock.get().isBefore(d.nextTry());
    }

    /** Testovi: zaboravi sve (stanje je statično, dijele ga svi primjeri {@link CaddyApplier}). */
    public static void reset() {
        FAILED_PORT_CHANGES.clear();
        DOWN_BY_ROOT.clear();
        UNBINDABLE_KEYS.clear();
        NO_L4.clear();
        APPLIED.clear();
        forgetExternal();
        RETIRED.clear();
        clock = Instant::now;
    }
}
