package net.slavus.spaas.osupdate;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import net.slavus.spaas.jobs.Job;

/**
 * Postupno ažuriranje više nodeova (spec 13): redoslijed i serije.
 * <ul>
 *   <li>prvo nodeovi bez servisa, pa nodeovi sa servisima (svaka skupina u svojim serijama, redom imena), a edge
 *       zadnji i sam, bez obzira na {@code parallel}</li>
 *   <li>u seriji je najviše {@code parallel} (1, 2 ili 4) nodeova koji se ažuriraju istodobno</li>
 *   <li>prvi neuspjeh zaustavlja posao: nodeovi iz iste serije koji već rade završavaju, a sljedeće serije se ne
 *       pokreću; poruka navodi node i servis</li>
 * </ul>
 */
public final class RollingUpdate {

    public static final List<Integer> PARALLEL = List.of(1, 2, 4);

    /** Ishod ažuriranja jednog noda; {@code service} je servis koji nije prošao health check (ili null). */
    public record NodeOutcome(String node, boolean ok, String service, String message) {

        static NodeOutcome ok(String node) {
            return new NodeOutcome(node, true, null, null);
        }

        static NodeOutcome failed(String node, String service, String message) {
            return new NodeOutcome(node, false, service, message);
        }

        String describe() {
            return "node " + node + (service == null ? "" : ", servis " + service) + ": " + message;
        }
    }

    private RollingUpdate() {}

    /** Serije nodeova redom izvođenja. */
    public static List<List<String>> plan(List<String> nodes, Set<String> withServices, String edge, int parallel) {
        if (!PARALLEL.contains(parallel)) {
            throw new IllegalArgumentException("parallel mora biti 1, 2 ili 4: " + parallel);
        }
        List<String> without = nodes.stream().filter(n -> !n.equals(edge) && !withServices.contains(n)).sorted()
                .toList();
        List<String> with = nodes.stream().filter(n -> !n.equals(edge) && withServices.contains(n)).sorted().toList();
        List<List<String>> out = new ArrayList<>();
        chunk(without, parallel, out);
        chunk(with, parallel, out);
        if (nodes.contains(edge)) out.add(List.of(edge));
        return out;
    }

    private static void chunk(List<String> nodes, int size, List<List<String>> out) {
        for (int i = 0; i < nodes.size(); i += size) {
            out.add(List.copyOf(nodes.subList(i, Math.min(nodes.size(), i + size))));
        }
    }

    /**
     * Izvodi serije redom; nodeovi serije rade istodobno (virtualne niti). Vraća ishode pokrenutih nodeova; nakon
     * prvog neuspjeha nove serije se ne pokreću, a posao dobiva neuspio korak sa sažetkom.
     */
    public static List<NodeOutcome> run(Job job, List<List<String>> batches, Function<String, NodeOutcome> update) {
        List<NodeOutcome> done = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            List<String> batch = batches.get(i);
            job.log("Serija " + (i + 1) + "/" + batches.size() + ": " + String.join(", ", batch));
            List<NodeOutcome> outcomes = runBatch(batch, update);
            done.addAll(outcomes);
            List<NodeOutcome> failed = outcomes.stream().filter(o -> !o.ok()).toList();
            if (!failed.isEmpty()) {
                List<String> untouched = batches.subList(i + 1, batches.size()).stream().flatMap(List::stream)
                        .toList();
                job.step("Postupno ažuriranje").fail("zaustavljeno: "
                        + String.join("; ", failed.stream().map(NodeOutcome::describe).toList())
                        + (untouched.isEmpty() ? "" : ". Nisu dirani: " + String.join(", ", untouched)));
                return done;
            }
        }
        job.step("Postupno ažuriranje").ok("ažurirano nodeova: " + done.size());
        return done;
    }

    private static List<NodeOutcome> runBatch(List<String> batch, Function<String, NodeOutcome> update) {
        if (batch.size() == 1) return List.of(safe(batch.get(0), update));
        var results = new ConcurrentHashMap<String, NodeOutcome>();
        List<Thread> threads = new ArrayList<>();
        for (String n : batch) {
            threads.add(Thread.ofVirtual().name("os-update-" + n).start(() -> results.put(n, safe(n, update))));
        }
        for (Thread t : threads) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Čekanje serije ažuriranja prekinuto", e);
            }
        }
        return batch.stream().map(results::get).toList();
    }

    private static NodeOutcome safe(String node, Function<String, NodeOutcome> update) {
        try {
            return update.apply(node);
        } catch (RuntimeException e) {
            return NodeOutcome.failed(node, null, e.getMessage() == null ? e.getClass().getSimpleName()
                    : e.getMessage());
        }
    }
}
