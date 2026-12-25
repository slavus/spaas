package net.slavus.spaas.system;

import net.slavus.spaas.Mappers;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ObjectMapper;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import net.slavus.spaas.auth.Audit;
import net.slavus.spaas.change.Attention;
import net.slavus.spaas.repo.RepoMigrator;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Zapis nadogradnje samog spaasa ({@code <state>/self-upgrade.json}) i što kontroler s njim radi pri pokretanju.
 * Zapis piše {@link SelfUpgradeService} (status {@value #PENDING}), a mijenja ga pomoćni kontejner
 * ({@code spaas-self-upgrade}: {@value #DONE}, {@value #ROLLED_BACK}, {@value #FAILED}) i ovaj razred.
 * <ul>
 *   <li>{@value #PENDING} i ova verzija je {@code to}: nakon spremnosti ({@link StartupReadiness}) status
 *       {@value #DONE} i audit;</li>
 *   <li>{@value #ROLLED_BACK} (jednom, {@code handled}): audit i {@link RepoMigrator#revertAfterRollback} od
 *       {@code headBefore}; pažnja {@value #KIND_ROLLED_BACK} 7 dana. Neuspio povratak formata se ponavlja
 *       ({@link #retryFormatRevert}) dok je repo u novijem formatu;</li>
 *   <li>{@value #DONE}: pažnja {@value #KIND_DONE} (info) 24 h;</li>
 *   <li>čuvaju se zadnja {@value #KEEP} direktorija {@code <state>/upgrade/<id>} (backup baze i ključeva, logovi).</li>
 * </ul>
 * Greška ovdje nikad ne ruši pokretanje kontrolera.
 */
@ApplicationScoped
public class SelfUpgradeMarker {

    public static final String FILE = "self-upgrade.json";
    public static final String UPGRADE_DIR = "upgrade";
    public static final String PENDING = "pending";
    public static final String DONE = "done";
    public static final String ROLLED_BACK = "rolled-back";
    public static final String FAILED = "failed";
    public static final String KIND_DONE = "self-upgrade-done";
    public static final String KIND_ROLLED_BACK = "self-upgrade-rolled-back";
    public static final String KIND_FAILED = "self-upgrade-failed";
    static final int KEEP = 3;
    static final Duration DONE_INFO = Duration.ofHours(24);
    static final Duration ROLLED_BACK_ATTENTION = Duration.ofDays(7);
    /** Zapis {@value #PENDING} stariji od ovoga, a kontroler nije nova verzija: pomoćni kontejner je prekinut. */
    static final Duration PENDING_STALE = Duration.ofMinutes(15);
    static final String MANUAL = "ručni povratak: docs/guide/upgrade.md";
    /** Id nadogradnje: {@code yyyyMMdd-HHmmss-xxxxxx} (sortira se po vremenu, siguran za ljusku). */
    static final Pattern ID = Pattern.compile("\\d{8}-\\d{6}-[0-9a-f]{6}");
    private static final ObjectMapper JSON = Mappers.json();
    private static final Logger LOG = Logger.getLogger(SelfUpgradeMarker.class);

    /** Upis u audit (u produkciji {@link Audit#record(String, String, String)}). */
    @FunctionalInterface
    public interface Recorder {
        void record(String user, String action, String object);
    }

    /** Sadržaj {@value #FILE}; polja koja piše pomoćni kontejner su nullable. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Marker(String id, String from, String to, String fromImage, String toImage, String headBefore,
            String backupDir, String status, String startedAt, String user, String reason, String finishedAt,
            Boolean rollbackReady, Boolean formatReverted, Boolean handled) {

        public Marker withStatus(String status, String reason, String finishedAt) {
            return new Marker(id, from, to, fromImage, toImage, headBefore, backupDir, status, startedAt, user,
                    reason, finishedAt, rollbackReady, formatReverted, handled);
        }

        Marker handled(boolean reverted) {
            return new Marker(id, from, to, fromImage, toImage, headBefore, backupDir, status, startedAt, user,
                    reason, finishedAt, rollbackReady, reverted, true);
        }
    }

    private final Path stateDir;
    private final SpaasVersion version;
    private final Recorder audit;
    private final Function<String, Boolean> revertFormat;
    private final BooleanSupplier ready;
    private final Supplier<Instant> clock;
    private final Object lock = new Object();
    /** Je li repo u formatu novijem od podržanog (dok jest, neuspio povratak formata se ponavlja). */
    BooleanSupplier formatNewer = () -> true;

    @Inject
    public SelfUpgradeMarker(@ConfigProperty(name = "spaas.state-dir") String stateDir, SpaasVersion version,
            Audit audit, RepoMigrator migrator,
            @org.eclipse.microprofile.health.Readiness StartupReadiness readiness) {
        this(Path.of(stateDir), version, audit::record, migrator::revertAfterRollback, readiness::isReady,
                Instant::now);
        this.formatNewer = migrator::newerFormat;
    }

    public SelfUpgradeMarker(Path stateDir, SpaasVersion version, Recorder audit,
            Function<String, Boolean> revertFormat, BooleanSupplier ready, Supplier<Instant> clock) {
        this.stateDir = stateDir;
        this.version = version;
        this.audit = audit;
        this.revertFormat = revertFormat;
        this.ready = ready;
        this.clock = clock;
    }

    /** Pri pokretanju, u pozadini: start ne čeka na repo ni na spremnost. */
    void onStart(@Observes StartupEvent ev) {
        Thread.ofVirtual().name("spaas-self-upgrade-marker").start(() -> {
            handleStart();
            completeWhenReady(Duration.ofMinutes(10));
            awaitStale();
        });
    }

    /** Povratak (format repoa, pažnja, audit) i čišćenje starih direktorija; nikad ne baca. */
    public void handleStart() {
        try {
            Marker m = readOrNull();
            if (m != null && ROLLED_BACK.equals(m.status()) && !Boolean.TRUE.equals(m.handled())) {
                rolledBack(m);
            } else {
                retryFormatRevert();
            }
            if (m != null && PENDING.equals(m.status())) expireStale(m);
            prune(m == null ? null : m.id());
        } catch (RuntimeException e) {
            LOG.warnf("Zapis nadogradnje spaasa nije obrađen: %s", e.getMessage());
        }
    }

    /**
     * Zapis {@value #PENDING} za ovu verziju postaje {@value #DONE} kad je kontroler spreman (čeka najviše
     * {@code wait}). Pomoćni kontejner isto upisuje nakon tri UP; audit ide samo odavde.
     */
    public void completeWhenReady(Duration wait) {
        try {
            Marker m = readOrNull();
            if (m == null || !PENDING.equals(m.status()) || !version.current().equals(m.to())) return;
            long deadline = System.nanoTime() + wait.toNanos();
            while (!ready.getAsBoolean()) {
                if (System.nanoTime() >= deadline) return;
                Thread.sleep(500);
            }
            synchronized (lock) {
                Marker now = readOrNull();
                if (now == null || !now.id().equals(m.id())) return;
                if (PENDING.equals(now.status())) write(now.withStatus(DONE, null, stamp()));
            }
            audit.record(m.user(), "nadogradnja spaasa završena", m.from() + " → " + m.to());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.warnf("Završetak nadogradnje spaasa nije zapisan: %s", e.getMessage());
        }
    }

    /** Zapis {@value #PENDING} koji ova (ne nova) verzija vidi i nakon {@link #PENDING_STALE}: failed + pažnja. */
    private void expireStale(Marker m) {
        if (version.current().equals(m.to())) return;
        Instant started = instant(m.startedAt());
        if (started == null || clock.get().isBefore(started.plus(PENDING_STALE))) return;
        String why = "pomoćni kontejner je prekinut ili nije završio (zapis pending od " + m.startedAt()
                + "); provjeri helper.log u " + m.backupDir() + ", " + MANUAL;
        synchronized (lock) {
            Marker now = readOrNull();
            if (now == null || !now.id().equals(m.id()) || !PENDING.equals(now.status())) return;
            write(now.withStatus(FAILED, why, stamp()));
        }
        audit.record(m.user(), "nadogradnja spaasa prekinuta", m.from() + " → " + m.to() + ": " + why);
        LOG.warnf("Nadogradnja spaasa na %s: %s", m.to(), why);
    }

    /** Pozadinska nit nakon starta: kad zapis {@value #PENDING} ove verzije zastari, označi ga (jednom). */
    private void awaitStale() {
        try {
            Marker m = readOrNull();
            if (m == null || !PENDING.equals(m.status()) || version.current().equals(m.to())) return;
            Instant started = instant(m.startedAt());
            if (started == null) return;
            Duration wait = Duration.between(clock.get(), started.plus(PENDING_STALE).plusSeconds(5));
            if (wait.isNegative() || wait.compareTo(PENDING_STALE.plusMinutes(1)) > 0) return;
            Thread.sleep(wait);
            handleStart();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            LOG.warnf("Provjera zastarjelog zapisa nadogradnje nije uspjela: %s", e.getMessage());
        }
    }

    private void rolledBack(Marker m) {
        boolean reverted;
        try {
            reverted = Boolean.TRUE.equals(revertFormat.apply(m.headBefore()));
        } catch (RuntimeException e) {
            LOG.warnf("Povratak formata repoa nakon neuspjele nadogradnje nije uspio: %s", e.getMessage());
            reverted = false;
        }
        synchronized (lock) {
            // ponovno čitanje: pomoćni kontejner je za vrijeme povratka formata mogao dopisati rollbackReady
            Marker now = readOrNull();
            write((now != null && now.id().equals(m.id()) ? now : m).handled(reverted));
        }
        audit.record(m.user(), "nadogradnja spaasa vraćena", m.from() + " → " + m.to() + ": " + m.reason()
                + (reverted ? "" : "; format repoa nije vraćen"));
        LOG.warnf("Nadogradnja spaasa na %s je vraćena: %s", m.to(), m.reason());
    }

    /** Svakih 10 min: neuspio povratak formata repoa (vidi {@link #retryFormatRevert}). */
    @io.quarkus.scheduler.Scheduled(every = "10m", delayed = "10m",
            concurrentExecution = io.quarkus.scheduler.Scheduled.ConcurrentExecution.SKIP)
    void scheduledRetry() {
        retryFormatRevert();
    }

    /**
     * Povratak formata koji nakon povratka spaasa nije uspio (odbijen push, mreža) ponavlja se na sljedećim
     * pokretanjima i u pozadini, dok je repo u novijem formatu; inače bi kontroler trajno ostao samo za čitanje.
     * Uspjeh se zapisuje ({@code formatReverted}) i ide u audit. Nikad ne baca.
     */
    public void retryFormatRevert() {
        try {
            Marker m = readOrNull();
            if (m == null || !ROLLED_BACK.equals(m.status()) || !Boolean.TRUE.equals(m.handled())
                    || !Boolean.FALSE.equals(m.formatReverted()) || !formatNewer.getAsBoolean()) {
                return;
            }
            if (!Boolean.TRUE.equals(revertFormat.apply(m.headBefore()))) return;
            synchronized (lock) {
                Marker now = readOrNull();
                if (now == null || !now.id().equals(m.id())) return;
                write(now.handled(true));
            }
            audit.record(m.user(), "format repoa vraćen nakon povratka spaasa", m.from() + " → " + m.to());
        } catch (RuntimeException e) {
            LOG.warnf("Ponovni povratak formata repoa nije uspio: %s", e.getMessage());
        }
    }

    /** Pažnja klastera ({@code cluster.settings}). */
    public List<Attention> attention() {
        Marker m = readOrNull();
        if (m == null) return List.of();
        Instant finished = instant(m.finishedAt());
        Instant now = clock.get();
        if (DONE.equals(m.status()) && finished != null && now.isBefore(finished.plus(DONE_INFO))) {
            return List.of(new Attention(KIND_DONE, "info", "spaas je nadograđen s " + m.from() + " na " + m.to()));
        }
        if (FAILED.equals(m.status()) && (finished == null || now.isBefore(finished.plus(ROLLED_BACK_ATTENTION)))) {
            String msg = "Nadogradnja spaasa na " + m.to() + " nije provedena: "
                    + (m.reason() == null ? "razlog nije zapisan" : m.reason());
            if (!msg.contains(MANUAL)) msg += "; ako kontroler ne radi ispravno, " + MANUAL;
            return List.of(new Attention(KIND_FAILED, "error", msg));
        }
        if (ROLLED_BACK.equals(m.status()) && (finished == null || now.isBefore(finished.plus(ROLLED_BACK_ATTENTION)))) {
            String msg = "Nadogradnja spaasa na " + m.to() + " nije uspjela i vraćena je verzija " + m.from() + ": "
                    + (m.reason() == null ? "razlog nije zapisan" : m.reason());
            if (Boolean.FALSE.equals(m.formatReverted())) {
                msg += ". Migracija formata repoa nije vraćena (kasniji commitovi diraju iste datoteke), pa kontroler "
                        + "radi samo za čitanje; vidi docs/guide/upgrade.md";
            }
            if (Boolean.FALSE.equals(m.rollbackReady())) {
                msg += ". Stari kontroler nakon povratka nije prijavio spremnost; provjeri helper.log u "
                        + m.backupDir();
            }
            return List.of(new Attention(KIND_ROLLED_BACK, "error", msg));
        }
        return List.of();
    }

    public Optional<Marker> read() {
        return Optional.ofNullable(readOrNull());
    }

    /** Zapis ili null (nema ga ili je nečitljiv). */
    public Marker readOrNull() {
        Path f = stateDir.resolve(FILE);
        if (!Files.isRegularFile(f)) return null;
        try {
            Marker m = JSON.readValue(f.toFile(), Marker.class);
            return m != null && m.id() != null && ID.matcher(m.id()).matches() ? m : null;
        } catch (tools.jackson.core.JacksonException e) {
            LOG.warnf("%s nije čitljiv: %s", f, e.getMessage());
            return null;
        }
    }

    /** Atomski zapis (0600). */
    public void write(Marker m) {
        Path f = stateDir.resolve(FILE);
        try {
            Files.createDirectories(stateDir);
            Path tmp = Files.createTempFile(stateDir, FILE + ".", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                JSON.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), m);
                try {
                    Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Zapis " + f + " nije uspio", e);
        } catch (tools.jackson.core.JacksonException e) {
            throw new UncheckedIOException("Zapis " + f + " nije uspio", new IOException(e.getMessage(), e));
        }
    }

    /** Briše sve osim zadnjih {@value #KEEP} direktorija nadogradnje (po imenu = vremenu); {@code keep} uvijek ostaje. */
    void prune(String keep) {
        Path dir = stateDir.resolve(UPGRADE_DIR);
        if (!Files.isDirectory(dir)) return;
        List<Path> ids;
        try (Stream<Path> s = Files.list(dir)) {
            ids = s.filter(Files::isDirectory).filter(p -> ID.matcher(p.getFileName().toString()).matches())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString())).toList();
        } catch (IOException e) {
            LOG.warnf("Popis %s nije pročitan: %s", dir, e.getMessage());
            return;
        }
        List<Path> old = new ArrayList<>(ids.subList(0, Math.max(0, ids.size() - KEEP)));
        old.removeIf(p -> p.getFileName().toString().equals(keep));
        for (Path p : old) {
            try (Stream<Path> walk = Files.walk(p)) {
                for (Path x : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(x);
            } catch (IOException | UncheckedIOException e) {
                LOG.warnf("Stari backup nadogradnje %s nije obrisan: %s", p, e.getMessage());
            }
        }
    }

    String stamp() {
        return clock.get().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static Instant instant(String s) {
        if (s == null) return null;
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
