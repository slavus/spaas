package net.slavus.spaas.testsupport;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.slavus.spaas.backup.ResticProcess;
import net.slavus.spaas.node.ExecResult;

/**
 * Testni {@link ResticProcess}: ne pokreće restic, nego bilježi svaki poziv (argumenti i okolina). Rezultate se
 * skriptira s {@link #when}; prvo pravilo koje odgovara pobjeđuje, a bez pravila vraća se exit 0 s praznim
 * izlazom. Pravila se uspoređuju s {@link Call#line()}: {@code <RESTIC_REPOSITORY> <argumenti razmakom>}.
 *
 * <p>{@code @Vetoed}: {@code @ApplicationScoped} se nasljeđuje, a u {@code @QuarkusTest} bi ovo bio drugi bean tipa
 * {@link ResticProcess}.
 */
@jakarta.enterprise.inject.Vetoed
public final class RecordingRestic extends ResticProcess {

    /** Jedan poziv restica. */
    public record Call(List<String> args, Map<String, String> env) {
        public String repository() {
            return env.getOrDefault("RESTIC_REPOSITORY", "");
        }

        public String line() {
            return repository() + " " + String.join(" ", args);
        }
    }

    private record Rule(Predicate<Call> match, Supplier<ExecResult> result) {}

    private final List<Call> calls = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final List<Rule> rules = new java.util.concurrent.CopyOnWriteArrayList<>();

    public RecordingRestic() {
        super(Path.of("/nema/restica"), Path.of("/nema/stanja"));
    }

    /** Pozivi čiji {@link Call#line()} sadrži {@code substring} vraćaju {@code result}. */
    public RecordingRestic when(String substring, Supplier<ExecResult> result) {
        return when(c -> c.line().contains(substring), result);
    }

    public RecordingRestic when(Predicate<Call> match, Supplier<ExecResult> result) {
        rules.add(new Rule(match, result));
        return this;
    }

    public List<Call> calls() {
        return List.copyOf(calls);
    }

    @Override
    public ExecResult run(List<String> args, Map<String, String> env, Duration timeout) {
        // ista provjera kao pravi proces: tajna u argumentu je greška i u testu
        ResticProcess.checkArgs(args, env);
        ResticProcess.checkRepository(env);
        Call call = new Call(List.copyOf(args), Map.copyOf(env));
        calls.add(call);
        for (Rule r : rules) {
            if (r.match().test(call)) {
                return r.result().get();
            }
        }
        return new ExecResult(0, "", "");
    }
}
