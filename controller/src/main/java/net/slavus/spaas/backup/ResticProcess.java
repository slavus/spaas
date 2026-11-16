package net.slavus.spaas.backup;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.slavus.spaas.node.ExecResult;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * restic kao podproces kontrolera ({@code spaas.restic-binary}, u imageu kontrolera {@code /usr/local/bin/restic}).
 * Tajne (lozinka repozitorija, administratorske vjerodajnice backupa) idu samo u okolinu podprocesa: nikad u argv,
 * datoteku ni log. Zato se argumenti provjeravaju: nijedan ne smije sadržavati vrijednost iz okoline.
 *
 * <p>Okolina počinje prazna (ništa od okoline kontrolera): zadana okolina, pa {@code PATH}, {@code HOME} u privatnom
 * privremenom direktoriju (0700, briše se nakon izvođenja), {@code RESTIC_CACHE_DIR} pod {@code spaas.state-dir}
 * (0700; cache je šifriran ključem repozitorija), {@code GOMEMLIMIT} ({@value #GO_MEMORY_LIMIT}) i
 * {@code AWS_EC2_METADATA_DISABLED=true}; te zadnje zadana okolina ne može promijeniti. Repozitorij
 * ({@code RESTIC_REPOSITORY}) smije biti samo {@code s3:} ili {@code rest:} ({@code rclone:} bi pokretao program,
 * {@code local:} pisao po disku kontrolera). stdin je prazan, stdout i stderr su ograničeni na
 * {@value #MAX_OUTPUT_BYTES} bajtova (višak se čita i odbacuje). Istek vremena prekida proces (SIGTERM, da restic
 * stigne maknuti svoj lock, pa SIGKILL nakon {@link #KILL_GRACE}).
 *
 * <p>Memorija: restic dijeli cgroup kontejnera s kontrolerom. Pokreće se kroz {@code /bin/sh} koji prije
 * {@code exec} upiše {@value #OOM_SCORE_ADJ} u {@code /proc/self/oom_score_adj}, pa OOM killer bira restic, a ne
 * kontroler; {@code GOMEMLIMIT} tjera Go GC da ostane ispod mekane granice.
 */
@ApplicationScoped
public class ResticProcess {

    static final int MAX_OUTPUT_BYTES = 8 * 1024 * 1024;
    static final Duration KILL_GRACE = Duration.ofSeconds(30);
    static final Duration REAP_WAIT = Duration.ofSeconds(10);
    static final String PATH = "/usr/local/bin:/usr/bin:/bin";
    static final String GO_MEMORY_LIMIT = "512MiB";
    static final String OOM_SCORE_ADJ = "1000";
    /** Privremeni cache {@code restic check}; ostaje samo ako je restic ubijen. */
    static final String CHECK_CACHE_PREFIX = "restic-check-cache-";
    /** Stariji od najduljeg održavanja (6 h) i sigurno nije u upotrebi. */
    static final Duration STALE_CHECK_CACHE = Duration.ofHours(7);
    /**
     * {@code /bin/sh -c SCRIPT restic args...}: {@code $0} je restic, {@code "$@"} argumenti (bez ljuske nad
     * argumentima); neuspjeli upis u oom_score_adj nije greška.
     */
    static final String OOM_WRAPPER = "{ echo " + OOM_SCORE_ADJ + " > /proc/self/oom_score_adj; } 2>/dev/null;"
            + " exec \"$0\" \"$@\"";
    /** Najkraća vrijednost iz okoline koja se traži u argumentima (kao {@link ResticMaintenance#redact}). */
    static final int MIN_SECRET_LENGTH = 4;
    static final int EXIT_TIMEOUT = 124;

    private static final Logger LOG = Logger.getLogger(ResticProcess.class);

    private final Path binary;
    private final Path cacheDir;

    @Inject
    public ResticProcess(@ConfigProperty(name = "spaas.restic-binary", defaultValue = "/usr/local/bin/restic")
            String binary, @ConfigProperty(name = "spaas.state-dir") String stateDir) {
        this(Path.of(binary), Path.of(stateDir));
    }

    public ResticProcess(Path binary, Path stateDir) {
        this.binary = binary;
        this.cacheDir = stateDir.resolve("restic-cache");
    }

    /**
     * Pokreće {@code restic <args>} s okolinom {@code env} i čeka kraj (najviše {@code timeout}).
     *
     * @return izlazni kod i izlaz; nakon isteka vremena kod {@value #EXIT_TIMEOUT} i poruka u stderr
     * @throws IllegalArgumentException neki argument sadrži vrijednost iz {@code env} (poruka bez vrijednosti)
     * @throws IllegalStateException restic se ne može pokrenuti
     */
    public ExecResult run(List<String> args, Map<String, String> env, Duration timeout) {
        return run(args, env, timeout, null);
    }

    /** Je li restic dostupan (izvršni {@code spaas.restic-binary}); JVM image ga nema. */
    public boolean available() {
        return Files.isRegularFile(binary) && Files.isExecutable(binary);
    }

    /**
     * Kao {@link #run(List, Map, Duration)}, u radnom direktoriju {@code workDir} (null: radni direktorij
     * kontrolera), npr. za relativne putanje u {@code restic backup}.
     */
    public ExecResult run(List<String> args, Map<String, String> env, Duration timeout, Path workDir) {
        checkArgs(args, env);
        checkRepository(env);
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary)) {
            throw new IllegalStateException("restic se ne može pokrenuti na kontroleru: nema izvršnog " + binary
                    + " (spaas.restic-binary)");
        }
        List<String> cmd = new ArrayList<>(args.size() + 4);
        cmd.addAll(List.of("/bin/sh", "-c", OOM_WRAPPER, binary.toString()));
        cmd.addAll(args);
        Path home = null;
        try {
            home = Files.createTempDirectory("spaas-restic-home.",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Files.createDirectories(cacheDir);
            Files.setPosixFilePermissions(cacheDir, PosixFilePermissions.fromString("rwx------"));
            removeStaleCheckCaches();
            ProcessBuilder pb = new ProcessBuilder(cmd);
            if (workDir != null) {
                pb.directory(workDir.toFile());
            }
            Map<String, String> penv = pb.environment();
            penv.clear();
            penv.putAll(env);
            penv.put("PATH", PATH);
            penv.put("HOME", home.toString());
            penv.put("RESTIC_CACHE_DIR", cacheDir.toString());
            penv.put("GOMEMLIMIT", GO_MEMORY_LIMIT);
            penv.put("AWS_EC2_METADATA_DISABLED", "true");
            pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
            Process p;
            try {
                p = pb.start();
            } catch (IOException e) {
                throw new IllegalStateException("restic se ne može pokrenuti na kontroleru (" + binary + "): "
                        + e.getMessage(), e);
            }
            return await(p, timeout);
        } catch (IOException e) {
            throw new UncheckedIOException("Privremeni direktorij za restic nije stvoren", e);
        } finally {
            if (home != null) {
                deleteTree(home);
            }
        }
    }

    /**
     * Nijedan argument ne smije sadržavati vrijednost iz okoline (barem {@value #MIN_SECRET_LENGTH} znaka).
     *
     * @throws IllegalArgumentException s imenom varijable, bez vrijednosti
     */
    public static void checkArgs(List<String> args, Map<String, String> env) {
        for (int i = 0; i < args.size(); i++) {
            String a = args.get(i);
            for (Map.Entry<String, String> e : env.entrySet()) {
                String v = e.getValue();
                if (v != null && v.length() >= MIN_SECRET_LENGTH && a.contains(v)) {
                    throw new IllegalArgumentException("Argument " + (i + 1) + " restica sadrži vrijednost "
                            + e.getKey() + " (tajne idu samo u okolinu)");
                }
            }
        }
    }

    /**
     * {@code RESTIC_REPOSITORY} mora biti {@code s3:} ili {@code rest:} (drugi backendi bi u kontroleru pokretali
     * programe ili pisali po disku).
     *
     * @throws IllegalArgumentException bez adrese u poruci (može sadržavati vjerodajnice)
     */
    public static void checkRepository(Map<String, String> env) {
        String repo = env.get("RESTIC_REPOSITORY");
        if (repo == null || !(repo.startsWith("s3:") || repo.startsWith("rest:"))) {
            throw new IllegalArgumentException("restic u kontroleru radi samo sa s3: i rest: repozitorijem");
        }
    }

    /** Privremeni cacheovi {@code restic check} koje je ostavio ubijeni restic. */
    private void removeStaleCheckCaches() {
        java.time.Instant before = java.time.Instant.now().minus(STALE_CHECK_CACHE);
        try (Stream<Path> s = Files.list(cacheDir)) {
            s.filter(d -> d.getFileName().toString().startsWith(CHECK_CACHE_PREFIX) && Files.isDirectory(d))
                    .filter(d -> {
                        try {
                            return Files.getLastModifiedTime(d).toInstant().isBefore(before);
                        } catch (IOException e) {
                            return false;
                        }
                    }).forEach(ResticProcess::deleteTree);
        } catch (IOException e) {
            LOG.debugf("Pregled cachea restica nije uspio: %s", e.getMessage());
        }
    }

    private static ExecResult await(Process p, Duration timeout) {
        Capture out = new Capture(p.getInputStream());
        Capture err = new Capture(p.getErrorStream());
        Thread to = Thread.ofVirtual().start(out);
        Thread te = Thread.ofVirtual().start(err);
        boolean timedOut = false;
        try {
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                timedOut = true;
                p.descendants().forEach(ProcessHandle::destroy);
                p.destroy();
                if (!p.waitFor(KILL_GRACE.toMillis(), TimeUnit.MILLISECONDS)) {
                    p.descendants().forEach(ProcessHandle::destroyForcibly);
                    p.destroyForcibly();
                    p.waitFor(REAP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
                }
            }
            // potomak koji drži cijev otvorenom ne smije zadržati poziv zauvijek
            to.join(Duration.ofSeconds(10));
            te.join(Duration.ofSeconds(10));
        } catch (InterruptedException e) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            try {
                // HOME se briše tek kad proces stvarno završi (ograničeno čekanje)
                p.waitFor(REAP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException again) {
                // svejedno dalje
            }
            Thread.currentThread().interrupt();
            throw new IllegalStateException("restic prekinut", e);
        } finally {
            closeQuietly(p.getInputStream());
            closeQuietly(p.getErrorStream());
        }
        String stderr = err.text();
        if (timedOut) {
            stderr = stderr + (stderr.isEmpty() || stderr.endsWith("\n") ? "" : "\n") + "restic prekinut nakon isteka"
                    + " vremena (" + timeout + ")\n";
            return new ExecResult(EXIT_TIMEOUT, out.text(), stderr);
        }
        return new ExecResult(p.exitValue(), out.text(), stderr);
    }

    /** Čita tok do kraja; zadržava prvih {@value #MAX_OUTPUT_BYTES} bajtova. */
    private static final class Capture implements Runnable {
        private final InputStream in;
        private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

        Capture(InputStream in) {
            this.in = in;
        }

        @Override
        public void run() {
            byte[] chunk = new byte[64 * 1024];
            try {
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    synchronized (buf) {
                        int room = MAX_OUTPUT_BYTES - buf.size();
                        if (room > 0) {
                            buf.write(chunk, 0, Math.min(room, n));
                        }
                    }
                }
            } catch (IOException e) {
                // tok zatvoren (proces prekinut): vrijedi ono što je pročitano
            }
        }

        String text() {
            synchronized (buf) {
                return buf.toString(StandardCharsets.UTF_8);
            }
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            // nebitno
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(f -> {
                try {
                    Files.deleteIfExists(f);
                } catch (IOException e) {
                    LOG.warnf("Privremena datoteka restica nije obrisana: %s", f);
                }
            });
        } catch (IOException e) {
            LOG.warnf("Privremeni direktorij restica nije obrisan: %s", dir);
        }
    }
}
