package net.slavus.spaas.testsupport;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.slavus.spaas.node.ExecResult;
import net.slavus.spaas.node.NodeExecutor;

/**
 * Testni {@link NodeExecutor}: ne izvršava ništa, nego redom bilježi svaki {@code exec} i {@code write}
 * u jedan popis {@link #events()}. Rezultate naredbi skriptira se s {@link #when}; prvo pravilo koje
 * odgovara pobjeđuje, a bez pravila vraća se exit 0 s praznim izlazom. {@link #read} služi iz memorije
 * koju {@code write} također ažurira.
 */
public final class RecordingExecutor implements NodeExecutor {

    /** Jedan događaj: naredba (content == null) ili zapis datoteke. */
    public record Event(String command, String path, byte[] content, String mode) {
        public boolean isWrite() {
            return path != null;
        }
    }

    private record Rule(Predicate<String> match, Supplier<ExecResult> result) {}

    // dretveno sigurno: tokovi (npr. LogStreams) zovu exec/stream iz drugih niti dok test čita commands()
    private final List<Event> events = new CopyOnWriteArrayList<>();
    private final List<Map.Entry<Predicate<String>, java.util.function.BiFunction<String, byte[], ExecResult>>>
            stdinRules = new CopyOnWriteArrayList<>();
    private final List<Rule> rules = new CopyOnWriteArrayList<>();
    private final Map<String, byte[]> files = Collections.synchronizedMap(new HashMap<>());
    private final List<String> reads = new CopyOnWriteArrayList<>();
    /** Naredba → stdin, za naredbe pozvane s nepraznim stdinom. */
    private final List<Map.Entry<String, byte[]>> stdins = new CopyOnWriteArrayList<>();
    private final List<String> unknown = new java.util.concurrent.CopyOnWriteArrayList<>();
    private volatile boolean strict;

    /** Strogi način: naredba bez pravila vraća izlaz 127 i bilježi se u {@link #unknown()}. */
    public RecordingExecutor strict() {
        strict = true;
        return this;
    }

    /** Naredbe bez pravila u strogom načinu. */
    public List<String> unknown() {
        return List.copyOf(unknown);
    }

    /** Naredbe koje sadrže {@code substring} vraćaju {@code result}. */
    public RecordingExecutor when(String substring, ExecResult result) {
        return when(c -> c.contains(substring), () -> result);
    }

    /** Općenito pravilo; {@code Supplier} omogućuje različite odgovore pri ponovljenim pozivima. */
    public RecordingExecutor when(Predicate<String> match, Supplier<ExecResult> result) {
        rules.add(new Rule(match, result));
        return this;
    }

    /** Kao {@link #when(Predicate, Supplier)}, uz naredbu i njezin stdin. */
    public RecordingExecutor whenStdin(Predicate<String> match,
            java.util.function.BiFunction<String, byte[], ExecResult> result) {
        stdinRules.add(Map.entry(match, result));
        return this;
    }

    /** Compose spaas Caddyja (image spaas/caddy), bez kojega CaddyApplier ne dira Caddy na nodeu. */
    public static final byte[] SPAAS_CADDY_COMPOSE =
            "name: caddy\nservices:\n  caddy:\n    image: spaas/caddy\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /** Datoteka koja već postoji na nodeu (bez događaja u {@link #events()}). */
    public RecordingExecutor seed(String path, byte[] content) {
        files.put(path, content);
        return this;
    }

    /** Putanje svih datoteka u memoriji (zapisane i {@link #seed}), npr. za lažni {@code find}. */
    public java.util.Set<String> paths() {
        synchronized (files) {
            return java.util.Set.copyOf(files.keySet());
        }
    }

    /** Sadržaj datoteke iz memorije bez zapisa u {@link #reads()}; null kad ne postoji. */
    public byte[] peek(String path) {
        return files.get(path);
    }

    /** Briše datoteku iz memorije (lažni {@code rm}), bez događaja. */
    public RecordingExecutor remove(String path) {
        files.remove(path);
        return this;
    }

    /** {@code <root>/compose.yml} spaas Caddyja, npr. {@code /services/caddy}. */
    public RecordingExecutor spaasCaddy(String root) {
        return seed(root + "/compose.yml", SPAAS_CADDY_COMPOSE);
    }

    public List<Event> events() {
        return events;
    }

    /** Samo naredbe, redoslijedom izvršavanja. */
    public List<String> commands() {
        return events.stream().filter(e -> !e.isWrite()).map(Event::command).toList();
    }

    /** Naredbe s nepraznim stdinom i taj stdin, redom. */
    public List<Map.Entry<String, byte[]>> stdins() {
        return List.copyOf(stdins);
    }

    /** Putanje svih {@link #read} poziva, redom. */
    public List<String> reads() {
        return reads;
    }

    public List<Event> writes() {
        return events.stream().filter(Event::isWrite).toList();
    }

    @Override
    public ExecResult exec(String command, Duration timeout) {
        return exec(command, new byte[0], timeout);
    }

    @Override
    public ExecResult exec(String command, byte[] stdin, Duration timeout) {
        events.add(new Event(command, null, null, null));
        if (stdin != null && stdin.length > 0) {
            stdins.add(Map.entry(command, stdin.clone()));
        }
        for (Rule r : rules) {
            if (r.match().test(command)) {
                return r.result().get();
            }
        }
        for (var r : stdinRules) {
            if (r.getKey().test(command)) return r.getValue().apply(command, stdin);
        }
        if (strict) {
            unknown.add(command);
            return new ExecResult(127, "", "naredba bez pravila u testu: " + command);
        }
        return new ExecResult(0, "", "");
    }

    @Override
    public void write(String path, byte[] content, String mode) {
        events.add(new Event(null, path, content, mode));
        files.put(path, content);
    }

    @Override
    public Optional<byte[]> read(String path) {
        reads.add(path);
        return Optional.ofNullable(files.get(path));
    }

    private volatile java.util.function.Function<String, LineStream> streams;
    private final java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();

    /** Odgovor na {@link #stream}: tok za naredbu (bez pravila stream baca {@link UnsupportedOperationException}). */
    public RecordingExecutor onStream(java.util.function.Function<String, LineStream> f) {
        this.streams = f;
        return this;
    }

    /** Tok koji vrati zadani tekst i završi (EOF). */
    public static LineStream textStream(String text) {
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.StringReader(text));
        return new LineStream() {
            @Override
            public java.io.BufferedReader reader() {
                return r;
            }

            @Override
            public void close() {}
        };
    }

    @Override
    public synchronized LineStream stream(String command) {
        events.add(new Event(command, null, null, null));
        var f = streams;
        if (f == null) {
            throw new UnsupportedOperationException("Tok naredbe nije podržan");
        }
        return f.apply(command);
    }

    /** Koliko puta je izvršitelj zatvoren. */
    public int closes() {
        return closes.get();
    }

    @Override
    public void close() {
        closes.incrementAndGet();
    }
}
